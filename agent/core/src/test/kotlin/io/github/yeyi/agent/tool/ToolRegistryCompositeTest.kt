package io.github.yeyi.agent.tool

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.fakes.testAgentContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ToolRegistryCompositeTest {

    private fun tool(name: String): Tool = object : Tool {
        override val name: String = name
        override val description: String = "tool $name"
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(
            arguments: JsonElement,
            context: ToolExecutionContext
        ): ToolExecutionResult = ToolExecutionResult.success(name)
    }

    @Test
    fun `all merges registries in append order`() {
        val first = ToolRegistry().apply {
            register(tool("a"))
            register(tool("b"))
        }
        val second = ToolRegistry().apply {
            register(tool("c"))
        }
        val composite = CompositeToolRegistry().apply {
            append(first)
            append(second)
        }

        assertEquals(listOf("a", "b", "c"), composite.all().map { it.name })
        assertEquals("a", composite.getOrNull("a")?.name)
        assertNull(composite.getOrNull("missing"))
    }

    @Test
    fun `composite reflects later registrations`() {
        val first = ToolRegistry()
        val second = ToolRegistry()
        val composite = CompositeToolRegistry().apply {
            append(first)
            append(second)
        }

        second.register(tool("late"))

        assertEquals(listOf("late"), composite.all().map { it.name })
    }

    @Test
    fun `register writes to the internal table, never to appended registries`() {
        val external = ToolRegistry()
        val composite = CompositeToolRegistry().apply { append(external) }

        composite.register(tool("local"))

        assertEquals(listOf("local"), composite.all().map { it.name })
        assertEquals(emptyList(), external.all())
    }

    @Test
    fun `conflicting names across registries throw instead of silently ignoring`() {
        val localTool = tool("shared")
        val composite = CompositeToolRegistry()
        composite.register(localTool)
        composite.append(ToolRegistry().apply { register(tool("shared")) })

        assertFailsWith<ToolDuplicateException> { composite.all() }
    }

    @Test
    fun `same tool instance across registries is merged`() {
        val shared = tool("shared")
        val first = ToolRegistry().apply { register(shared) }
        val second = ToolRegistry().apply { register(shared) }
        val composite = CompositeToolRegistry().apply {
            append(first)
            append(second)
        }

        assertEquals(listOf("shared"), composite.all().map { it.name })
    }

    @Test
    fun `append adds a live registry without affecting writes`() {
        val composite = CompositeToolRegistry()
        composite.register(tool("local"))
        val external = ToolRegistry()
        composite.append(external)

        external.register(tool("late"))
        composite.register(tool("another"))

        assertEquals(listOf("local", "another", "late"), composite.all().map { it.name })
        assertEquals(listOf("late"), external.all().map { it.name })
    }

    @Test
    fun `dispatch of a missing tool returns an error result without touching external registries`() = runTest {
        var externalDispatches = 0
        val external = object : ToolRegistry {
            override fun register(tool: Tool) = error("read-only")
            override fun register(tools: Iterable<Tool>) = error("read-only")
            override fun all(): List<Tool> = emptyList()
            override fun get(name: String): Tool = error("read-only")
            override fun getOrNull(name: String): Tool? = null
            override suspend fun dispatch(
                name: String,
                arguments: JsonElement,
                context: ToolExecutionContext
            ): ToolExecutionResult {
                externalDispatches++
                return ToolExecutionResult.success("external")
            }
        }
        val composite = CompositeToolRegistry().apply { append(external) }

        val result = composite.dispatch(
            "ghost",
            JsonObject(emptyMap()),
            ToolExecutionContext("c1", testAgentContext())
        )

        assertTrue(result.isError)
        assertEquals(0, externalDispatches)
    }

    @Test
    fun `get of a missing name reports ToolNotFound even when sources have conflicting names`() {
        val composite = CompositeToolRegistry()
        composite.register(tool("shared"))
        composite.append(ToolRegistry().apply { register(tool("shared")) })

        assertFailsWith<AgentException.ToolNotFound> { composite.get("missing") }
    }

    @Test
    fun `conflict is reported by all while getOrNull resolves the first table`() {
        val local = tool("shared")
        val composite = CompositeToolRegistry()
        composite.register(local)
        composite.append(ToolRegistry().apply { register(tool("shared")) })

        // 菜单每轮经 all() 生成，冲突在那时就抛；解析路径不做重复校验，取靠前的表
        assertSame(local, composite.getOrNull("shared"))
        assertFailsWith<ToolDuplicateException> { composite.all() }
    }
}
