package io.github.yeyi.agent.memory.shared

import io.github.yeyi.agent.AgentPlugin
import io.github.yeyi.agent.AgentPluginContext
import io.github.yeyi.agent.llm.LlmProvider
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 共享记忆插件的接线类。
 *
 * 无 config block(`C = Unit`):所有配置项都是 [io.github.yeyi.agent.AgentBuilder.sharedMemory]
 * 的参数(directory / maxFileCount / maxFileCharSize / llmProvider),在构造本类时已经就绪——
 * 宿主不会也没办法再通过 `plugin(...) { }` 二次配置一个 `internal` 插件。
 *
 * 直接实现 [AgentPlugin],install 阶段只做内存接线、不碰磁盘:
 * 1. addInstruction("memory-guidance") 注册**静态段落**:提醒模型主动保存长期信息
 * 2. addInstruction("user-profile") 注册**动态段落**:首次渲染时在渲染协程里确保 `user.md` 存在
 *    (不存在则写空正文模板),之后每次渲染 system prompt 时读一次 user.md(正文为空则不注入)
 * 3. registerTool(SharedMemoryLoadTool(loader))  → load_shared_memory
 * 4. registerTool(SharedMemorySaveTool(loader, maxFileCharSize, llmProvider)) → save_shared_memory
 *
 * 补建 `user.md` 放在首次渲染而非 install:install 是同步接口而 store 读写是挂起函数,
 * 在 install 里 runBlocking 会用线程阻塞桥接 IO(并发打满 IO 池时形成许可环);首次渲染
 * 本身已是挂起边界,不阻塞任何线程,且首轮请求求值工具描述前文件与快照都已就绪。
 *
 * **user 永远等于磁盘当前值**:段落是 supplier,[io.github.yeyi.agent.ReActAgent] 每轮都重新
 * `persona.render()`,所以本会话写、其他会话写,都在下一次构建请求时生效——
 * 不需要 save 工具回调,也不需要 turn hook,更不持有其他会话的任何引用。
 *
 * 读取走 [SharedMemoryLoader.userProfile]:渲染本身是挂起函数,读盘就在渲染协程里挂起完成,
 * 不占线程阻塞、不加锁、不写盘;user.md 既不在清单里也不参与淘汰,不需要刷新 lastAccessedAt。
 *
 * 插件不持有 [SharedMemoryStore]、也不调 reload:存储、快照与条数淘汰都由 [SharedMemoryLoader]
 * 独占维护,读写入口内部自动重建快照。
 */
internal class SharedMemoryPlugin(
    private val loader: SharedMemoryLoader,
    private val maxFileCharSize: Int,
    private val llmProvider: LlmProvider?,
) : AgentPlugin<Unit> {

    override val id: String = "shared-memory"

    /** 首次渲染补建 `user.md` 的一次性门闩;任何失败(含取消)都会复位,下一轮重试。 */
    private val userMemoryPrepared = AtomicBoolean(false)

    override fun configure(block: Unit.() -> Unit) {
        // no-op: 本插件没有 config block,配置项全部在构造参数里
    }

    override fun install(context: AgentPluginContext) {
        // 主动保存的策略只能放在 system prompt:工具描述只说明"怎么用",不构成每轮的行为约束,
        // 模型容易只在用户明确说"记住"时才调用 save。
        context.addInstruction("memory-guidance") { MEMORY_GUIDANCE }

        // 每轮渲染时读一次 user.md:本会话与其他会话的写入都在下一轮生效。
        // 不存在/正文空白/读取失败时 supplier 返回 null,段落整段省略。
        // label 固定 "user-profile":同名段落原位替换,不追加。
        // 首次渲染时顺带补建 user.md(一次性,挂起写盘在渲染协程内完成)。
        context.addInstruction("user-profile") {
            ensureUserMemoryOnce()
            loader.userProfile()
        }

        // 注册两个工具(普通 Tool,不经过 CapabilityAdapter)
        context.registerTool(SharedMemoryLoadTool(loader))
        context.registerTool(SharedMemorySaveTool(loader, maxFileCharSize, llmProvider))
    }

    /**
     * 首次渲染前确保 user.md 存在(成功后不再重复)。
     *
     * 任何失败都会复位门闩,下一轮渲染重试:普通失败打 WARN 日志后降级为"没有画像",
     * 不拖垮整轮渲染;取消原样传出、不打日志。
     */
    private suspend fun ensureUserMemoryOnce() {
        if (!userMemoryPrepared.compareAndSet(false, true)) return
        try {
            ensureUserMemory()
        } catch (e: Throwable) {
            userMemoryPrepared.set(false)
            if (e is CancellationException) throw e
            log.warn("ensure user memory failed, treating as absent", e)
        }
    }

    /**
     * 若 user.md 不存在,创建空模板。
     *
     * 描述是**给读者看的**:说明这份文件装的是什么内容(内容口径),不是创作指引,
     * 也不是消费方式(注入进 system prompt 属于本插件的行为,写在这里只会随时间失真)。
     * 它不进模型上下文(user.md 不在记忆清单里),只随 frontmatter 落盘。
     *
     * 已存在时 transform 原样返回当前内容,而 store 对"内容未变"做 no-op(零 IO),
     * 所以后续每次渲染的补建不会重写文件(也就不会改写已有 user.md 的描述);真正发生的只有
     * loader.modify 末尾的 reload,首次渲染后的记忆清单快照就靠它。
     */
    private suspend fun ensureUserMemory() {
        val empty = SharedMemory.create(
            name = SharedMemory.USER_PROFILE_NAME,
            description = SharedMemory.USER_PROFILE_DESCRIPTION,
            now = Instant.now(),
        )
        loader.modify(SharedMemory.USER_PROFILE_NAME) { current ->
            current ?: empty.render(body = "")
        }
    }
}

/**
 * 保存与回忆的触发条件。
 *
 * 只写"什么时候该记、什么时候该回忆":该记什么、不要记什么,以及归属、模式、
 * 格式等细则,都在两个工具的 description 里，模型决定调用工具后自然能看到。
 * 保持简短是因为它是每轮固定开销。
 */
private val MEMORY_GUIDANCE: String = """
    共享记忆是跨会话可用的长期稳定的信息：所有会话、所有 agent 共用。善于记录/回忆是你的优良品质。
    - 记录：不要等用户要求，积极调用 save_shared_memory「记住/更正/忘记」某些信息（见该工具描述）。
    - 回忆：当任务与某个记忆文件的主题相关时，可调用 load_shared_memory 参考其中内容（记忆文件清单见该工具描述）。
""".trimIndent()
