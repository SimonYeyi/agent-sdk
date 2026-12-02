package io.github.yeyi.agent.subagent

import io.github.yeyi.agent.capability.CapabilityRegistry
import io.github.yeyi.agent.capability.DefaultCapabilityRegistry

/**
 * Subagent 的注册中心，复用 [DefaultCapabilityRegistry] 的逻辑。
 */
public class SubagentRegistry :
    CapabilityRegistry<Subagent, SubagentTask, SubagentContext> by DefaultCapabilityRegistry(
        capabilityType = Subagent.CAPABILITY_TYPE
    )

/**
 * 复制成一张独立注册表：容器独立、[Subagent] 实例按引用共享。
 *
 * 之后向任一表增删互不影响。把共享注册表交给某个 agent 时，先 [copy] 再传入即可隔离写入。
 */
public fun SubagentRegistry.copy(): SubagentRegistry {
    val source = all()
    return SubagentRegistry().apply { register(source) }
}
