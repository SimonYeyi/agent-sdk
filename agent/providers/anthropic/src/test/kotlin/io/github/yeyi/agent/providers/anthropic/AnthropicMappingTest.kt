package io.github.yeyi.agent.providers.anthropic

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.MediaSource
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.llm.ToolDefinition
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AnthropicMappingTest {

    @Test
    fun `system prompt is extracted to top-level field`() {
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.System("you are concise"),
                ChatMessage.User(listOf(ContentPart.Text("hi"))),
            ),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        assertEquals("you are concise", mapped.system)
    }

    @Test
    fun `null system prompt produces null system field`() {
        val req = ChatRequest(
            messages = listOf(ChatMessage.User(listOf(ContentPart.Text("hi")))),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        assertNull(mapped.system)
    }

    @Test
    fun `multiple System messages are merged into top-level system field`() {
        // Anthropic Messages API 不接受 messages 数组里出现 role="system",
        // 因此所有 System 必须在 mapping 阶段合并到顶层 system 字段, 用空行分隔。
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.System("persona: helpful"),
                ChatMessage.System("summary: previous conversation"),
                ChatMessage.User(listOf(ContentPart.Text("hi"))),
            ),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        assertEquals("persona: helpful\n\nsummary: previous conversation", mapped.system)
        // 合并后 messages 数组里不应残留 System(2 个 System 已合并,只剩 1 条 User)
        assertEquals(1, mapped.messages.size)
    }

    @Test
    fun `User and Assistant messages are mapped with text content block`() {
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.User(listOf(ContentPart.Text("hello"))),
                ChatMessage.Assistant(content = "hi back"),
            ),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        assertEquals(
            listOf(
                AnthropicMessage("user", listOf(AnthropicContentBlock.Text("hello"))),
                AnthropicMessage("assistant", listOf(AnthropicContentBlock.Text("hi back"))),
            ),
            mapped.messages,
        )
    }

    @Test
    fun `Assistant tool call is mapped to tool_use content block`() {
        val arguments = buildJsonObject { put("city", JsonPrimitive("Beijing")) }
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.User(listOf(ContentPart.Text("weather?"))),
                ChatMessage.Assistant(
                    content = null,
                    toolCalls = listOf(ToolCall("call_1", "get_weather", arguments)),
                ),
            ),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        val assistantMsg = mapped.messages[1]
        assertEquals("assistant", assistantMsg.role)
        assertEquals(1, assistantMsg.content.size)
        val block = assistantMsg.content[0]
        assertEquals(AnthropicContentBlock.ToolUse("call_1", "get_weather", arguments), block)
    }

    @Test
    fun `Assistant without content or tool calls gets a single empty text block`() {
        // 可终结短路会把 content=null 且无 toolCalls 的 Assistant 写进记忆;
        // 这类消息映射出的 content 数组若为空, 下一轮请求会被 API 以空 content 拒绝。
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.User(listOf(ContentPart.Text("hi"))),
                ChatMessage.Assistant(),
            ),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        assertEquals(
            AnthropicMessage("assistant", listOf(AnthropicContentBlock.Text(""))),
            mapped.messages[1],
        )
    }

    @Test
    fun `ToolResult is mapped to user message with tool_result block`() {
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.User(listOf(ContentPart.Text("weather?"))),
                ChatMessage.Assistant(
                    content = null,
                    toolCalls = listOf(ToolCall("call_1", "get_weather", buildJsonObject {})),
                ),
                ChatMessage.ToolResult(toolCallId = "call_1", toolName = "get_weather", parts = listOf(ContentPart.Text("25C sunny")), isError = false),
            ),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        val toolResultMsg = mapped.messages[2]
        assertEquals("user", toolResultMsg.role)
        assertEquals(
            AnthropicContentBlock.ToolResult("call_1", "25C sunny", isError = false),
            toolResultMsg.content[0],
        )
    }

    @Test
    fun `tools list maps ToolDefinition with input_schema field name`() {
        val schemaJson = Json.parseToJsonElement("""{"type":"object","properties":{"city":{"type":"string"}}}""") as JsonObject
        val req = ChatRequest(
            messages = listOf(ChatMessage.User(listOf(ContentPart.Text("hi")))),
            tools = listOf(
                ToolDefinition(
                    name = "get_weather",
                    description = "Get current weather",
                    parametersSchema = schemaJson,
                ),
            ),
        )
        val mapped = mapToAnthropic("claude-sonnet-4-6", req)
        assertEquals(1, mapped.tools?.size)
        val tool = mapped.tools!![0]
        assertEquals("get_weather", tool.name)
        assertEquals("Get current weather", tool.description)
        // input_schema 是 Anthropic 特定字段名
        val expected = JsonObject(mapOf(
            "type" to JsonPrimitive("object"),
            "properties" to JsonObject(mapOf("city" to JsonObject(mapOf("type" to JsonPrimitive("string"))))),
        ))
        assertEquals(expected, tool.inputSchema)
    }

    @Test
    fun `mapToCore converts Anthropic response to ChatResponse with text`() {
        val resp = AnthropicChatResponse(
            id = "msg_1",
            model = "claude-sonnet-4-6",
            content = listOf(AnthropicContentBlock.Text("hello back")),
            stopReason = "end_turn",
            usage = AnthropicUsage(inputTokens = 10, outputTokens = 5),
        )
        val core = mapAnthropicToCore(resp)
        assertEquals(
            ChatMessage.Assistant(content = "hello back", toolCalls = emptyList()),
            core.message,
        )
        assertEquals(FinishReason.Stop, core.finishReason)
        assertEquals(15, core.usage?.totalTokens)
    }

    @Test
    fun `mapToCore converts tool_use content block to ToolCall`() {
        val arguments = buildJsonObject { put("city", JsonPrimitive("Beijing")) }
        val resp = AnthropicChatResponse(
            id = "msg_1",
            model = "claude-sonnet-4-6",
            content = listOf(
                AnthropicContentBlock.Text("let me check"),
                AnthropicContentBlock.ToolUse("toolu_1", "get_weather", arguments),
            ),
            stopReason = "tool_use",
            usage = null,
        )
        val core = mapAnthropicToCore(resp)
        assertEquals(1, core.message.toolCalls.size)
        val call = core.message.toolCalls[0]
        assertEquals("toolu_1", call.id)
        assertEquals("get_weather", call.name)
        assertEquals(arguments, call.arguments)
        assertEquals(FinishReason.ToolCalls, core.finishReason)
    }

    @Test
    fun `response with thinking blocks deserializes and maps text only`() {
        // thinking 开启后响应会带 thinking/redacted_thinking 块: 必须能反序列化, 内容不进 LLM 层结果
        val body = """
            {"id":"m1","model":"claude-sonnet-4-6","content":[
              {"type":"thinking","thinking":"think step by step","signature":"sig_1"},
              {"type":"text","text":"final answer"},
              {"type":"redacted_thinking","data":"redacted"}
            ],"stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":5}}
        """.trimIndent()
        val resp = Json { ignoreUnknownKeys = true }.decodeFromString<AnthropicChatResponse>(body)
        val core = mapAnthropicToCore(resp)
        assertEquals("final answer", core.message.content)
        assertEquals(emptyList(), core.message.toolCalls)
    }

    @Test
    fun `mapToAnthropic throws UnsupportedContent when User Image has Local MediaSource`() {
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.User(listOf(ContentPart.Image(MediaSource.Local("id1", "image/jpeg")))),
            ),
        )
        val ex = assertFailsWith<AgentException.UnsupportedContent> {
            mapToAnthropic("claude-sonnet-4-6", req)
        }
        assertTrue(ex.message!!.contains("Local"))
    }

    @Test
    fun `mapToAnthropic throws UnsupportedContent when User Video has Local MediaSource`() {
        val req = ChatRequest(
            messages = listOf(
                ChatMessage.User(listOf(ContentPart.Video(MediaSource.Local("id3", "video/mp4")))),
            ),
        )
        val ex = assertFailsWith<AgentException.UnsupportedContent> {
            mapToAnthropic("claude-sonnet-4-6", req)
        }
        assertTrue(ex.message!!.contains("Local"))
    }

    @Test
    fun `thinking false maps to disabled thinking object`() {
        val req = ChatRequest(messages = listOf(ChatMessage.User(listOf(ContentPart.Text("hi")))))
        val mapped = mapToAnthropic("claude-sonnet-4-6", req, thinking = false)
        assertEquals(AnthropicThinking(type = "disabled"), mapped.thinking)
    }

    @Test
    fun `thinking true maps to enabled thinking object with default budget`() {
        val req = ChatRequest(messages = listOf(ChatMessage.User(listOf(ContentPart.Text("hi")))))
        val mapped = mapToAnthropic("claude-sonnet-4-6", req, thinking = true)
        assertEquals(AnthropicThinking(type = "enabled", budgetTokens = 4096), mapped.thinking)
    }

    @Test
    fun `thinking true raises default maxTokens above budget`() {
        // Anthropic 要求 thinking enabled 时 max_tokens 必须大于 budget_tokens，否则 400；
        // 未显式传 maxTokens 时兜底为 budget + 输出余量。
        val req = ChatRequest(messages = listOf(ChatMessage.User(listOf(ContentPart.Text("hi")))))
        val mapped = mapToAnthropic("claude-sonnet-4-6", req, thinking = true)
        assertEquals(4096 + 10240, mapped.maxTokens)
        assertTrue(mapped.maxTokens > (mapped.thinking as AnthropicThinking).budgetTokens!!)
    }

    @Test
    fun `thinking true keeps larger explicit maxTokens`() {
        val req = ChatRequest(messages = listOf(ChatMessage.User(listOf(ContentPart.Text("hi")))), maxTokens = 16000)
        val mapped = mapToAnthropic("claude-sonnet-4-6", req, thinking = true)
        assertEquals(16000, mapped.maxTokens)
    }

    @Test
    fun `thinking false serializes to thinking disabled wire format`() {
        val req = ChatRequest(messages = listOf(ChatMessage.User(listOf(ContentPart.Text("hi")))))
        val mapped = mapToAnthropic("claude-sonnet-4-6", req, thinking = false)
        // explicitNulls=false 与生产 HttpClient 的 Json 配置保持一致
        val json = Json { explicitNulls = false }.encodeToString(AnthropicChatRequest.serializer(), mapped)
        // Sonnet 5 等新模型默认开思考, 必须显式发 {"type":"disabled"} 才能关闭
        assertTrue(json.contains(""""thinking":{"type":"disabled"}"""), "actual: $json")
    }
}
