package io.github.yeyi.agent.config

import io.github.yeyi.agent.skill.SkillRegistry
import java.util.concurrent.ConcurrentHashMap

/**
 * A named grouping of skills: a configuration-level shortcut, not a capability
 * (it is never exposed to the LLM). Members are held by a [SkillRegistry].
 *
 * Bundles are selected by name in [AgentDefinition.skillBundles] (Ref entries) and merged
 * in registration order; on name collision the earlier bundle wins.
 *
 * @param name bundle name
 * @param skills member table of this bundle
 */
public class SkillBundle(
    public val name: String,
    public val skills: SkillRegistry,
)

/**
 * [SkillBundle] 的完整注册表：skill 的完整容器，内部装多个命名子注册表（[SkillBundle]）。
 *
 * 轻量非能力注册表——[SkillBundle] 不是能力，无法复用
 * [io.github.yeyi.agent.capability.CapabilityRegistry]。[AgentDefinition.skillBundles] 为 null
 * 时全量跟随本表（按注册顺序合并所有分组，重名靠前优先）；非空名单按名挑选分组
 * （[AgentDefinition.SkillBundle.Ref] 条目），未命中只告警，待 [AgentRuntime.update] 补入。
 */
public class SkillBundleRegistry {
    private val bundles: MutableMap<String, SkillBundle> = ConcurrentHashMap()

    /** 注册一个 bundle，同名覆盖。 */
    public fun register(bundle: SkillBundle) {
        bundles[bundle.name] = bundle
    }

    /** 按名查找，找不到返回 null。 */
    public fun getOrNull(name: String): SkillBundle? = bundles[name]

    /** 返回所有已注册 bundle。 */
    public fun all(): List<SkillBundle> = bundles.values.toList()

    /** 是否为空（无任何 bundle）。 */
    public fun isEmpty(): Boolean = bundles.isEmpty()
}
