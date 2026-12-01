package io.github.yeyi.agent.tool

import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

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
    fun `copy freezes the current merged view`() {
        val first = ToolRegistry().apply { register(tool("a")) }
        val second = ToolRegistry().apply { register(tool("b")) }
        val snapshot = CompositeToolRegistry().apply {
            append(first)
            append(second)
        }.copy()

        second.register(tool("late"))

        assertEquals(listOf("a", "b"), snapshot.all().map { it.name })
    }
}
