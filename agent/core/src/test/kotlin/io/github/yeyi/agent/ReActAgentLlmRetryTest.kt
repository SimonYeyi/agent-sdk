package io.github.yeyi.agent

import io.github.yeyi.agent.fakes.registryOf
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.RetryableLlmProvider
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.modality.DefaultModalityAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * LLM 调用重试的职责切分：普通异常重试由 [RetryableLlmProvider] 装饰器承担（此处经装饰器端到端
 * 验证，判据细节见 RetryableLlmProviderTest），ReActAgent 自身只保留上下文溢出裁剪重试与取消不重试。
 */
class ReActAgentLlmRetryTest {

    private fun agentOf(
        provider: LlmProvider,
        memory: InMemoryMemory = InMemoryMemory(),
        hook: AgentHook = EmptyAgentHook(),
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ) = ReActAgent(
        id = "test",
        persona = AgentPersona(""),
        llmProvider = provider,
        toolRegistry = registryOf(),
        memory = memory,
        modalityAdapter = DefaultModalityAdapter(null),
        maxMemoryRounds = 20,
        maxIterations = 5,
        hook = hook,
        dispatcher = dispatcher,
    )

    @Test
    fun `non-overflow failure is retried once and recovers`() = runTest {
        val provider = object : LlmProvider {
            override val name: String = "flaky"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse {
                calls++
                if (calls == 1) throw AgentException.LlmError(RuntimeException("boom"))
                return ChatResponse(ChatMessage.Assistant(content = "recovered"), finishReason = FinishReason.Stop)
            }

            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { }
        }
        val hook = object : EmptyAgentHook() {
            var before = 0
            var after = 0
            override suspend fun beforeLlmCall(context: AgentContext, request: ChatRequest): ChatRequest {
                before++
                return request
            }

            override suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse) {
                after++
            }
        }
        val agent = agentOf(RetryableLlmProvider(provider), hook = hook, dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.run(AgentQuery.text("hi")).toList()

        assertEquals(2, provider.calls, "失败一次后应重试一次")
        assertTrue(events.last() is AgentEvent.Final, "重试成功后正常终结：$events")
        // 重试对 hook 透明：一轮迭代仍是一对 beforeLlmCall / afterLlmResponse
        assertEquals(1, hook.before)
        assertEquals(1, hook.after)
    }

    @Test
    fun `non-overflow failure exhausts retries then fails`() = runTest {
        val boom = AgentException.LlmError(RuntimeException("llm unavailable"))
        val provider = object : LlmProvider {
            override val name: String = "always-failing"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse {
                calls++
                throw boom
            }

            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { }
        }
        val agent = agentOf(RetryableLlmProvider(provider), dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.run(AgentQuery.text("hi")).toList()

        assertEquals(4, provider.calls, "默认重试 3 次：首次 + 3 次重试，仍失败则 Failed 收口")
        val failed = events.last()
        assertTrue(failed is AgentEvent.Failed, "重试仍失败则 Failed 收口：$events")
        assertEquals(boom, failed.cause, "终局携带最后一次的原始异常")
    }

    @Test
    fun `non-overflow failure is not retried without decorator`() = runTest {
        val boom = AgentException.LlmError(RuntimeException("boom"))
        val provider = object : LlmProvider {
            override val name: String = "plain-failing"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse {
                calls++
                throw boom
            }

            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { }
        }
        val agent = agentOf(provider, dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.run(AgentQuery.text("hi")).toList()

        assertEquals(1, provider.calls, "普通异常重试已移交 RetryableLlmProvider，ReActAgent 不再重试")
        val failed = events.last()
        assertTrue(failed is AgentEvent.Failed, "直接 Failed 收口：$events")
        assertEquals(boom, failed.cause)
    }

    @Test
    fun `cancellation is never retried`() = runTest {
        val provider = object : LlmProvider {
            override val name: String = "canceling"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse {
                calls++
                throw CancellationException("user canceled")
            }

            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { }
        }
        val agent = agentOf(RetryableLlmProvider(provider), dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.run(AgentQuery.text("hi")).toList()

        assertEquals(1, provider.calls, "取消不得重试")
        assertTrue(events.last() is AgentEvent.Canceled, "取消仍以 Canceled 收口：$events")
    }

    @Test
    fun `stream failure before any delta is retried once`() = runTest {
        val provider = object : LlmProvider {
            override val name: String = "stream-fails-first"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse = error("not used")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow {
                calls++
                if (calls == 1) throw AgentException.LlmError(RuntimeException("boom"))
                emit(ChatResponseEvent.ContentDelta("ok"))
                emit(ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop))
            }
        }
        val agent = agentOf(RetryableLlmProvider(provider), dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.runStream(AgentQuery.text("hi")).toList()

        assertEquals(2, provider.calls, "未吐 delta 的流式失败可重试")
        assertTrue(events.last() is AgentEvent.Final, "重试成功后正常终结：$events")
        assertEquals(1, events.filterIsInstance<AgentEvent.TextDelta>().size, "重试不得让收集方看到重复文本")
    }

    @Test
    fun `stream failure after a delta is not retried`() = runTest {
        val provider = object : LlmProvider {
            override val name: String = "stream-fails-midway"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse = error("not used")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow {
                calls++
                emit(ChatResponseEvent.ContentDelta("partial"))
                throw AgentException.LlmError(RuntimeException("stream broke"))
            }
        }
        val agent = agentOf(RetryableLlmProvider(provider), dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.runStream(AgentQuery.text("hi")).toList()

        assertEquals(1, provider.calls, "已吐 delta 后重试会让收集方看到重复文本")
        assertTrue(events.last() is AgentEvent.Failed, "直接 Failed 收口：$events")
        assertEquals(
            listOf("partial"),
            events.filterIsInstance<AgentEvent.TextDelta>().map { it.text },
        )
    }

    @Test
    fun `stream context overflow after a delta is not retried`() = runTest {
        // 守卫提到 catch 顶部后对溢出分支同样生效：已吐 delta 后即使命中溢出也不得裁剪重试
        val provider = object : LlmProvider {
            override val name: String = "stream-overflow-midway"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse = error("not used")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow {
                calls++
                emit(ChatResponseEvent.ContentDelta("partial"))
                throw AgentException.ContextOverflow("context length exceeded")
            }
        }
        val agent = agentOf(provider, dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.runStream(AgentQuery.text("hi")).toList()

        assertEquals(1, provider.calls, "已吐 delta 后溢出也不得重试")
        val failed = events.last()
        assertTrue(failed is AgentEvent.Failed, "直接 Failed 收口：$events")
        assertTrue(failed.cause is AgentException.ContextOverflow, "终局携带原始溢出异常")
        assertEquals(
            listOf("partial"),
            events.filterIsInstance<AgentEvent.TextDelta>().map { it.text },
        )
    }

    @Test
    fun `context overflow stops when crop makes no progress`() = runTest {
        // 预置两条不带 turnId 的历史 User（非轮首）；本轮 query 拿到 turnId=1，历史只有 1 轮：
        // dropToolMessages 无工具消息可删，truncate 算得 toRetain=0 走“只留 System/User”分支，
        // 同样什么也裁不掉 → 再试也是同样的请求，必须终止而不是空转。
        val memory = InMemoryMemory()
        memory.add(MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("prev-1")))))
        memory.add(MemoryEntry(ChatMessage.User(listOf(ContentPart.Text("prev-2")))))
        val provider = object : LlmProvider {
            override val name: String = "always-overflow"
            var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse {
                calls++
                throw AgentException.ContextOverflow("context length exceeded")
            }

            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { }
        }
        val agent = agentOf(provider, memory = memory, dispatcher = StandardTestDispatcher(testScheduler))

        val events = agent.run(AgentQuery.text("hi")).toList()

        assertEquals(1, provider.calls, "裁剪无进展时不得继续重试")
        val failed = events.last()
        assertTrue(failed is AgentEvent.Failed, "以 Failed 收口：$events")
        assertTrue(failed.cause is AgentException.ContextOverflow, "终局携带原始溢出异常")
    }
}
