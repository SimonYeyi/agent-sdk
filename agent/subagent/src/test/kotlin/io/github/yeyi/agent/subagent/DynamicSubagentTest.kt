package io.github.yeyi.agent.subagent

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentQuery
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.awaitResult
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.fakes.testAgentContext
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.text
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DynamicSubagentTest {

    /**
     * 按顺序回放脚本响应。
     *
     * 动态子代理在 async 中并发调用 chat，谁先取到响应不保证；顺序回放会让"任务 ↔ 结果"
     * 配对依赖调度顺序（断言据此偶发失败）。给出 [assign] 后按请求内容分派：
     * 每个任务稳定拿到自己脚本化的那条，回放顺序不再影响配对。
     */
    private class StubLlmProvider(
        private val responses: List<ChatResponse> = listOf(
            ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
        ),
        private val assign: ((request: ChatRequest, response: ChatResponse) -> Boolean)? = null,
    ) : LlmProvider {
        override val name: String = "stub"
        val chatRequests: MutableList<ChatRequest> = mutableListOf()
        private var index = 0

        override suspend fun chat(request: ChatRequest): ChatResponse {
            chatRequests += request
            if (assign != null) {
                return responses.first { assign(request, it) }
            }
            check(index < responses.size) {
                "StubLlmProvider: chat() called ${index + 1} times, but only ${responses.size} responses scripted"
            }
            return responses[index++]
        }

        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> =
            flowOf(ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop))
    }

    private fun chatResponse(content: String): ChatResponse =
        ChatResponse(ChatMessage.Assistant(content = content), finishReason = FinishReason.Stop)

    private fun stubAgentContext(
        llm: LlmProvider,
        maxIterations: Int = 100,
        maxMemoryRounds: Int = 20,
        tools: List<Tool> = emptyList(),
        memory: Memory = InMemoryMemory(),
    ): AgentContext = testAgentContext(
        persona = AgentPersona("main"),
        maxIterations = maxIterations,
        memory = memory,
        llmProvider = llm,
        tools = tools,
        maxMemoryRounds = maxMemoryRounds,
    )

    private class StubTool(private val toolName: String) : Tool {
        override val name: String get() = toolName
        override val description: String = "stub $toolName"
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
            ToolExecutionResult.success("")
    }

    private fun toolCtx(ac: AgentContext): ToolExecutionContext =
        ToolExecutionContext(toolCallId = "tc-1", agentContext = ac)

    private fun agentJson(role: String, context: String? = null, task: String): JsonElement =
        buildJsonObject {
            put("role", role)
            if (context != null) put("context", context)
            put("task", task)
        }

    @Test
    fun `schema declares subagents array with per-item role context task tools`() {
        val tool = DynamicSubagentTool()
        val schema = (tool.parametersSchema as ToolParameters.JsonSchema).schema
        val parsed = Json.parseToJsonElement(schema) as JsonObject
        val topRequired = (parsed["required"] as JsonArray).map { it.toString().trim('"') }.toSet()
        assertEquals(setOf("subagents"), topRequired)
        val topProps = parsed["properties"] as JsonObject
        val agents = topProps["subagents"] as JsonObject
        assertEquals(1, (agents["minItems"] as JsonPrimitive).content.toInt())
        val item = agents["items"] as JsonObject
        val itemProps = item["properties"] as JsonObject
        assertNotNull(itemProps["role"])
        assertNotNull(itemProps["context"])
        assertNotNull(itemProps["task"])
        assertNull(itemProps["tools"], "tools 参数已移除：子代理恒定继承全部主工具")
        val itemRequired = (item["required"] as JsonArray).map { it.toString().trim('"') }.toSet()
        assertEquals(setOf("role", "task"), itemRequired)
    }

    @Test
    fun `tool name is dynamic_subagent`() {
        assertEquals("dynamic_subagent", DynamicSubagentTool().name)
    }

    @Test
    fun `subagents(dynamic=true) DSL registers the tool for the LLM`() = runTest {
        val llm = StubLlmProvider(listOf(chatResponse("ok")))
        val a = agent {
            llmProvider(llm)
            subagents(dynamic = true)
        }
        a.run(AgentQuery.text("hi")).awaitResult()
        val toolNames = llm.chatRequests.single().tools.map { it.name }
        assertTrue(
            "dynamic_subagent" in toolNames,
            "expected 'dynamic_subagent' in $toolNames"
        )
    }

    @Test
    fun `subagents(dynamic=false) DSL registers nothing`() = runTest {
        val llm = StubLlmProvider(listOf(chatResponse("ok")))
        val a = agent {
            llmProvider(llm)
            subagents(dynamic = false)
        }
        a.run(AgentQuery.text("hi")).awaitResult()
        val toolNames = llm.chatRequests.single().tools.map { it.name }
        assertTrue(toolNames.isEmpty(), "dynamic=false must not register any tool, got $toolNames")
    }

    @Test
    fun `tool description carries the trigger condition`() {
        val description = DynamicSubagentTool().description
        assertTrue(description.contains("互不依赖"), description)
    }

    @Test
    fun `execute rejects empty role`() = runTest {
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(StubLlmProvider()))
        val args = buildJsonObject {
            put("subagents", buildJsonArray { add(agentJson(role = "", task = "t1")) })
        }
        val result = tool.execute(args, ctx)
        assertTrue(result.isError, "empty role must produce error result")
        assertTrue(result.parts.text.contains("role"), "error must mention 'role'")
    }

    @Test
    fun `execute rejects empty agents list`() = runTest {
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(StubLlmProvider()))
        val args = buildJsonObject {
            put("subagents", buildJsonArray { })
        }
        val result = tool.execute(args, ctx)
        assertTrue(result.isError)
        assertTrue(result.parts.text.contains("subagents"))
    }

    @Test
    fun `execute with single agent invokes LLM once and returns its content`() = runTest {
        val llm = StubLlmProvider(listOf(chatResponse("done")))
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(llm))
        val args = buildJsonObject {
            put("subagents", buildJsonArray { add(agentJson(role = "reviewer", task = "review X")) })
        }
        val result = tool.execute(args, ctx)
        assertFalse(result.isError)
        assertEquals("[1] review X\ndone", result.parts.text)
        assertEquals(1, llm.chatRequests.size)
    }

    @Test
    fun `execute runs N agents concurrently and aggregates in order with task tags`() = runTest {
        // 并发调用下响应顺序不定：按任务文本分派，结果才能与任务一一对上
        val llm = StubLlmProvider(
            listOf(chatResponse("result-A"), chatResponse("result-B"), chatResponse("result-C"))
        ) { request, response ->
            val suffix = response.message.content?.last() ?: return@StubLlmProvider true
            request.messages.filterIsInstance<ChatMessage.User>().any { "task $suffix" in it.parts.text }
        }
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(llm))
        val args = buildJsonObject {
            put("subagents", buildJsonArray {
                add(agentJson(role = "code", task = "task A"))
                add(agentJson(role = "security", task = "task B"))
                add(agentJson(role = "ux", task = "task C"))
            })
        }
        val result = tool.execute(args, ctx)
        assertFalse(result.isError)
        assertEquals(3, llm.chatRequests.size)
        val expected = "[1] task A\nresult-A\n\n[2] task B\nresult-B\n\n[3] task C\nresult-C"
        assertEquals(expected, result.parts.text)
    }

    @Test
    fun `result format uses blank line separator between agents`() = runTest {
        val llm = StubLlmProvider(listOf(chatResponse("x"), chatResponse("y")))
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(llm))
        val args = buildJsonObject {
            put("subagents", buildJsonArray {
                add(agentJson(role = "a", task = "x"))
                add(agentJson(role = "b", task = "y"))
            })
        }
        val result = tool.execute(args, ctx)
        assertEquals("[1] x\nx\n\n[2] y\ny", result.parts.text)
    }

    @Test
    fun `execute inherits all filtered main tools`() = runTest {
        val keep = StubTool("read_file")
        val keep2 = StubTool("write_file")
        val containsSubagent = StubTool("subagent_dispatch")
        val dynamicSelf = StubTool("dynamic_subagent")
        val llm = StubLlmProvider(listOf(chatResponse("ok")))
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(llm, tools = listOf(keep, keep2, containsSubagent, dynamicSelf)))
        val args = buildJsonObject {
            put("subagents", buildJsonArray { add(agentJson(role = "p", task = "t")) })
        }
        tool.execute(args, ctx)
        val visible = llm.chatRequests.single().tools.map { it.name }.toSet()
        assertEquals(
            setOf("read_file", "write_file", "subagent_dispatch"),
            visible,
            "subagent must inherit main tools minus load/dynamic subagent tools",
        )
    }

    @Test
    fun `every agent in a batch gets the same full tool set`() = runTest {
        val llm = StubLlmProvider(listOf(chatResponse("ok-1"), chatResponse("ok-2"), chatResponse("ok-3")))
        val readOnly = StubTool("read_file")
        val writeFile = StubTool("write_file")
        val loader = StubTool("load_skill")
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(llm, tools = listOf(readOnly, writeFile, loader)))
        val args = buildJsonObject {
            put("subagents", buildJsonArray {
                add(agentJson(role = "code", task = "review A"))
                add(agentJson(role = "writer", context = "needs to persist", task = "draft B"))
                add(agentJson(role = "summarizer", task = "summarize C"))
            })
        }
        val result = tool.execute(args, ctx)
        assertFalse(result.isError)
        assertEquals(3, llm.chatRequests.size)
        val expected = setOf("read_file", "write_file", "load_skill")
        val requests = llm.chatRequests
        assertEquals(expected, requests[0].tools.map { it.name }.toSet())
        assertEquals(expected, requests[1].tools.map { it.name }.toSet())
        assertEquals(expected, requests[2].tools.map { it.name }.toSet())
        assertTrue(result.parts.text.contains("[1] review A"))
        assertTrue(result.parts.text.contains("[2] draft B"))
        assertTrue(result.parts.text.contains("[3] summarize C"))
    }

    @Test
    fun `single agent failure does not cancel siblings and is marked FAILED`() = runTest {
        val llm = object : LlmProvider {
            override val name = "fail-mid"
            override suspend fun chat(request: ChatRequest): ChatResponse {
                // 按任务文本判失败：并发下调用顺序不定，且失败的 agent 会被 llmCall 重试一次，
                // 靠 callCount 判失败会让「第 2 次调用」漂到别的 agent 上。
                val task = request.messages.filterIsInstance<ChatMessage.User>()
                    .joinToString(" ") { it.parts.text }
                if ("t2" in task) throw IllegalStateException("simulated agent 2 failure")
                return chatResponse(if ("t1" in task) "ok-1" else "ok-3")
            }

            override fun chatStream(request: ChatRequest) =
                flowOf(ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop))
        }
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(llm))
        val args = buildJsonObject {
            put("subagents", buildJsonArray {
                add(agentJson(role = "a", task = "t1"))
                add(agentJson(role = "b", task = "t2"))
                add(agentJson(role = "c", task = "t3"))
            })
        }
        val result = tool.execute(args, ctx)
        assertTrue(
            result.isError,
            "tool.execute must return error when any agent fails: ${result.parts.text}"
        )
        val parts = result.parts.text.split("\n\n")
        assertEquals(3, parts.size, "expected exactly 3 result parts, got: ${result.parts.text}")
        assertTrue(parts[0].startsWith("[1] t1\nok-1"), "agent 1 should succeed: ${parts[0]}")
        assertTrue(parts[1].startsWith("[2] t2 — FAILED"), "agent 2 should be marked FAILED: ${parts[1]}")
        assertTrue(parts[1].contains("simulated agent 2 failure"), "agent 2 should include error: ${parts[1]}")
        assertTrue(parts[2].startsWith("[3] t3\nok-3"), "agent 3 should succeed: ${parts[2]}")
    }

    @Test
    fun `execute never reads or writes main agent memory`() = runTest {
        val mainMemory = InMemoryMemory()
        val llm = StubLlmProvider(listOf(chatResponse("ok")))
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(llm, memory = mainMemory))
        val args = buildJsonObject {
            put("subagents", buildJsonArray { add(agentJson(role = "p", task = "a separate task")) })
        }
        tool.execute(args, ctx)
        assertTrue(mainMemory.history().isEmpty(), "main agent memory must remain untouched")
    }

    @Test
    fun `agents run in parallel not sequentially`() = runTest {
        val slowLlm = object : LlmProvider {
            override val name = "slow"
            override suspend fun chat(request: ChatRequest): ChatResponse {
                delay(50)
                return chatResponse("ok")
            }

            override fun chatStream(request: ChatRequest) =
                flowOf(ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop))
        }
        val tool = DynamicSubagentTool()
        val ctx = toolCtx(stubAgentContext(slowLlm))
        val args = buildJsonObject {
            put("subagents", buildJsonArray {
                add(agentJson(role = "a", task = "a"))
                add(agentJson(role = "b", task = "b"))
                add(agentJson(role = "c", task = "c"))
            })
        }
        val start = currentTime
        tool.execute(args, ctx)
        val elapsed = currentTime - start
        assertTrue(elapsed < 120, "expected ~50ms (parallel), got ${elapsed}ms (likely sequential)")
    }
}