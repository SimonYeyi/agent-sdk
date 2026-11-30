package io.github.yeyi.agent.tool

import io.github.yeyi.agent.fakes.EchoTool
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** [ToolRegistry.copy] 的语义：工具实例共享，容器独立。 */
class ToolRegistryTest {

    @Test
    fun `copy keeps declaration order and shares tool instances`() {
        val a = EchoTool("a")
        val b = EchoTool("b")
        val original = ToolRegistry().apply { register(listOf(a, b)) }

        val copy = original.copy()

        assertEquals(listOf("a", "b"), copy.all().map { it.name })
        assertSame(a, copy.get("a"))
        assertSame(b, copy.get("b"))
    }

    @Test
    fun `register into copy does not leak into original`() {
        val original = ToolRegistry().apply { register(EchoTool("a")) }
        val copy = original.copy()

        copy.register(EchoTool("b"))

        assertEquals(listOf("a"), original.all().map { it.name })
        assertEquals(listOf("a", "b"), copy.all().map { it.name })
    }

    @Test
    fun `register into original does not leak into copy`() {
        val original = ToolRegistry().apply { register(EchoTool("a")) }
        val copy = original.copy()

        original.register(EchoTool("c"))

        assertEquals(listOf("a"), copy.all().map { it.name })
        assertEquals(listOf("a", "c"), original.all().map { it.name })
    }

    @Test
    fun `copy rejects duplicate names within itself`() {
        val copy = ToolRegistry().apply { register(EchoTool("a")) }.copy()

        assertFailsWith<ToolDuplicateException> { copy.register(EchoTool("a")) }
    }
}
