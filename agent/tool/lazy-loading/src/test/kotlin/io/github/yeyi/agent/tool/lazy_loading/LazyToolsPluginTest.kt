package io.github.yeyi.agent.tool.lazy_loading

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPluginContext
import io.github.yeyi.agent.fakes.FakeAgentHook
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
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
        // 并发注册测试会从多线程写：用线程安全容器，避免测试自身产生竞态
        private val tools = CopyOnWriteArrayList<Tool>()
        override fun registerTool(tool: Tool) {
            tools.add(tool)
        }
        override fun addInstruction(label: String?, content: suspend () -> String?) {}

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

    @Test
    fun `concurrent registration installs each entrypoint exactly once`() {
        // 补装钩子可能从任意线程进入：@Synchronized + installed 集合必须保证每个 level 只装一次
        val registry = LazyToolRegistry()
        val context = wire(registry)

        val threads = 8
        val perThread = 50
        val gate = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val workers = (0 until threads).map { t ->
            Thread {
                try {
                    gate.await()
                    repeat(perThread) { i ->
                        val level = if (i % 2 == 0) LazyTool.Level.SCHEMA else LazyTool.Level.TOOL
                        registry.register(LazyTool(FixedTool("t${t}_$i"), level))
                    }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                }
            }.apply { start() }
        }

        gate.countDown()
        workers.forEach { it.join() }
        failure.get()?.let { throw it }

        val names = context.names()
        assertEquals(1, names.count { it == "load_lazy_tool" }, "SCHEMA entrypoint must be installed once: $names")
        assertEquals(1, names.count { it == "search_tool" }, "TOOL entrypoint must be installed once: $names")
    }
}
