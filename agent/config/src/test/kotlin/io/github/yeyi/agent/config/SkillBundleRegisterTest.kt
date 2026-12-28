package io.github.yeyi.agent.config

import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.skill.Skill
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.skill.loader.SkillLoader
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SkillBundleRegisterTest {

    private class RecordingLoader(
        private val result: List<Skill> = emptyList(),
    ) : SkillLoader {
        val calls = mutableListOf<Pair<Path, List<String>?>>()

        override suspend fun load(path: Path, includes: List<String>?): List<Skill> {
            calls += path to includes
            return result
        }
    }

    private fun createSkill(name: String) = object : Skill {
        override val name: String = name
        override val description: String = "Skill $name"
        override suspend fun load(): String = "Skill $name content"
    }

    private fun createDefinition(
        name: String = "testAgent",
        skillBundles: List<AgentDefinition.SkillBundle>? = null,
    ) = AgentDefinition(
        name = name,
        persona = "Test persona",
        provider = AgentDefinition.LlmProvider.Defined.Anthropic(
            name = "anthropic",
            baseUrl = "https://api.anthropic.com",
            model = "claude-3-5-sonnet",
            apiKey = "sk-test",
        ),
        skillBundles = skillBundles,
    )

    private fun deleteRecursively(path: Path) {
        path.toFile().deleteRecursively()
    }

    @Test
    fun `register ignores null and empty entries without calling loader`() = runTest {
        val loader = RecordingLoader()
        val registry = SkillBundleRegistry()

        registry.register(null, loader = loader)
        registry.register(emptyList(), owner = "agentA", loader = loader)

        assertTrue(loader.calls.isEmpty())
        assertTrue(registry.isEmpty(null))
        assertTrue(registry.isEmpty("agentA"))
    }

    @Test
    fun `register skips Ref entries without calling loader`() = runTest {
        val loader = RecordingLoader()
        val registry = SkillBundleRegistry()

        registry.register(
            listOf(AgentDefinition.SkillBundle.Ref("shared")),
            owner = "agentA",
            loader = loader,
        )

        assertTrue(loader.calls.isEmpty())
        assertTrue(registry.isEmpty("agentA"))
    }

    @Test
    fun `register passes path and skills as includes to loader`() = runTest {
        val loader = RecordingLoader(listOf(createSkill("s1"), createSkill("s2")))
        val registry = SkillBundleRegistry()

        registry.register(
            listOf(AgentDefinition.SkillBundle.Defined("manual", "/tmp/manual", skills = listOf("s1"))),
            owner = "agentA",
            loader = loader,
        )

        assertEquals(1, loader.calls.size)
        assertEquals(Paths.get("/tmp/manual"), loader.calls.single().first)
        assertEquals(listOf("s1"), loader.calls.single().second)
        val bundle = registry.getOrNull("agentA", "manual")
        assertNotNull(bundle)
        assertEquals("agentA", bundle.owner)
        assertEquals(listOf("s1", "s2"), bundle.skills.all().map { it.name })
    }

    @Test
    fun `register passes null includes when skills is absent`() = runTest {
        val loader = RecordingLoader()
        val registry = SkillBundleRegistry()

        registry.register(
            listOf(AgentDefinition.SkillBundle.Defined("manual", "/tmp/manual")),
            owner = "agentA",
            loader = loader,
        )

        assertNull(loader.calls.single().second)
    }

    @Test
    fun `register writes into shared domain when owner is null`() = runTest {
        val loader = RecordingLoader(listOf(createSkill("s1")))
        val registry = SkillBundleRegistry()

        registry.register(
            listOf(AgentDefinition.SkillBundle.Defined("sharedBundle", "/tmp/shared")),
            loader = loader,
        )

        val bundle = registry.getOrNull(null, "sharedBundle")
        assertNotNull(bundle)
        assertNull(bundle.owner)
        assertEquals(listOf("s1"), bundle.skills.all().map { it.name })
    }

    @Test
    fun `register with invalid path registers empty bundle without calling loader`() = runTest {
        val loader = RecordingLoader(listOf(createSkill("s1")))
        val registry = SkillBundleRegistry()

        registry.register(
            listOf(AgentDefinition.SkillBundle.Defined("bad", "bad\u0000path")),
            owner = "agentA",
            loader = loader,
        )

        assertTrue(loader.calls.isEmpty())
        val bundle = registry.getOrNull("agentA", "bad")
        assertNotNull(bundle)
        assertTrue(bundle.skills.all().isEmpty())
    }

    @Test
    fun `register fails fast on duplicate owner and name`() = runTest {
        val loader = RecordingLoader()
        val registry = SkillBundleRegistry()
        val entries = listOf(AgentDefinition.SkillBundle.Defined("manual", "/tmp/manual"))

        registry.register(entries, owner = "agentA", loader = loader)

        assertFailsWith<IllegalArgumentException> {
            registry.register(entries, owner = "agentA", loader = loader)
        }
    }

    @Test
    fun `same bundle name in different owners does not conflict`() = runTest {
        val loader = RecordingLoader()
        val registry = SkillBundleRegistry()
        val entries = listOf(AgentDefinition.SkillBundle.Defined("manual", "/tmp/manual"))

        registry.register(entries, owner = "agentA", loader = loader)
        registry.register(entries, owner = "agentB", loader = loader)

        assertNotNull(registry.getOrNull("agentA", "manual"))
        assertNotNull(registry.getOrNull("agentB", "manual"))
    }

    @Test
    fun `Defined bundle loaded from directory resolves into scope skill registry`() = runTest {
        val dir = Files.createTempDirectory("skill-bundle-register-test")
        try {
            File(dir.toFile(), "weather.md").writeText("---\ndescription: 天气助手\n---\n使用 weather 工具")
            val entries = listOf(AgentDefinition.SkillBundle.Defined("manual", dir.toString()))
            val registry = SkillBundleRegistry()
            registry.register(entries, owner = "agentA", loader = SkillLoader())
            val runtime = AgentRuntime(skillBundleRegistry = registry)

            val scope = runtime.resolve(
                createDefinition(name = "agentA", skillBundles = entries),
                "agentA-1",
                InMemoryMemory(),
            )

            val skill = scope.skillRegistry!!.all().single()
            assertEquals("weather", skill.name)
            assertEquals("天气助手", skill.description)
            assertEquals("使用 weather 工具", skill.load())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun `Ref resolves bundle loaded into shared domain`() = runTest {
        val dir = Files.createTempDirectory("skill-bundle-ref-test")
        try {
            File(dir.toFile(), "weather.md").writeText("使用 weather 工具")
            val registry = SkillBundleRegistry()
            registry.register(
                listOf(AgentDefinition.SkillBundle.Defined("sharedBundle", dir.toString())),
                loader = SkillLoader(),
            )
            val runtime = AgentRuntime(skillBundleRegistry = registry)

            val scope = runtime.resolve(
                createDefinition(
                    name = "agentA",
                    skillBundles = listOf(AgentDefinition.SkillBundle.Ref("sharedBundle")),
                ),
                "agentA-1",
                InMemoryMemory(),
            )

            assertEquals(listOf("weather"), scope.skillRegistry!!.all().map { it.name })
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun `hot reload replaces private domain via runtime update`() = runTest {
        val dir = Files.createTempDirectory("skill-bundle-reload-test")
        try {
            File(dir.toFile(), "a.md").writeText("body a")
            val loader = SkillLoader()
            val entries = listOf(AgentDefinition.SkillBundle.Defined("manual", dir.toString()))
            val registry = SkillBundleRegistry()
            registry.register(entries, owner = "agentA", loader = loader)
            val runtime = AgentRuntime(skillBundleRegistry = registry)
            val scope = runtime.resolve(
                createDefinition(name = "agentA", skillBundles = entries),
                "agentA-1",
                InMemoryMemory(),
            )
            assertEquals(setOf("a"), scope.skillRegistry!!.all().map { it.name }.toSet())

            File(dir.toFile(), "b.md").writeText("body b")
            val newTable = SkillBundleRegistry()
            newTable.register(
                listOf(AgentDefinition.SkillBundle.Defined("sharedBundle", dir.toString())),
                loader = loader,
            )
            newTable.register(entries, owner = "agentA", loader = loader)
            runtime.update(skillBundles = newTable)

            assertEquals(setOf("a", "b"), scope.skillRegistry.all().map { it.name }.toSet())
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun `private domains of different definitions stay isolated`() = runTest {
        val dirA = Files.createTempDirectory("skill-bundle-a")
        val dirB = Files.createTempDirectory("skill-bundle-b")
        try {
            File(dirA.toFile(), "a.md").writeText("body a")
            File(dirB.toFile(), "b.md").writeText("body b")
            val entriesA = listOf(AgentDefinition.SkillBundle.Defined("manual", dirA.toString()))
            val entriesB = listOf(AgentDefinition.SkillBundle.Defined("manual", dirB.toString()))
            val registry = SkillBundleRegistry()
            registry.register(entriesA, owner = "agentA", loader = SkillLoader())
            registry.register(entriesB, owner = "agentB", loader = SkillLoader())
            val runtime = AgentRuntime(skillBundleRegistry = registry)

            val scopeA = runtime.resolve(
                createDefinition(name = "agentA", skillBundles = entriesA),
                "agentA-1",
                InMemoryMemory(),
            )
            val scopeB = runtime.resolve(
                createDefinition(name = "agentB", skillBundles = entriesB),
                "agentB-1",
                InMemoryMemory(),
            )

            assertEquals(setOf("a"), scopeA.skillRegistry!!.all().map { it.name }.toSet())
            assertEquals(setOf("b"), scopeB.skillRegistry!!.all().map { it.name }.toSet())
        } finally {
            deleteRecursively(dirA)
            deleteRecursively(dirB)
        }
    }
}
