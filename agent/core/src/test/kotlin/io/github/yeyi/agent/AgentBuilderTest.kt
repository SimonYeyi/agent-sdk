package io.github.yeyi.agent

import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.copy
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AgentBuilderTest {

    private fun fakeProvider() = FakeLlmProvider(
        nonStreamResponses = listOf(
            ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
        )
    )

    /** 反射读取构建产物持有的 persona 渲染文本（ReActAgent.persona）。 */
    private suspend fun OmniAgent.personaText(): String {
        val f = ReActAgent::class.java.getDeclaredField("persona").apply { isAccessible = true }
        return (f.get(this) as AgentPersona).render()
    }

    @Test
    fun `missing llmProvider throws`() {
        assertFailsWith<IllegalArgumentException> {
            agent { persona(AgentPersona("x")) }
        }
    }

    @Test
    fun `agent built via DSL can actually run`() = runTest {
        val a = agent {
            llmProvider(fakeProvider())
        }
        val r = a.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("ok", r.message.content)
    }

    @Test
    fun `build wraps llmProvider with RetryableLlmProvider by default`() = runTest {
        var calls = 0
        val flaky = object : LlmProvider {
            override val name: String = "flaky"
            override suspend fun chat(request: ChatRequest): ChatResponse {
                calls++
                if (calls == 1) throw AgentException.LlmError(RuntimeException("service unavailable"), httpStatus = 503)
                return ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            }

            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { }
        }
        val a = agent {
            llmProvider(flaky)
        }

        val r = a.run(AgentQuery.text("hi")).awaitResult()

        assertEquals("ok", r.message.content)
        assertEquals(2, calls, "build 默认包装 RetryableLlmProvider：5xx 失败一次后重试成功")
    }

    // --- plugin() tests ---

    @Test
    fun `plugin can register tools`() = runTest {
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                context.registerTool(object : Tool {
                    override val name: String = "echo"
                    override val description: String = "echo"
                    override val parametersSchema: ToolParameters = ToolParameters.Empty
                    override suspend fun execute(
                        arguments: JsonElement,
                        context: ToolExecutionContext
                    ): ToolExecutionResult = ToolExecutionResult.success("ok")
                })
            }
        }

        val a = agent {
            llmProvider(fakeProvider())
            plugin(testPlugin)
        }

        val r = a.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("ok", r.message.content)
    }

    @Test
    fun `plugin can add instructions`() = runTest {
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                context.addInstruction { "you are a helpful assistant" }
            }
        }

        val a = agent {
            llmProvider(fakeProvider())
            plugin(testPlugin)
        }

        val r = a.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("ok", r.message.content)
    }

    @Test
    fun `addInstruction with same label replaces content`() = runTest {
        var retainedContext: AgentPluginContext? = null
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                retainedContext = context
                context.addInstruction("usage") { "v1" }
            }
        }

        val a = agent {
            llmProvider(fakeProvider())
            plugin(testPlugin)
        }

        val before = a.personaText()
        assertTrue("<usage>" in before)
        assertTrue("v1" in before)

        // 插件持有 context，后续更新自己的具名段落 —— 原位替换
        retainedContext!!.addInstruction("usage") { "v2" }

        val after = a.personaText()
        assertTrue("v1" !in after)
        assertTrue("v2" in after)
        assertEquals(1, Regex("<usage>").findAll(after).count())
    }

    @Test
    fun `addInstruction same label from different plugins later one wins`() = runTest {
        fun pluginWith(id: String, content: String) = object : AgentPlugin<Unit> {
            override val id = id
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                context.addInstruction("usage") { content }
            }
        }

        val a = agent {
            llmProvider(fakeProvider())
            plugin(pluginWith("pluginA", "A content"))
            plugin(pluginWith("pluginB", "B content"))
        }

        // label 全局共享，后写入者原位替换先到者
        val text = a.personaText()
        assertTrue("A content" !in text)
        assertTrue("B content" in text)
        assertEquals(1, Regex("<usage>").findAll(text).count())
    }

    @Test
    fun `addInstruction without label appends anonymously`() = runTest {
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                context.addInstruction { "first" }
                context.addInstruction { "second" }
            }
        }

        val a = agent {
            llmProvider(fakeProvider())
            plugin(testPlugin)
        }

        val text = a.personaText()
        assertTrue("first" in text)
        assertTrue("second" in text)
    }

    @Test
    fun `plugin with configure block`() = runTest {
        var configuredValue: String? = null

        data class Config(var value: String = "")

        val testPlugin = object : AgentPlugin<Config> {
            private var cfg = Config()
            override val id = "test"
            override fun configure(block: Config.() -> Unit) {
                cfg.block()
            }
            override fun install(context: AgentPluginContext) {
                configuredValue = cfg.value
                context.addInstruction { "value=${cfg.value}" }
            }
        }

        agent {
            llmProvider(fakeProvider())
            plugin(testPlugin) {
                value = "configured"
            }
        }

        assertEquals("configured", configuredValue)
    }

    @Test
    fun `plugin with no configure block`() = runTest {
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                context.addInstruction { "no config needed" }
            }
        }

        val a = agent {
            llmProvider(fakeProvider())
            plugin(testPlugin)
        }

        val r = a.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("ok", r.message.content)
    }

    @Test
    fun `findPlugin returns registered plugin by id`() {
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {}
        }

        val b = AgentBuilder().apply { plugin(testPlugin) }

        kotlin.test.assertSame(testPlugin, b.findPlugin("test"))
    }

    @Test
    fun `findPlugin returns null for unknown id`() {
        val b = AgentBuilder()
        kotlin.test.assertNull(b.findPlugin("nope"))
    }

    @Test
    fun `configure runs at plugin registration time not build time`() {
        var configured = false
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) { configured = true }
            override fun install(context: AgentPluginContext) {}
        }

        val b = AgentBuilder().apply { plugin(testPlugin) }
        kotlin.test.assertTrue(configured, "configure should have run inside plugin()")
    }

    // --- tools(registry) source semantics ---

    private fun namedTool(name: String): Tool = object : Tool {
        override val name: String = name
        override val description: String = "tool $name"
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(
            arguments: JsonElement,
            context: ToolExecutionContext
        ): ToolExecutionResult = ToolExecutionResult.success(name)
    }

    @Test
    fun `tools(registry) is adopted so builder and later registrations share it`() = runTest {
        val external = ToolRegistry().apply { register(namedTool("ext-1")) }
        val provider = FakeLlmProvider(
            nonStreamResponses = List(2) {
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            }
        )
        val a = agent {
            llmProvider(provider)
            tool(namedTool("local"))
            tools(external)
        }

        a.run(AgentQuery.text("hi")).awaitResult()
        assertEquals(
            listOf("ext-1", "local"),
            provider.recordedRequests.last().tools.map { it.name }
        )
        assertEquals(
            listOf("ext-1", "local"),
            external.all().map { it.name },
            "接管语义：builder 的本地工具并入外部注册表"
        )

        external.register(namedTool("ext-2"))
        a.run(AgentQuery.text("hi")).awaitResult()
        assertEquals(
            listOf("ext-1", "local", "ext-2"),
            provider.recordedRequests.last().tools.map { it.name },
            "外部表后续注册的工具应在下一轮请求中可见"
        )
    }

    @Test
    fun `tools(copy) isolates the agent from the shared registry`() = runTest {
        val shared = ToolRegistry().apply { register(namedTool("shared")) }
        val provider = FakeLlmProvider(
            nonStreamResponses = List(1) {
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            }
        )
        val a = agent {
            llmProvider(provider)
            tools(shared.copy())
        }

        shared.register(namedTool("later"))
        a.run(AgentQuery.text("hi")).awaitResult()
        assertEquals(
            listOf("shared"),
            provider.recordedRequests.last().tools.map { it.name },
            "传入 copy 后，共享表的后续变更不应影响该 agent"
        )
    }

    @Test
    fun `buildRequest sends persona render output as the system message`() = runTest {
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val testPlugin = object : AgentPlugin<Unit> {
            override val id = "test"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                context.addInstruction("usage") { "plugin instruction" }
            }
        }
        val persona = AgentPersona("role").personality("Friendly")
        val a = agent {
            llmProvider(provider)
            persona(persona)
            plugin(testPlugin)
        }

        a.run(AgentQuery.text("hi")).awaitResult()

        val expected = AgentPersona("role").personality("Friendly")
            .extra("usage") { "plugin instruction" }
            .render()
        val system = provider.recordedRequests.single().messages.first()
        assertTrue(system is ChatMessage.System)
        assertEquals(expected, (system as ChatMessage.System).content)
    }

    @Test
    fun `tools(registry) fails fast when a local tool and the registry share a name`() {
        val external = ToolRegistry().apply { register(namedTool("dup")) }

        val error = assertFailsWith<IllegalStateException> {
            agent {
                llmProvider(fakeProvider())
                tool(namedTool("dup"))
                tools(external)
            }
        }

        assertTrue("Duplicate tool name: 'dup'" in error.message.orEmpty(), error.message)
    }
}
