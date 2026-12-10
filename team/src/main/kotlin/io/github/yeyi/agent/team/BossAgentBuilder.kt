package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.shared.SharedMemoryConfig
import io.github.yeyi.agent.memory.shared.sharedMemory
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import java.util.UUID

public class BossAgentBuilder internal constructor() {
    private var id0: String? = null
    private var bossPersona0: AgentPersona? = null
    private var llmProvider0: LlmProvider? = null
    private var memory0: Memory? = null
    private var maxMemoryRounds0: Int = 20
    private var maxIterations0: Int = 20
    private var modalityAdapter0: ModalityAdapter? = null
    private var hook0: AgentHook? = null

    private var toolRegistry0: ToolRegistry? = null
    private var lazyToolRegistry0: LazyToolRegistry? = null
    private var toolsetRegistry0: ToolsetRegistry? = null
    private var skillRegistry0: SkillRegistry? = null
    private var subagentRegistry0: SubagentRegistry? = null
    private var mcpRegistry0: McpRegistry? = null
    private var sharedMemory0: SharedMemoryConfig? = null
    private var onShutdown0: (() -> Unit)? = null

    private val baseRole: String = """
        You are the boss of a team. You can:
        1. Respond to chitchat directly.
        2. Handle simple questions using your tools.
        3. Split a composite task into workers (beast) by calling publish_task — see the tool description for available capabilities and how to choose a selection.

        **Async call rule**: 
        When you call publish_task or cancel_task, you MUST also write a short present-continuous
        transition message (e.g. "正在为您派发/取消任务，请稍等") in the same message.

        **About reports**: A user message whose text starts with "report:" is a system report from
        a worker about finished task results. It is NOT a real user input — treat it as an internal
        status update, not as if the user said something.
    """.trimIndent()

    /**
     * 注入 agent 身份标识。
     *
     * 不设置时 [build] 生成一个 UUID——它是 parent id：worker 的 agentId 由它派生
     * （`<bossId>/worker/<taskId>`），因此即使不显式设置，worker 的事件也能回溯到
     * 本次 boss 实例。
     */
    public fun id(value: String) {
        id0 = value
    }

    /**
     * 注入 boss persona — [AgentPersona.role] 由 framework 保留, 必须为空字符串.
     */
    public fun persona(persona: AgentPersona) {
        require(persona.role.isBlank()) {
            "AgentPersona.role is reserved by the BossAgent framework — must be blank. " +
                    "Use personality / knowledge / capabilities / instructions / extra to customize agent persona."
        }
        bossPersona0 = persona
    }

    public fun llmProvider(value: LlmProvider) {
        llmProvider0 = value
    }

    public fun memory(memory: Memory, maxRounds: Int) {
        memory0 = memory; maxMemoryRounds0 = maxRounds
    }

    public fun maxIterations(value: Int) {
        maxIterations0 = value
    }

    public fun modalityAdapter(adapter: ModalityAdapter) {
        modalityAdapter0 = adapter
    }

    /**
     * 运行时观察/介入 hook；同一个实例同时挂到 boss 与每个 worker（每次派发新建）。
     *
     * 按引用共享：boss 与 worker 的 LLM 调用、工具调用都会经过它，审批拒绝（如
     * ApprovalHook）同样作用于 worker 的工具调用。因此传入实例需支持并发使用；需要按
     * agent 隔离时传 `HookPipeline.copy()`，也不要在高频派发期间对同一实例 register。
     */
    public fun hook(value: AgentHook) {
        hook0 = value
    }

    /**
     * 注册 boss 可直接调用的工具池 — 作为只读来源并入 boss 的工具视图.
     * LLM 可见可调, 走 boss 同步路径, 无 beast 派发开销.
     *
     * 不接管也不写入传入的 registry：boss 自身的编排工具（发布/取消任务）与插件工具
     * 只存在于内部本地层，因此该池始终是普通工具池，可直接交给 worker 或其他 agent；
     * 构建后向它注册的新工具在 boss 的下一轮请求即可见。
     *
     * **注意**: 注册的工具由 boss LLM 直接控制 (同步阻塞当前 run), 必须确保
     * 工具执行耗时足够短, 否则会阻塞 boss 的 ReAct 循环.
     */
    public fun tools(registry: ToolRegistry) {
        toolRegistry0 = registry
    }

    /**
     * 注册延迟加载的工具池 — boss 通过 [Selection.Tool] 选用, pasture 解析注入 Horse.
     * 工具通过 [io.github.yeyi.agent.tool.lazy_loading.lazyTools] 机制按需激活.
     */
    public fun lazyTools(registry: LazyToolRegistry) {
        lazyToolRegistry0 = registry
    }

    public fun toolsets(registry: ToolsetRegistry) {
        toolsetRegistry0 = registry
    }

    public fun skills(registry: SkillRegistry) {
        skillRegistry0 = registry
    }

    public fun subagents(registry: SubagentRegistry) {
        subagentRegistry0 = registry
    }

    /**
     * 注册 MCP 服务 — 内容并入 worker 的 toolset 通道, boss LLM 不直接可见.
     *
     * 生命周期归调用方: [BossAgent.shutdown] 只停止 boss 自身, 不注销也不关闭传入的
     * registry; 不再使用时请由创建者调用 [McpRegistry.unregisterAll].
     */
    public fun mcps(registry: McpRegistry) {
        mcpRegistry0 = registry
    }

    /**
     * 跨会话共享记忆：boss 与它派出的 worker（beast）都安装。
     *
     * 与 [io.github.yeyi.agent.config.AgentRuntime.sharedMemory] 同构——配置按引用
     * 交给插件：worker 随每次派发新建，但同一目录在进程内落到同一个 loader，因此 boss
     * 与多个 worker 读写的是同一份记忆；null（不调用）表示都不装。
     */
    public fun sharedMemory(config: SharedMemoryConfig) {
        sharedMemory0 = config
    }

    /**
     * 注入 shutdown 钩子（internal，仅供框架组装使用）：在 [BossAgent.shutdown] 收尾阶段执行，
     * 负责回收本次 spawn 注入的私有资源（如内联 MCP 连接）。
     */
    internal fun onShutdown(value: () -> Unit) {
        onShutdown0 = value
    }

    public fun build(): BossAgent {
        val llm = requireNotNull(llmProvider0) { "llmProvider must be set" }
        val mem = requireNotNull(memory0) { "memory must be set" }

        // MCP 服务作为 Toolset 特例并入 worker 的能力通道：
        // 由 McpRegistry 自己组合私有存储, 不写入调用方的 ToolsetRegistry, 也不暴露私有表。
        // 此后 register / unregisterAll 动态反映到 boss 的能力清单与派发路径。
        mcpRegistry0?.let {
            toolsetRegistry0 = it.combineWith(toolsetRegistry0)
        }

        // 构建期合并一次：跨来源（调用方 Toolset 表 / MCP 私有表）的重名在此即失败，
        // 而不是拖到运行后首次读能力清单才抛（与 AgentBuilder.build 的 toolRegistry.all() 对齐）
        toolsetRegistry0?.all()

        val bulletinBoard = BulletinBoard()
        val bossScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        // worker 的 id 从这里派生，所以它必须始终有值：没显式设置也要生一个，
        // 否则 worker 的 agentId 会退化成「null/worker/<taskId>」。
        val bossId = id0 ?: UUID.randomUUID().toString()

        // Beast 直接使用调用方的共享池：boss 的编排工具在本地层，从不写入这里。
        val assembler = BeastAssembler(
            bossId = bossId,
            llmProvider = llm,
            maxMemoryRounds = maxMemoryRounds0,
            maxIterations = maxIterations0,
            toolRegistry = toolRegistry0,
            lazyToolRegistry = lazyToolRegistry0,
            toolsetRegistry = toolsetRegistry0,
            skillRegistry = skillRegistry0,
            subagentRegistry = subagentRegistry0,
            // worker 与 boss 同一套 hook：worker 的 LLM/工具调用同样可观测、可拦截
            hook = hook0,
            // worker 与 boss 安装同一配置：同一目录共享同一份记忆
            sharedMemory = sharedMemory0,
        )
        val pasture = Pasture(
            assembler = assembler,
            scope = bossScope,
        )
        val boss = buildBoss(bossId, mem, llm, bulletinBoard, bossScope, onShutdown0)

        // 短阻塞当前线程, 等订阅 collector 就位 (attach/observe 内部用 onSubscription +
        // CompletableDeferred 同步等到自己的 collector 注册, 几 ms 完成).
        // 调用方拿到的 BossAgent 已"开箱即用", 不再有"构造返回 ≠ 订阅就位"的隐性 race.
        runBlocking {
            pasture.observe(bulletinBoard)
            boss.attach(bulletinBoard)
        }

        return boss
    }

    private fun buildBoss(
        bossId: String,
        memory: Memory,
        llmProvider: LlmProvider,
        bulletinBoard: BulletinBoard,
        scope: CoroutineScope,
        onShutdown: (() -> Unit)?,
    ): BossAgent {
        // 能力清单在每次读取 publish_task.description 时现算：外部后续注册的
        // tool / toolset / skill / subagent（含 MCP）下一轮请求即可被发现，无需重建 boss。
        val capabilities: () -> Map<String, List<NamedCapability>> = {
            buildMap {
                lazyToolRegistry0?.let { reg ->
                    put(
                        Selection.Type.Tool.value,
                        reg.all().map { NamedCapability(it.name, it.description) }
                    )
                }
                toolsetRegistry0?.let { reg ->
                    put(
                        Selection.Type.Toolset.value,
                        reg.all().map { NamedCapability(it.name, it.description) }
                    )
                }
                skillRegistry0?.let { reg ->
                    put(
                        Selection.Type.Skill.value,
                        reg.all().map { NamedCapability(it.name, it.description) }
                    )
                }
                subagentRegistry0?.let { reg ->
                    put(
                        Selection.Type.Subagent.value,
                        reg.all().map { NamedCapability(it.name, it.description) }
                    )
                }
            }
        }

        val persona = AgentPersona(baseRole).apply { bossPersona0?.let { extra { it.toString() } } }
        val publishTask = PublishTaskTool(bulletinBoard, capabilities)
        val cancelTask = CancelTaskTool(bulletinBoard)

        val innerAgent = agent {
            id(bossId)
            persona(persona)
            llmProvider(llmProvider)
            memory(memory, maxMemoryRounds0)
            maxIterations(maxIterations0)
            modalityAdapter0?.let { modalityAdapter(it) }
            hook0?.let { hook(it) }
            // boss 自身装一份；worker 由 BeastAssembler 在同目录上各自安装
            sharedMemory0?.let { sharedMemory(it) }
            tool(publishTask)
            tool(cancelTask)
            // 本地层承载 boss 编排工具，共享池只读并入：不写回调用方的表，
            // 同一个池因此可以直接交给 worker 与其他 agent。
            tools(BossToolRegistry(shared = toolRegistry0))
        }

        return BossAgent(innerAgent, scope, onShutdown)
    }
}

public fun bossAgent(block: BossAgentBuilder.() -> Unit): BossAgent =
    BossAgentBuilder().apply(block).build()
