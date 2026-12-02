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
 * 如需让插件/调用方的动态注册跨多次构建保留，请缓存
 * `runtime.resolve(...)` 得到的 scope，再调用 [AgentScope.spawnBoss]。
 *
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey），唯一性由调用方保证。
 * @param memory 会话记忆，本次 spawn 产出的 boss 独占
 * @param runtime 运行时上下文，只含可复用的运行时组件；解析时各注册表会复制给本 agent，
 * runtime 的后续增删暂不影响已 spawn 的 agent
 * @return BossAgent 实例
 */
public fun AgentDefinition.spawnBoss(agentId: String, memory: Memory, runtime: AgentRuntime): BossAgent =
    runtime.resolve(this, agentId, memory).spawnBoss()

/**
 * 用本 scope 的组件组装 BossAgent。
 *
 * BossAgent 的角色由框架收敛（[BossAgentBuilder] 保留 [AgentPersona.role]），因此 scope 的
 * [AgentScope.persona] 必须为空；外部增强请配置定义的 instructions。
 *
 * 可重复调用：scope 是单 agent 的完整快照，注册表容器为私有副本、元素按引用共享。
 * 先缓存 scope、再在需要时调用本方法，注册表上的私有修改（插件安装、调用方动态注册）
 * 即可在重建的 boss 上继续生效。
 */
public fun AgentScope.spawnBoss(): BossAgent {
    // 显式契约：boss 角色由框架定义，外部 persona 无落点，配置即违约 fail-fast。
    require(persona.isNullOrBlank()) {
        "BossAgent's role is owned by the framework — persona must be null or blank; use instructions to customize the boss."
    }
    val scope = this
    return bossAgent {
        id(scope.agentId)
        persona(AgentPersona("").apply {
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
}
