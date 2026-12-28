package io.github.yeyi.agent.skill.loader

import io.github.yeyi.agent.log.LoggingTagged
import io.github.yeyi.agent.skill.Skill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Path

internal val log = LoggingTagged("skill-loader")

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
     * @param path 来源路径（默认实现中为 skill 目录）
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
     * `path` 下直接子文件（非递归）中扩展名为 `.md`（大小写不敏感）的文件，每个文件
     * 解析为一个 [Skill]；子目录与其他扩展名忽略。无 `includes` 时按文件名字典序输出。
     *
     * ### 文件格式
     * 可选 frontmatter（首行 `trim() == "---"` 开始，找到后续 `trim() == "---"` 结束）：
     * ```
     * ---
     * description: 文本
     * standalone: true
     * ---
     * 正文……
     * ```
     * 首行不是 `---` 或未闭合时整文件当正文（不报错）。frontmatter 只支持单行
     * `key: value`（两侧 trim，空行与无冒号行跳过），未知 key 忽略。
     *
     * ### 解析规则
     * - skill 名 = 文件名去掉末尾 `.md`（为空则告警跳过）；文件名权威，frontmatter
     *   里的 `name` 若存在且不一致只告警。
     * - `description` 缺省取正文首个非空行并告警。
     * - `standalone` 缺省 `false`；仅 `true` / `false`（忽略大小写）有效，非法值告警
     *   并按 `false`。
     * - 正文 trim 后为空则告警跳过该文件。
     *
     * ### 加载期与正文
     * 扫描时读取文件仅用于解析元数据（name / description / standalone）与空正文校验，
     * 不保留正文；返回的 [Skill] 持有文件 [Path]，正文在每次 [Skill.load] 时按需读取。
     * 因此正文内容变化无需重扫即可生效；元数据变化、增删文件或白名单变化仍需重扫。
     */
    public companion object : SkillLoader {
        /** 返回默认的文件系统加载器（即本伴生实现）。 */
        public operator fun invoke(): SkillLoader = this

        override suspend fun load(path: Path, includes: List<String>?): List<Skill> {
            if (includes != null && includes.isEmpty()) return emptyList()
            return withContext(Dispatchers.IO) {
                val directory = path.toFile()
                if (!directory.isDirectory) {
                    log.warn("Skill path is not a readable directory: $path")
                    return@withContext emptyList()
                }
                val files = directory.listFiles { file ->
                    file.isFile && file.name.endsWith(".md", ignoreCase = true)
                }?.map { it.toPath() }?.sortedBy { it.fileName.toString() }
                if (files == null) {
                    log.warn("Failed to list skill directory: $path")
                    return@withContext emptyList()
                }

                if (includes == null) {
                    return@withContext files.mapNotNull { readSkill(it) }
                }

                val byName = files.associateBy { it.fileName.toString().dropLast(3) }
                includes.distinct().mapNotNull { name ->
                    val file = byName[name]
                    if (file == null) {
                        log.warn("Skill '$name' not found in $path")
                        null
                    } else {
                        readSkill(file)
                    }
                }
            }
        }
    }
}

/**
 * 文件支撑的 [Skill]：元数据在加载期解析，正文在每次 [load] 时按 `path` 实时读取并剥离
 * frontmatter 返回。只读、无状态，多次调用幂等且无副作用（内容反映文件当前值）。
 *
 * 文件在加载后被删除或不可读时，[load] 直接抛出底层 IO 异常，不做静默兜底。
 */
internal class FileSkill(
    override val name: String,
    override val description: String,
    override val standalone: Boolean,
    private val path: Path,
) : Skill {
    override suspend fun load(): String = withContext(Dispatchers.IO) {
        parseDocument(path.toFile().readText()).body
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

/** 读取并解析单个 `.md` 文件为 [FileSkill]；读取或校验失败告警并返回 null。 */
private fun readSkill(file: Path): FileSkill? {
    val content = try {
        file.toFile().readText()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.warn("Failed to read skill file: $file", e)
        return null
    }
    return createFileSkill(file, content)
}

private fun createFileSkill(file: Path, content: String): FileSkill? {
    val name = file.fileName.toString().dropLast(3)
    if (name.isBlank()) {
        log.warn("Skill file name is empty: $file")
        return null
    }
    val document = parseDocument(content)
    if (document.body.isBlank()) {
        log.warn("Skill body is empty: $file")
        return null
    }
    document.fields["name"]?.takeIf { it.isNotBlank() && it != name }?.let { declared ->
        log.warn("frontmatter name '$declared' differs from file name '$name' in $file")
    }
    val description = document.fields["description"]?.takeIf { it.isNotEmpty() } ?: run {
        log.warn("Missing description in skill '$name' ($file); using first body line")
        document.body.lineSequence().first { it.isNotBlank() }.trim()
    }
    val standalone = document.fields["standalone"]?.let { raw ->
        when (raw.lowercase()) {
            "true" -> true
            "false" -> false
            else -> {
                log.warn("Invalid standalone '$raw' in skill '$name' ($file); using false")
                false
            }
        }
    } ?: false
    return FileSkill(name, description, standalone, file)
}
