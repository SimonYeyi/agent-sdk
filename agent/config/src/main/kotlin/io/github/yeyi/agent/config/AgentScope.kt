package io.github.yeyi.agent.config

import io.github.yeyi.agent.Agent.Shutdownable
import io.github.yeyi.agent.AgentEvent
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.OmniAgent
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.hook.HookPipeline
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.mcps
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.shared.SharedMemoryConfig
import io.github.yeyi.agent.memory.shared.sharedMemory
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.skill.skills
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.subagent.subagents
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.lazyTools
import io.github.yeyi.agent.toolset.ToolsetRegistry
import io.github.yeyi.agent.toolset.toolsets
import kotlinx.coroutines.flow.Flow

/**
 * 单个 agent 的实例作用域：由 [AgentRuntime.resolve] 解析出的运行时组件，加上本次 spawn 的
 * 身份（[agentId]）、会话记忆（[memory]）与定义中固化的行为配置。
 *
 * 同一 [AgentRuntime] 解析出的不同 scope 相互独立（注册表为各自副本，元素按引用共享）。
 *
 * **可缓存**：缓存 scope 的目的在于**持有运行时组件以便动态调整**——按 session 留存后，
 * 仍可向 [toolRegistry] 等注册表增删条目、或替换 [llmProvider] 槽，改动在 agent 的下一轮
 * 请求即可见，无需重建 agent。
 * 定义后续变化不影响已解析的 scope；runtime 注册表的后续更新通过 [AgentRuntime.update]
 * 完成，换表后差异落到已关联 scope（scope 自己的条目只要不与 runtime 同名就不受影响）。
 * 各通道注册表（可能为空表）即本 scope 的能力边界（定义名单到注册表的投影规则见
 * [AgentDefinition]）：后续同步只增删边界内的条目；解析时未命中的名字不会让该能力缺失，
 * 注册表仍保留（可能为空），待后续同步补入。
 *
 * 除工具表外，本类各通道表为 null 与 runtime 的 null 同一语义——**不提供该能力**，
 * 只是范围落在单个 agent（局部不提供）；成因是 runtime 缺省或定义未启用该通道。**前提是
 * resolve 时 runtime 已提供该能力的表**：runtime 缺省的通道在 scope 上也是 null，
 * [AgentRuntime.update] 不会为已解析的 scope 补建，只能重新 resolve。工具表例外，恒有
 * （空表即无工具）。
 *
 * [hookPipeline] 在 config 路径同样恒有：resolve 恒下发一份私有副本（可经
 * [AgentRuntime.update] 换表），插件注册落在副本。类型保留可空：自定义组装不提供时为
 * null（spawn 不安装 hook 通道），此时 [AgentRuntime.update] 无表可投影。
 *
 * **生命周期与关联**：本 scope 是拥有运行时组件、可被动态调整的句柄。[spawn] 组装时
 * 把本 scope 关联进 [runtime]（[AgentRuntime.add]），产物 shutdown 时自动
 * 移出（[AgentRuntime.remove]）——[AgentRuntime.add] 后由 runtime 强持有、跟随产物生命周期。
 * 差异同步不依赖登记：resolve 后即被弱引用跟踪，未 spawn 的 scope 存活期间同样接收
 * 同步（resolve 与 spawn 之间没有盲区），只是不被强持有、可被正常回收。自定义组装
 * 路径由调用方经 [AgentRuntime.add] / [AgentRuntime.remove] 自行管理。
 *
 * scope 只应 [spawn] 一次：插件安装与 agent 专属工具生成都在组装时完成，重复组装会因
 * 同名工具冲突失败；需要另一个 agent 时重新 resolve 出新的 scope。
 *
 * **注意**：这里的 scope 指依赖注入的作用域，与协程
 * [kotlinx.coroutines.CoroutineScope] 无关。
 *
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey）
 * @param memory 会话记忆，本次 spawn 产出的 agent 独占
 * @param llmProvider 本次解析装入 LLM 槽的 provider；组装注入的是 `llmProvider` 属性的
 *   转发对象，之后替换槽对已组装 agent 下一轮生效（见该属性文档）
 * @param persona 角色描述，来自 [AgentDefinition]，供 [spawn] 组装使用
 * @param instructions 附加行为指令，来自 [AgentDefinition]，供 [spawn] 组装使用
 * @param maxIterations 单次 run 的最大迭代轮数，来自 [AgentDefinition]
 * @param maxMemoryRounds 记忆保留轮数，来自 [AgentDefinition]
 * @param toolRegistry 工具注册表，恒有（resolve 恒下发，可能为空表；工具通道没有
 *   「不启用」概念）
 * @param lazyToolRegistry 延迟加载工具注册表；null 表示本 agent 不提供 lazy 能力
 * @param toolsetRegistry 工具集注册表；null 表示本 agent 不提供该能力
 * @param skillRegistry 技能注册表；null 表示本 agent 不提供该能力
 * @param subagentRegistry 子代理注册表；null 表示本 agent 不提供该能力
 * @param mcpRegistry 本 agent 的 MCP 注册表；null 表示本 agent 不提供 MCP 能力。内联（完整形态）条目由 spawn 创建连接并负责关闭，
 *   引用（名字形态）条目关联全局同名配置、实例按引用共享，连接归 runtime
 * @param hookPipeline 本 agent 的 hook 流水线；config 路径恒非空（resolve 恒下发副本，可能
 *   为空表），插件注册落这份私有副本、各 agent 互不可见；null 表示自定义组装未提供该通道。
 *   runtime 换表时按 name 差异同步，同名不同实例会被拒绝（或由同步跳过）
 * @param sharedMemory 跨会话共享记忆配置，来自 [AgentRuntime]；null 表示本 agent 不安装
 *   共享记忆插件（与 runtime 未配置同一语义）。[spawn] 在组装时安装，自定义组装路径
 *   由调用方自行安装；记忆按目录在插件内部共享，多个 agent 配同一目录仍是一份
 * @param modalityAdapter 历史消息 media 可见性适配器
 */
public class AgentScope(
    public val agentId: String,
    public val memory: Memory,
    llmProvider: LlmProvider,
    public val persona: String?,
    public val instructions: String?,
    public val maxIterations: Int,
    public val maxMemoryRounds: Int,
    public val toolRegistry: ToolRegistry?,
    public val lazyToolRegistry: LazyToolRegistry?,
    public val toolsetRegistry: ToolsetRegistry?,
    public val skillRegistry: SkillRegistry?,
    public val subagentRegistry: SubagentRegistry?,
    public val mcpRegistry: McpRegistry?,
    public val hookPipeline: HookPipeline?,
    public val sharedMemory: SharedMemoryConfig?,
    public val modalityAdapter: ModalityAdapter?
) {
    private val mutableLlmProvider: MutableLlmProvider =
        MutableLlmProvider(llmProvider, null)

    /**
     * 本 scope 的 LLM 槽：get 恒返回同一个转发对象（每次调用转发到槽内当前实例），
     * [spawn] 组装注入的是该转发对象而非实例快照，因此换槽对已组装 agent 的下一轮请求
     * 生效，无需重建。
     *
     * 换槽有两个入口：setter 为 internal，由 [AgentRuntime.update] 重载基础实例时写入
     * （只换 provider 实例，model 覆盖保留在转发层）；实例级 model 切换经 [model] 写转发层。
     */
    public var llmProvider: LlmProvider
        get() = mutableLlmProvider
        internal set(value) {
            mutableLlmProvider.llmProvider = value
        }

    /**
     * 实例级 model 覆盖，独立于 [definition]：非 null 时覆盖基础 provider 的默认 model
     * （下一轮请求生效；请求级 [ChatRequest.model] 更优先，会盖过本值），null 表示不覆盖，
     * 跟随基础 provider 实例自身的默认 model。
     *
     * 这是动态覆盖、不是定义的一部分：config 层只负责让它生效，持久化由调用方自行负责。
     * resolve 时若定义为引用形态且带模型覆盖（[AgentDefinition.LlmProvider.Ref.model]），
     * 本字段初始即该值；之后设回 null 只取消覆盖（跟随基础实例默认 model），不会恢复
     * 定义里的覆盖初值——如需恢复，调用方应在 resolve 后自行保存初始值。
     */
    public var model: String?
        get() = mutableLlmProvider.model
        set(value) {
            mutableLlmProvider.model = value
        }

    /**
     * 来源 runtime：本 scope 的同步登记锚点——[spawn] 组装时自动登记进它、产物 shutdown
     * 自动移出；自定义组装路径经 [AgentRuntime.add] / [AgentRuntime.remove] 操作。
     * 由 [AgentRuntime.resolve] 写入，外部只读；null 表示未经 resolve（正常使用不会
     * 出现），此时 [spawn] 的自动登记跳过。
     */
    public var runtime: AgentRuntime? = null
        internal set

    /**
     * 解析用的定义；由 [AgentRuntime.resolve] 写入，[AgentRuntime.update] 据此判断名单边界、
     * [ownedMcpNames] 据此计算内联 MCP 名。正常解析必写；读取未经 resolve 写入的 scope
     * 会抛 [kotlin.UninitializedPropertyAccessException]。
     */
    internal lateinit var definition: AgentDefinition

    /**
     * 内联（完整形态）MCP 的名字：这些 MCP 由本 scope 从定义创建、连接归本 scope，
     * spawn 产物关闭时需回收；引用全局的 MCP 不在此列。
     */
    public val ownedMcpNames: List<String>
        get() = definition.mcps
            ?.filterIsInstance<AgentDefinition.Mcp.Defined>()
            ?.map { it.name }
            ?: emptyList()

    private class MutableLlmProvider(
        var llmProvider: LlmProvider,
        var model: String?,
    ) : LlmProvider {
        override val name: String get() = llmProvider.name
        override suspend fun chat(request: ChatRequest): ChatResponse =
            llmProvider.chat(request.withModel(model))

        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> =
            llmProvider.chatStream(request.withModel(model))
    }
}

/** 把实例级 [model] 覆盖写入请求：请求已带 model 时保持原样（请求级优先）；否则用实例级 [model] 填充（null 则不填，provider 取自身默认）。 */
private fun ChatRequest.withModel(model: String?): ChatRequest =
    if (model == null || this.model != null) this else copy(model = model)

/**
 * 用本 scope 的组件组装一个可运行的 agent。
 *
 * 注册表按引用交给 agent（builder 接管，不复制），因此组装之后向 [toolRegistry] 等注册表
 * 增删条目，下一轮请求即可见 —— 这是缓存 scope 的用途：持有运行时组件以动态调整，
 * 而不是反复重建。
 *
 * 组装一次：插件安装与 agent 专属工具生成都在本方法内完成，重复调用会因同名工具冲突
 * 失败；需要新 agent 时请重新 resolve。
 *
 * 组装时把本 scope 关联进 [runtime]（[AgentRuntime.add]），产物 shutdown 时
 * 自动移出（[AgentRuntime.remove]）：产物存活期间持续接收 [AgentRuntime.update] 的被动
 * 差异同步，shutdown 后不再接收。
 */
public fun AgentScope.spawn(): SpawnedAgent {
    val scope = this
    val delegate = agent {
        id(scope.agentId)
        persona(AgentPersona(scope.persona ?: "").apply {
            scope.instructions?.let { instructions(it) }
        })
        llmProvider(scope.llmProvider)
        memory(scope.memory, scope.maxMemoryRounds)
        maxIterations(scope.maxIterations)
        scope.hookPipeline?.let { hook(it) }
        scope.sharedMemory?.let { sharedMemory(it) }
        scope.modalityAdapter?.let { modalityAdapter(it) }
        scope.toolRegistry?.let { tools(it) }
        scope.lazyToolRegistry?.let { lazyTools(it) }
        scope.toolsetRegistry?.let { toolsets(it) }
        scope.skillRegistry?.let { skills(it) }
        scope.subagentRegistry?.let { subagents(it) }
        scope.mcpRegistry?.let { mcps(it) }
    }
    // 组装成功即关联进来源 runtime：产物存活期间持续接收 [AgentRuntime.update]，
    // shutdown 时（下方 onShutdown）自动移出，runtime 不再强持有本 scope。未经 resolve
    // （runtime 为 null）时跳过登记——无来源可登记。
    scope.runtime?.add(scope)
    // onShutdown 在 delegate.shutdown() 之后执行：delegate.shutdown() 的 scope.cancel() 是
    // 投递语义（立即返回、回合异步收尾），紧随的 unregister 因此安全——只同步删名，在途
    // 调用已持有 client 引用、连接关闭异步完成（runCatching 吞异常、子进程被 destroy），
    // 无资源泄漏。若将来 MCP 客户端改成「拆卸时同步中断在途请求」，此顺序需重新审视。
    return SpawnedAgent(delegate) {
        scope.runtime?.remove(scope)
        scope.mcpRegistry?.unregister(scope.ownedMcpNames)
    }
}

/**
 * spawn 产物：以 `by` 委托整体转发底层 [OmniAgent]，仅对 [Shutdownable.shutdown]
 * 追加 [onShutdown] 资源回收钩子（由 [spawn] 组装时注入，负责回收本次挂载的额外
 * 资源，如内联 MCP 连接），其余能力（run / runStream / steer / feed / cancel）与
 * delegate 原生语义完全一致：
 * shutdown 后 [run] / [runStream] 因 delegate 的 runTurn 守卫抛 [IllegalStateException]，
 * [steer] 返回 false、[cancel] 返回 null。
 *
 * [shutdown] 是终态操作：先 delegate.shutdown()（进行中回合以 [AgentEvent.Canceled]
 * 收尾并标记已关闭，之后调用 [run] 抛出 [IllegalStateException]），再执行 [onShutdown]
 * （移出来源 runtime 的同步集合、回收内联 MCP 连接）；如需继续使用必须重新 spawn。
 * 幂等性由 delegate.shutdown()（scope.cancel 幂等）与 [onShutdown] 钩子自身的幂等
 * 共同保证。
 *
 * 一个 scope 只应 [spawn] 一次（重复组装会因同名工具冲突失败），多个 agent 各自 resolve。
 * [shutdown] 只回收内联（完整形态）MCP 的连接；引用全局的 MCP 实例按引用共享、连接归
 * runtime，不受本次 shutdown 影响，关闭后需重新解析才能继续使用。
 *
 * [cancel] 是可恢复的中断：只打断当前回合，SpawnedAgent 本身仍可继续使用；
 * 在途回合以 [AgentEvent.Canceled] 收尾——收集方按事件分支判断，不再 catch 取消异常。
 */
public class SpawnedAgent internal constructor(
    private val delegate: OmniAgent,
    private val onShutdown: (() -> Unit)? = null
) : OmniAgent by delegate {

    /** 永久关闭 Agent 并回收资源。先 delegate.shutdown()，再执行 [onShutdown] 钩子。幂等。 */
    override fun shutdown() {
        delegate.shutdown()
        onShutdown?.invoke()
    }
}
