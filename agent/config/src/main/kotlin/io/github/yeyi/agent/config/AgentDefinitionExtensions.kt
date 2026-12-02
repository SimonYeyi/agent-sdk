package io.github.yeyi.agent.config

import io.github.yeyi.agent.Agent.Shutdownable
import io.github.yeyi.agent.AgentEvent
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.OmniAgent
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.mcps
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.skill.skills
import io.github.yeyi.agent.subagent.subagents
import io.github.yeyi.agent.tool.lazy_loading.lazyTools
import io.github.yeyi.agent.toolset.toolsets

/**
 * 从 AgentDefinition 和 AgentRuntime 构建 Agent 实例。
 *
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey），唯一性由调用方保证。
 * @param memory 会话记忆，本次 spawn 产出的 agent 独占
 * @param runtime 运行时上下文，只含可复用的运行时组件；其注册表按引用交给 agent，
 * 插件与调用方的后续写入都作用于同一实例。跨 spawn 复用同一份 runtime 即共享写入，
 * 需要隔离时为每个 agent 传入注册表的 `copy()`。
 * @return [SpawnedAgent]，可通过 [Shutdownable.shutdown] 永久关闭并回收资源
 */
public fun AgentDefinition.spawn(agentId: String, memory: Memory, runtime: AgentRuntime): SpawnedAgent {
    val scope = runtime.resolver().resolve(this@spawn, agentId, memory)
    val delegate = agent {
        id(scope.agentId)
        persona(AgentPersona(persona ?: "").apply { instructions?.let { instructions(it) } })
        llmProvider(scope.llmProvider)
        memory(scope.memory, maxMemoryRounds)
        maxIterations(maxIterations)
        scope.hook?.let { hook(it) }
        scope.modalityAdapter?.let { modalityAdapter(it) }
        scope.toolRegistry?.let { tools(it) }
        scope.lazyToolRegistry?.let { lazyTools(it) }
        scope.toolsetRegistry?.let { toolsets(it) }
        scope.skillRegistry?.let { skills(it) }
        scope.subagentRegistry?.let { subagents(it) }
        scope.mcpRegistry?.let { mcps(it) }
    }
    return SpawnedAgent(delegate, scope.mcpRegistry)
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
