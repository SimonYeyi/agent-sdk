package io.github.yeyi.agent.config

import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.skill.copy
import io.github.yeyi.agent.skill.loader.SkillLoader
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A named grouping of skills: a configuration-level shortcut, not a capability
 * (it is never exposed to the LLM). Members are held by a [SkillRegistry].
 *
 * Bundles are selected by name from [AgentDefinition.skillBundles] entries — both
 * [AgentDefinition.SkillBundle.Ref] and [AgentDefinition.SkillBundle.Defined] — and merged
 * in registration order; on name collision the earlier bundle wins.
 *
 * @param name bundle name
 * @param skills member table of this bundle
 * @param owner 归属：null 表示全局共享（[AgentDefinition.SkillBundle.Ref] 的目标），非空表示
 *   局部共享、归该 definition（= [AgentDefinition.name]）。同名时不同 owner 的私有 bundle
 *   与共享 bundle 互不覆盖。
 */
public class SkillBundle(
    public val name: String,
    public val skills: SkillRegistry,
    public val owner: String? = null,
)

/**
 * [SkillBundle] 的完整注册表：skill 的完整容器，内部持有一组 [SkillBundle]。
 *
 * 轻量非能力注册表——[SkillBundle] 不是能力，无法复用
 * [io.github.yeyi.agent.capability.CapabilityRegistry]。每个 [SkillBundle] 自带
 * [SkillBundle.owner] 表达归属：null 为全局共享（[AgentDefinition.SkillBundle.Ref] 的
 * 目标 + null 全量默认集，按 name 选取），非空为局部共享
 * （[AgentDefinition.SkillBundle.Defined] 的内联分组，归该 agent，按 (owner, name) 选取，
 * 各 agent 独享、互不覆盖、不进 null 全量）。
 *
 * 内部按注册顺序单表保存：注册顺序即合并顺序（重名靠前优先），(owner, name) 组合唯一，
 * 同名重复注册抛 [IllegalArgumentException]（替换同名 bundle 需先 [unregister] 再 [register]）。
 * owner 取 [AgentDefinition.name]；私有域由同文件的 `register(entries, owner, loader)` 扩展
 * 扫描 path 填充，热更时重扫产出带 owner 的新 bundle，经 [AgentRuntime.update] 传入同步。
 * 重扫须产出全新表（或先 [copy] 再增删）再 update，不得复用旧表原地 [register]——否则
 * 第二批同名 bundle 触发 fail-fast。
 *
 * 线程安全：读操作（[getOrNull]/[all]/[isEmpty]）与遍历并发读安全；写操作
 * （[register]/[unregister]）不提供并发写原子性，同一实例须由调用方保证单归属线程写表。
 */
public class SkillBundleRegistry {
    private val bundles = CopyOnWriteArrayList<SkillBundle>()

    /** 注册 bundle，(owner, name) 重复时抛 [IllegalArgumentException]（不覆盖）；否则追加、保持注册顺序。 */
    public fun register(bundle: SkillBundle) {
        require(bundles.none { it.owner == bundle.owner && it.name == bundle.name }) {
            "SkillBundle with owner '${bundle.owner}' and name '${bundle.name}' is already registered"
        }
        bundles.add(bundle)
    }

    /** 删除 (owner, name) 的 bundle，返回是否删除成功；owner 为 null 时删共享 bundle。 */
    public fun unregister(owner: String? = null, name: String): Boolean {
        val index = bundles.indexOfFirst { it.owner == owner && it.name == name }
        if (index < 0) return false
        bundles.removeAt(index)
        return true
    }

    /** 按 (owner, name) 查找，找不到返回 null；owner 为 null 时查共享 bundle。 */
    public fun getOrNull(owner: String? = null, name: String): SkillBundle? =
        bundles.find { it.owner == owner && it.name == name }

    /** 返回该域所有已注册 bundle（注册顺序）；owner 为 null 时返回共享 bundle。 */
    public fun all(owner: String? = null): List<SkillBundle> =
        bundles.filter { it.owner == owner }

    /** 该域是否为空（无任何 bundle）；owner 为 null 时判共享 bundle。 */
    public fun isEmpty(owner: String? = null): Boolean =
        bundles.none { it.owner == owner }

    /** 复制成一张独立的注册表。本表是嵌套表（bundle 内还有 skills 表），copy 复制全部表容器：
     *  外层表、[SkillBundle] 实例及其 [SkillBundle.skills] 容器均独立，仅最里层能力对象
     *  [io.github.yeyi.agent.skill.Skill] 成员仍按引用共享（与全系统「复制表容器、共享能力
     *  对象」的 copy 契约一致）。之后向任一表增删 bundle、或往任一 bundle 的
     *  [SkillBundle.skills] 增删 skill 成员，均互不影响。 */
    public fun copy(): SkillBundleRegistry =
        SkillBundleRegistry().also { copy ->
            bundles.forEach { bundle ->
                copy.register(SkillBundle(bundle.name, bundle.skills.copy(), bundle.owner))
            }
        }
}

/**
 * 按配置条目加载 [AgentDefinition.SkillBundle.Defined] 分组并注册进本表的 [owner] 域。
 *
 * - 使用 [loader] 按 `defined.path` + `defined.skills`（作为 loader 的 `includes` 白名单）
 *   加载 skills，包装为 [SkillBundle]（owner = [owner]）；`owner == null` 落共享域，
 *   非空落该 owner 的私有域（通常为 [AgentDefinition.name]）。
 * - [AgentDefinition.SkillBundle.Ref] 条目跳过（由 resolve 按名查共享域），不调用 loader。
 * - [entries] 为 null 或空时不产生任何操作；全为 Ref 时也不调用 loader。
 * - `defined.path` 非法或目录不可用时注册空 [SkillRegistry] 的 bundle，保留分组语义
 *   （非法路径由本扩展告警，目录不可用由 loader 告警）。
 * - `(owner, name)` 重复时由成员 [register] fail-fast。
 */
public suspend fun SkillBundleRegistry.register(
    entries: List<AgentDefinition.SkillBundle>?,
    owner: String? = null,
    loader: SkillLoader,
) {
    if (entries.isNullOrEmpty()) return

    suspend fun loadBundle(defined: AgentDefinition.SkillBundle.Defined): SkillBundle {
        val path = runCatching { Paths.get(defined.path) }.getOrNull()
        if (path == null) {
            log.warn("Invalid skill bundle path for '${defined.name}': ${defined.path}")
            return SkillBundle(defined.name, SkillRegistry(), owner)
        }
        val skills = SkillRegistry()
        loader.load(path, includes = defined.skills).forEach { skills.register(it) }
        return SkillBundle(defined.name, skills, owner)
    }

    entries.forEach { entry ->
        if (entry is AgentDefinition.SkillBundle.Defined) {
            register(loadBundle(entry))
        }
    }
}
