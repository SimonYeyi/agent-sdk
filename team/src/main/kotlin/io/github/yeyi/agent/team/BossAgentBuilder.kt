package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.memory.Memory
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

public class BossAgentBuilder internal constructor() {
    private var id0: String? = null
    private var bossPersona0: AgentPersona? = null
    private var llmProvider0: LlmProvider? = null
    private var memory0: Memory? = null
    private var maxRounds0: Int = 20
    private var maxIterations0: Int = 20
    private var modalityAdapter0: ModalityAdapter? = null
    private var hook0: AgentHook? = null

    private var toolRegistry0: ToolRegistry? = null
    private var lazyToolRegistry0: LazyToolRegistry? = null
    private var toolsetRegistry0: ToolsetRegistry? = null
    private var skillRegistry0: SkillRegistry? = null
    private var subagentRegistry0: SubagentRegistry? = null
    private var mcpRegistry0: McpRegistry? = null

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
     * 注入 agent 身份标识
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
        memory0 = memory; maxRounds0 = maxRounds
    }

    public fun maxIterations(value: Int) {
        maxIterations0 = value
    }

    public fun modalityAdapter(adapter: ModalityAdapter) {
        modalityAdapter0 = adapter
    }

    public fun hook(value: AgentHook) {
        hook0 = value
    }

    /**
     * 注册 boss 可直接调用的工具池 — 由 innerAgent 接管，与 boss 同步链路的工具同表.
     * LLM 可见可调, 走 boss 同步路径, 无 beast 派发开销.
     *
     * 工具表按引用交给 innerAgent 接管：构建后向它注册的新工具在下一轮请求即可见；
     * boss 自身的工具（发布/取消任务）也会写入该表。因此同一实例只能供一个 boss 使用 ——
     * 再建第二个 boss 会因 publish_task / cancel_task 重名抛 ToolDuplicateException；
     * 需要多个 boss 时各自传入 `ToolRegistry.copy()` 出的副本。
     *
     * 写入该表的 boss 专属编排工具会被标记为内部工具，boss 派生 beast 的组装会复制该表
     * 并剔除它们，因此发布/取消任务不会渗透到 beast。该过滤只覆盖 BeastAssembler 这条路径，
     * 其他直接使用该表的消费者仍能看到它们，需要时自行 copy 并排除。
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

        val assembler = BeastAssembler(
            llmProvider = llm,
            toolRegistry = toolRegistry0,
            lazyToolRegistry = lazyToolRegistry0,
            toolsetRegistry = toolsetRegistry0,
            skillRegistry = skillRegistry0,
            subagentRegistry = subagentRegistry0,
            maxIterations = maxIterations0,
            maxRounds = maxRounds0,
        )
        val pasture = Pasture(
            assembler = assembler,
            scope = bossScope,
        )
        val boss = buildBoss(mem, llm, bulletinBoard, bossScope)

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
        memory: Memory,
        llmProvider: LlmProvider,
        bulletinBoard: BulletinBoard,
        scope: CoroutineScope,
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
            id0?.let { id(it) }
            persona(persona)
            llmProvider(llmProvider)
            memory(memory, maxRounds0)
            maxIterations(maxIterations0)
            modalityAdapter0?.let { modalityAdapter(it) }
            hook0?.let { hook(it) }
            tool(publishTask)
            tool(cancelTask)
            toolRegistry0?.let { tools(it) }
        }

        return BossAgent(innerAgent, scope)
    }
}

public fun bossAgent(block: BossAgentBuilder.() -> Unit): BossAgent =
    BossAgentBuilder().apply(block).build()
