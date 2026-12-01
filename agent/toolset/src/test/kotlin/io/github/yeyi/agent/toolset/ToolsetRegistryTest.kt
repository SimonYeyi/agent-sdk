package io.github.yeyi.agent.toolset

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.fakes.testAgentContext
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.text
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ToolsetRegistryTest {

    private class StubMemberTool(
        override val name: String,
    ) : Tool {
        override val description: String = "stub"
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
            ToolExecutionResult.success("ok")
    }

    private object UnusedLlm : LlmProvider {
        override val name: String = "unused"
        override suspend fun chat(request: ChatRequest): ChatResponse =
            error("LlmProvider.chat must not be called in ToolsetRegistryTest")
        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> =
            flowOf(ChatResponseEvent.Error(IllegalStateException("unused")))
    }

    private fun emptyContext(): ToolExecutionContext = ToolExecutionContext(
        toolCallId = "test",
        agentContext = testAgentContext(llmProvider = UnusedLlm),
    )

    // ---------- Registry basics ----------

    @Test
    fun `capabilityName is toolset`() {
        val r = ToolsetRegistry()
        assertEquals("toolset", r.capabilityType)
        assertEquals(Toolset.CAPABILITY_TYPE, r.capabilityType)
    }

    @Test
    fun `register stores a toolset visible via all`() {
        val r = ToolsetRegistry()
        val ts = Toolset("weather", "d")
        r.register(ts)
        assertEquals(listOf("weather"), r.all().map { it.name })
    }

    @Test
    fun `register iterable stores multiple toolsets`() {
        val r = ToolsetRegistry()
        r.register(listOf(Toolset("a", "d1"), Toolset("b", "d2"), Toolset("c", "d3")))
        assertEquals(setOf("a", "b", "c"), r.all().map { it.name }.toSet())
        assertEquals(3, r.all().size)
    }

    @Test
    fun `register duplicate toolset name throws`() {
        val r = ToolsetRegistry()
        r.register(Toolset("dup", "d"))
        assertFailsWith<IllegalArgumentException> {
            r.register(Toolset("dup", "d2"))
        }
    }

    @Test
    fun `get returns the same toolset instance by name`() = runTest {
        val r = ToolsetRegistry()
        val ts = Toolset("weather", "d").apply { add(StubMemberTool("inner")) }
        r.register(ts)
        val resolved = r.get("weather")
        assertSame(ts, resolved)
        // Sanity: the resolved toolset is functional (get + execute works through the instance)
        val out = resolved.get("inner").execute(JsonNull, emptyContext())
        assertEquals("ok", out.parts.text)
    }

    @Test
    fun `get unknown name throws NoSuchElementException`() {
        val r = ToolsetRegistry()
        assertFailsWith<NoSuchElementException> {
            r.get("missing")
        }
    }

    @Test
    fun `get unknown name after some toolsets registered throws and mentions the missing name`() {
        val r = ToolsetRegistry()
        r.register(Toolset("a", "d"))
        val ex = assertFailsWith<NoSuchElementException> { r.get("zzz") }
        assertTrue("zzz" in (ex.message ?: ""), "exception should mention the missing name, got: ${ex.message}")
    }

    @Test
    fun `all returns empty when nothing is registered`() {
        val r = ToolsetRegistry()
        assertEquals(0, r.all().size)
    }

    @Test
    fun `all returns the registered toolsets without crashing when names are arbitrary`() {
        val r = ToolsetRegistry()
        r.register(listOf(Toolset("z", "d"), Toolset("a", "d"), Toolset("m", "d")))
        // The registry doesn't guarantee insertion order (backed by ConcurrentHashMap);
        // we only assert every registered toolset is discoverable via all().
        assertEquals(setOf("z", "a", "m"), r.all().map { it.name }.toSet())
        assertEquals(3, r.all().size)
    }

    @Test
    fun `unregister removes a single entry by name`() {
        val r = ToolsetRegistry()
        r.register(listOf(Toolset("a", "d"), Toolset("b", "d")))
        r.unregister("a")
        assertEquals(listOf("b"), r.all().map { it.name })
        assertFailsWith<NoSuchElementException> { r.get("a") }
    }

    @Test
    fun `unregister unknown name is a no-op`() {
        val r = ToolsetRegistry()
        r.register(listOf(Toolset("a", "d"), Toolset("b", "d")))
        r.unregister("zzz")
        assertEquals(setOf("a", "b"), r.all().map { it.name }.toSet())
    }

    @Test
    fun `registry can be re-registered after unregister`() {
        val r = ToolsetRegistry()
        r.register(Toolset("old", "d"))
        r.unregister("old")
        r.register(Toolset("new", "d"))
        assertEquals(listOf("new"), r.all().map { it.name })
    }

    @Test
    fun `unregisterAll clears the registry`() {
        val r = ToolsetRegistry()
        r.register(listOf(Toolset("a", "d"), Toolset("b", "d")))
        r.unregisterAll()
        assertEquals(0, r.all().size)
        assertFailsWith<NoSuchElementException> { r.get("a") }
    }

    @Test
    fun `registry can be re-populated after unregisterAll`() {
        val r = ToolsetRegistry()
        r.register(Toolset("old", "d"))
        r.unregisterAll()
        r.register(Toolset("new", "d"))
        assertEquals(listOf("new"), r.all().map { it.name })
    }

    @Test
    fun `all on a registry with no tools is empty and isEmpty check holds`() {
        val r = ToolsetRegistry()
        assertTrue(r.all().isEmpty())
    }

    @Test
    fun `composite view is read-only and reflects source mutations`() {
        val source = ToolsetRegistry()
        val view = ToolsetRegistry(listOf(source))

        assertTrue(view.all().isEmpty())
        assertFailsWith<UnsupportedOperationException> { view.register(Toolset("x", "d")) }
        assertFailsWith<UnsupportedOperationException> { view.unregisterAll() }

        source.register(Toolset("weather", "d"))
        assertEquals(listOf("weather"), view.all().map { it.name })
    }

    @Test
    fun `composite view with no sources is empty and safe`() {
        val view = ToolsetRegistry(emptyList())
        assertTrue(view.all().isEmpty())
        assertEquals(Toolset.CAPABILITY_TYPE, view.capabilityType)
    }

    @Test
    fun `composite view reports a name clash across sources on first read`() {
        val a = ToolsetRegistry().apply { register(Toolset("dup", "d1")) }
        val b = ToolsetRegistry().apply { register(Toolset("dup", "d2")) }

        // 组合本身不主动读来源表，冲突在首次读取时爆；何时 fail-fast 由装配方决定
        val view = ToolsetRegistry(listOf(a, b))
        val ex = assertFailsWith<IllegalArgumentException> { view.all() }
        assertTrue("dup" in (ex.message ?: ""), "exception should mention the clashing name, got: ${ex.message}")
    }

    @Test
    fun `composite view tolerates the same source listed twice`() {
        val source = ToolsetRegistry().apply { register(Toolset("weather", "d")) }

        val view = ToolsetRegistry(listOf(source, source))

        assertEquals(listOf("weather"), view.all().map { it.name })
        assertEquals("weather", view.getOrNull("weather")?.name)
    }

    @Test
    fun `clash introduced after construction is reported by all`() {
        val a = ToolsetRegistry()
        val b = ToolsetRegistry()
        val view = ToolsetRegistry(listOf(a, b))

        // 来源表后续动态注册导致的冲突：由每轮能力清单的 all() 兜住，解析路径不重复校验
        a.register(Toolset("dup", "d1"))
        b.register(Toolset("dup", "d2"))

        assertFailsWith<IllegalArgumentException> { view.all() }
        assertEquals("d1", view.getOrNull("dup")?.description)
    }
}
