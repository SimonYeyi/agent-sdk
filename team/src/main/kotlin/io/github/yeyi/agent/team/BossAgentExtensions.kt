package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.config.AgentDefinition
import io.github.yeyi.agent.config.AgentRuntime
import io.github.yeyi.agent.config.AgentScope
import io.github.yeyi.agent.config.resolve
import io.github.yeyi.agent.memory.Memory

/**
 * 快捷方法：解析出本定义的 [AgentScope] 并立即组装 BossAgent。
 *
 * 缓存 `runtime.resolve(...)` 得到的 scope，是为了在 boss 运行期间继续调整运行时组件
 * （如向 `toolRegistry` 动态注册工具），改动下一轮请求即可见；需要另一个 boss 时重新
 * resolve，不要复用同一 scope 再次 [AgentScope.spawnBoss]。
 *
 * @param runtime 运行时上下文，只含可复用的运行时组件；解析时各注册表会复制给本 agent，
 * 之后 runtime 的增删需调用 [AgentRuntime.update] 才会落到本 agent（名单是边界）
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey），唯一性由调用方保证。
 * @param memory 会话记忆，本次 spawn 产出的 boss 独占
 * @param model 初始实例级 model 覆盖：null 表示不指定，沿用定义中 `LlmProvider.Ref.model`
 *   （定义无覆盖则跟随基础 provider 默认）；非 null 时覆盖定义中的模型
 * @return BossAgent 实例
 */
public fun AgentDefinition.spawnBoss(
    runtime: AgentRuntime,
    agentId: String,
    memory: Memory,
    model: String? = null
): BossAgent = runtime.resolve(this, agentId, memory, model).spawnBoss()

/**
 * 用本 scope 的组件组装 BossAgent。
 *
 * BossAgent 的角色由框架收敛（[BossAgentBuilder] 保留 [AgentPersona.role]），因此 scope 的
 * [AgentScope.persona] 必须为空；外部增强请配置定义的 instructions。
 *
 * 注册表按引用交给 boss（builder 接管，不复制），因此组装之后向注册表增删条目，
 * 下一轮请求即可见 —— 这是缓存 scope 的用途：持有运行时组件以动态调整，而不是反复重建。
 *
 * 组装一次：boss 专属工具与插件安装都在本方法内完成，重复调用会因同名工具冲突失败；
 * 需要新 boss 时请重新 resolve。
 *
 * 组装时把本 scope 关联进来源 runtime（[AgentRuntime.add]），boss shutdown
 * 时自动移出（[AgentRuntime.remove]）：boss 存活期间持续接收 [AgentRuntime.update] 的被动
 * 差异同步，shutdown 后不再接收。
 */
public fun AgentScope.spawnBoss(): BossAgent {
    // 显式契约：boss 角色由框架定义，外部 persona 无落点，配置即违约 fail-fast。
    require(persona.isNullOrBlank()) {
        "BossAgent's role is owned by the framework — persona must be null or blank; use instructions to customize the boss."
    }
    val scope = this
    // 与 spawn() 对齐：组装成功即关联进来源 runtime，boss 存活期间持续接收
    // [AgentRuntime.update]；shutdown 时（上方 onShutdown）自动移出，runtime 不再强持有本 scope。
    return bossAgent {
        id(scope.agentId)
        persona(AgentPersona("").apply {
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
        // 与 spawn() 对齐：BossAgent.shutdown 只回收内联（完整形态）MCP 的连接，
        // 引用全局的 MCP 实例按引用共享、连接归 runtime，不受本次 shutdown 影响。
        onShutdown {
            scope.runtime?.remove(scope)
            scope.mcpRegistry?.unregister(scope.ownedMcpNames)
        }
    }.also { scope.runtime?.add(scope) }
}
