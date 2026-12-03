package io.github.yeyi.agent.config

import io.github.yeyi.agent.Agent.Shutdownable
import io.github.yeyi.agent.AgentEvent
import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.OmniAgent
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.mcps
import io.github.yeyi.agent.memory.Memory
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

/**
 * 单个 agent 的实例作用域：由 [AgentRuntime.resolve] 解析出的运行时组件，加上本次 spawn 的
 * 身份（[agentId]）、会话记忆（[memory]）与定义中固化的行为配置。
 *
 * 同一 [AgentRuntime] 解析出的不同 scope 相互独立（注册表为各自副本，元素按引用共享）。
 *
 * **可缓存**：缓存 scope 的目的在于**持有运行时组件以便动态调整**——按 session 留存后，
 * 仍可向 [toolRegistry] 等注册表增删条目，改动在 agent 的下一轮请求即可见，无需重建 agent。
 * 定义后续变化不影响已解析的 scope；runtime 注册表的后续增删由 [AgentRuntime.syncScopes]
 * 按「只增不删」补入（scope 自己的条目不受影响）。定义名单同时是权限边界：
 * null 表示该类能力全量跟随；空名单表示显式禁用（不安装该类通道）；非空名单只补名单内
 * 条目——解析时未命中的名字不会让该类能力缺失，注册表仍保留（可能为空），待后续同步补入。
 *
 * **生命周期与持有**：本 scope 是拥有运行时组件、可被动态调整的句柄，runtime 只以弱引用
 * 登记它。被动同步（[AgentRuntime.syncScopes]）只对仍被调用方持有的 scope 生效：若需要
 * agent 随环境变化被动获得新增能力，必须让 scope 与 spawn 产物同生命周期持有；仅调用
 * [spawn] 而不保留 scope 时，agent 停留在装配时的能力集（已装配的注册表仍可被外部写入）。
 *
 * scope 只应 [spawn] 一次：插件安装与 agent 专属工具生成都在组装时完成，重复组装会因
 * 同名工具冲突失败；需要另一个 agent 时重新 resolve 出新的 scope。
 *
 * **注意**：这里的 scope 指依赖注入的作用域，与协程
 * [kotlinx.coroutines.CoroutineScope] 无关。
 *
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey）
 * @param memory 会话记忆，本次 spawn 产出的 agent 独占
 * @param llmProvider 本次 spawn 使用的 LLM provider
 * @param persona 角色描述，来自 [AgentDefinition]，供 [spawn] 组装使用
 * @param instructions 附加行为指令，来自 [AgentDefinition]，供 [spawn] 组装使用
 * @param maxIterations 单次 run 的最大迭代轮数，来自 [AgentDefinition]
 * @param maxMemoryRounds 记忆保留轮数，来自 [AgentDefinition]
 * @param toolRegistry 工具注册表
 * @param lazyToolRegistry 延迟加载工具注册表
 * @param toolsetRegistry 工具集注册表
 * @param skillRegistry 技能注册表
 * @param subagentRegistry 子代理注册表
 * @param mcpRegistry MCP 注册表；由本 spawn 从 definition 创建时，其关闭也由 spawn 负责
 * @param hook 运行时观察/介入 hook
 * @param modalityAdapter 历史消息 media 可见性适配器
 */
public class AgentScope(
    public val agentId: String,
    public val memory: Memory,
    public val llmProvider: LlmProvider,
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
    public val hook: AgentHook?,
    public val modalityAdapter: ModalityAdapter?
) {
    /**
     * 解析用的定义；由 [AgentRuntime.resolve] 写入，[AgentRuntime.syncScopes] 据此判断名单边界。
     * null 表示未记录来源（正常解析不会出现），此时同步按全量处理。
     */
    internal var definition: AgentDefinition? = null
}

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
 * scope 被回收后 agent 仍可运行，但不会再接收 [AgentRuntime.syncScopes] 的被动同步；
 * 需要被动同步时请保持 scope 与产物同生命周期。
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
        scope.hook?.let { hook(it) }
        scope.modalityAdapter?.let { modalityAdapter(it) }
        scope.toolRegistry?.let { tools(it) }
        scope.lazyToolRegistry?.let { lazyTools(it) }
        scope.toolsetRegistry?.let { toolsets(it) }
        scope.skillRegistry?.let { skills(it) }
        scope.subagentRegistry?.let { subagents(it) }
        scope.mcpRegistry?.let { mcps(it) }
    }
    return SpawnedAgent(delegate, this.mcpRegistry)
}

/**
 * spawn 产物：以 `by` 委托整体转发底层 [OmniAgent]，仅对 [Shutdownable.shutdown]
 * 追加 MCP 资源回收职责，其余能力（run / runStream / steer / feed / cancel）与
 * delegate 原生语义完全一致：
 * shutdown 后 [run] / [runStream] 因 delegate 的 runTurn 守卫抛 [IllegalStateException]，
 * [steer] 返回 false、[cancel] 返回 null。
 *
 * [shutdown] 是终态操作：回收底层资源（MCP 子进程等）、进行中回合以 [AgentEvent.Canceled]
 * 收尾并标记已关闭，之后调用 [run] 抛出 [IllegalStateException]；如需继续使用必须重新 spawn。
 * 幂等性由 delegate.shutdown()（scope.cancel 幂等）与 [McpRegistry.unregisterAll]
 * （一次性守卫）共同保证。
 *
 * 一个 scope 只应 [spawn] 一次（重复组装会因同名工具冲突失败），多个 agent 各自 resolve。
 * [shutdown] 回收本次组装持有的 MCP 资源（含 scope 内的 MCP 注册表），关闭后需重新解析
 * 才能继续使用。
 *
 * [cancel] 是可恢复的中断：只打断当前回合，SpawnedAgent 本身仍可继续使用；
 * 在途回合以 [AgentEvent.Canceled] 收尾——收集方按事件分支判断，不再 catch 取消异常。
 */
public class SpawnedAgent internal constructor(
    private val delegate: OmniAgent,
    private val mcpRegistry: McpRegistry? = null
) : OmniAgent by delegate {

    /** 永久关闭 Agent 并回收资源（MCP 子进程等）。幂等，可重复调用。 */
    override fun shutdown() {
        // delegate.shutdown()：scope.cancel() 是投递语义 —— 立即返回，活跃回合在 agent
        // scope 里异步收尾（NonCancellable 发完 Canceled）。这里不等它，紧跟的
        // unregisterAll() 是安全的：它只同步从 registry 删名（纯 Map 操作），在途工具
        // 调用手里已持有 client 引用，不受影响；真正的连接关闭在后台协程里执行且会跑完
        // （runCatching 吞异常、子进程被 destroy），无资源泄漏。且 scope.cancel 之后
        // 下游挂起点立即抛取消，在途调用基本走不到「检查连接已关」那一步。
        // 若将来 MCP 客户端改成「拆卸时同步中断在途请求」，此处的先后顺序需要重新审视。
        delegate.shutdown()
        mcpRegistry?.unregisterAll()
    }
}
