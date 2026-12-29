package io.github.yeyi.agent.skill.loader

import io.github.yeyi.agent.log.LoggingTagged
import io.github.yeyi.agent.skill.Skill
import io.github.yeyi.agent.skill.SkillResources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

internal val log = LoggingTagged("skill-loader")

private const val SKILL_FILE_NAME = "SKILL.md"

/**
 * Skill 加载器契约：按路径加载 [Skill] 实现。
 *
 * 加载语义：
 * - `includes`：`null` = 加载 `path` 下全部；空列表 = 不加载且不触盘（直接返回空）；
 *   非空 = 白名单，按给定顺序去重保序输出，未命中的名字告警后跳过，只读取命中项。
 * - 单条读取/解析失败只告警跳过，不影响其他条目；`path` 整体不可用告警并返回空列表。
 * - [CancellationException] 原样抛出，不被降级为「跳过」。
 */
public interface SkillLoader {
    /**
     * 加载 [path] 下的 skills。
     *
     * @param path 来源路径（默认实现中为 bundle 目录，其下每个子目录是一个 skill 目录）
     * @param includes 可选白名单；语义见接口 KDoc
     * @return 加载出的 skills，无可用项时返回空列表
     */
    public suspend fun load(
        path: Path,
        includes: List<String>? = null,
    ): List<Skill>

    /**
     * 默认实现：文件系统目录扫描。
     *
     * ### 目录布局
     * 采用标准 skill 目录结构：`path` 下每个直接子目录是一个 skill，目录名即 skill 名，
     * 目录内固定 `SKILL.md` 为主体（frontmatter + 正文）。同目录下其他文件与子目录
     * （如 `references/`、`scripts/`）作为该 skill 的引用资源，不参与扫描；`path`
     * 下的散文件与不含 `SKILL.md` 的子目录忽略。无 `includes` 时按目录名字典序输出。
     *
     * ### 文件格式
     * `SKILL.md` 可选 frontmatter（首行 `trim() == "---"` 开始，找到后续 `trim() == "---"` 结束）：
     * ```
     * ---
     * description: 文本
     * ---
     * 正文……
     * ```
     * 首行不是 `---` 或未闭合时整文件当正文（不报错）。frontmatter 只支持单行
     * `key: value`（两侧 trim，空行与无冒号行跳过），未知 key 忽略。
     *
     * ### 解析规则
     * - skill 名 = 子目录名（为空则告警跳过）；目录名权威，frontmatter 里的 `name`
     *   若存在且不一致只告警。
     * - 缺少 `SKILL.md` 的子目录告警跳过。
     * - `description` 缺省取正文首个非空行并告警。
     * - 正文 trim 后为空则告警跳过该 skill。
     *
     * ### 加载期与正文
     * 扫描时读取 `SKILL.md` 仅用于解析元数据（name / description）与空正文校验，
     * 不保留正文；返回的 [Skill] 持有 skill 目录 [Path]，正文在每次 [Skill.load] 时按需读取。
     * 因此正文内容变化无需重扫即可生效；元数据变化、增删 skill 或白名单变化仍需重扫。
     */
    public companion object : SkillLoader {
        /** 返回默认的文件系统加载器（即本伴生实现）。 */
        public operator fun invoke(): SkillLoader = this

        override suspend fun load(path: Path, includes: List<String>?): List<Skill> {
            if (includes != null && includes.isEmpty()) return emptyList()
            return withContext(Dispatchers.IO) {
                val bundle = path.toFile()
                if (!bundle.isDirectory) {
                    log.warn("Skill path is not a readable directory: $path")
                    return@withContext emptyList()
                }
                val directories = bundle.listFiles { file -> file.isDirectory }
                    ?.map { it.toPath() }
                    ?.sortedBy { it.fileName.toString() }
                if (directories == null) {
                    log.warn("Failed to list skill directory: $path")
                    return@withContext emptyList()
                }

                if (includes == null) {
                    return@withContext directories.mapNotNull { readSkill(it) }
                }

                val byName = directories.associateBy { it.fileName.toString() }
                includes.distinct().mapNotNull { name ->
                    val directory = byName[name]
                    if (directory == null) {
                        log.warn("Skill '$name' not found in $path")
                        null
                    } else {
                        readSkill(directory)
                    }
                }
            }
        }
    }
}

/**
 * 文件支撑的 [Skill]：元数据在加载期解析，正文在每次 [load] 时实时读取 skill 目录下的
 * `SKILL.md` 并剥离 frontmatter 返回。只读、无状态，多次调用幂等且无副作用
 * （内容反映文件当前值）。引用资源根即该 skill 目录，见 [resources]。
 *
 * `SKILL.md` 在加载后被删除或不可读时，[load] 直接抛出底层 IO 异常，不做静默兜底。
 */
internal class FileSkill(
    override val name: String,
    override val description: String,
    private val directory: Path,
) : Skill {

    override val resources: SkillResources = FileSkillResources(directory)

    override suspend fun load(): String = withContext(Dispatchers.IO) {
        val skillFile = directory.resolve(SKILL_FILE_NAME)
        parseDocument(skillFile.toFile().readText()).body
    }
}

/**
 * 以 skill 目录为资源根的 [SkillResources]：所有路径相对目录解析，绝对路径、越界路径
 * 与指向根外的符号链接均被拒绝。
 */
internal class FileSkillResources(skillDirectory: Path) : SkillResources {
    override val root: Path = skillDirectory.toAbsolutePath().normalize()

    override fun resolve(relativePath: String): Path? {
        if (relativePath.isBlank()) return null
        val relative = runCatching { Paths.get(relativePath) }.getOrNull() ?: return null
        if (relative.isAbsolute) return null
        val target = root.resolve(relative).normalize()
        if (!target.startsWith(root)) return null
        // 目标可不存在：回溯到最深的已存在祖先做符号链接校验，避免中间目录逃出根目录
        var probe = target
        while (probe != root && !probe.toFile().exists()) {
            if (Files.isSymbolicLink(probe)) return null
            probe = probe.parent ?: return null
        }
        if (!probe.toFile().exists()) return null
        val realRoot = runCatching { root.toRealPath() }.getOrNull() ?: return null
        val realProbe = runCatching { probe.toRealPath() }.getOrNull() ?: return null
        return target.takeIf { realProbe.startsWith(realRoot) }
    }

    override suspend fun read(relativePath: String): String = withContext(Dispatchers.IO) {
        val target = resolve(relativePath)
            ?: throw IllegalArgumentException("Invalid skill resource path: $relativePath")
        target.toFile().readText()
    }
}

/** 解析后的 markdown 文档：frontmatter 字段表（文件无 frontmatter 时为空）与 trim 后的正文。 */
private data class SkillDocument(
    val fields: Map<String, String>,
    val body: String,
)

/**
 * 纯函数：拆分可选 frontmatter 与正文。首行非 `---` 或未闭合时按无 frontmatter 处理
 * （全文作正文），不抛异常。
 */
private fun parseDocument(content: String): SkillDocument {
    val lines = content.lines()
    if (lines.firstOrNull()?.trim() != "---") return SkillDocument(emptyMap(), content.trim())
    val closing = lines.drop(1).indexOfFirst { it.trim() == "---" }
    if (closing < 0) return SkillDocument(emptyMap(), content.trim())

    val fields = HashMap<String, String>()
    for (line in lines.subList(1, closing + 1)) {
        val sep = line.indexOf(':')
        if (sep <= 0) continue
        fields[line.substring(0, sep).trim()] = line.substring(sep + 1).trim()
    }
    val body = lines.drop(closing + 2).joinToString("\n").trim()
    return SkillDocument(fields, body)
}

/** 读取并解析 skill 目录下的 `SKILL.md` 为 [FileSkill]；缺失、读取或校验失败告警并返回 null。 */
private fun readSkill(directory: Path): FileSkill? {
    val name = directory.fileName.toString()
    if (name.isBlank()) {
        log.warn("Skill directory name is empty: $directory")
        return null
    }
    val skillFile = directory.resolve(SKILL_FILE_NAME).toFile()
    if (!skillFile.isFile) {
        log.warn("Missing $SKILL_FILE_NAME in skill directory: $directory")
        return null
    }
    val content = try {
        skillFile.readText()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("Failed to read skill file: $skillFile", e)
        return null
    }
    return createFileSkill(directory, name, content)
}

private fun createFileSkill(directory: Path, name: String, content: String): FileSkill? {
    val document = parseDocument(content)
    if (document.body.isBlank()) {
        log.warn("Skill body is empty: ${directory.resolve(SKILL_FILE_NAME)}")
        return null
    }
    document.fields["name"]?.takeIf { it.isNotBlank() && it != name }?.let { declared ->
        log.warn("frontmatter name '$declared' differs from directory name '$name' in $directory")
    }
    val description = document.fields["description"]?.takeIf { it.isNotEmpty() } ?: run {
        log.warn("Missing description in skill '$name' ($directory); using first body line")
        document.body.lineSequence().first { it.isNotBlank() }.trim()
    }
    return FileSkill(name, description, directory)
}
