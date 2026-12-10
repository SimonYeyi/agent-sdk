package io.github.yeyi.agent.team

import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import io.github.yeyi.agent.tool.ToolRegistry
import kotlinx.serialization.json.JsonElement
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val OK = "ok"

private fun testTool(name: String) = object : Tool {
    override val name: String = name
    override val description: String = "fake $name"
    override val parametersSchema: ToolParameters = ToolParameters.Empty
    override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
        ToolExecutionResult.success(OK)
}

/**
 * boss 工具视图的分层语义：本地层承载 boss 编排工具，共享池只读并入、永不写回。
 */
class BossToolRegistryTest {

    @Test
    fun `all merges local tools before shared tools`() {
        val shared = ToolRegistry().apply { register(testTool("shared_tool")) }
        val view = BossToolRegistry(shared)
        view.register(testTool("publish_task"))

        assertEquals(listOf("publish_task", "shared_tool"), view.all().map { it.name })
    }

    @Test
    fun `local registration does not write through to the shared registry`() {
        val shared = ToolRegistry().apply { register(testTool("shared_tool")) }
        val view = BossToolRegistry(shared)

        view.register(testTool("publish_task"))

        assertEquals(setOf("shared_tool"), shared.all().map { it.name }.toSet())
        assertEquals(setOf("publish_task", "shared_tool"), view.all().map { it.name }.toSet())
    }

    @Test
    fun `tools registered on the shared registry later become visible`() {
        val shared = ToolRegistry()
        val view = BossToolRegistry(shared)

        shared.register(testTool("late_tool"))

        assertEquals(listOf("late_tool"), view.all().map { it.name })
        assertSame(shared.getOrNull("late_tool"), view.getOrNull("late_tool"))
    }

    @Test
    fun `same name in both layers fails in all`() {
        val shared = ToolRegistry().apply { register(testTool("dup")) }
        val view = BossToolRegistry(shared)
        view.register(testTool("dup"))

        val error = assertFailsWith<IllegalStateException> { view.all() }

        assertTrue("Duplicate tool name: 'dup'" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `getOrNull prefers the local layer without validating conflicts`() {
        val sharedTool = testTool("dup")
        val localTool = testTool("dup")
        val view = BossToolRegistry(ToolRegistry().apply { register(sharedTool) })
        view.register(localTool)

        assertSame(localTool, view.getOrNull("dup"))
    }
}
