package io.github.yeyi.agent.skill.loader

import io.github.yeyi.agent.skill.Skill
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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

    private fun writeFile(name: String, content: String): Path =
        tempDir.resolve(name).also { it.toFile().writeText(content) }

    @Test
    fun `load returns all md files sorted by name and ignores others`() = runTest {
        writeFile("b.md", "body b")
        writeFile("a.md", "body a")
        writeFile("notes.txt", "not a skill")
        File(tempDir.toFile(), "sub").mkdirs()
        File(tempDir.toFile(), "sub/c.md").writeText("body c")
        File(tempDir.toFile(), "folder.md").mkdirs()

        val skills = SkillLoader().load(tempDir)

        assertEquals(listOf("a", "b"), skills.map { it.name })
    }

    @Test
    fun `load accepts uppercase md extension`() = runTest {
        writeFile("upper.MD", "body")

        val skills = SkillLoader().load(tempDir)

        assertEquals(listOf("upper"), skills.map { it.name })
    }

    @Test
    fun `load parses frontmatter description standalone and body`() = runTest {
        writeFile(
            "weather.md",
            """
            ---
            description: 天气查询助手
            standalone: true
            ---
            使用 weather 工具
            """.trimIndent(),
        )

        val skill = SkillLoader().load(tempDir).single()

        assertEquals("weather", skill.name)
        assertEquals("天气查询助手", skill.description)
        assertTrue(skill.standalone)
        assertEquals("使用 weather 工具", skill.load())
    }

    @Test
    fun `load treats missing frontmatter as whole body`() = runTest {
        writeFile("plain.md", "第一行正文\n第二行")

        val skill = SkillLoader().load(tempDir).single()

        assertEquals("plain", skill.name)
        assertEquals("第一行正文", skill.description)
        assertFalse(skill.standalone)
        assertEquals("第一行正文\n第二行", skill.load())
    }

    @Test
    fun `load treats unclosed frontmatter as whole body`() = runTest {
        val content = "---\ndescription: broken\nbody after"
        writeFile("unclosed.md", content)

        val skill = SkillLoader().load(tempDir).single()

        assertEquals(content, skill.load())
        assertFalse(skill.standalone)
    }

    @Test
    fun `file name wins over frontmatter name`() = runTest {
        writeFile(
            "filename.md",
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
        writeFile(
            "fallback.md",
            """
            ---
            standalone: true
            ---

              First line  
            Second line
            """.trimIndent(),
        )

        val skill = SkillLoader().load(tempDir).single()

        assertEquals("First line", skill.description)
        assertTrue(skill.standalone)
        assertEquals("First line  \nSecond line", skill.load())
    }

    @Test
    fun `invalid standalone falls back to false`() = runTest {
        writeFile(
            "bad.md",
            """
            ---
            description: desc
            standalone: yes
            ---
            body
            """.trimIndent(),
        )

        val skill = SkillLoader().load(tempDir).single()

        assertFalse(skill.standalone)
    }

    @Test
    fun `includes filters by name preserving declared order and deduplicating`() = runTest {
        writeFile("a.md", "body a")
        writeFile("b.md", "body b")
        writeFile("c.md", "body c")

        val skills = SkillLoader().load(tempDir, includes = listOf("c", "a", "c", "missing"))

        assertEquals(listOf("c", "a"), skills.map { it.name })
    }

    @Test
    fun `empty includes returns empty without touching path`() = runTest {
        val missing = tempDir.resolve("does-not-exist")

        assertTrue(SkillLoader().load(missing, includes = emptyList()).isEmpty())
    }

    @Test
    fun `blank body files are skipped while valid ones load`() = runTest {
        writeFile(
            "blank.md",
            """
            ---
            description: desc
            ---
               
            """.trimIndent(),
        )
        writeFile("valid.md", "body valid")

        val skills = SkillLoader().load(tempDir)

        assertEquals(listOf("valid"), skills.map { it.name })
    }

    @Test
    fun `missing or non-directory path returns empty list`() = runTest {
        val missing = tempDir.resolve("missing")
        val file = writeFile("plain.md", "body")

        assertTrue(SkillLoader().load(missing).isEmpty())
        assertTrue(SkillLoader().load(file).isEmpty())
    }

    @Test
    fun `load reads current file content on each call`() = runTest {
        val file = writeFile(
            "live.md",
            """
            ---
            description: desc
            ---
            old body
            """.trimIndent(),
        )
        val skill = SkillLoader().load(tempDir).single()

        file.toFile().writeText(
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
    fun `load throws when file is deleted after loading`() = runTest {
        val file = writeFile("gone.md", "body")
        val skill = SkillLoader().load(tempDir).single()

        file.toFile().delete()

        assertFailsWith<IOException> { skill.load() }
    }

    @Test
    fun `loader contract returns same instance from companion invoke`() {
        val loader: SkillLoader = SkillLoader()

        assertTrue(loader === SkillLoader())
    }
}
