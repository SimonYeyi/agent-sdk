package io.github.yeyi.agent.skill

import java.nio.file.Path

/**
 * Skill 引用资源的访问接口。
 *
 * 资源根为 skill 自身目录（标准布局中与 `SKILL.md` 同级的 `references/`、`scripts/`
 * 等归属该 skill）。所有路径均相对 skill 目录解析，不得越出资源根。
 */
public interface SkillResources {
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
