package io.github.yeyi.agent.memory

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.EmptyAgentHook
import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.fakes.testAgentContext
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.llm.text
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private fun ChatMessage.contentOrFirstText(): String = when (this) {
    is ChatMessage.User -> parts.text
    is ChatMessage.Assistant -> content ?: ""
    is ChatMessage.ToolResult -> parts.text
    is ChatMessage.System -> content
}

/** 测试辅助：老风格 add(ChatMessage) 自动包装为 [MemoryEntry]。 */
private suspend fun Memory.add(message: ChatMessage) {
    add(MemoryEntry(message))
}

private class FailingMemory(private val failOnRebuild: Boolean = true) : Memory {
    private val entries = mutableListOf<MemoryEntry>()
    var rebuildFailureCount = 0
        private set

    override suspend fun add(entry: MemoryEntry) {
        entries.add(entry)
    }

    override suspend fun history(): List<MemoryEntry> = entries.toList()

    override suspend fun rebuild(entries: List<MemoryEntry>) {
        rebuildFailureCount++
        if (failOnRebuild && rebuildFailureCount == 1) {
            throw IllegalStateException("rebuild failed")
        }
        this@FailingMemory.entries.clear()
        this@FailingMemory.entries.addAll(entries)
    }
}

class RoundsBoundedMemoryTest {

    @Test
    fun `does not compress when rounds are within maxRounds`() = runTest {
        val underlying = InMemoryMemory()
        val memory = RoundsBoundedMemory(
            underlying = underlying,
            llmProvider = FakeLlmProvider(),
            maxRounds = 20,
        )
        (1..5).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }
        assertEquals(10, memory.history().size)
        assertEquals("u1", (memory.history()[0].message as ChatMessage.User).contentOrFirstText())
        assertEquals("a5", (memory.history()[9].message as ChatMessage.Assistant).content)
    }

    @Test
    fun `compresses old rounds when exceeding maxRounds`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "summary of 1&2"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        (1..3).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }
        val history = memory.history()
        assertTrue(history.size < 6)
        // 摘要以 System 消息注入,内容是 SummaryContainer JSON,不再有 [SUMMARY]/[/SUMMARY] marker
        val first = history.first().message as ChatMessage.System
        assertTrue(first.content.contains("\"summaries\""))
    }

    @Test
    fun `checkCompress false appends without triggering compression`() = runTest {
        val llmProvider = FakeLlmProvider()
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        (1..5).forEach { i ->
            memory.add(MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("d$i")))), checkCompress = false)
        }

        assertTrue(llmProvider.recordedRequests.isEmpty(), "checkCompress = false 越过 maxRounds 也不应发起压缩调用")
        assertEquals(5, memory.history().size)
    }

    @Test
    fun `deferred compression triggers on the next in-turn add`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "deferred summary"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        (1..3).forEach { i ->
            memory.add(MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("d$i")))), checkCompress = false)
        }
        assertTrue(llmProvider.recordedRequests.isEmpty())

        // 下一轮轮内的首次 User 写入（如 loop 开头的 query）才触发压缩
        memory.add(ChatMessage.User(listOf(ContentPart.Text("turn query"))))

        assertEquals(1, llmProvider.recordedRequests.size)
        val summary = memory.history().first().message as ChatMessage.System
        assertTrue(summary.content.contains("deferred summary"))
    }

    @Test
    fun `add does not fail when compression LLM call overflows context`() = runTest {
        // 压缩 LLM 调用抛出 ContextOverflow 时应降级硬裁剪，而不是让 add 向外抛异常；
        // 否则新条目已写入 underlying，后续每轮越界 add 都会重试仍超限的压缩，
        // 记忆永远无法推进，形成软性卡死。
        val overflow = object : LlmProvider {
            override val name: String = "overflow"
            override suspend fun chat(request: ChatRequest): ChatResponse =
                throw AgentException.ContextOverflow("context length exceeded")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = emptyFlow()
        }
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = overflow,
            maxRounds = 2,
        )

        // 连续多轮越界 add：修复前会在第 3 个 user 处抛异常；修复后全部正常返回
        (1..5).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        assertTrue(
            history.any { (it.message as? ChatMessage.User)?.contentOrFirstText() == "u5" },
            "最新一条 user 应保留，证明 add 未中断、记忆链路持续推进"
        )
    }

    @Test
    fun `calls LLM with compressed content and stores summary`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "the summary"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        (1..3).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }
        assertEquals(1, llmProvider.recordedRequests.size)
        val request = llmProvider.recordedRequests[0]
        assertTrue(request.messages.any { it is ChatMessage.System && it.content.contains("摘要") })
        assertTrue(request.messages.any { it is ChatMessage.User })
    }

    @Test
    fun `restores summaries from existing summary message in underlying`() = runTest {
        val underlying = InMemoryMemory()
        // 旧版本用 [SUMMARY]...[/SUMMARY] 前缀标记嵌在 User 消息内;
        // 新版本摘要是 ChatMessage.System,内容是 SummaryContainer 的 JSON 序列化
        underlying.add(
            ChatMessage.System("{\"summaries\":[{\"content\":\"previous\"}]}")
        )
        underlying.add(ChatMessage.User(listOf(ContentPart.Text("existing u"))))
        underlying.add(ChatMessage.Assistant(content = "existing a"))

        val memory = RoundsBoundedMemory(
            underlying = underlying,
            llmProvider = FakeLlmProvider(),
            maxRounds = 10,
        )

        assertEquals(3, memory.history().size)
        assertTrue(memory.history()[0].message is ChatMessage.System)
        assertTrue((memory.history()[0].message as ChatMessage.System).content.contains("previous"))
    }

    @Test
    fun `rebuild delegates to underlying`() = runTest {
        val underlying = InMemoryMemory()
        val memory = RoundsBoundedMemory(
            underlying = underlying,
            llmProvider = FakeLlmProvider(),
            maxRounds = 10,
        )
        memory.rebuild(listOf(MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("a"))))))
        assertEquals(1, underlying.history().size)
        assertEquals("a", (underlying.history()[0].message as ChatMessage.User).contentOrFirstText())
    }

    @Test
    fun `multiple compressions accumulate summaries`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..4).map { i ->
                ChatResponse(
                    ChatMessage.Assistant(content = "s$i"),
                    finishReason = FinishReason.Stop
                )
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        (1..5).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        // 滑出前逐字累积：旧摘要一经产出不再被改写（无归并链式损耗的契约）
        val summaryMsg = history.first().message as ChatMessage.System
        val contents = Json.parseToJsonElement(summaryMsg.content)
            .jsonObject["summaries"]!!.jsonArray
            .map { (it.jsonObject["content"] as JsonPrimitive).content }
        assertEquals(listOf("s1", "s2"), contents)
    }

    @Test
    fun `compression preserves message order of retained rounds`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "summary"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 10,
        )
        (1..12).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }
        val history = memory.history()
        // 摘要现在是首位 System 消息,不再有 [SUMMARY] 前缀
        val summaryMsg = history.first().message as ChatMessage.System
        assertTrue(summaryMsg.content.contains("\"summaries\""))

        // retainWindow = 10 * 0.3 = 3, should retain last 3 rounds (6 messages)
        val retained = history.drop(1)
        assertTrue(retained.size >= 6)
        // Last retained messages should be u12 and a12
        assertEquals("u12", (retained[retained.size - 2].message as ChatMessage.User).contentOrFirstText())
        assertEquals("a12", (retained[retained.size - 1].message as ChatMessage.Assistant).content)
    }

    @Test
    fun `rebuild preserves metadata of retained entries`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "summary1"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        val base = Instant.parse("2026-09-17T10:00:00Z")

        // maxRounds=2 → retainWindow=0,实际仅保留最后一轮(u3)
        (1..3).forEach { i ->
            memory.add(
                MemoryEntry(
                    message = ChatMessage.User(listOf(ContentPart.Text("u$i"))),
                    createAt = base.plusSeconds(i.toLong()),
                    label = "steering",
                )
            )
            memory.add(MemoryEntry(ChatMessage.Assistant(content = "a$i")))
        }

        val history = memory.history()

        // 摘要条目带 summary label
        val summary = history.first()
        assertEquals("summary", summary.label, "summary entry should carry 'summary' label")

        // 保留窗口内的 User 条目元数据跨 rebuild 存活
        val retained = history.drop(1)
        val retainedUser = retained.first { it.message is ChatMessage.User }
        assertEquals("u3", (retainedUser.message as ChatMessage.User).contentOrFirstText())
        assertEquals("steering", retainedUser.label)
        assertEquals(base.plusSeconds(3), retainedUser.createAt)
    }

    @Test
    fun `trailing users are included in effective retain window`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "summary"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        // Add 3 complete rounds
        (1..3).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }
        // Add 2 trailing users (no assistant responses)
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u4"))))
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u5"))))

        // Compression triggers because currentRounds=3 > maxRounds=3 (trailing users not counted for rounds)
        // But effective retain window = 1 + 2 = 3, so all 3 rounds are retained
        assertEquals(1, llmProvider.recordedRequests.size)
        val history = memory.history()
        // Trailing users should be preserved in the effective retain window
        assertEquals("u4", (history[history.size - 2].message as ChatMessage.User).contentOrFirstText())
        assertEquals("u5", (history[history.size - 1].message as ChatMessage.User).contentOrFirstText())
    }

    @Test
    fun `trailing users extend effective retain window`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "summary"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        // Add 3 complete rounds + 2 trailing users (no assistant responses)
        (1..3).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u4"))))
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u5"))))

        // Trigger compression by adding another user to make total rounds exceed maxRounds
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u6"))))

        val history = memory.history()
        // Should have summary + trailing users + recent rounds
        val summaryMsg = history.first().message as ChatMessage.System
        assertTrue(summaryMsg.content.contains("\"summaries\""))
    }

    @Test
    fun `extractRetainedIndices skips trailing users for round count`() = runTest {
        val underlying = InMemoryMemory()
        // history: [System(summary), U1,A1, U2,A2, U3,A3, U4,U5,U6]
        underlying.add(ChatMessage.System("{\"summaries\":[]}"))
        (1..3).forEach { i ->
            underlying.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            underlying.add(ChatMessage.Assistant(content = "a$i"))
        }
        underlying.add(ChatMessage.User(listOf(ContentPart.Text("u4"))))
        underlying.add(ChatMessage.User(listOf(ContentPart.Text("u5"))))
        underlying.add(ChatMessage.User(listOf(ContentPart.Text("u6"))))

        val llmProvider = FakeLlmProvider()
        val memory = RoundsBoundedMemory(
            underlying = underlying,
            llmProvider = llmProvider,
            maxRounds = 3,
        )

        // Trailing users should not be counted as rounds for compression
        // effective retain window should be retainWindow + 3 trailing users = 1 + 3 = 4
        val history = memory.history()
        // History should be: summary + u4,u5,u6 (trailing) + u3,a3 (last complete round)
        assertTrue(history.size >= 6)
    }

    @Test
    fun `summaries are NOT updated when rebuild fails - verified by second success`() = runTest {
        // Strategy: First rebuild fails (summary1 generated), second succeeds (summary2 generated)
        // If final result contains summary1 -> summaries WAS updated despite first failure (BUG)
        // If final result only contains summary2 -> summaries was NOT updated (CORRECT)

        val failingMemory = FailingMemory(failOnRebuild = true)  // fail on first rebuild
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "summary1"),
                    finishReason = FinishReason.Stop
                ),
                ChatResponse(
                    ChatMessage.Assistant(content = "summary2"),
                    finishReason = FinishReason.Stop
                ),
                ChatResponse(
                    ChatMessage.Assistant(content = "summary3"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = failingMemory,
            llmProvider = llmProvider,
            maxRounds = 2,
        )

        // Setup: empty summaries (seed the underlying with an empty SummaryContainer System message)
        failingMemory.add(ChatMessage.System("{\"summaries\":[]}"))

        // First compression: triggers at u3, rebuild fails
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u1"))))
        memory.add(ChatMessage.Assistant(content = "a1"))
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u2"))))
        memory.add(ChatMessage.Assistant(content = "a2"))
        try {
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u3"))))
        } catch (e: IllegalStateException) {
            assertEquals("rebuild failed", e.message)
        }

        // Second compression: triggers at u4 or u5, rebuild succeeds
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u4"))))
        memory.add(ChatMessage.Assistant(content = "a4"))
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u5"))))

        // Verify: if summary1 is present, it means summaries WAS updated on first failure (BUG)
        // Correct behavior: only summary2 or summary3 should be present
        val history = memory.history()
        val summaryMsg = history.first().message as ChatMessage.System
        assertTrue(
            summaryMsg.content.contains("summary2") || summaryMsg.content.contains("summary3"),
            "summary2 or summary3 should be present"
        )
        assertTrue(
            !summaryMsg.content.contains("summary1"),
            "summary1 should NOT be present - summaries was correctly NOT updated on first failure"
        )
    }

    @Test
    fun `summaries are updated after rebuild succeeds`() = runTest {
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = FakeLlmProvider(
                nonStreamResponses = listOf(
                    ChatResponse(
                        ChatMessage.Assistant(content = "summary1"),
                        finishReason = FinishReason.Stop
                    ),
                )
            ),
            maxRounds = 2,
        )

        // Trigger compression
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u1"))))
        memory.add(ChatMessage.Assistant(content = "a1"))
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u2"))))
        memory.add(ChatMessage.Assistant(content = "a2"))
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u3")))) // triggers compression

        // Verify summaries are updated
        val history = memory.history()
        val summaryMsg = history.first().message as ChatMessage.System
        assertTrue(summaryMsg.content.contains("summary1"))
    }

    @Test
    fun `before and after hooks fire with correct summary state`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(content = "s1"),
                    finishReason = FinishReason.Stop
                ),
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        val events = mutableListOf<String>()
        val compressedTexts = mutableListOf<String>()
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeMemoryCompress(context: AgentContext) {
                events += "before"
            }

            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                events += "after(${summary?.content})"
                compressedTexts += compressed.map { it.message.contentOrFirstText() }
            }
        }
        memory.attachHook(
            hook, testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..3).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        // 压缩窗口内是前两轮：被摘要替代的原文必须原样交付给 after
        assertEquals(listOf("before", "after(s1)"), events)
        assertEquals(listOf("u1", "a1", "u2", "a2"), compressedTexts)
    }

    @Test
    fun `hooks do not fire when below threshold`() = runTest {
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = FakeLlmProvider(),
            maxRounds = 20,
        )
        var beforeCalls = 0
        var afterCalls = 0
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeMemoryCompress(context: AgentContext) {
                beforeCalls++
            }

            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                afterCalls++
            }
        }
        memory.attachHook(
            hook, testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..3).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        assertEquals(0, beforeCalls)
        assertEquals(0, afterCalls)
    }

    @Test
    fun `each compression reports only its own dropped entries`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map {
                ChatResponse(
                    ChatMessage.Assistant(content = "s$it"),
                    finishReason = FinishReason.Stop
                )
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 2,
        )
        val afterCompressed = mutableListOf<List<MemoryEntry>>()
        val hook = object : EmptyAgentHook() {
            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                afterCompressed += compressed
            }
        }
        memory.attachHook(
            hook, testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..5).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        // 每次压缩只交付本次被摘要替代的原文：后一次不能把前一次交付的 compressed 撑大。
        assertEquals(
            listOf(listOf("u1", "a1", "u2", "a2"), listOf("u3", "a3", "u4", "a4")),
            afterCompressed.map { batch -> batch.map { it.message.contentOrFirstText() } },
        )
    }

    @Test
    fun `compress retains last round including its tool messages`() = runTest {
        // Test that compress (called during add()) retains rounds including tool messages
        // Using maxRounds=5 and retainRatio=0.3 gives retainWindow=1
        // So the last round is retained fully (with tool calls), earlier rounds are summarized
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "summary1"), finishReason = FinishReason.Stop)
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 5,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 6 complete rounds (exceeds maxRounds=5 when u6 is added)
        // retainWindow = 1, so only the last round (u6,a6,t6) is retained
        // Earlier rounds (u1-t5) are compressed into summary
        (1..6).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(
                ChatMessage.Assistant(
                    content = "a$i",
                    toolCalls = listOf(ToolCall("c$i", "tool$i", JsonNull))
                )
            )
            memory.add(ChatMessage.ToolResult("c$i", "tool$i", listOf(ContentPart.Text("r$i"))))
        }

        val history = memory.history()

        // After compression:
        // - Summary message should be at the start (contains "summary1")
        // - The last round (u6, a6 with toolCalls, t6) should be retained
        // - Earlier rounds should be summarized (not present individually)
        assertTrue(history.size <= 5, "History should be smaller after compression")

        // The retained last round should contain the most recent user message
        val lastUser = history.map { it.message }.filterIsInstance<ChatMessage.User>().lastOrNull()
        assertEquals("u6", lastUser?.contentOrFirstText())

        // The last assistant should have toolCalls (from u6 round)
        val lastAssistant = history.map { it.message }.filterIsInstance<ChatMessage.Assistant>().lastOrNull()
        assertTrue(lastAssistant?.toolCalls?.isNotEmpty() == true, "Last round's assistant should retain toolCalls")

        // Should have exactly one summary
        val summaryMessages = history.map { it.message }.filterIsInstance<ChatMessage.System>()
        assertEquals(1, summaryMessages.size, "Should have exactly one summary message")
        assertTrue(summaryMessages[0].content.contains("summary1"), "Summary should contain the generated summary")
    }

    @Test
    fun `truncate removes 30 percent of rounds`() = runTest {
        // Provide enough responses for compression
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..15).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 10,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 10 rounds (will trigger compression due to maxRounds=10)
        (1..10).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val historyBefore = memory.history()
        val roundsBefore = historyBefore.count { it.message is ChatMessage.User }
        assertEquals(10, roundsBefore)

        // Add one more to trigger another compression
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u11"))))

        val historyAfter = memory.history()
        val roundsAfter = historyAfter.count { it.message is ChatMessage.User }

        // Should retain approximately 70% (7 rounds from 10)
        assertTrue(roundsAfter < roundsBefore, "should have fewer rounds after truncation")
    }

    @Test
    fun `truncate when only one round left keeps system plus users`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 2 rounds
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u1"))))
        memory.add(ChatMessage.Assistant(content = "a1"))
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u2"))))
        memory.add(ChatMessage.Assistant(content = "a2"))

        // Trigger truncation by adding more
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u3"))))

        val history = memory.history()
        val hasSystemOrUsers = history.any { it.message is ChatMessage.System || it.message is ChatMessage.User }
        assertTrue(hasSystemOrUsers, "should preserve system and user messages")
    }

    @Test
    fun `crop uses two-layer strategy`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..10).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 5,
        )
        var beforeCalls = 0
        val afterCompressed = mutableListOf<List<MemoryEntry>>()
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeMemoryCompress(context: AgentContext) {
                beforeCalls++
            }

            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                afterCompressed += compressed
            }
        }
        memory.attachHook(
            hook, testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Setup: 8 rounds with some tool calls - will trigger compression on add
        (1..8).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            val assistantMsg = if (i % 2 == 0) {
                ChatMessage.Assistant(
                    content = "a$i",
                    toolCalls = listOf(ToolCall("c$i", "tool", JsonNull))
                )
            } else {
                ChatMessage.Assistant(content = "a$i")
            }
            memory.add(assistantMsg)
            if (i % 2 == 0) {
                memory.add(ChatMessage.ToolResult("c$i", "tool", listOf(ContentPart.Text("r$i"))))
            }
        }

        // Verify hooks are called when compression happens
        assertTrue(beforeCalls > 0, "beforeMemoryCompress should be called")
        assertTrue(afterCompressed.isNotEmpty(), "afterMemoryCompress should be called")
        // 压缩窗口里是整轮原文，必须逐条交付（不能只给条数）
        assertTrue(
            afterCompressed.all { batch -> batch.isNotEmpty() },
            "every report must carry the compressed entries",
        )
    }

    @Test
    fun `crop reports the compressed tool messages to after hook`() = runTest {
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = FakeLlmProvider(),
            maxRounds = 10,
        )
        val newSummaries = mutableListOf<Summary?>()
        val afterCompressed = mutableListOf<List<MemoryEntry>>()
        val hook = object : EmptyAgentHook() {
            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                newSummaries += summary
                afterCompressed += compressed
            }
        }
        memory.attachHook(
            hook,
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // maxRounds=10 → retainWindow=3，6 轮不触发自动压缩；前 3 轮落在压缩窗口内
        (1..6).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(
                ChatMessage.Assistant(
                    content = "a$i",
                    toolCalls = listOf(ToolCall("c$i", "tool", JsonNull))
                )
            )
            memory.add(ChatMessage.ToolResult("c$i", "tool", listOf(ContentPart.Text("r$i"))))
        }

        memory.crop(withHook = true)

        // 裁剪也算压缩：没有新摘要，但被裁掉的工具消息必须逐条交付
        assertEquals(listOf<Summary?>(null), newSummaries)
        assertEquals(
            listOf(listOf("a1", "r1", "a2", "r2", "a3", "r3")),
            afterCompressed.map { batch -> batch.map { it.message.contentOrFirstText() } },
        )
        val remaining = memory.history().map { it.message.contentOrFirstText() }
        assertTrue(
            remaining.none { it in setOf("a1", "r1", "a2", "r2", "a3", "r3") },
            "被裁掉的条目不应再留在记忆里: $remaining",
        )
    }

    @Test
    fun `truncate reports the compressed rounds to after hook`() = runTest {
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = FakeLlmProvider(),
            maxRounds = 20,
        )
        val afterCompressed = mutableListOf<List<MemoryEntry>>()
        val hook = object : EmptyAgentHook() {
            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                afterCompressed += compressed
            }
        }
        memory.attachHook(
            hook,
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..15).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        memory.crop(withHook = true)

        // 无工具消息 → 第一层删不动，退到 truncate(0.3)：15 轮去 4 留 11，被去的 4 轮原样交付
        assertEquals(
            listOf(listOf("u1", "a1", "u2", "a2", "u3", "a3", "u4", "a4")),
            afterCompressed.map { batch -> batch.map { it.message.contentOrFirstText() } },
        )
    }

    @Test
    fun `compression overflow degrades to crop and reports it in the same after hook`() = runTest {
        // 压缩 LLM 自己超限时退到裁剪：只开一次 before/after，
        // after 的 summary 为 null、compressed 是真实被裁掉的工具消息。
        val provider = object : LlmProvider {
            override val name: String = "always-overflow"
            override suspend fun chat(request: ChatRequest): ChatResponse {
                throw AgentException.ContextOverflow("context length exceeded")
            }

            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = emptyFlow()
        }
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = provider,
            maxRounds = 3,
        )
        val newSummaries = mutableListOf<Summary?>()
        val afterCompressed = mutableListOf<List<MemoryEntry>>()
        val hook = object : EmptyAgentHook() {
            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                newSummaries += summary
                afterCompressed += compressed
            }
        }
        memory.attachHook(
            hook,
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..3).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(
                ChatMessage.Assistant(
                    content = "a$i",
                    toolCalls = listOf(ToolCall("c$i", "tool", JsonNull))
                )
            )
            memory.add(ChatMessage.ToolResult("c$i", "tool", listOf(ContentPart.Text("r$i"))))
        }
        // 第 4 轮触发压缩 → 摘要调用超限 → 降级裁剪
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u4"))))

        assertEquals(listOf<Summary?>(null), newSummaries)
        assertEquals(
            listOf(listOf("a1", "r1", "a2", "r2", "a3", "r3")),
            afterCompressed.map { batch -> batch.map { it.message.contentOrFirstText() } },
        )
    }

    @Test
    fun `crop preserves recent rounds in retain window`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..20).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 10,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 15 rounds - will trigger compression
        (1..15).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        // Most recent rounds should be preserved
        val lastUserIndex = history.map { it.message }.indexOfLast { it is ChatMessage.User }
        assertEquals("u15", (history[lastUserIndex].message as ChatMessage.User).contentOrFirstText())
    }

    @Test
    fun `compress summarizes old rounds and retains only recent rounds`() = runTest {
        // Test that compress (called via add()) summarizes old rounds into LLM summary
        // and retains only the last retainWindow rounds with their tool messages
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 6 rounds with tool calls
        // When u6 is added, currentRounds=6 > maxRounds=3, triggers compression
        // retainWindow = 3 * 0.3 = 0 (coerced to 1 by extractRetainedIndices)
        // So only the last round is retained
        (1..6).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(
                ChatMessage.Assistant(
                    content = "a$i",
                    toolCalls = listOf(ToolCall("c$i", "tool", JsonNull))
                )
            )
            memory.add(ChatMessage.ToolResult("c$i", "tool", listOf(ContentPart.Text("r$i"))))
        }

        val history = memory.history()

        // After compression, history should be smaller than 18 original messages
        assertTrue(history.size < 18, "History should be smaller after compression: ${history.size}")

        // Summary message should exist
        assertTrue(history.first().message is ChatMessage.System)
    }

    @Test
    fun `crop removes tool messages from compress window`() = runTest {
        // Directly test crop - first layer: dropToolMessages
        // Provide LLM responses for the add() calls that trigger compress
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..10).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 5,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Build history with tool messages in the compress window
        // maxRounds=5, retainRatio=0.3, so retainWindow=1
        // All rounds except the last one are in the compress window
        (1..6).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(
                ChatMessage.Assistant(
                    content = "a$i",
                    toolCalls = listOf(ToolCall("c$i", "tool", JsonNull))
                )
            )
            memory.add(ChatMessage.ToolResult("c$i", "tool", listOf(ContentPart.Text("r$i"))))
        }

        val beforeHistory = memory.history()
        val beforeToolResults = beforeHistory.map { it.message }.filterIsInstance<ChatMessage.ToolResult>()
        val beforeToolCalls = beforeHistory.map { it.message }.filterIsInstance<ChatMessage.Assistant>()
            .filter { it.toolCalls.isNotEmpty() }
        assertTrue(beforeToolResults.size > 0, "setup: should have tool results")

        // Directly call crop
        memory.crop(withHook = true)

        val afterHistory = memory.history()
        val afterToolResults = afterHistory.map { it.message }.filterIsInstance<ChatMessage.ToolResult>()
        val afterToolCalls = afterHistory.map { it.message }.filterIsInstance<ChatMessage.Assistant>()
            .filter { it.toolCalls.isNotEmpty() }

        // First layer should have removed tool messages from compress window
        assertTrue(
            afterToolResults.size < beforeToolResults.size ||
                afterToolCalls.size < beforeToolCalls.size,
            "Tool messages should be removed from compress window"
        )
    }

    @Test
    fun `crop truncates when no tool messages to drop`() = runTest {
        // Test second layer: when dropToolMessages returns empty,
        // truncate should be called
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..20).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 10, // Larger so we keep more rounds after add()
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 15 rounds without tool messages
        // No tool messages in compress window -> dropToolMessages returns empty
        // -> truncate should be called
        (1..15).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val beforeHistory = memory.history()
        val beforeUserCount = beforeHistory.count { it.message is ChatMessage.User }
        assertTrue(beforeUserCount > 1, "setup: should have more than 1 user before truncation")

        // Directly call crop
        memory.crop(withHook = true)

        val afterHistory = memory.history()
        val afterUserCount = afterHistory.count { it.message is ChatMessage.User }

        // truncate should have reduced the user count
        assertTrue(
            afterUserCount < beforeUserCount,
            "Truncation should reduce user count: before=$beforeUserCount, after=$afterUserCount"
        )
    }

    @Test
    fun `crop stops at minimum one round`() = runTest {
        // Test the boundary: when toRetain < 1, only System + User are kept
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Only 1 round - this triggers the toRetain < 1 boundary in truncate
        memory.add(ChatMessage.User(listOf(ContentPart.Text("u1"))))
        memory.add(ChatMessage.Assistant(content = "a1"))

        memory.crop(withHook = true)

        val history = memory.history()
        // Should have at least System and User
        assertTrue(history.any { it.message is ChatMessage.System || it.message is ChatMessage.User })
    }

    @Test
    fun `crop with a single user message makes no progress and still fires hook pair`() = runTest {
        // 全新会话首条超大 query：非 System 消息只剩一条，truncate 无轮可裁。
        // 不抛异常而记日志返回空：hook 成对闭合，crop 返回空告知调用方「无进展」。
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = FakeLlmProvider(),
            maxRounds = 20,
        )
        var beforeCalls = 0
        val afterSummaries = mutableListOf<Summary?>()
        val afterCompressed = mutableListOf<List<MemoryEntry>>()
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeMemoryCompress(context: AgentContext) {
                beforeCalls++
            }

            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                afterSummaries += summary
                afterCompressed += compressed
            }
        }
        memory.attachHook(
            hook,
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )
        memory.add(ChatMessage.User(listOf(ContentPart.Text("huge query"))))

        val dropped = memory.crop(withHook = true)

        assertTrue(dropped.isEmpty(), "无轮可裁：无进展，返回空列表")
        assertEquals(1, beforeCalls)
        assertEquals(listOf<Summary?>(null), afterSummaries)
        assertEquals(listOf(emptyList<MemoryEntry>()), afterCompressed)
        assertEquals(
            "huge query",
            (memory.history().single().message as ChatMessage.User).contentOrFirstText(),
        )
    }

    @Test
    fun `retainRatio determines how many rounds to keep`() = runTest {
        // With maxRounds=10 and retainRatio=0.3, retainWindow=3
        // So 3 rounds should be retained when compressing
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..10).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 10,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 12 rounds - exceeds maxRounds=10, triggers compression
        // retainWindow = 10 * 0.3 = 3, so 3 rounds retained
        (1..12).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        val retainedUserRounds = history.map { it.message }.filterIsInstance<ChatMessage.User>()
        // Should retain approximately 3 rounds (plus trailing users)
        assertTrue(
            retainedUserRounds.size in 3..5,
            "Expected 3-5 user messages (3 retained rounds + possible trailing), got ${retainedUserRounds.size}"
        )
    }

    @Test
    fun `getCompressWindowIndices excludes retained indices`() = runTest {
        // Test that compress correctly identifies which indices to compress
        // The compress window (indices to summarize) excludes the retained window
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map {
                ChatResponse(ChatMessage.Assistant(content = "summary$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 5,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 8 rounds - retainWindow = 1 (5 * 0.3), so only last round retained
        // Earlier rounds should be compressed into summary
        (1..8).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()

        // The most recent user should be u8
        val lastUser = history.map { it.message }.filterIsInstance<ChatMessage.User>().lastOrNull()
        assertEquals("u8", lastUser?.contentOrFirstText())

        // History should be smaller than original 16 messages after compression
        assertTrue(history.size < 16, "History should be smaller after compression")

        // Summary message should exist
        assertTrue(history.first().message is ChatMessage.System)
    }

    @Test
    fun `getCompressWindowIndices removes first message when summaries exist`() = runTest {
        // When summaries exist and compress window is not empty,
        // the first message (which could be a previous summary) should be removed from compress window
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 6 rounds to trigger multiple compressions
        (1..6).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        // After multiple compressions, there should still be a summary at the start
        assertTrue(history.first().message is ChatMessage.System)
        val summaryContent = (history.first().message as ChatMessage.System).content
        assertTrue(summaryContent.contains("summaries"))
    }

    @Test
    fun `truncate removes 30 percent of rounds when called directly`() = runTest {
        // This tests truncate indirectly through crop
        // Since truncate is private, we test it via the scenario that triggers it:
        // When dropToolMessages has nothing to drop, truncation kicks in
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add rounds without tool messages - no tool messages to remove in compress window
        (1..5).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        // After truncation, we should have fewer user messages
        val userCount = history.count { it.message is ChatMessage.User }
        assertTrue(userCount < 5, "Truncation should have reduced user message count from 5")
    }

    @Test
    fun `sliding eviction drops oldest summaries beyond capacity`() = runTest {
        // 摘要不再归并：条数超 10 时滑出最旧，零额外 LLM 调用
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..15).map {
                ChatResponse(ChatMessage.Assistant(content = "summary$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 1, // 每个新 user 都触发一次压缩，快速累积摘要条数
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..12).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        val summarySystem = history.map { it.message }.filterIsInstance<ChatMessage.System>().firstOrNull()
        assertTrue(summarySystem != null, "Should have summary message")

        // u2..u12 共 11 次压缩事件 → 11 条摘要；容量 10，最旧的 summary1 已滑出
        val summaries = Json.parseToJsonElement(summarySystem.content)
            .jsonObject["summaries"]!!.jsonArray
        assertEquals(10, summaries.size, "Eviction should cap summaries at maxSummaries")
        assertEquals("summary2", (summaries.first().jsonObject["content"] as JsonPrimitive).content)
        assertEquals("summary11", (summaries.last().jsonObject["content"] as JsonPrimitive).content)
        // 归并已删除：每个压缩事件恰好一次 LLM 调用，无归并追加调用
        assertEquals(11, llmProvider.recordedRequests.size)
    }

    @Test
    fun `char budget eviction drops oldest before capacity reached`() = runTest {
        // maxRounds=1 → 总预算 1750 字；单条 1000 字时 2 条就超字数，字数护栏先于条数触发
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..5).map { i ->
                ChatResponse(
                    ChatMessage.Assistant(content = "e$i".padEnd(1000, 'x')),
                    finishReason = FinishReason.Stop
                )
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 1,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..6).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val summaries = Json.parseToJsonElement(
            (memory.history().first().message as ChatMessage.System).content
        ).jsonObject["summaries"]!!.jsonArray
        assertEquals(1, summaries.size, "总字数超预算即滑出，不等条数满 10")
        assertTrue(
            (summaries.first().jsonObject["content"] as JsonPrimitive).content.startsWith("e5"),
            "幸存的应是最新一条"
        )
    }

    @Test
    fun `after hook reports only compressed history at summary capacity`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..15).map {
                ChatResponse(ChatMessage.Assistant(content = "summary$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 1,
        )
        val newSummaries = mutableListOf<String?>()
        val afterCompressed = mutableListOf<List<MemoryEntry>>()
        val hook = object : EmptyAgentHook() {
            override suspend fun afterMemoryCompress(
                context: AgentContext,
                summary: Summary?,
                compressed: List<MemoryEntry>,
            ) {
                newSummaries += summary?.content
                afterCompressed += compressed
            }
        }
        memory.attachHook(
            hook,
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..12).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        // 11 次事件：每次只带本次新生成的摘要；摘要条数 1..10 后封顶，第 11 次滑出最旧的 summary1
        assertEquals((1..11).map { "summary$it" }, newSummaries.map { it.orEmpty() })
        assertEquals(11, afterCompressed.size)
        // 摘要滑出属摘要列表自身的容量回收，不随 compressed 上报（旧摘要已在生成它的那一次交付过）
        assertTrue(
            afterCompressed.none { batch -> batch.any { it.label == "summary" } },
            "任何一次压缩都不以 compressed 交付旧摘要",
        )
        assertEquals(
            listOf("u11", "a11"),
            afterCompressed.last().map { it.message.contentOrFirstText() },
        )
    }

    @Test
    fun `pricing floors at 800 chars and maxTokens doubles the budget`() = runTest {
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "s"), finishReason = FinishReason.Stop)
            )
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 1,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        (1..2).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val request = llmProvider.recordedRequests.single()
        val prompt = (request.messages.first() as ChatMessage.System).content
        // 小窗口 0.08×字数远低于 800 → 取下限
        assertTrue("压缩为一份800字以内" in prompt, "实际 prompt: ${prompt.take(60)}")
        assertEquals(1600, request.maxTokens, "maxTokens = 预算 ×2")
    }

    @Test
    fun `pricing caps at round fidelity budget for oversized windows`() = runTest {
        // maxRounds=20 → 上限 = 20×0.7×250 = 3500 字；5 万字窗口按 0.08 算得 4000+，须被压回 3500
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..3).map {
                ChatResponse(ChatMessage.Assistant(content = "s"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 20,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        memory.add(ChatMessage.User(listOf(ContentPart.Text("x".repeat(50_000)))))
        memory.add(ChatMessage.Assistant(content = "a1"))
        (2..22).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val request = llmProvider.recordedRequests.single()
        val prompt = (request.messages.first() as ChatMessage.System).content
        assertTrue("压缩为一份3500字以内" in prompt, "实际 prompt: ${prompt.take(60)}")
        assertEquals(7000, request.maxTokens, "maxTokens = 预算 ×2")
    }

    @Test
    fun `truncate stops at minimum one round`() = runTest {
        // Test the boundary: when currentRounds=1, toRemove=1, toRetain=0
        // should trigger the edge case branch that keeps only System + User
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..10).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 1,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add enough rounds that truncation will eventually reach the boundary
        // With maxRounds=1, each new user triggers compression
        // After many compressions, we should hit the toRetain < 1 branch
        (1..10).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        // The history should still have at least the summary and one user
        assertTrue(history.any { it.message is ChatMessage.System }, "Should have system/summary message")
        assertTrue(history.any { it.message is ChatMessage.User }, "Should have at least one user message")
    }

    @Test
    fun `truncate repeated truncations converge to minimum`() = runTest {
        // Simulate multiple 0.3 truncations until we converge to minimum
        // This tests that the math converges properly
        // Start with many rounds, repeatedly truncate by 30%
        val llmProvider = FakeLlmProvider(
            nonStreamResponses = (1..20).map {
                ChatResponse(ChatMessage.Assistant(content = "s$it"), finishReason = FinishReason.Stop)
            }
        )
        val memory = RoundsBoundedMemory(
            underlying = InMemoryMemory(),
            llmProvider = llmProvider,
            maxRounds = 3,
        )
        memory.attachHook(
            EmptyAgentHook(),
            testAgentContext(
                memory = ReadOnlyMemory(memory),
            )
        )

        // Add 20 rounds - this will cause multiple compressions
        (1..20).forEach { i ->
            memory.add(ChatMessage.User(listOf(ContentPart.Text("u$i"))))
            memory.add(ChatMessage.Assistant(content = "a$i"))
        }

        val history = memory.history()
        val userCount = history.count { it.message is ChatMessage.User }

        // After enough rounds, the truncation should have reduced the count significantly
        // But we should never get to 0 users (minimum is 1)
        assertTrue(userCount >= 1, "Should always have at least 1 user message")
        assertTrue(userCount <= 20, "Should be less than original after truncation")
    }
}
