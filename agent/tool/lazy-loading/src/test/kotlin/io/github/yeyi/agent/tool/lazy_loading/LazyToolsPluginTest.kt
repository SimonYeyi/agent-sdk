package io.github.yeyi.agent.tool.lazy_loading

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPluginContext
import io.github.yeyi.agent.fakes.FakeAgentHook
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LazyToolsPluginTest {

    private class FixedTool(override val name: String, override val description: String = "test") : Tool {
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
            ToolExecutionResult.success("ok")
    }

    private class RecordingContext : AgentPluginContext {
        override val hookPipeline: AgentHook = FakeAgentHook
        private val tools = mutableListOf<Tool>()
        override fun registerTool(tool: Tool) {
            tools.add(tool)
        }
        override fun addInstruction(label: String?, content: () -> String?) {}

        fun names(): List<String> = tools.map { it.name }
    }

    /** 模拟 build：装配插件并立即返回其工具表视图。 */
    private fun wire(registry: LazyToolRegistry): RecordingContext {
        val context = RecordingContext()
        LazyToolsPlugin(registry).install(context)
        return context
    }

    @Test
    fun `install with ready levels wires both entrypoints`() {
        val registry = LazyToolRegistry()
        registry.register(LazyTool(FixedTool("weather", "天气查询"), LazyTool.Level.SCHEMA))
        registry.register(LazyTool(FixedTool("news", "新闻查询"), LazyTool.Level.TOOL))

        val names = wire(registry).names()

        assertTrue("load_lazy_tool" in names, "load_lazy_tool should be installed: $names")
        assertTrue("search_tool" in names, "search_tool should be installed: $names")
        assertTrue(DynamicToolCaller.NAME in names, "tool_caller should be installed: $names")
    }

    @Test
    fun `install on an empty registry wires no entrypoint`() {
        val names = wire(LazyToolRegistry()).names()

        assertTrue(names.isEmpty(), "nothing should be installed for an empty registry: $names")
    }

    @Test
    fun `register after build wires the matching entrypoint`() {
        val registry = LazyToolRegistry()
        val context = wire(registry)
        assertTrue(context.names().isEmpty(), "no entrypoint before any lazy tool: ${context.names()}")

        registry.register(LazyTool(FixedTool("weather", "天气查询"), LazyTool.Level.SCHEMA))
        assertTrue("load_lazy_tool" in context.names(), "SCHEMA entrypoint should appear: ${context.names()}")
        assertTrue("search_tool" !in context.names(), "TOOL entrypoint must wait: ${context.names()}")

        registry.register(LazyTool(FixedTool("news", "新闻查询"), LazyTool.Level.TOOL))
        assertTrue("search_tool" in context.names(), "TOOL entrypoint should appear: ${context.names()}")
    }

    @Test
    fun `registering the same level twice installs the entrypoint once`() {
        val registry = LazyToolRegistry()
        val context = wire(registry)

        registry.register(LazyTool(FixedTool("weather", "天气查询"), LazyTool.Level.SCHEMA))
        registry.register(LazyTool(FixedTool("news", "新闻查询"), LazyTool.Level.SCHEMA))

        assertEquals(1, context.names().count { it == "load_lazy_tool" }, "entrypoint must be idempotent: ${context.names()}")
    }

    @Test
    fun `batch register after build wires the entrypoints`() {
        val registry = LazyToolRegistry()
        val context = wire(registry)

        // 批量注册必须逐条触发补装钩子，否则委托实现会绕过 LazyToolRegistry.register
        registry.register(
            listOf(
                LazyTool(FixedTool("weather", "天气查询"), LazyTool.Level.SCHEMA),
                LazyTool(FixedTool("news", "新闻查询"), LazyTool.Level.TOOL),
            )
        )

        val names = context.names()
        assertTrue("load_lazy_tool" in names, "SCHEMA entrypoint should be wired: $names")
        assertTrue("search_tool" in names, "TOOL entrypoint should be wired: $names")
    }

    @Test
    fun `attaching a second agent to the same registry fails fast`() {
        val registry = LazyToolRegistry()
        wire(registry)

        assertFailsWith<IllegalStateException> { wire(registry) }
    }
}
