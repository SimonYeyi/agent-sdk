@file:OptIn(ExperimentalCoroutinesApi::class)

package io.github.yeyi.agent

import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.fakes.registryOf
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.modality.DefaultModalityAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FeedableTest {

    private fun TestScope.agentOf(
        provider: LlmProvider,
        mem: Memory,
        maxMemoryRounds: Int = 20,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher = StandardTestDispatcher(testScheduler),
        hook: AgentHook = NoOpAgentHook,
    ) = ReActAgent(
        id = "test",
        persona = AgentPersona(""),
        llmProvider = provider,
        toolRegistry = registryOf(),
        memory = mem,
        modalityAdapter = DefaultModalityAdapter(null),
        maxMemoryRounds = maxMemoryRounds,
        maxIterations = 5,
        dispatcher = dispatcher,
        hook = hook,
    )

    /**
     * 让 chat 挂起在 [gate] 上：run 启动即占槽、执行体在 LLM 处挂起，制造"活跃期"，
     * 用于断言 feed 拒绝对活跃期注入。
     */
    private class SuspendingLlmProvider(
        private val gate: CompletableDeferred<ChatResponse>,
    ) : LlmProvider {
        override val name: String = "suspending"
        override suspend fun chat(request: ChatRequest): ChatResponse = gate.await()
        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow {}
    }

    /**
     * 可挂起的 [Memory] 包装：命中已登记闸门的 label 在 delegate.add 之前挂起，
     * 用来制造「feed 写入在途 / 链式等待」的确定性时序；同时统计进入 add 的最大并发数，
     * 直接编码 memory 单写者不变量（并发写交错时 > 1）。
     */
    private class GatedMemory(private val delegate: InMemoryMemory) : Memory {
        private val releaseGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        private var activeAdds = 0
        var maxConcurrentAdds = 0
            private set

        /** 让 label 匹配的 add 在 delegate.add 之前挂起，返回放行闸门。 */
        fun gateOn(label: String): CompletableDeferred<Unit> {
            val release = CompletableDeferred<Unit>()
            releaseGates[label] = release
            return release
        }

        override suspend fun add(entry: MemoryEntry) {
            activeAdds++
            if (activeAdds > maxConcurrentAdds) maxConcurrentAdds = activeAdds
            try {
                entry.label?.let { releaseGates[it] }?.await()
                delegate.add(entry)
            } finally {
                activeAdds--
            }
        }

        override suspend fun history(): List<MemoryEntry> = delegate.history()

        override suspend fun rebuild(entries: List<MemoryEntry>) = delegate.rebuild(entries)
    }

    /** 记录开场与三终态回调次数的 hook：开场前取消不得触发任何回调。 */
    private class RecordingLifecycleHook : EmptyAgentHook() {
        var started = 0
            private set
        var completed = 0
            private set
        var failed = 0
            private set
        var canceled = 0
            private set

        override suspend fun onRunStarted(context: AgentContext) {
            started++
        }

        override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) {
            completed++
        }

        override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
            failed++
        }

        override suspend fun onRunCanceled(context: AgentContext, cause: CancellationException) {
            canceled++
        }
    }

    /** 取出 User 消息的纯文本拼接（用于断言落盘内容） */
    private fun MemoryEntry.userText(): String =
        (message as? ChatMessage.User)?.parts?.filterIsInstance<ContentPart.Text>()?.joinToString("") { it.text } ?: ""

    @Test
    fun `feed returns a joinable job when idle and writes the message into memory`() = runTest {
        val mem = InMemoryMemory()
        val agent = agentOf(
            FakeLlmProvider(
                nonStreamResponses = listOf(
                    ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
                )
            ),
            mem,
        )

        val job = agent.feed(AgentQuery.text("idle event"))
        assertNotNull(job, "idle feed should return a write job")
        job.join() // join 即确保写入协程落笔

        val written = mem.history().any { entry ->
            val msg = entry.message
            msg is ChatMessage.User &&
                    msg.parts.any { it is ContentPart.Text && it.text.contains("idle event") }
        }
        assertTrue(written, "fed message should be written into memory after joining the job")
    }

    @Test
    fun `fed message is visible in the next run's request`() = runTest {
        val mem = InMemoryMemory()
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val agent = agentOf(provider, mem)

        val fed = assertNotNull(agent.feed(AgentQuery.text("pre-fed context")))
        fed.join() // join 确保喂入消息已进 memory，再启动 run

        agent.run(AgentQuery.text("hi")).toList()

        val fedInRequest = provider.recordedRequests.first().messages
            .filterIsInstance<ChatMessage.User>()
            .flatMap { it.parts }
            .filterIsInstance<ContentPart.Text>()
            .any { it.text.contains("pre-fed context") }
        assertTrue(fedInRequest, "fed message should be included in the next run's first request")
    }

    @Test
    fun `feed returns null after shutdown instead of throwing`() = runTest {
        val mem = InMemoryMemory()
        val agent = agentOf(
            FakeLlmProvider(
                nonStreamResponses = listOf(
                    ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
                )
            ),
            mem,
        )

        agent.shutdown()
        assertNull(agent.feed(AgentQuery.text("after shutdown")))
    }

    @Test
    fun `feed refuses injection during an active run`() = runTest {
        val mem = InMemoryMemory()
        val gate = CompletableDeferred<ChatResponse>()
        val agent = agentOf(SuspendingLlmProvider(gate), mem)

        // run 启动即占槽（turnSlot 变为 Active），执行体在 LLM 处挂起，保持活跃期
        agent.run(AgentQuery.text("in-flight"))
        assertNull(agent.feed(AgentQuery.text("during-active")), "active run must refuse feed")

        // 释放挂起点，让回合正常收尾，避免测试结束仍有挂起协程残留
        gate.complete(ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop))
    }

    @Test
    fun `feed does not trigger compression, next run defers it into the turn`() = runTest {
        val mem = InMemoryMemory()
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "summary of fed"), finishReason = FinishReason.Stop),
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop),
            )
        )
        val agent = agentOf(provider, mem, maxMemoryRounds = 2)
        // 先有 2 轮完整对话（未超阈值）
        (1..2).forEach { i ->
            mem.add(MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("u$i"))), turnId = i.toLong()))
            mem.add(MemoryEntry(ChatMessage.Assistant(content = "a$i")))
        }

        (1..3).forEach { i ->
            val job = agent.feed(AgentQuery.text("fed-$i"))
            assertNotNull(job, "idle feed #$i should be accepted")
            job.join()
        }
        assertTrue(provider.recordedRequests.isEmpty(), "feed 越过 maxMemoryRounds 不应触发压缩 LLM 调用")
        assertEquals(7, mem.history().size)
        // feed 条目均不带 turnId，轮首仍是预填的两轮
        assertEquals(listOf(1L, 2L), mem.history().mapNotNull { it.turnId })

        // feed 不带 turnId 不推进轮数；轮内 query 拿到第 3 个 turnId：3 轮 > maxMemoryRounds=2，触发压缩
        agent.run(AgentQuery.text("hi")).toList()
        // 压缩后只保留最新一轮（含 feed 前缀），轮首仍是续号得到的 turnId=3
        assertEquals(listOf(3L), mem.history().mapNotNull { it.turnId })

        // 首次调用是轮内 query add 触发的压缩（先于 buildRequest），第二次才是本轮推理
        assertEquals(2, provider.recordedRequests.size)
        val firstTurnRequest = provider.recordedRequests[1]
        assertTrue(
            firstTurnRequest.messages.any {
                it is ChatMessage.System && it.content.contains("summary of fed")
            },
            "首个推理请求应携带轮内压缩产出的摘要"
        )
    }

    @Test
    fun `run waits for the in-flight feed chain before touching memory`() = runTest {
        val mem = InMemoryMemory()
        val gated = GatedMemory(mem)
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val agent = agentOf(provider, gated)

        val release = gated.gateOn("fed-early")
        val feedJob = assertNotNull(agent.feed(AgentQuery.text("fed-early", label = "fed-early")))
        advanceUntilIdle()
        assertFalse(feedJob.isCompleted, "feed 写入被闸门挡住，仍在途")
        assertTrue(mem.history().isEmpty(), "feed 被挡住，尚未落盘")

        val events = mutableListOf<AgentEvent>()
        val collector = launch { events += agent.run(AgentQuery.text("q")).toList() }
        advanceUntilIdle()

        // 等链屏障：run 必须停在 join 上 —— 未发 Initial、未写 query、未发 LLM 请求
        assertTrue(events.isEmpty(), "run 等链期间不应发出事件：$events")
        assertTrue(mem.history().isEmpty(), "run 等链期间不得先写 memory：${mem.history()}")
        assertTrue(provider.recordedRequests.isEmpty(), "run 等链期间不得先发 LLM 请求")

        release.complete(Unit)
        advanceUntilIdle()
        collector.join()

        assertEquals(1, provider.recordedRequests.size)
        val fedInRequest = provider.recordedRequests.single().messages
            .filterIsInstance<ChatMessage.User>()
            .flatMap { it.parts }
            .filterIsInstance<ContentPart.Text>()
            .any { it.text.contains("fed-early") }
        assertTrue(fedInRequest, "首个 LLM 请求必须已包含先落盘的 feed 消息")

        val userTexts = mem.history().filter { it.message is ChatMessage.User }.map { it.userText() }
        assertEquals(listOf("fed-early", "q"), userTexts, "feed 消息必须先于本轮 query 落盘")
        assertEquals(1, gated.maxConcurrentAdds, "feed 与轮次写入必须严格串行")
        assertEquals(1, events.count { it.isTerminal }, "正常终局恰一个：$events")
    }

    @Test
    fun `cancel while waiting on feed chain emits only Canceled and returns the in-flight tail`() = runTest {
        val mem = InMemoryMemory()
        val gated = GatedMemory(mem)
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val hook = RecordingLifecycleHook()
        val agent = agentOf(provider, gated, hook = hook)

        val releaseFirst = gated.gateOn("fed")
        val feedJob = assertNotNull(agent.feed(AgentQuery.text("fed", label = "fed")))
        advanceUntilIdle()
        assertFalse(feedJob.isCompleted, "第一笔 feed 被闸门挡住，仍在途")

        val events = mutableListOf<AgentEvent>()
        val collector = launch { events += agent.run(AgentQuery.text("q")).toList() }
        advanceUntilIdle()
        assertTrue(events.isEmpty(), "等链屏障期间不应发 Initial：$events")

        val turnJob = assertNotNull(agent.cancel(), "run 已占槽，cancel 必须返回 job")
        turnJob.join()
        advanceUntilIdle()
        collector.join()

        assertEquals(1, events.size, "等链取消只发唯一终局事件：$events")
        assertTrue(events.single() is AgentEvent.Canceled, "终局必须是 Canceled：$events")
        assertEquals(0, hook.started, "未越过开场序列，不应触发 onRunStarted")
        assertEquals(0, hook.canceled, "未越过开场序列，不应触发 onRunCanceled")
        assertEquals(0, hook.completed + hook.failed, "开场前取消不得触发其他终态 hook")
        assertTrue(provider.recordedRequests.isEmpty(), "等链取消不得进入 loop 发请求")

        // 链尾归还：第一笔 feed 仍在途，新 feed 必须排在其后（链尾丢失时它会立即落盘）
        val feedJob2 = assertNotNull(agent.feed(AgentQuery.text("after", label = "after")))
        advanceUntilIdle()
        assertTrue(mem.history().isEmpty(), "新 feed 必须等归还的在途链尾落盘")
        assertFalse(feedJob2.isCompleted)

        releaseFirst.complete(Unit)
        advanceUntilIdle()
        feedJob.join()
        feedJob2.join()

        assertEquals(listOf("fed", "after"), mem.history().filter { it.message is ChatMessage.User }.map { it.userText() })
        assertEquals(1, gated.maxConcurrentAdds, "memory 写入必须严格串行")
    }

    @Test
    fun `concurrent feeds are serialized FIFO along the tail chain`() = runTest {
        val mem = InMemoryMemory()
        val gated = GatedMemory(mem)
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val agent = agentOf(provider, gated)

        val releaseFirst = gated.gateOn("f1")
        val job1 = assertNotNull(agent.feed(AgentQuery.text("one", label = "f1")))
        advanceUntilIdle()
        assertFalse(job1.isCompleted)

        val releaseSecond = gated.gateOn("f2")
        val job2 = assertNotNull(agent.feed(AgentQuery.text("two", label = "f2")))
        val job3 = assertNotNull(agent.feed(AgentQuery.text("three", label = "f3")))
        advanceUntilIdle()

        // 链式等待：第一条还卡在闸门，后两条都不能进 add
        assertTrue(mem.history().isEmpty(), "后续 feed 必须等前一条链尾完成")
        assertEquals(1, gated.maxConcurrentAdds, "feed 之间不得并发写 memory")

        releaseFirst.complete(Unit)
        advanceUntilIdle()
        assertTrue(job1.isCompleted)
        assertFalse(job2.isCompleted, "第二条应接手闸门 f2 并挂起")
        assertFalse(job3.isCompleted, "第三条应等第二条链尾")
        assertEquals(listOf("one"), mem.history().filter { it.message is ChatMessage.User }.map { it.userText() })

        releaseSecond.complete(Unit)
        advanceUntilIdle()
        job1.join()
        job2.join()
        job3.join()

        assertEquals(listOf("one", "two", "three"), mem.history().filter { it.message is ChatMessage.User }.map { it.userText() })
        assertEquals(1, gated.maxConcurrentAdds, "memory 写入必须严格串行")
    }

    @Test
    fun `shutdown cancels an in-flight feed write and rejects further feeds`() = runTest {
        val mem = InMemoryMemory()
        val gated = GatedMemory(mem)
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val agent = agentOf(provider, gated)

        val release = gated.gateOn("inflight")
        val feedJob = assertNotNull(agent.feed(AgentQuery.text("inflight", label = "inflight")))
        advanceUntilIdle()
        assertFalse(feedJob.isCompleted, "feed 被闸门挡住，仍在途")

        agent.shutdown()
        feedJob.join()
        assertTrue(feedJob.isCancelled, "shutdown 应取消在途的 feed 写入 job")
        assertTrue(mem.history().isEmpty(), "被取消的写入不得落盘")
        assertNull(agent.feed(AgentQuery.text("after shutdown")), "shutdown 后 feed 返回 null")

        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(mem.history().isEmpty(), "放行后也不得再落盘")
    }
}
