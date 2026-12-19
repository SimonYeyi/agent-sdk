package io.github.yeyi.agent.session

import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.memory.MemoryEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * 锁定 ChatMessage 多态持久化契约：
 * 1. sealed 子类使用 [ChatMessage] 上声明的短 [kotlinx.serialization.SerialName] 作为 type 判别值；
 * 2. 无需显式 SerializersModule 注册，裸 Json（与 [JsonlMemory]/[JsonlConversation] 生产配置一致）即可编解码。
 */
class ChatMessageSerializationTest {

    // 与 JsonlMemory/JsonlConversation 的生产配置保持一致：无 SerializersModule，sealed 子类由编译器自动注册
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `type discriminator uses short serial names`() {
        val system = encode(ChatMessage.System("sys"))
        assertEquals("system", system.messageType())

        val user = encode(ChatMessage.User(listOf(ContentPart.Text("u"))))
        assertEquals("user", user.messageType())

        val assistant = encode(ChatMessage.Assistant(content = "a"))
        assertEquals("assistant", assistant.messageType())

        val toolResult = encode(
            ChatMessage.ToolResult(toolCallId = "tc", toolName = "echo", parts = listOf(ContentPart.Text("r")))
        )
        assertEquals("tool_result", toolResult.messageType())
    }

    @Test
    fun `roundtrip preserves variants and metadata without explicit registration`() {
        val created = Instant.parse("2026-09-17T10:00:00Z")
        val entries = listOf(
            MemoryEntry(ChatMessage.System("sys")),
            MemoryEntry(
                ChatMessage.User(listOf(ContentPart.Text("u"))),
                createAt = created,
                label = "steering",
            ),
            MemoryEntry(ChatMessage.Assistant(content = "a")),
            MemoryEntry(
                ChatMessage.ToolResult(toolCallId = "tc", toolName = "echo", parts = listOf(ContentPart.Text("r")))
            ),
        )

        val decoded = entries.map { json.decodeFromString<MemoryEntry>(json.encodeToString(it)) }

        assertEquals(4, decoded.size)
        assertEquals("sys", (decoded[0].message as ChatMessage.System).content)
        assertEquals("u", (decoded[1].message as ChatMessage.User).parts[0].let { (it as ContentPart.Text).text })
        assertEquals(created, decoded[1].createAt)
        assertEquals("steering", decoded[1].label)
        assertEquals("a", (decoded[2].message as ChatMessage.Assistant).content)
        assertEquals("tc", (decoded[3].message as ChatMessage.ToolResult).toolCallId)
        assertEquals("echo", (decoded[3].message as ChatMessage.ToolResult).toolName)
        assertTrue(decoded[3].message is ChatMessage.ToolResult)
    }

    @Test
    fun `metadata defaults to null for legacy entries and survives round trip`() {
        // 旧版本持久化的条目没有 metadata 字段：反序列化回退默认 null，会话数据不破坏。
        // 模拟旧数据：从当前序列化产物中剔除 metadata 键。
        val entry = MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("hello"))))
        val full = json.encodeToString(entry)
        val withoutMetadata = buildJsonObject {
            json.parseToJsonElement(full).jsonObject.filterKeys { it != "metadata" }
                .forEach { (k, v) -> put(k, v) }
        }.toString()
        val legacy = json.decodeFromString<MemoryEntry>(withoutMetadata)
        assertNull(legacy.metadata)
        assertEquals("hello", (legacy.message as ChatMessage.User).parts[0].let { (it as ContentPart.Text).text })

        // 带 metadata 的条目 roundtrip 完整保留
        val withMeta = MemoryEntry(
            ChatMessage.ToolResult(toolCallId = "tc", toolName = "echo", parts = listOf(ContentPart.Text("r"))),
            metadata = JsonObject(mapOf("card" to JsonPrimitive("ir"))),
        )
        val decoded = json.decodeFromString<MemoryEntry>(json.encodeToString(withMeta))
        assertEquals("tc", (decoded.message as ChatMessage.ToolResult).toolCallId)
        assertEquals("ir", decoded.metadata!!["card"]!!.jsonPrimitive.content)
    }

    @Test
    fun `turnId defaults to null for legacy entries and survives round trip`() {
        // 带 turnId 的轮首条目 roundtrip 完整保留
        val tagged = MemoryEntry(
            ChatMessage.User(listOf(ContentPart.Text("u"))),
            turnId = 42L,
        )
        val decoded = json.decodeFromString<MemoryEntry>(json.encodeToString(tagged))
        assertEquals(42L, decoded.turnId)
        assertEquals("u", (decoded.message as ChatMessage.User).parts[0].let { (it as ContentPart.Text).text })

        // 旧版本持久化的条目没有 turnId 字段：反序列化回退默认 null，会话数据不破坏。
        val untagged = MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("legacy"))))
        val full = json.encodeToString(untagged)
        val withoutTurnId = buildJsonObject {
            json.parseToJsonElement(full).jsonObject.filterKeys { it != "turnId" }
                .forEach { (k, v) -> put(k, v) }
        }.toString()
        val legacy = json.decodeFromString<MemoryEntry>(withoutTurnId)
        assertNull(legacy.turnId)
        assertEquals("legacy", (legacy.message as ChatMessage.User).parts[0].let { (it as ContentPart.Text).text })
    }

    private fun encode(message: ChatMessage): String =
        json.encodeToString(MemoryEntry.serializer(), MemoryEntry(message))

    private fun String.messageType(): String =
        json.parseToJsonElement(this).jsonObject["message"]!!.jsonObject["type"]!!.jsonPrimitive.content
}
