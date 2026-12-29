package io.github.yeyi.agent.skill.loader

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkillLoaderTest {

    private lateinit var tempDir: Path

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("skill-loader-test")
    }

    @After
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    private fun skillDir(name: String): File =
        File(tempDir.toFile(), name).also { it.mkdirs() }

    private fun writeSkill(name: String, content: String): File =
        File(skillDir(name), "SKILL.md").also { it.writeText(content) }

    private fun writeFile(relativePath: String, content: String): File =
        File(tempDir.toFile(), relativePath).also {
            it.parentFile.mkdirs()
            it.writeText(content)
        }

    @Test
    fun `load scans skill subdirectories sorted by name and ignores non skill entries`() = runTest {
        writeSkill("b", "body b")
        writeSkill("a", "body a")
        writeFile("notes.md", "not a skill")
        writeFile("loose.txt", "not a skill")
        writeFile("no_skill/readme.md", "no SKILL.md")

        val skills = SkillLoader().load(tempDir)

        assertEquals(listOf("a", "b"), skills.map { it.name })
    }

    @Test
    fun `load parses SKILL md frontmatter description and body`() = runTest {
        writeSkill(
            "weather",
            """
            ---
            description: 天气查询助手
            ---
            使用 weather 工具
            """.trimIndent(),
        )

        val skill = SkillLoader().load(tempDir).single()

        assertEquals("weather", skill.name)
        assertEquals("天气查询助手", skill.description)
        assertEquals("使用 weather 工具", skill.load())
    }

    @Test
    fun `load treats missing frontmatter as whole body`() = runTest {
        writeSkill("plain", "第一行正文\n第二行")

        val skill = SkillLoader().load(tempDir).single()

        assertEquals("plain", skill.name)
        assertEquals("第一行正文", skill.description)
        assertEquals("第一行正文\n第二行", skill.load())
    }

    @Test
    fun `load treats unclosed frontmatter as whole body`() = runTest {
        val content = "---\ndescription: broken\nbody after"
        writeSkill("unclosed", content)

        val skill = SkillLoader().load(tempDir).single()

        assertEquals(content, skill.load())
    }

    @Test
    fun `directory name wins over frontmatter name`() = runTest {
        writeSkill(
            "filename",
            """
            ---
            name: declared
            description: desc
            ---
            body
            """.trimIndent(),
        )

        val skill = SkillLoader().load(tempDir).single()

        assertEquals("filename", skill.name)
    }

    @Test
    fun `missing description falls back to first non blank body line`() = runTest {
        writeSkill(
            "fallback",
            """
            ---
            name: fallback
            ---

              First line  
            Second line
            """.trimIndent(),
        )

        val skill = SkillLoader().load(tempDir).single()

        assertEquals("First line", skill.description)
        assertEquals("First line  \nSecond line", skill.load())
    }

    @Test
    fun `includes filters by name preserving declared order and deduplicating`() = runTest {
        writeSkill("a", "body a")
        writeSkill("b", "body b")
        writeSkill("c", "body c")

        val skills = SkillLoader().load(tempDir, includes = listOf("c", "a", "c", "missing"))

        assertEquals(listOf("c", "a"), skills.map { it.name })
    }

    @Test
    fun `empty includes returns empty without touching path`() = runTest {
        val missing = tempDir.resolve("does-not-exist")

        assertTrue(SkillLoader().load(missing, includes = emptyList()).isEmpty())
    }

    @Test
    fun `skill directory with blank body is skipped while valid ones load`() = runTest {
        writeSkill(
            "blank",
            """
            ---
            description: desc
            ---
               
            """.trimIndent(),
        )
        writeSkill("valid", "body valid")

        val skills = SkillLoader().load(tempDir)

        assertEquals(listOf("valid"), skills.map { it.name })
    }

    @Test
    fun `missing or non-directory path returns empty list`() = runTest {
        val missing = tempDir.resolve("missing")
        val file = writeFile("plain.md", "body")

        assertTrue(SkillLoader().load(missing).isEmpty())
        assertTrue(SkillLoader().load(file.toPath()).isEmpty())
    }

    @Test
    fun `load reads current SKILL md content on each call`() = runTest {
        val file = writeSkill(
            "live",
            """
            ---
            description: desc
            ---
            old body
            """.trimIndent(),
        )
        val skill = SkillLoader().load(tempDir).single()

        file.writeText(
            """
            ---
            description: desc
            ---
            new body
            """.trimIndent(),
        )

        assertEquals("new body", skill.load())
    }

    @Test
    fun `load throws when SKILL md is deleted after loading`() = runTest {
        val file = writeSkill("gone", "body")
        val skill = SkillLoader().load(tempDir).single()

        file.delete()

        assertFailsWith<IOException> { skill.load() }
    }

    @Test
    fun `resources read and resolve reference files relative to skill directory`() = runTest {
        writeSkill("weather", "使用引导")
        val guide = writeFile("weather/references/guide.md", "ref content")
        val script = writeFile("weather/scripts/run.sh", "echo hi")
        val skill = SkillLoader().load(tempDir).single()

        val resources = assertNotNull(skill.resources)
        assertEquals(
            skillDir("weather").toPath().toAbsolutePath().normalize(),
            resources.root,
        )
        assertEquals(
            guide.toPath().toAbsolutePath().normalize(),
            resources.resolve("references/guide.md"),
        )
        assertEquals(
            script.toPath().toAbsolutePath().normalize(),
            resources.resolve("scripts/run.sh"),
        )
        assertEquals("ref content", resources.read("references/guide.md"))
    }

    @Test
    fun `resources reject paths escaping skill directory`() = runTest {
        writeSkill("weather", "body")
        val secret = writeFile("secret.txt", "secret")
        val skill = SkillLoader().load(tempDir).single()
        val resources = assertNotNull(skill.resources)

        assertNull(resources.resolve("../secret.txt"))
        assertNull(resources.resolve("references/../../secret.txt"))
        assertNull(resources.resolve(secret.absolutePath))
        assertNull(resources.resolve(""))
        assertFailsWith<IllegalArgumentException> { resources.read("../secret.txt") }
    }

    @Test
    fun `resources reject nonexistent path through symlink escaping skill directory`() = runTest {
        writeSkill("weather", "body")
        val outside = File(tempDir.toFile(), "outside").also { it.mkdirs() }
        File(outside, "secret.txt").writeText("secret")
        val link = skillDir("weather").toPath().resolve("link")
        val linked = runCatching { Files.createSymbolicLink(link, outside.toPath()) }.isSuccess
        assumeTrue("symbolic links are unavailable on this platform", linked)
        val skill = SkillLoader().load(tempDir).single()
        val resources = assertNotNull(skill.resources)

        assertNull(resources.resolve("link/secret.txt"))
        assertNull(resources.resolve("link/missing.txt"))
    }

    @Test
    fun `loader contract returns same instance from companion invoke`() {
        val loader: SkillLoader = SkillLoader()

        assertTrue(loader === SkillLoader())
    }
}
