package io.github.yeyi.agent.skill

import io.github.yeyi.agent.capability.CapabilityRegistry
import io.github.yeyi.agent.capability.DefaultCapabilityRegistry

/**
 * Skill 的注册中心，复用 [DefaultCapabilityRegistry] 的逻辑。
 */
public class SkillRegistry :
    CapabilityRegistry<Skill, Unit, SkillContext> by DefaultCapabilityRegistry(
    capabilityType = Skill.CAPABILITY_TYPE
)

/**
 * 复制成一张独立注册表：容器独立、[Skill] 实例按引用共享。
 *
 * 之后向任一表增删互不影响。把共享注册表交给某个 agent 时，先 [copy] 再传入即可隔离写入。
 */
public fun SkillRegistry.copy(): SkillRegistry {
    val source = all()
    return SkillRegistry().apply { register(source) }
}
