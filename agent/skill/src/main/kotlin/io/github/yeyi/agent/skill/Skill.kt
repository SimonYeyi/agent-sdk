package io.github.yeyi.agent.skill

import io.github.yeyi.agent.capability.Capability
import java.nio.file.Path

/**
 * A named, lazily-loaded documentation unit that the LLM can pull into context on demand.
 *
 * `Skill` is consumed by being adapted to a `Tool` via [io.github.yeyi.agent.capability.CapabilityAdapter]; the LLM invokes the
 * skill exactly like any other tool, and the tool's result is whatever [load] returns. The
 * body is loaded into the LLM context only when the model explicitly asks for the skill —
 * not on every turn.
 *
 * Implements [Capability] with `Unit` arguments (skills take no parameters) and
 * [SkillContext] as the execution context.
 *
 * `load` is an abstract method rather than a string field so that different
 * implementations can choose where the content lives and when to materialize it:
 * - read it from a file (e.g. a markdown skill with frontmatter)
 * - fetch it from a network endpoint
 * - compute it from application state
 * - hard-code it for trivial cases
 *
 * Implementations should treat [load] as idempotent and side-effect free: the same
 * `Skill` may be invoked many times in one agent run, and the calling layer will
 * call [load] each time.
 *
 * ### Example
 * ```kotlin
 * class WeatherSkill : Skill {
 *     override val name = "weather"
 *     override val description = "天气查询助手"
 *     override fun load() = "你是天气助手,使用 get_weather / get_forecast 工具回答问题。"
 * }
 * ```
 *
 * Note: the SDK intentionally does not ship a `StringSkill` convenience class — every
 * skill is expected to declare its own concrete `Skill` class so that the load strategy
 * is explicit and type-checked.
 */
public interface Skill : Capability<Unit, SkillContext> {
    /** 加载技能指令文本。不再需要 context 参数。 */
    public suspend fun load(): String

    /** 引用资源访问入口；不提供文件资源的实现返回 null。 */
    public val resources: Resources? get() = null

    override suspend fun activate(arguments: Unit?, context: SkillContext): String =
        load()

    public companion object {
        internal const val CAPABILITY_TYPE: String = "skill"
    }

    /**
     * 引用资源的访问接口。
     *
     * 资源根为 skill 自身目录（标准布局中与 `SKILL.md` 同级的 `references/`、`scripts/`
     * 等归属该 skill）。所有路径均相对 skill 目录解析，不得越出资源根。
     */
    public interface Resources {
        /** 资源根的宿主路径（供需要工作目录的场景，如执行 `scripts/` 下脚本时使用）。 */
        public val root: Path

        /**
         * 把相对路径解析为宿主路径。
         *
         * @param relativePath 相对 skill 目录的路径
         * @return 规范化后的宿主路径；路径为空、为绝对路径、越出资源根或解析失败时返回 null
         */
        public fun resolve(relativePath: String): Path?

        /**
         * 读取相对路径资源文件的文本内容（UTF-8）。
         *
         * @param relativePath 相对 skill 目录的路径
         * @return 文件文本内容
         * @throws IllegalArgumentException 路径为空、为绝对路径或越出资源根
         * @throws java.io.IOException 文件不存在或不可读
         */
        public suspend fun read(relativePath: String): String
    }
}
