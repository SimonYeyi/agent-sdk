package io.github.yeyi.agent.config

import io.github.yeyi.agent.Agent
import io.github.yeyi.agent.Agent.Shutdownable
import io.github.yeyi.agent.AgentEvent
import io.github.yeyi.agent.AgentQuery
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.hook.Hook
import io.github.yeyi.agent.hook.HookContext
import io.github.yeyi.agent.hook.HookEvent
import io.github.yeyi.agent.hook.HookPipeline
import io.github.yeyi.agent.hook.HookResult
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.ClientInfo
import io.github.yeyi.agent.mcp.HttpTransport
import io.github.yeyi.agent.mcp.JsonRpcNotification
import io.github.yeyi.agent.mcp.JsonRpcRequest
import io.github.yeyi.agent.mcp.JsonRpcResponse
import io.github.yeyi.agent.mcp.Mcp
import io.github.yeyi.agent.mcp.McpClient
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.McpTransport
import io.github.yeyi.agent.mcp.copy
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.shared.SharedMemoryConfig
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.Skill
import io.github.yeyi.agent.skill.copy
import io.github.yeyi.agent.subagent.Subagent
import io.github.yeyi.agent.subagent.copy
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import io.github.yeyi.agent.tool.copy
import io.github.yeyi.agent.tool.lazy_loading.LazyTool
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.copy
import io.github.yeyi.agent.toolset.Toolset
import io.github.yeyi.agent.toolset.copy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AgentResolverTest {

    /** 具名 hook 桩：hook 表测试只关心 getHooks 的名单，事件处理恒 Continue。 */
    private class TaggedHook(override val name: String) : Hook {
        override suspend fun execute(event: HookEvent, context: HookContext): HookResult =
            HookResult.Continue
    }

    private fun createPassthroughModalityAdapter() = object : ModalityAdapter(null) {
        override suspend fun resolve(
            entries: List<MemoryEntry>,
            resolver: Resolver
        ): List<MemoryEntry> = entries.map { resolver.resolve(it, true) }
    }


    private fun createTestDefinition(
        name: String = "testAgent",
        tools: List<String>? = null,
        toolsets: List<String>? = null,
        skillbundles: List<AgentDefinition.SkillBundle>? = null,
        subagents: List<String>? = null,
        mcps: List<AgentDefinition.Mcp>? = null
    ) = AgentDefinition(
        name = name,
        persona = "Test persona",
        provider = AgentDefinition.LlmProvider.Defined.Anthropic(
            name = "anthropic",
            baseUrl = "https://api.anthropic.com",
            model = "claude-3-5-sonnet",
            apiKey = "sk-test"
        ),
        tools = tools,
        toolsets = toolsets,
        skillBundles = skillbundles,
        subagents = subagents,
        mcps = mcps
    )

    private fun createTool(name: String) = object : Tool {
        override val name: String = name
        override val description: String = "Tool $name"
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
            ToolExecutionResult.success(name)
    }

    private fun createSkill(name: String) = object : Skill {
        override val name: String = name
        override val description: String = "Skill $name"
        override suspend fun load(): String = "Skill $name content"
    }

    private fun createSubagent(name: String) = object : Subagent {
        override val name: String = name
        override val description: String = "Subagent $name"
        override val maxIterations: Int? = null
        override val memory: io.github.yeyi.agent.memory.Memory? = null
        override val tools: List<Tool>? = null
        override suspend fun load(): String = "Subagent $name content"
    }

    /** 运行时 Mcp 桩：仅注册表级断言用，client 指向不会被调用的本地端点。 */
    private fun createMcp(name: String) = object : Mcp() {
        override val name: String = name
        override val description: String = "Mcp $name"
        override val client: McpClient = McpClient(HttpTransport("http://localhost:1/mcp"))
    }

    /** 记录 close() 的传输桩：断言退役回收用；send / sendNotification 不应被触达。 */
    private class RecordingTransport : McpTransport {
        @Volatile
        var closed = false

        override val notifications: Flow<JsonRpcNotification<JsonElement>> = emptyFlow()
        override suspend fun send(request: JsonRpcRequest<JsonElement>): JsonRpcResponse<JsonElement> =
            error("not used in this test")

        override suspend fun sendNotification(notification: JsonRpcNotification<JsonElement>) =
            error("not used in this test")

        override suspend fun close() {
            closed = true
        }
    }

    private fun createMcp(name: String, transport: McpTransport) = object : Mcp() {
        override val name: String = name
        override val description: String = "Mcp $name"
        override val client: McpClient = McpClient(transport)
    }

    @Test
    fun `resolve with null tools returns all from both registries`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("tool1"))
            register(createTool("tool2"))
        }
        val lazyToolRegistry = LazyToolRegistry().apply {
            register(LazyTool(createTool("lazy1")))
        }
        val runtime = AgentRuntime(
            toolRegistry = toolRegistry,
            lazyToolRegistry = lazyToolRegistry
        )
        val definition = createTestDefinition(tools = null)

        val info = runtime.resolveForTest(definition)

        assertEquals(2, info.toolRegistry!!.all().size)
        assertEquals(1, info.lazyToolRegistry!!.all().size)
    }

    @Test
    fun `resolve with null tools copies runtime registries for the agent scope`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("tool1"))
        }
        val lazyToolRegistry = LazyToolRegistry().apply {
            register(LazyTool(createTool("lazy1")))
        }
        val runtime = AgentRuntime(
            toolRegistry = toolRegistry,
            lazyToolRegistry = lazyToolRegistry
        )

        val info = runtime.resolveForTest(createTestDefinition(tools = null))

        // 全量分支拷贝给 scope：插件与调用方的写入不落到 runtime 共享表
        assertNotSame(toolRegistry, info.toolRegistry)
        assertNotSame(lazyToolRegistry, info.lazyToolRegistry)
        assertEquals(setOf("tool1"), info.toolRegistry!!.all().map { it.name }.toSet())
        assertEquals(setOf("lazy1"), info.lazyToolRegistry!!.all().map { it.name }.toSet())

        toolRegistry.register(createTool("tool2"))
        assertEquals(setOf("tool1"), info.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `constructor copies registry arguments in so later source mutation does not leak in`() = runTest {
        val source = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("tool1")) }
        val runtime = AgentRuntime(toolRegistry = source)

        // 构造后对传入实例原地增删，不应影响 runtime 内部持有的表
        source.register(createTool("tool2"))

        assertEquals(setOf("tool1"), runtime.toolRegistry.all().map { it.name }.toSet())
    }

    @Test
    fun `registry getter returns a defensive copy so in-place mutation does not write back`() = runTest {
        val runtime = AgentRuntime(
            toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("tool1")) }
        )

        // getter 拿到的是防御性副本，原地增删不会写回 runtime 内部表
        runtime.toolRegistry.register(createTool("tool2"))

        assertEquals(setOf("tool1"), runtime.toolRegistry.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve snapshots definition config into a cached scope`() = runTest {
        val runtime = AgentRuntime(
            toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("tool1")) }
        )
        val definition = createTestDefinition().copy(
            instructions = "Be brief",
            maxIterations = 7,
            maxMemoryRounds = 9
        )

        val scope = runtime.resolveForTest(definition)

        assertEquals("Test persona", scope.persona)
        assertEquals("Be brief", scope.instructions)
        assertEquals(7, scope.maxIterations)
        assertEquals(9, scope.maxMemoryRounds)

        // scope 缓存后仍持有本次解析出的注册表；此处只挂普通工具、未安装插件，
        // 故组装一次即可（重复组装会因插件重新注册同名工具而失败）
        val spawned = scope.spawn()
        assertNotNull(spawned)
        spawned.shutdown()
    }

    @Test
    fun `resolve with emptyList tools keeps an empty tool registry and no lazy registry`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("tool1"))
        }
        val lazyToolRegistry = LazyToolRegistry().apply {
            register(LazyTool(createTool("lazy1")))
        }
        val runtime = AgentRuntime(
            toolRegistry = toolRegistry,
            lazyToolRegistry = lazyToolRegistry
        )
        val definition = createTestDefinition(tools = emptyList())

        val info = runtime.resolveForTest(definition)

        // 工具通道没有「不启用」概念：空名单投影空表（与 null 对 agent 等价，都不产生工具）
        assertNotNull(info.toolRegistry)
        assertTrue(info.toolRegistry!!.all().isEmpty())
        assertNull(info.lazyToolRegistry)
    }

    @Test
    fun `resolve with full tools and no runtime entries keeps an empty tool registry`() = runTest {
        // 工具表恒存在：runtime 未注入任何工具时按默认空表投影，空表即无工具
        val runtime = AgentRuntime()
        val info = runtime.resolveForTest(createTestDefinition(tools = null))

        assertNotNull(info.toolRegistry)
        assertTrue(info.toolRegistry!!.all().isEmpty())
    }

    @Test
    fun `update injects the first tool table into a full scope`() = runTest {
        // 全量 scope 也持有工具表：update 首次注入按「只增不删」落到它
        val runtime = AgentRuntime()
        val scope = runtime.resolveForTest(createTestDefinition(tools = null))
        assertTrue(scope.toolRegistry!!.all().isEmpty())

        val firstTable = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("later")) }
        runtime.update(tools = firstTable)

        assertEquals(setOf("later"), runtime.toolRegistry.all().map { it.name }.toSet())
        assertEquals(setOf("later"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update skips a clashing entry and still applies the rest`() = runTest {
        // 第二个 scope 自有 b 实例；新表要新增 b 的另一实例 → 该条跳过，其余照常应用
        val runtimeTable = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("a")) }
        val runtime = AgentRuntime(runtimeTable)
        val cleanScope = runtime.resolveForTest(createTestDefinition(tools = null))
        val clashingScope = runtime.resolveForTest(createTestDefinition(tools = null))
        val ownB = createTool("b")
        clashingScope.toolRegistry!!.register(ownB)

        val nextTable = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("a"))
            register(createTool("b"))
        }
        runtime.update(tools = nextTable)

        // 换表照常提交
        assertEquals(setOf("a", "b"), runtime.toolRegistry.all().map { it.name }.toSet())
        // 无冲突的 scope 全量跟随：a 替换为新实例、b 新增
        assertSame(nextTable.getOrNull("a"), cleanScope.toolRegistry!!.getOrNull("a"))
        assertSame(nextTable.getOrNull("b"), cleanScope.toolRegistry!!.getOrNull("b"))
        // 撞名的 b 被跳过：保留 scope 自有实例；同 scope 的 a 替换照常生效
        assertSame(ownB, clashingScope.toolRegistry!!.getOrNull("b"))
        assertSame(nextTable.getOrNull("a"), clashingScope.toolRegistry!!.getOrNull("a"))
    }

    @Test
    fun `update lands on a resolved scope before it is registered`() = runTest {
        // resolve 后即弱跟踪：未 spawn（未 add）也接收差异，删除当次就落到它
        val a = createTool("a")
        val runtime = AgentRuntime(toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(a)
            register(createTool("b"))
        })
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = null))

        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply { register(a) })

        assertSame(a, scope.toolRegistry!!.getOrNull("a"))
        assertNull(scope.toolRegistry!!.getOrNull("b"))
    }

    @Test
    fun `update removes then restores the same name on an unregistered scope`() = runTest {
        // 删除当次就摘掉；随后再加回同名时不会被残留实例撞名冻结
        val a = createTool("a")
        val runtime = AgentRuntime(toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(a)
            register(createTool("b"))
        })
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = null))

        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply { register(a) })
        val restored = createTool("b")
        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(a)
            register(restored)
        })

        assertSame(restored, scope.toolRegistry!!.getOrNull("b"))
    }

    @Test
    fun `remove detaches a weakly tracked scope`() = runTest {
        // 未登记（仅弱跟踪）的 scope 也能被显式切断：之后不再接收同步
        val runtime = AgentRuntime(
            toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("a")) }
        )
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = null))

        runtime.remove(scope)
        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("b")) })

        assertEquals(setOf("a"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update lands on an unregistered scope for the mcp channel`() = runTest {
        // 未 spawn 也参与同步：旧实例摘名（close=false）、新实例入表，旧表整体退役关连接
        val oldTransport = RecordingTransport()
        val oldMcp = createMcp("weather", oldTransport)
        val runtime = AgentRuntime(
            mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply { register(oldMcp) }
        )
        val scope = runtime.resolveWithoutAdd(createTestDefinition(mcps = null))

        val newMcp = createMcp("weather")
        runtime.update(
            mcps = McpRegistry(ClientInfo("runtime", "1.0")).apply { register(newMcp) }
        )

        assertSame(newMcp, scope.mcpRegistry!!.getOrNull("weather"))
        withTimeout(5_000) { while (!oldTransport.closed) delay(10) }
    }

    @Test
    fun `update lands on a resolved scope before registration (added tools)`() = runTest {
        // resolve 后即弱跟踪；add 只是提升为强持有，不重复投影（结果幂等）
        val a = createTool("a")
        val runtime = AgentRuntime(toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(a) })
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = null))
        val b = createTool("b")
        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(a)
            register(b)
        })

        runtime.add(scope)

        assertSame(a, scope.toolRegistry!!.getOrNull("a"))
        assertSame(b, scope.toolRegistry!!.getOrNull("b"))
    }

    @Test
    fun `update lands on a resolved scope before registration (deleted tools)`() = runTest {
        // 关键场景：删除只在发生当次的 diff 里（旧→新）；只要 resolve 后保持跟踪，
        // 就不会出现「后续 diff 不再含该名字、残留永远摘不掉」的漏网。
        val a = createTool("a")
        val runtime = AgentRuntime(toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(a)
            register(createTool("b"))
        })
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = null))
        assertNotNull(scope.toolRegistry!!.getOrNull("b"))

        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply { register(a) })
        runtime.add(scope)

        assertSame(a, scope.toolRegistry!!.getOrNull("a"))
        assertNull(scope.toolRegistry!!.getOrNull("b"))
    }

    @Test
    fun `update lands on a resolved scope before registration (replaced tools)`() = runTest {
        val runtime = AgentRuntime(
            toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("a")) }
        )
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = null))
        val replaced = createTool("a")
        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply { register(replaced) })

        runtime.add(scope)

        assertSame(replaced, scope.toolRegistry!!.getOrNull("a"))
    }

    @Test
    fun `update respects the definition name list for an unregistered scope`() = runTest {
        // 未登记与已登记同一套名单边界：名单外的名字不进入
        val a = createTool("a")
        val runtime = AgentRuntime(toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(a) })
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = listOf("a")))
        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(a)
            register(createTool("b"))
        })

        runtime.add(scope)

        assertSame(a, scope.toolRegistry!!.getOrNull("a"))
        assertNull(scope.toolRegistry!!.getOrNull("b"))
    }

    @Test
    fun `add without an intervening update leaves the scope untouched`() = runTest {
        val a = createTool("a")
        val runtime = AgentRuntime(toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(a) })
        val scope = runtime.resolveWithoutAdd(createTestDefinition(tools = null))

        runtime.add(scope)

        assertEquals(setOf("a"), scope.toolRegistry!!.all().map { it.name }.toSet())
        assertSame(a, scope.toolRegistry!!.getOrNull("a"))
    }

    @Test
    fun `update lands on a resolved scope before registration (LlmProvider slot)`() = runTest {
        val oldLlm = MarkerLlm("swap", "old")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(oldLlm) })
        val definition = createTestDefinition().copy(provider = AgentDefinition.LlmProvider.Ref("swap"))
        val scope = runtime.resolveWithoutAdd(definition)
        val newLlm = MarkerLlm("swap", "new")
        runtime.update(llmProviders = LlmProviderRegistry().apply { register(newLlm) })

        runtime.add(scope)

        // 单槽不跟表 diff，登记时按 Ref 名写入当前表实例
        assertEquals("new", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `resolve falls back to the runtime default provider when the definition omits it`() = runTest {
        val first = MarkerLlm("first", "first")
        val second = MarkerLlm("second", "second")
        val runtime = AgentRuntime(
            llmProviderRegistry = LlmProviderRegistry().apply {
                register(first)
                register(second)
            }
        )

        val scope = runtime.resolveWithoutAdd(createTestDefinition().copy(provider = null))

        assertEquals("first", scope.llmProvider.name)
        assertEquals("first", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `resolve fails fast when the definition omits provider and runtime has none`() = runTest {
        // 无全局表
        assertFailsWith<NoSuchElementException> {
            AgentRuntime().resolveWithoutAdd(createTestDefinition().copy(provider = null))
        }
        // 有表但为空：同样无默认可用
        assertFailsWith<NoSuchElementException> {
            AgentRuntime(llmProviderRegistry = LlmProviderRegistry())
                .resolveWithoutAdd(createTestDefinition().copy(provider = null))
        }
    }

    @Test
    fun `update rewrites the default slot for a definition without provider`() = runTest {
        val oldLlm = MarkerLlm("default", "old")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(oldLlm) })
        val scope = runtime.resolveWithoutAdd(createTestDefinition().copy(provider = null))
        assertEquals("old", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)

        val newLlm = MarkerLlm("default", "new")
        runtime.update(llmProviders = LlmProviderRegistry().apply { register(newLlm) })
        runtime.add(scope)

        // 缺省 provider 的 scope 跟随新表默认，否则新旧 agent 会用上不同模型
        assertEquals("new", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `model setter overrides the model without touching the definition`() = runTest {
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply {
            register(ModelEchoLlm("gpt", model = "base-model"))
        })
        val scope = runtime.resolveForTest(createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref("gpt")
        ))

        scope.model = "gpt-4o"

        // definition 保持原样，覆盖落在独立字段
        assertEquals(AgentDefinition.LlmProvider.Ref("gpt"), scope.definition.provider)
        assertEquals("gpt-4o", scope.model)
        // 覆盖由转发层注入请求：ModelEchoLlm 以 request.model 作为回复内容
        assertEquals("gpt-4o", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `model setter overrides a Defined provider without touching the definition`() = runTest {
        val runtime = AgentRuntime()
        val scope = runtime.resolveForTest(createTestDefinition())

        scope.model = "claude-3-7-sonnet"

        // 覆盖落在独立字段，definition 的内联 model 保持原样
        assertEquals("claude-3-7-sonnet", scope.model)
        val provider = scope.definition.provider as AgentDefinition.LlmProvider.Defined.Anthropic
        assertEquals("claude-3-5-sonnet", provider.model)
    }

    @Test
    fun `model setter overrides a null provider without pinning it to a Ref`() = runTest {
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply {
            register(ModelEchoLlm("gpt", model = "base-model"))
        })
        val scope = runtime.resolveForTest(createTestDefinition().copy(provider = null))

        scope.model = "gpt-4o"

        // definition 仍「跟随默认」，不钉成 Ref；覆盖落在独立字段
        assertNull(scope.definition.provider)
        assertEquals("gpt-4o", scope.model)
        assertEquals("gpt-4o", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `model setter works on a plain provider without special capability`() = runTest {
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply {
            register(MarkerLlm("plain", "plain"))
        })
        val scope = runtime.resolveForTest(createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref("plain")
        ))

        // 模型覆盖经转发层注入 request.model，不再要求 provider 具备特殊能力，故不抛异常
        scope.model = "gpt-4o"
        assertEquals("gpt-4o", scope.model)
    }

    @Test
    fun `model setter injects into the chatStream path`() = runTest {
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply {
            register(ModelEchoLlm("gpt", model = "base-model"))
        })
        val scope = runtime.resolveForTest(createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref("gpt")
        ))

        scope.model = "gpt-4o"

        // 覆盖同样注入流式路径：chatStream 以生效 model 作为首个 ContentDelta 文本
        val delta = scope.llmProvider.chatStream(ChatRequest(messages = listOf()))
            .filterIsInstance<ChatResponseEvent.ContentDelta>()
            .single()
        assertEquals("gpt-4o", delta.text)
    }

    @Test
    fun `request model takes precedence over scope model`() = runTest {
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply {
            register(ModelEchoLlm("gpt", model = "base-model"))
        })
        val scope = runtime.resolveForTest(createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref("gpt")
        ))

        scope.model = "scope-model"

        // 请求级 model 更具体，优先于 scope.model
        assertEquals(
            "request-model",
            scope.llmProvider.chat(ChatRequest(messages = listOf(), model = "request-model")).message.content
        )
        // 请求不带 model 时，scope.model 作为默认生效
        assertEquals("scope-model", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `resolve with specific tools filters correctly`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
            register(createTool("search"))
            register(createTool("calculator"))
        }
        val lazyToolRegistry = LazyToolRegistry().apply {
            register(LazyTool(createTool("lazyWeather")))
        }
        val runtime = AgentRuntime(
            toolRegistry = toolRegistry,
            lazyToolRegistry = lazyToolRegistry
        )
        val definition = createTestDefinition(tools = listOf("weather", "lazyWeather"))

        val info = runtime.resolveForTest(definition)

        assertEquals(1, info.toolRegistry!!.all().size)
        assertEquals("weather", info.toolRegistry.all()[0].name)
        assertEquals(1, info.lazyToolRegistry!!.all().size)
        assertEquals("lazyWeather", info.lazyToolRegistry.all()[0].name)
    }

    @Test
    fun `resolve with null toolsets returns all`() = runTest {
        val toolsetRegistry = io.github.yeyi.agent.toolset.ToolsetRegistry().apply {
            register(Toolset("ts1", "Toolset 1"))
            register(Toolset("ts2", "Toolset 2"))
        }
        val runtime = AgentRuntime(toolsetRegistry = toolsetRegistry)
        val definition = createTestDefinition(toolsets = null)

        val info = runtime.resolveForTest(definition)

        assertEquals(2, info.toolsetRegistry!!.all().size)
    }

    @Test
    fun `resolve with null toolsets copies runtime registry for the agent scope`() = runTest {
        val toolsetRegistry = io.github.yeyi.agent.toolset.ToolsetRegistry().apply {
            register(io.github.yeyi.agent.toolset.Toolset("weather", "weather-desc"))
        }
        val runtime = AgentRuntime(toolsetRegistry = toolsetRegistry)

        val info = runtime.resolveForTest(createTestDefinition(toolsets = null))

        assertNotSame(toolsetRegistry, info.toolsetRegistry)
        toolsetRegistry.register(io.github.yeyi.agent.toolset.Toolset("news", "news-desc"))
        assertEquals(setOf("weather"), info.toolsetRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve with emptyList toolsets returns null`() = runTest {
        val toolsetRegistry = io.github.yeyi.agent.toolset.ToolsetRegistry().apply {
            register(Toolset("ts1", "Toolset 1"))
        }
        val runtime = AgentRuntime(toolsetRegistry = toolsetRegistry)
        val definition = createTestDefinition(toolsets = emptyList())

        val info = runtime.resolveForTest(definition)

        assertNull(info.toolsetRegistry)
    }

    @Test
    fun `resolve with specific toolsets filters correctly`() = runTest {
        val toolsetRegistry = io.github.yeyi.agent.toolset.ToolsetRegistry().apply {
            register(Toolset("weather", "Weather"))
            register(Toolset("search", "Search"))
            register(Toolset("calculator", "Calculator"))
        }
        val runtime = AgentRuntime(toolsetRegistry = toolsetRegistry)
        val definition = createTestDefinition(toolsets = listOf("weather", "search"))

        val info = runtime.resolveForTest(definition)

        assertEquals(2, info.toolsetRegistry!!.all().size)
        assertTrue(info.toolsetRegistry.all().any { it.name == "weather" })
        assertTrue(info.toolsetRegistry.all().any { it.name == "search" })
        assertTrue(info.toolsetRegistry.all().none { it.name == "calculator" })
    }

    @Test
    fun `resolve with null skillbundles follows all bundles`() = runTest {
        val skillRegistry = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skill1"))
            register(createSkill("skill2"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", skillRegistry))
        })
        val definition = createTestDefinition(skillbundles = null)

        val info = runtime.resolveForTest(definition)

        assertEquals(2, info.skillRegistry!!.all().size)
    }

    @Test
    fun `resolve with empty skillbundles returns null`() = runTest {
        val skillRegistry = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skill1"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", skillRegistry))
        })
        val definition = createTestDefinition(skillbundles = emptyList())

        val info = runtime.resolveForTest(definition)

        assertNull(info.skillRegistry)
    }

    @Test
    fun `resolve with a non-empty skillbundle list but no global registry returns null`() = runTest {
        // skill 通道必须先有全局表：Ref 关联共享域、Defined 关联 owner 私有域（skills 由加载器
        // 预加载进 registry），均不自包含，故无全局表即返回 null，即使名单含 Defined 也不内联
        // —— 与 MCP「非空名单恒建私有表」不同（Mcp.Defined 自包含）。
        val runtime = AgentRuntime()
        val definition = createTestDefinition(
            skillbundles = listOf(
                AgentDefinition.SkillBundle.Ref("cockpit"),
                AgentDefinition.SkillBundle.Defined("manual", "/path/to/bundles")
            )
        )

        assertNull(runtime.resolveForTest(definition).skillRegistry)
    }

    @Test
    fun `resolve with null skillbundles isolates the agent scope registry`() = runTest {
        val skillRegistry = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skill1"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", skillRegistry))
        })

        val info = runtime.resolveForTest(createTestDefinition(skillbundles = null))

        assertNotSame(skillRegistry, info.skillRegistry)
        skillRegistry.register(createSkill("skill2"))
        assertEquals(setOf("skill1"), info.skillRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve with null skillbundles merges bundles in registration order`() = runTest {
        val loose = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillA"))
        }
        val dedicated = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillB"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", loose))
            register(SkillBundle("cockpit", dedicated))
        })

        val scope = runtime.resolveForTest(createTestDefinition(skillbundles = null))

        assertEquals(setOf("skillA", "skillB"), scope.skillRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve with null skillbundles lets earlier bundle win on name collision`() = runTest {
        val loose = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val dedicated = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", loose))
            register(SkillBundle("cockpit", dedicated))
        })

        val scope = runtime.resolveForTest(createTestDefinition(skillbundles = null))

        val skill = scope.skillRegistry!!.all().single()
        assertEquals("skillX", skill.name)
        assertSame(loose.all().single(), skill)
    }

    @Test
    fun `resolve with ref skillbundles picks only named bundles`() = runTest {
        val loose = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillA"))
        }
        val dedicated = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillB"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", loose))
            register(SkillBundle("cockpit", dedicated))
        })

        val scope = runtime.resolveForTest(
            createTestDefinition(skillbundles = listOf(AgentDefinition.SkillBundle.Ref("cockpit")))
        )

        assertEquals(setOf("skillB"), scope.skillRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update replacing a bundle in the full table re-projects scope skills`() = runTest {
        val loose = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillA"))
        }
        val dedicated = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillB1"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", loose))
            register(SkillBundle("cockpit", dedicated))
        })
        val scope = runtime.resolveForTest(
            createTestDefinition(
                skillbundles = listOf(
                    AgentDefinition.SkillBundle.Ref(""),
                    AgentDefinition.SkillBundle.Ref("cockpit")
                )
            )
        )
        assertEquals(setOf("skillA", "skillB1"), scope.skillRegistry!!.all().map { it.name }.toSet())

        // 整表替换：新表含散装分组 + 新 cockpit 分组（skillB2），散装分组不动
        runtime.update(
            skillBundles = SkillBundleRegistry().apply {
                register(SkillBundle("", loose))
                register(SkillBundle("cockpit", io.github.yeyi.agent.skill.SkillRegistry().apply {
                    register(createSkill("skillB2"))
                }))
            }
        )

        assertEquals(setOf("skillA", "skillB2"), scope.skillRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update removing a skill from earlier bundle lets later bundle fill in`() = runTest {
        val earlier = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val later = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("a", earlier))
            register(SkillBundle("b", later))
        })
        val scope = runtime.resolveForTest(createTestDefinition(skillbundles = null))

        // 靠前优先：初始命中 a 的 skillX
        assertSame(earlier.all().single(), scope.skillRegistry!!.all().single())

        // 更新靠前 bundle 移除 skillX → 靠后 b 补位（整表替换：a 换空表，b 保留）
        runtime.update(
            skillBundles = SkillBundleRegistry().apply {
                register(SkillBundle("a", io.github.yeyi.agent.skill.SkillRegistry()))
                register(SkillBundle("b", later))
            }
        )

        assertSame(later.all().single(), scope.skillRegistry!!.all().single())
    }

    @Test
    fun `update removing a bundle lets later bundle fill in same-named skill`() = runTest {
        val earlier = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val later = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("a", earlier))
            register(SkillBundle("b", later))
        })
        val scope = runtime.resolveForTest(createTestDefinition(skillbundles = null))

        // 靠前优先：初始命中 a 的 skillX
        assertSame(earlier.all().single(), scope.skillRegistry!!.all().single())

        // 删除靠前 bundle a（目录消失）→ 靠后 b 补位（整表替换：不再含 a）
        runtime.update(
            skillBundles = SkillBundleRegistry().apply {
                register(SkillBundle("b", later))
            }
        )

        assertSame(later.all().single(), scope.skillRegistry!!.all().single())
    }

    @Test
    fun `unregistering on a copy then passing it back removes the bundle`() = runTest {
        val aSkills = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val bSkills = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillY"))
        }

        // 构造时 copy 持有：runtime 内部表与传入实例隔离
        val held = SkillBundleRegistry().apply {
            register(SkillBundle("a", aSkills))
            register(SkillBundle("b", bSkills))
        }
        val runtime = AgentRuntime(skillBundleRegistry = held)
        val scope = runtime.resolveForTest(createTestDefinition(skillbundles = null))
        assertEquals(setOf("skillX", "skillY"), scope.skillRegistry!!.all().map { it.name }.toSet())

        // 调用侧 copy 出独立容器、就地 unregister a 后整表传回，scope 同步摘除 a 的 skill
        val updated = held.copy()
        assertTrue(updated.unregister(name = "a"))
        runtime.update(skillBundles = updated)

        assertEquals(setOf("skillY"), scope.skillRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `copy isolates bundle skill members from the source registry`() = runTest {
        val original = SkillBundleRegistry().apply {
            register(
                SkillBundle(
                    "a",
                    io.github.yeyi.agent.skill.SkillRegistry().apply { register(createSkill("skillX")) }
                )
            )
        }
        val copy = original.copy()

        // 往 copy 后的 bundle.skills 原地增删 skill 成员，不应污染原表
        copy.getOrNull(name = "a")!!.skills.register(createSkill("skillY"))

        assertEquals(setOf("skillX"), original.getOrNull(name = "a")!!.skills.all().map { it.name }.toSet())
        assertEquals(setOf("skillX", "skillY"), copy.getOrNull(name = "a")!!.skills.all().map { it.name }.toSet())
    }

    @Test
    fun `update deleting a projected skill keeps a same-named scope-owned skill`() = runTest {
        val bundle = io.github.yeyi.agent.skill.SkillRegistry().apply {
            register(createSkill("skillX"))
        }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("a", bundle))
        })
        val scope = runtime.resolveForTest(createTestDefinition(skillbundles = null))

        // 调用方用自有实例覆盖投影：先摘投影、再注册自有同名（register 同名 fail-fast）
        val projected = bundle.all().single()
        assertSame(projected, scope.skillRegistry!!.getOrNull("skillX"))
        scope.skillRegistry!!.unregister("skillX")
        val owned = createSkill("skillX")
        scope.skillRegistry!!.register(owned)

        // 更新删掉投影的 skillX（bundle 换空表）→ 删除侧不应误删 scope 自有的同名 skill
        runtime.update(
            skillBundles = SkillBundleRegistry().apply {
                register(SkillBundle("a", io.github.yeyi.agent.skill.SkillRegistry()))
            }
        )

        assertSame(owned, scope.skillRegistry!!.getOrNull("skillX"))
    }

    @Test
    fun `first skill bundle update lazy-enables a null registry for later scopes`() = runTest {
        // 初始未提供 skill 表（null）：resolve 的 scope 无 skill 通道
        val runtime = AgentRuntime()
        val before = runtime.resolveForTest(createTestDefinition(skillbundles = null))
        assertNull(before.skillRegistry)

        // 首个 skill 表到来：lazy enable 建表，只影响后续 resolve
        runtime.update(
            skillBundles = SkillBundleRegistry().apply {
                register(SkillBundle("", io.github.yeyi.agent.skill.SkillRegistry().apply {
                    register(createSkill("skill1"))
                }))
            }
        )

        // 已解析 scope 不补建
        assertNull(before.skillRegistry)

        // 之后 resolve 的新 scope 获得 skill 通道
        val after = runtime.resolveForTest(createTestDefinition(skillbundles = null))
        assertEquals(setOf("skill1"), after.skillRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `Defined skillbundles are isolated per owner and never leak into shared projection`() = runTest {
        val onlyA = io.github.yeyi.agent.skill.SkillRegistry().apply { register(createSkill("onlyA")) }
        val onlyB = io.github.yeyi.agent.skill.SkillRegistry().apply { register(createSkill("onlyB")) }
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("inline", onlyA, owner = "agentA"))
            register(SkillBundle("inline", onlyB, owner = "agentB"))
        })

        val scopeA = runtime.resolveForTest(
            createTestDefinition(
                name = "agentA",
                skillbundles = listOf(AgentDefinition.SkillBundle.Defined("inline", "/path/a"))
            )
        )
        val scopeB = runtime.resolveForTest(
            createTestDefinition(
                name = "agentB",
                skillbundles = listOf(AgentDefinition.SkillBundle.Defined("inline", "/path/b"))
            )
        )

        // 同名内联 bundle 各自独享，互不覆盖
        assertEquals(setOf("onlyA"), scopeA.skillRegistry!!.all().map { it.name }.toSet())
        assertEquals(setOf("onlyB"), scopeB.skillRegistry!!.all().map { it.name }.toSet())

        // 内联不进共享域：null 全量的其他 agent 看不到任何内联 skill
        val scopeC = runtime.resolveForTest(createTestDefinition(name = "other", skillbundles = null))
        assertTrue(scopeC.skillRegistry!!.all().isEmpty())
    }

    @Test
    fun `registering duplicate skill bundle under same owner fails fast`() {
        val registry = SkillBundleRegistry()
        registry.register(SkillBundle("inline", io.github.yeyi.agent.skill.SkillRegistry(), owner = "agentA"))

        // 同一 owner 下同名内联分组是配置冲突：fail-fast 而非静默覆盖，前面的分组不丢失
        assertFailsWith<IllegalArgumentException> {
            registry.register(SkillBundle("inline", io.github.yeyi.agent.skill.SkillRegistry(), owner = "agentA"))
        }
    }

    @Test
    fun `resolve with null subagents returns all`() = runTest {
        val subagentRegistry = io.github.yeyi.agent.subagent.SubagentRegistry().apply {
            register(createSubagent("subagent1"))
            register(createSubagent("subagent2"))
        }
        val runtime = AgentRuntime(subagentRegistry = subagentRegistry)
        val definition = createTestDefinition(subagents = null)

        val info = runtime.resolveForTest(definition)

        assertEquals(2, info.subagentRegistry!!.all().size)
    }

    @Test
    fun `resolve with emptyList subagents returns null`() = runTest {
        val subagentRegistry = io.github.yeyi.agent.subagent.SubagentRegistry().apply {
            register(createSubagent("subagent1"))
        }
        val runtime = AgentRuntime(subagentRegistry = subagentRegistry)
        val definition = createTestDefinition(subagents = emptyList())

        val info = runtime.resolveForTest(definition)

        assertNull(info.subagentRegistry)
    }

    @Test
    fun `resolve with null subagents copies runtime registry for the agent scope`() = runTest {
        val subagentRegistry = io.github.yeyi.agent.subagent.SubagentRegistry().apply {
            register(createSubagent("subagent1"))
        }
        val runtime = AgentRuntime(subagentRegistry = subagentRegistry)

        val info = runtime.resolveForTest(createTestDefinition(subagents = null))

        assertNotSame(subagentRegistry, info.subagentRegistry)
        subagentRegistry.register(createSubagent("subagent2"))
        assertEquals(setOf("subagent1"), info.subagentRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve with null mcps returns null`() = runTest {
        val runtime = AgentRuntime()
        val definition = createTestDefinition(mcps = null)

        val info = runtime.resolveForTest(definition)

        // runtime 未提供全局注册表 = 全局无此能力，全量跟随也解析为空
        assertNull(info.mcpRegistry)
    }

    @Test
    fun `resolve with emptyList mcps returns null`() = runTest {
        val runtime = AgentRuntime()
        val definition = createTestDefinition(mcps = emptyList())

        val info = runtime.resolveForTest(definition)

        // 空名单 = 显式禁用
        assertNull(info.mcpRegistry)
    }

    @Test
    fun `resolve with Http transport creates Mcp`() = runTest {
        val runtime = AgentRuntime()
        val definition = createTestDefinition(
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "httpMcp",
                    description = "HTTP MCP",
                    transport = AgentDefinition.Mcp.Transport.Http(
                        url = "https://mcp.example.com",
                        headers = mapOf("Authorization" to "Bearer token")
                    )
                )
            )
        )

        val info = runtime.resolveForTest(definition)

        assertTrue(info.mcpRegistry != null)
    }

    @Test
    fun `resolve with Stdio transport creates Mcp`() = runTest {
        val runtime = AgentRuntime()
        val definition = createTestDefinition(
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "stdioMcp",
                    description = "Stdio MCP",
                    transport = AgentDefinition.Mcp.Transport.Stdio(
                        command = "npx",
                        args = listOf("-y", "@modelcontextprotocol/server-filesystem")
                    )
                )
            )
        )

        val info = runtime.resolveForTest(definition)

        assertTrue(info.mcpRegistry != null)
    }

    @Test
    fun `resolve with null mcps follows all global mcps`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(createMcp("weather"))
            register(createMcp("calc"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(mcps = null))

        // 全量跟随：全局所有实例按引用关联进 scope 私有表
        val resolvedMcps = scope.mcpRegistry!!
        assertEquals(setOf("weather", "calc"), resolvedMcps.all().map { it.name }.toSet())

        // 快照语义：runtime 后续新增不自动进已解析 scope，需重新 resolve
        mcpRegistry.register(createMcp("news"))
        assertEquals(setOf("weather", "calc"), resolvedMcps.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve with mcp name refs selects only listed global mcps`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(createMcp("weather"))
            register(createMcp("search"))
            register(createMcp("calc"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val definition = createTestDefinition(
            mcps = listOf(
                AgentDefinition.Mcp.Ref("weather"),
                AgentDefinition.Mcp.Ref("search")
            )
        )

        val scope = runtime.resolveForTest(definition)

        // 名单引用：只选取名单内名字，实例按引用共享
        assertEquals(setOf("weather", "search"), scope.mcpRegistry!!.all().map { it.name }.toSet())
        assertNull(scope.mcpRegistry.getOrNull("calc"))
        assertNotNull(scope.mcpRegistry.getOrNull("weather"))
    }

    @Test
    fun `resolve keeps empty mcp registry when listed name is missing`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0"))
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        // 名单先声明、全局后注册：解析时未命中，表保留但为空
        val definition = createTestDefinition(mcps = listOf(AgentDefinition.Mcp.Ref("later")))
        val scope = runtime.resolveForTest(definition)

        val resolvedMcps = scope.mcpRegistry!!
        assertTrue(resolvedMcps.all().isEmpty())

        // 未调用 update 前不自动跟随：后续注册不进已解析 scope
        mcpRegistry.register(createMcp("later"))
        assertTrue(resolvedMcps.all().isEmpty())
    }

    @Test
    fun `update fills a missing listed mcp ref`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0"))
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        // 名单先声明、全局后重载：解析时未命中，update 补入
        val scope = runtime.resolveForTest(
            createTestDefinition(mcps = listOf(AgentDefinition.Mcp.Ref("later")))
        )
        assertTrue(scope.mcpRegistry!!.all().isEmpty())

        runtime.update(mcps = mcpRegistry.copy().apply { register(createMcp("later")) })

        assertEquals(setOf("later"), scope.mcpRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update fills new global mcps into a full mcp scope`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(createMcp("weather"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(mcps = null))

        assertEquals(setOf("weather"), scope.mcpRegistry!!.all().map { it.name }.toSet())

        runtime.update(
            mcps = McpRegistry(ClientInfo("runtime", "1.0")).apply {
                register(createMcp("weather"))
                register(createMcp("news"))
            }
        )

        assertEquals(setOf("weather", "news"), scope.mcpRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update ignores global mcps outside the mcp list`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(createMcp("weather"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val scope = runtime.resolveForTest(
            createTestDefinition(mcps = listOf(AgentDefinition.Mcp.Ref("weather")))
        )

        runtime.update(
            mcps = McpRegistry(ClientInfo("runtime", "1.0")).apply {
                register(createMcp("weather"))
                register(createMcp("other"))
            }
        )

        assertEquals(setOf("weather"), scope.mcpRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve with mixed defined and ref mcps merges into one registry`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(createMcp("shared"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val definition = createTestDefinition(
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "own",
                    description = "Own MCP",
                    transport = AgentDefinition.Mcp.Transport.Stdio(command = "echo")
                ),
                AgentDefinition.Mcp.Ref("shared")
            )
        )

        val scope = runtime.resolveForTest(definition)

        // 内联与引用都进 scope 私有表
        assertEquals(setOf("own", "shared"), scope.mcpRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `spawnedAgent shutdown keeps runtime global mcps registered`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(createMcp("weather"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val definition = createTestDefinition(mcps = listOf(AgentDefinition.Mcp.Ref("weather")))
        val scope = runtime.resolveForTest(definition)

        scope.spawn().shutdown()

        // 全局注册表生命周期归 runtime：shutdown 不注销、不关闭其条目
        assertEquals(setOf("weather"), mcpRegistry.all().map { it.name }.toSet())
        assertEquals(setOf("weather"), scope.mcpRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve fails fast when defined and ref mcp names clash`() = runTest {
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(createMcp("dup"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val definition = createTestDefinition(
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "dup",
                    description = "Inline MCP",
                    transport = AgentDefinition.Mcp.Transport.Stdio(command = "echo")
                ),
                AgentDefinition.Mcp.Ref("dup")
            )
        )

        // 内联与引用重名：解析时注册进同一私有表，按名去重 fail-fast
        assertFailsWith<IllegalArgumentException> {
            definition.spawn(runtime, "agent_dup", InMemoryMemory(), null)
        }
    }

    @Test
    fun `toolsets with mcps both resolve and spawn merges without conflict`() = runTest {
        val toolsetRegistry = io.github.yeyi.agent.toolset.ToolsetRegistry().apply {
            register(Toolset("ts1", "Toolset 1"))
        }
        val runtime = AgentRuntime(toolsetRegistry = toolsetRegistry)
        val definition = createTestDefinition(
            toolsets = listOf("ts1"),
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "stdioMcp",
                    description = "Stdio MCP",
                    transport = AgentDefinition.Mcp.Transport.Stdio(command = "echo")
                )
            )
        )

        val info = runtime.resolveForTest(definition)

        // mcps 与 toolsets 同时非空：两者都解析，spawn 经共享插件自动合并，不再互斥
        assertNotNull(info.toolsetRegistry)
        assertNotNull(info.mcpRegistry)

        val agent = definition.spawn(runtime, "agent_test", InMemoryMemory(), null)
        assertNotNull(agent)
    }

    @Test
    fun `hook removal reaches a resolved scope`() = runTest {
        val runtime = AgentRuntime(hookPipeline = HookPipeline(listOf(TaggedHook("only"))))
        val scope = runtime.resolveWithoutAdd(createTestDefinition())

        runtime.update(hooks = HookPipeline())

        assertTrue(scope.hookPipeline!!.getHooks().isEmpty())
    }

    @Test
    fun `hook update with the same table does not disturb scope hooks`() = runTest {
        val table = HookPipeline(listOf(TaggedHook("stable")))
        val runtime = AgentRuntime(hookPipeline = table)
        val scope = runtime.resolveWithoutAdd(createTestDefinition())

        runtime.update(hooks = table)

        assertEquals(listOf("stable"), scope.hookPipeline!!.getHooks().map { it.name })
    }

    @Test
    fun `spawn wires scope hook and modalityAdapter`() = runTest {
        val runtime = AgentRuntime(
            hookPipeline = HookPipeline(listOf(TaggedHook("spawnHook"))),
            modalityAdapter = createPassthroughModalityAdapter()
        )
        val definition = createTestDefinition()

        val agent = definition.spawn(runtime, "agent_test", InMemoryMemory(), null)

        assertNotNull(agent)
    }

    @Test
    fun `hook registrations stay private to the scope`() = runTest {
        val runtime = AgentRuntime(hookPipeline = HookPipeline())
        val first = runtime.resolveWithoutAdd(createTestDefinition())
        val second = runtime.resolveWithoutAdd(createTestDefinition())
        val pluginHook = TaggedHook("plugin")

        first.hookPipeline!!.register(pluginHook)

        assertEquals(listOf("plugin"), first.hookPipeline!!.getHooks().map { it.name })
        assertTrue(second.hookPipeline!!.getHooks().isEmpty())
        assertTrue(runtime.hookPipeline.getHooks().isEmpty())
    }

    @Test
    fun `hook table hot swap reaches a resolved scope`() = runTest {
        val runtime = AgentRuntime(hookPipeline = HookPipeline(listOf(TaggedHook("old"))))
        val scope = runtime.resolveWithoutAdd(createTestDefinition())

        assertEquals(listOf("old"), scope.hookPipeline!!.getHooks().map { it.name })

        runtime.update(hooks = HookPipeline(listOf(TaggedHook("new"))))

        assertEquals(listOf("new"), scope.hookPipeline!!.getHooks().map { it.name })
    }

    @Test
    fun `hook table can be supplied after resolve when runtime started without one`() = runTest {
        val runtime = AgentRuntime()
        val scope = runtime.resolveWithoutAdd(createTestDefinition())

        assertTrue(scope.hookPipeline!!.getHooks().isEmpty())

        runtime.update(hooks = HookPipeline(listOf(TaggedHook("late"))))

        assertEquals(listOf("late"), scope.hookPipeline!!.getHooks().map { it.name })
    }

    @Test
    fun `hook sync skips a clashing private hook and keeps it`() = runTest {
        val runtime = AgentRuntime()
        val scope = runtime.resolveWithoutAdd(createTestDefinition())
        val privateHook = TaggedHook("shared")
        scope.hookPipeline!!.register(privateHook)

        runtime.update(
            hooks = HookPipeline(listOf(TaggedHook("shared"), TaggedHook("global")))
        )

        val hooks = scope.hookPipeline!!.getHooks()
        assertSame(privateHook, hooks.single { it.name == "shared" })
        assertEquals(listOf("global", "shared"), hooks.map { it.name }.sorted())
    }

    @Test
    fun `shared memory config is projected onto the scope by reference`() = runTest {
        val config = SharedMemoryConfig(Files.createTempDirectory("shared-memory-scope"))
        val runtime = AgentRuntime(sharedMemory = config)

        val scope = runtime.resolveForTest(createTestDefinition(tools = null))

        // 记忆按目录在插件内部共享，配置不需要复制
        assertSame(config, scope.sharedMemory)
    }

    @Test
    fun `scope has no shared memory when runtime is not configured`() = runTest {
        val scope = AgentRuntime().resolveForTest(createTestDefinition(tools = null))

        assertNull(scope.sharedMemory)
    }

    @Test
    fun `spawn installs shared memory tools when runtime is configured`() = runTest {
        val runtime = AgentRuntime(
            sharedMemory = SharedMemoryConfig(Files.createTempDirectory("shared-memory-spawn"))
        )
        val scope = runtime.resolveForTest(createTestDefinition(tools = null))

        val spawned = scope.spawn()
        val names = scope.toolRegistry!!.all().map { it.name }.toSet()
        spawned.shutdown()

        assertTrue("load_shared_memory" in names, "installed tools: $names")
        assertTrue("save_shared_memory" in names, "installed tools: $names")
    }

    @Test
    fun `spawn installs no shared memory tools when runtime is not configured`() = runTest {
        val scope = AgentRuntime().resolveForTest(createTestDefinition(tools = null))

        val spawned = scope.spawn()
        val names = scope.toolRegistry!!.all().map { it.name }.toSet()
        spawned.shutdown()

        assertFalse("load_shared_memory" in names, "installed tools: $names")
        assertFalse("save_shared_memory" in names, "installed tools: $names")
    }

    @Test
    fun `spawnedAgent is shutdownable and shutdown is terminal and idempotent`() = runTest {
        val spawned: Shutdownable = createTestDefinition().spawn(AgentRuntime(), "agent_test", InMemoryMemory(), null)

        spawned.shutdown()
        spawned.shutdown() // 幂等，第二次无副作用

        // shutdown 后 run 抛 IllegalStateException（终态语义，与 BossAgent 一致）
        assertFailsWith<IllegalStateException> { (spawned as Agent).run(AgentQuery.text("ping")) }
    }

    @Test
    fun `spawnedAgent shutdown releases mcp registry`() = runTest {
        val definition = createTestDefinition(
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "stdioMcp",
                    description = "Stdio MCP",
                    transport = AgentDefinition.Mcp.Transport.Stdio(command = "echo")
                )
            )
        )
        val spawned = definition.spawn(AgentRuntime(), "agent_test", InMemoryMemory(), null)

        spawned.shutdown()
        spawned.shutdown() // 幂等
    }

    @Test
    fun `spawnedAgent shutdown terminates in-flight run flow`() = runTest {
        // agent 执行体跑在自己的私有 scope（Dispatchers.Default）上，与测试协程不同调度器；
        // started 是真实挂起点，跨调度器同步成立，不依赖 runTest 的虚拟时间。
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val spawned = SpawnedAgent(
            agent {
                llmProvider(GatedLlm(started, gate))
                memory(InMemoryMemory())
            }
        )

        // 收集进外部列表：断言留在测试协程上，避免 launch 内的断言失败被吞掉。
        val events = mutableListOf<AgentEvent>()
        val collector = launch { spawned.run(AgentQuery.text("ping")).toList(events) }
        started.await() // 确认 delegate 已挂起在 LLM 调用
        spawned.shutdown()
        collector.join()

        assertTrue(events.last() is AgentEvent.Canceled, "shutdown must end the round with Canceled: $events")
        assertTrue(
            generateSequence<Throwable>((events.last() as AgentEvent.Canceled).cause) { it.cause }
                .any { it is Agent.Shutdownable.ShutdownError },
            "shutdown 诊断应沿 cause.cause 链携带 ShutdownError: ${events.last()}"
        )
    }

    @Test
    fun `spawnedAgent cancel interrupts in-flight run and stays usable`() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val spawned = SpawnedAgent(
            agent {
                llmProvider(GatedLlm(started, gate))
                memory(InMemoryMemory())
            }
        )

        val events = mutableListOf<AgentEvent>()
        var completed = false
        val collector = launch {
            spawned.run(AgentQuery.text("ping")).toList(events)
            completed = true
        }
        started.await() // 确认 delegate 已挂起在 LLM 调用
        spawned.cancel("test cancel")
        collector.join()

        // 回合以 Canceled 收尾，但收集方协程不被取消：toList 正常返回（cancel 只杀执行体）。
        // 注：job.isCancelled 检查的是收集方协程，它经 toList 的 finally 取消订阅后
        // 本就会被置为 cancelled，故此处的"未被取消"以 toList 正常完成为准。
        assertFalse(collector.isCancelled, "collector coroutine must complete normally")
        assertTrue(completed, "collector must return normally after Canceled terminal")
        assertTrue(events.last() is AgentEvent.Canceled, "cancel must end the round with Canceled: $events")
        assertEquals("test cancel", (events.last() as AgentEvent.Canceled).cause.message)

        // cancel 是可恢复的中断 —— spawn 产物本身仍然可用，直到 shutdown。
        spawned.shutdown()
        assertFailsWith<IllegalStateException> { spawned.run(AgentQuery.text("ping")) }
    }

    @Test
    fun `spawnedAgent run forwards delegate events to collector`() = runTest {
        // 正常收集路径：delegate emit 的事件必须原样转发给收集方。
        // 此前实现从 launch 子协程 emit 违反 flow 不变式（"Emission from another coroutine"），
        // 本测试守护该路径不再回归。
        val delegate = agent {
            llmProvider(StubLlm)
            memory(InMemoryMemory())
        }
        val spawned = SpawnedAgent(delegate)

        val events = spawned.run(AgentQuery.text("ping")).toList()

        assertEquals(2, events.size)
        assertTrue(events[0] is AgentEvent.Initial)
        assertTrue(events[1] is AgentEvent.Final)
    }

    @Test
    fun `spawnedAgent run collected after shutdown replays canceled terminal`() = runTest {
        // run() 启动即执行：collect 是事后订阅，只能回放历史。回合在 shutdown 时仍在途，
        // 回放序列以 Canceled 收尾；LLM 只被调用一次（订阅不触发第二次执行）。
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val llm = GatedLlm(started, gate)
        val spawned = SpawnedAgent(
            agent {
                llmProvider(llm)
                memory(InMemoryMemory())
            }
        )

        val flow = spawned.run(AgentQuery.text("ping"))
        started.await()
        spawned.shutdown()

        val events = flow.toList()
        assertTrue(events.last() is AgentEvent.Canceled, "late collect must end with Canceled: $events")
        assertTrue(
            generateSequence<Throwable>((events.last() as AgentEvent.Canceled).cause) { it.cause }
                .any { it is Agent.Shutdownable.ShutdownError },
            "shutdown 诊断应沿 cause.cause 链携带 ShutdownError: ${events.last()}"
        )
        assertEquals(1, llm.calls, "round must execute exactly once")
    }

    @Test
    fun `spawnedAgent runStream terminates in-flight stream flow`() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val spawned = SpawnedAgent(
            agent {
                llmProvider(GatedLlm(started, gate))
                memory(InMemoryMemory())
            }
        )

        val events = mutableListOf<AgentEvent>()
        val collector = launch { spawned.runStream(AgentQuery.text("ping")).toList(events) }
        started.await() // 确认 delegate 已挂起在流式 LLM 调用
        spawned.shutdown()
        collector.join()

        assertTrue(events.last() is AgentEvent.Canceled, "shutdown must end the stream round with Canceled: $events")
        assertTrue(
            generateSequence<Throwable>((events.last() as AgentEvent.Canceled).cause) { it.cause }
                .any { it is Agent.Shutdownable.ShutdownError },
            "shutdown 诊断应沿 cause.cause 链携带 ShutdownError: ${events.last()}"
        )
    }

    @Test
    fun `spawnedAgent runStream collected after shutdown replays canceled terminal`() = runTest {
        // runStream() 启动即执行，collect 是事后订阅：回合在 shutdown 时仍在途，
        // 回放序列以 Canceled 收尾；流式 LLM 只被调用一次。
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val llm = GatedLlm(started, gate)
        val spawned = SpawnedAgent(
            agent {
                llmProvider(llm)
                memory(InMemoryMemory())
            }
        )

        val flow = spawned.runStream(AgentQuery.text("ping"))
        started.await()
        spawned.shutdown()

        val events = flow.toList()
        assertTrue(events.last() is AgentEvent.Canceled, "late collect must end with Canceled: $events")
        assertTrue(
            generateSequence<Throwable>((events.last() as AgentEvent.Canceled).cause) { it.cause }
                .any { it is Agent.Shutdownable.ShutdownError },
            "shutdown 诊断应沿 cause.cause 链携带 ShutdownError: ${events.last()}"
        )
        assertEquals(1, llm.calls, "round must execute exactly once")
    }

    @Test
    fun `spawnedAgent runStream throws and steer follows delegate after shutdown`() = runTest {
        // 已关闭的 Agent 调用 runStream 抛 ISE（经 delegate 的 runTurn 守卫）;
        // steer 跟随 delegate 原生语义返回 false（无活跃回合可注入）。
        val delegate = agent {
            llmProvider(StubLlm)
            memory(InMemoryMemory())
        }
        val spawned = SpawnedAgent(delegate)
        spawned.shutdown()

        assertFailsWith<IllegalStateException> { spawned.runStream(AgentQuery.text("ping")) }
        assertFalse(spawned.steer(AgentQuery.text("ping")))
    }

    @Test
    fun `spawnedAgent run without collect still occupies delegate slot`() = runTest {
        // 与 ReActAgent "run 即占槽" 语义对齐：run() 返回后即使未收集，
        // delegate 槽位已被占用——steer() 返回 true 而非误判空闲，
        // 否则调用方按 KDoc 模式（steer()==false 触发 fallback run）会并发双 run。
        // GatedLlm 把回合钉在在途状态，避免回合先于 steer 自然终局导致 flaky。
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val spawned = SpawnedAgent(
            agent {
                llmProvider(GatedLlm(started, gate))
                memory(InMemoryMemory())
            }
        )

        spawned.run(AgentQuery.text("ping")) // 不 collect
        started.await()
        assertTrue(spawned.steer(AgentQuery.text("ping")))
        gate.complete(Unit)
    }

    @Test
    fun `update merges new runtime entries into a full scope`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("tool1"))
        }
        val toolsetRegistry = io.github.yeyi.agent.toolset.ToolsetRegistry().apply {
            register(Toolset("ts1", "Toolset 1"))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry, toolsetRegistry = toolsetRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = null, toolsets = null))

        // scope 私有条目应保留
        scope.toolRegistry!!.register(createTool("local"))

        runtime.update(
            tools = toolRegistry.copy().apply { register(createTool("tool2")) },
            toolsets = toolsetRegistry.copy().apply { register(Toolset("ts2", "Toolset 2")) }
        )

        assertEquals(
            setOf("tool1", "local", "tool2"),
            scope.toolRegistry!!.all().map { it.name }.toSet()
        )
        assertEquals(setOf("ts1", "ts2"), scope.toolsetRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve alone receives update without being registered`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        // 仅 resolve 未 spawn：弱引用跟踪（不强持有、可被回收），但已在同步目标里——
        // update 直接落到它，resolve 与 spawn 之间没有盲区
        val scope = runtime.resolve(createTestDefinition(tools = null), "agent_test", InMemoryMemory(), null)

        runtime.update(tools = toolRegistry.copy().apply { register(createTool("other")) })

        assertEquals(setOf("weather", "other"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `spawn registers for update and shutdown detaches`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        val scope = runtime.resolve(createTestDefinition(tools = null), "agent_test", InMemoryMemory(), null)
        // 组装时自动登记：产物存活期间接收同步
        val spawned = scope.spawn()

        runtime.update(tools = toolRegistry.copy().apply { register(createTool("other")) })
        assertEquals(setOf("weather", "other"), scope.toolRegistry!!.all().map { it.name }.toSet())

        // shutdown 自动脱离：此后不再接收同步
        spawned.shutdown()
        runtime.update(tools = toolRegistry.copy().apply { register(createTool("third")) })
        assertEquals(setOf("weather", "other"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update ignores entries outside the definition list`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
            register(createTool("news"))
            register(createTool("search"))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = listOf("weather", "news")))

        // 名单外的存量（search）与后续新增（other）都不补入
        runtime.update(tools = toolRegistry.copy().apply { register(createTool("other")) })

        assertEquals(setOf("weather", "news"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve keeps the registry and update fills a missing listed tool`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = listOf("weather", "later")))

        // 未命中只告警：名单已声明该能力，命中的条目照常装
        assertEquals(setOf("weather"), scope.toolRegistry!!.all().map { it.name }.toSet())

        runtime.update(tools = toolRegistry.copy().apply { register(createTool("later")) })

        assertEquals(setOf("weather", "later"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve keeps an empty toolset registry when a listed name is missing`() = runTest {
        val toolsetRegistry = io.github.yeyi.agent.toolset.ToolsetRegistry()
        val runtime = AgentRuntime(toolsetRegistry = toolsetRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(toolsets = listOf("k8s")))

        // 零命中：表存在但为空（不是 null）—— null 只表示未配置或显式禁用
        assertTrue(scope.toolsetRegistry!!.all().isEmpty())

        runtime.update(toolsets = toolsetRegistry.copy().apply { register(Toolset("k8s", "K8s")) })

        assertEquals(setOf("k8s"), scope.toolsetRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve keeps an empty skill registry when a listed bundle is missing`() = runTest {
        val runtime = AgentRuntime(skillBundleRegistry = SkillBundleRegistry())
        val scope = runtime.resolveForTest(
            createTestDefinition(skillbundles = listOf(AgentDefinition.SkillBundle.Ref("missing")))
        )

        // 零命中：表存在但为空（不是 null）—— null 只表示未配置或显式禁用
        assertTrue(scope.skillRegistry!!.all().isEmpty())

        runtime.update(
            skillBundles = SkillBundleRegistry().apply {
                register(SkillBundle("missing", io.github.yeyi.agent.skill.SkillRegistry().apply {
                    register(createSkill("k8sSkill"))
                }))
            }
        )

        assertEquals(setOf("k8sSkill"), scope.skillRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve keeps an empty subagent registry when a listed name is missing`() = runTest {
        val subagentRegistry = io.github.yeyi.agent.subagent.SubagentRegistry()
        val runtime = AgentRuntime(subagentRegistry = subagentRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(subagents = listOf("k8sSubagent")))

        assertTrue(scope.subagentRegistry!!.all().isEmpty())

        runtime.update(subagents = subagentRegistry.copy().apply { register(createSubagent("k8sSubagent")) })

        assertEquals(setOf("k8sSubagent"), scope.subagentRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve keeps an empty lazy registry when the list has no lazy tools`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
        }
        val lazyToolRegistry = LazyToolRegistry().apply {
            register(LazyTool(createTool("lazyWeather")))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry, lazyToolRegistry = lazyToolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = listOf("weather")))

        // 名单里没有 lazy 条目 ≠ 禁用 lazy：表保留但为空，通道由 spawn 侧 lazyTools 按内容决定
        assertTrue(scope.lazyToolRegistry!!.all().isEmpty())

        runtime.update(lazyTools = lazyToolRegistry.copy().apply { register(LazyTool(createTool("lazyLater"))) }) // 名单不含 lazyLater：表存在也不补

        assertTrue(scope.lazyToolRegistry!!.all().isEmpty())
    }

    @Test
    fun `update fills a missing listed lazy tool`() = runTest {
        val lazyToolRegistry = LazyToolRegistry()
        val runtime = AgentRuntime(lazyToolRegistry = lazyToolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = listOf("lazyLater")))

        assertTrue(scope.lazyToolRegistry!!.all().isEmpty())

        runtime.update(lazyTools = lazyToolRegistry.copy().apply { register(LazyTool(createTool("lazyLater"))) })

        assertEquals(setOf("lazyLater"), scope.lazyToolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `resolve does not project a lazy registry when runtime has none`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
        }
        // runtime 未提供 lazy 表 = 全局无 lazy 能力
        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = listOf("weather")))

        assertNull(scope.lazyToolRegistry)

        runtime.update()
        assertNull(scope.lazyToolRegistry)
    }

    @Test
    fun `resolve with only a lazy runtime keeps an empty tool registry`() = runTest {
        val lazyToolRegistry = LazyToolRegistry().apply {
            register(LazyTool(createTool("lazyWeather")))
        }
        // runtime 无普通工具表：普通通道投影为空表（对 agent 与 null 等价），lazy 不受影响
        val runtime = AgentRuntime(lazyToolRegistry = lazyToolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = listOf("lazyWeather")))

        assertTrue(scope.toolRegistry!!.all().isEmpty())
        assertEquals(setOf("lazyWeather"), scope.lazyToolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update injects the first tool table into a listed scope`() = runTest {
        // runtime 工具表为空：名单模式解析出空表，update 首次注入按「只增不删」补入
        val runtime = AgentRuntime()
        val scope = runtime.resolveForTest(createTestDefinition(tools = listOf("later")))
        assertTrue(scope.toolRegistry!!.all().isEmpty())

        val firstTable = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("later")) }
        runtime.update(tools = firstTable)

        assertEquals(setOf("later"), runtime.toolRegistry.all().map { it.name }.toSet())
        assertEquals(setOf("later"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update removes retired entries from a full scope`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("tool1"))
            register(createTool("tool2"))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = null))

        // 新表不再含 tool1：退役，从 scope 摘除；tool2 同实例沿用：保留
        runtime.update(tools = toolRegistry.copy().apply { unregister("tool1") })

        assertEquals(setOf("tool2"), scope.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `update replaces a same-name entry with the fresh instance`() = runTest {
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply {
            register(createTool("weather"))
        }
        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(tools = null))

        // 同名换新实例 = 删旧 + 增新：scope 持有的必须是新实例
        val fresh = createTool("weather")
        runtime.update(tools = io.github.yeyi.agent.tool.ToolRegistry().apply { register(fresh) })

        assertTrue(scope.toolRegistry!!.getOrNull("weather") === fresh)
    }

    @Test
    fun `update retires removed mcp instances by closing their clients`() = runBlocking {
        val transportA = RecordingTransport()
        val mcpA = createMcp("weather", transportA)
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply { register(mcpA) }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        val scope = runtime.resolveForTest(createTestDefinition(mcps = null)) // 全量跟随

        // 全量换新对象：旧 weather 实例退役，连接必须被回收（close 是异步的，轮询等待）
        runtime.update(mcps = McpRegistry(ClientInfo("runtime", "1.0")).apply { register(createMcp("weather")) })

        assertNotSame(mcpA, scope.mcpRegistry!!.getOrNull("weather"))
        withTimeout(5_000) { while (!transportA.closed) delay(10) }
    }

    @Test
    fun `update with reused mcp instance fails fast`() {
        runBlocking {
            val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
                register(createMcp("weather"))
            }
            val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
            runtime.resolveForTest(createTestDefinition(mcps = null))

            // 复用旧实例（新容器 + 引用共享）：违反 MCP 全新实例契约，fail-fast 而非静默悬挂
            assertFailsWith<IllegalArgumentException> {
                runtime.update(mcps = mcpRegistry.copy())
            }
        }
    }

    @Test
    fun `update mcp reuse failure leaves runtime and connections untouched`() = runBlocking {
        val transportA = RecordingTransport()
        val mcpA = createMcp("weather", transportA)
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply { register(mcpA) }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        runtime.resolveForTest(createTestDefinition(mcps = null))

        // require 在换表与退役之前触发：fail-fast 后 runtime 表未变、旧连接未被关闭
        assertFailsWith<IllegalArgumentException> {
            runtime.update(mcps = mcpRegistry.copy())
        }
        assertSame(mcpA, runtime.mcpRegistry?.getOrNull("weather"))
        delay(100) // 给「误关闭」留暴露窗口
        assertFalse(transportA.closed)
    }

    @Test
    fun `mcp reuse failure leaves earlier channels unapplied`() = runBlocking<Unit> {
        val mcpA = createMcp("a")
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply { register(mcpA) }
        val toolRegistry = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("t0")) }
        val runtime = AgentRuntime(toolRegistry = toolRegistry, mcpRegistry = mcpRegistry)
        runtime.resolveForTest(createTestDefinition(mcps = null))

        // tools + 复用旧 MCP 一次提交：MCP 校验提前到所有通道替换前 fail-fast，tools 表不应被替换
        assertFailsWith<IllegalArgumentException> {
            runtime.update(
                tools = io.github.yeyi.agent.tool.ToolRegistry().apply { register(createTool("t1")) },
                mcps = mcpRegistry.copy(),
            )
        }
        assertEquals(setOf("t0"), runtime.toolRegistry.all().map { it.name }.toSet())
        assertSame(mcpA, runtime.mcpRegistry?.getOrNull("a"))
    }

    @Test
    fun `update mcp with one fresh and one reused instance fails fast`() = runBlocking<Unit> {
        val mcpA = createMcp("a")
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply {
            register(mcpA)
            register(createMcp("b"))
        }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        runtime.resolveForTest(createTestDefinition(mcps = null))

        // 新表混入 1 新 + 1 复用：复用的 mcpA 也必须被 catch，而非只查整表复制
        assertFailsWith<IllegalArgumentException> {
            runtime.update(mcps = McpRegistry(ClientInfo("runtime", "1.0")).apply {
                register(mcpA)            // 复用旧实例 → 违规
                register(createMcp("b"))  // 全新实例
            })
        }
    }

    @Test
    fun `update retires removed mcp instances even with no scope attached`() = runBlocking {
        val transportA = RecordingTransport()
        val mcpA = createMcp("weather", transportA)
        val mcpRegistry = McpRegistry(ClientInfo("runtime", "1.0")).apply { register(mcpA) }
        val runtime = AgentRuntime(mcpRegistry = mcpRegistry)
        // 不 resolve：退役是 runtime 级动作，无 scope 也照常回收，不泄漏

        runtime.update(mcps = McpRegistry(ClientInfo("runtime", "1.0")))

        withTimeout(5_000) { while (!transportA.closed) delay(10) }
    }

    @Test
    fun `resolve with LlmProvider Ref associates shared global instance`() = runTest {
        val llmProviderRegistry = LlmProviderRegistry().apply { register(StubLlm) }
        val runtime = AgentRuntime(llmProviderRegistry = llmProviderRegistry)
        val definition = createTestDefinition().copy(provider = AgentDefinition.LlmProvider.Ref(StubLlm.name))

        val scope = runtime.resolveForTest(definition)

        // 引用形态：按引用关联全局同名实例，不重新构造——槽内即该实例，名字与回复可辨
        assertEquals(StubLlm.name, scope.llmProvider.name)
        assertEquals("done", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `resolve with LlmProvider Ref and model initializes scope override on shared base`() = runTest {
        val base = ModelEchoLlm("stub", model = "base-model")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(base) })
        val definition = createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref(base.name, "gpt-4.5-preview")
        )

        val scope = runtime.resolveForTest(definition)

        // 带模型覆盖：不派生新实例，槽内仍复用全局共享 base；覆盖作为 scope.model 初值，
        // 由转发层注入请求，原全局实例自身默认模型不变
        assertEquals(base.name, scope.llmProvider.name)
        assertEquals("gpt-4.5-preview", scope.model)
        assertEquals("gpt-4.5-preview", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
        assertEquals("base-model", base.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `resolve with explicit model overrides the definition Ref model`() = runTest {
        val base = ModelEchoLlm("stub", model = "base-model")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(base) })
        val definition = createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref(base.name, "gpt-4.5-preview")
        )

        val scope = runtime.resolveForTest(definition, model = "session-model")

        // 显式传入的 model 覆盖定义中的 Ref.model；定义本身与全局 base 默认模型保持原样
        assertEquals("session-model", scope.model)
        assertEquals("session-model", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
        assertEquals(AgentDefinition.LlmProvider.Ref(base.name, "gpt-4.5-preview"), scope.definition.provider)
        assertEquals("base-model", base.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `resolve with null model falls back to definition Ref model`() = runTest {
        val base = ModelEchoLlm("stub", model = "base-model")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(base) })
        val definition = createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref(base.name, "gpt-4.5-preview")
        )

        val scope = runtime.resolveForTest(definition, model = null)

        // 显式 null 与缺省同义：不指定覆盖，沿用定义 Ref.model
        assertEquals("gpt-4.5-preview", scope.model)
        assertEquals("gpt-4.5-preview", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `spawn forwards explicit model to resolve`() = runTest {
        val base = ModelEchoLlm("stub", model = "base-model")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(base) })
        val definition = createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref(base.name, "gpt-4.5-preview")
        )

        val agent = definition.spawn(runtime, "agent_test", InMemoryMemory(), model = "session-model")
        try {
            assertEquals("session-model", finalContent(agent.run(AgentQuery.text("hi"))))
        } finally {
            agent.shutdown()
        }
    }

    @Test
    fun `resolve with LlmProvider Ref model on a plain provider initializes override without special capability`() = runTest {
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(StubLlm) })
        val definition = createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref(StubLlm.name, "gpt-4")
        )

        // 覆盖经转发层注入 request.model，不再要求 provider 具备特殊能力，故 resolve 不抛异常
        val scope = runtime.resolveForTest(definition)
        assertEquals(StubLlm.name, scope.llmProvider.name)
        assertEquals("gpt-4", scope.model)
    }

    @Test
    fun `update llmProviders keeps scope model override when the base changes`() = runTest {
        val base = ModelEchoLlm("swap", model = "a")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(base) })
        val definition = createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Ref("swap", "b")
        )
        val scope = runtime.resolveForTest(definition)
        assertEquals("b", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)

        // 换表后 base 变为默认 "c" 的新实例，但 scope 的 model 覆盖 "b" 保留在转发层，
        // 仍注入新请求，不会被裸 base 的 "c" 覆盖
        runtime.update(
            llmProviders = LlmProviderRegistry().apply { register(ModelEchoLlm("swap", model = "c")) }
        )

        assertEquals("b", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `resolve with missing LlmProvider Ref fails fast`() = runTest {
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry())
        val definition = createTestDefinition().copy(provider = AgentDefinition.LlmProvider.Ref("missing"))

        // LLM 是运行必需组件：引用未命中即 fail-fast，与 MCP 的「留空待补」语义不同
        assertFailsWith<NoSuchElementException> { runtime.resolveForTest(definition) }
    }

    @Test
    fun `update llmProviders same-name replacement lands on scope slot`() = runTest {
        val a = MarkerLlm("swap", "a")
        val b = MarkerLlm("swap", "b")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(a) })
        val definition = createTestDefinition().copy(provider = AgentDefinition.LlmProvider.Ref("swap"))
        val scope = runtime.resolveForTest(definition)

        // 场景 2：name 不变、实例换新（如 apiKey 变更）——同名替换落到槽，下一轮生效
        runtime.update(llmProviders = LlmProviderRegistry().apply { register(b) })

        assertEquals("b", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
        assertSame(b, runtime.llmProviderRegistry?.getOrNull("swap"))
    }

    @Test
    fun `update llmProviders missing name keeps current slot`() = runTest {
        val a = MarkerLlm("swap", "a")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(a) })
        val definition = createTestDefinition().copy(provider = AgentDefinition.LlmProvider.Ref("swap"))
        val scope = runtime.resolveForTest(definition)

        // 场景 1：全局表移除该 provider——LLM 是必需品不跟随移除，agent 继续用旧实例
        runtime.update(llmProviders = LlmProviderRegistry())

        assertEquals("a", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
    }

    @Test
    fun `update llmProviders Defined provider untouched`() = runTest {
        val runtime = AgentRuntime()
        // 端点不可达：槽仍是内联实例时 chat 必定失败，这就是「未被替换」的可观测证据
        val definition = createTestDefinition().copy(
            provider = AgentDefinition.LlmProvider.Defined.Anthropic(
                name = "anthropic",
                baseUrl = "http://127.0.0.1:1",
                model = "claude-3-5-sonnet",
                apiKey = "sk-test"
            )
        )
        val scope = runtime.resolveForTest(definition)

        // 内联（完整形态）独享实例，不跟随全局表，即使名字撞上也不替换
        runtime.update(
            llmProviders = LlmProviderRegistry().apply { register(MarkerLlm("anthropic", "x")) }
        )

        // 若槽被表内同名声顶掉，会直接拿到 "x"；仍然失败说明槽还是内联实例
        assertFails { scope.llmProvider.chat(ChatRequest(messages = listOf())) }
    }

    @Test
    fun `llmProvider forwards to current slot instance`() = runTest {
        val a = MarkerLlm("swap", "a")
        val b = MarkerLlm("swap2", "b")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(a) })
        val definition = createTestDefinition().copy(provider = AgentDefinition.LlmProvider.Ref("swap"))
        val scope = runtime.resolveForTest(definition)

        assertEquals("a", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)

        // 场景 3：名字也变了的运行时切换——模块内直接赋值槽（与 update 同一条写路径），
        // 下一轮即转发到新实例
        scope.llmProvider = b

        assertEquals("b", scope.llmProvider.chat(ChatRequest(messages = listOf())).message.content)
        assertEquals("swap2", scope.llmProvider.name)
    }

    @Test
    fun `update llmProviders takes effect on the next turn of a spawned agent`() = runTest {
        val a = MarkerLlm("swap", "a")
        val b = MarkerLlm("swap", "b")
        val runtime = AgentRuntime(llmProviderRegistry = LlmProviderRegistry().apply { register(a) })
        val definition = createTestDefinition().copy(provider = AgentDefinition.LlmProvider.Ref("swap"))
        val scope = runtime.resolveForTest(definition)
        val agent = scope.spawn()

        try {
            // 组装注入的是转发对象：首轮走 a
            assertEquals("a", finalContent(agent.run(AgentQuery.text("hi"))))

            runtime.update(llmProviders = LlmProviderRegistry().apply { register(b) })

            // 不重建 agent，下一轮直接走 b
            assertEquals("b", finalContent(agent.run(AgentQuery.text("hi"))))
        } finally {
            agent.shutdown()
        }
    }

    // ===== SpawnedAgent 测试桩 =====

    /** 立即返回固定回复的 LLM。 */
    private object StubLlm : LlmProvider {
        override val name: String = "stub"
        override suspend fun chat(request: ChatRequest): ChatResponse =
            ChatResponse(message = ChatMessage.Assistant("done"), finishReason = FinishReason.Stop)

        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flowOf()
    }

    /** 首次调用挂起在 gate 上，用于构造 in-flight run 的 LLM。 */
    private class GatedLlm(
        private val started: CompletableDeferred<Unit>,
        private val gate: CompletableDeferred<Unit>
    ) : LlmProvider {
        /** 被调用次数（chat + chatStream），用于断言回合只执行一次。 */
        var calls = 0
            private set
        override val name: String = "gated"
        override suspend fun chat(request: ChatRequest): ChatResponse {
            calls++
            started.complete(Unit)
            gate.await()
            return ChatResponse(message = ChatMessage.Assistant("done"), finishReason = FinishReason.Stop)
        }

        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow {
            calls++
            started.complete(Unit)
            gate.await()
            emit(ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop))
        }
    }

    /** 跑完一回合取终局文本：热切换只看「这一轮实际调到了谁」。 */
    private suspend fun finalContent(events: Flow<AgentEvent>): String? =
        events.toList().filterIsInstance<AgentEvent.Final>().single().result.message.content

    /** 回复固定为构造 marker 的 LLM，供同名替换断言区分新旧实例。 */
    private class MarkerLlm(
        override val name: String,
        private val marker: String
    ) : LlmProvider {
        override suspend fun chat(request: ChatRequest): ChatResponse =
            ChatResponse(message = ChatMessage.Assistant(marker), finishReason = FinishReason.Stop)

        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flowOf()
    }

    /** 按生效模型回复的 LLM：chat 回复 `request.model ?: model`，用于断言转发层注入的模型覆盖。 */
    private class ModelEchoLlm(
        override val name: String,
        private val model: String = "base-model",
    ) : LlmProvider {
        override suspend fun chat(request: ChatRequest): ChatResponse =
            ChatResponse(
                message = ChatMessage.Assistant(request.model ?: model),
                finishReason = FinishReason.Stop
            )

        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow {
            emit(ChatResponseEvent.ContentDelta(request.model ?: model))
            emit(ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop))
        }
    }
}

/** 单测辅助：以固定身份与空记忆解析作用域并登记进同步集合，聚焦 registry 投影逻辑。 */
private fun AgentRuntime.resolveForTest(definition: AgentDefinition, model: String? = null): AgentScope =
    resolve(definition, "agent_test", InMemoryMemory(), model).also { add(it) }

/** 单测辅助：只解析不登记（弱跟踪状态），用于验证未 spawn 时的同步行为。 */
private fun AgentRuntime.resolveWithoutAdd(definition: AgentDefinition): AgentScope =
    resolve(definition, "agent_test", InMemoryMemory(), null)
