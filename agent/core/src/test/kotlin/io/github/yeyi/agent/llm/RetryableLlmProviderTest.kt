package io.github.yeyi.agent.llm

import io.github.yeyi.agent.AgentException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * 重试判据：仅重试传输层失败（status == null）与 5xx；4xx、上下文溢出与其余确定性失败不重试；
 * 流式仅在尚未向收集方发出任何事件时才允许重试。
 */
class RetryableLlmProviderTest {

    private class FakeProvider(
        private val onChat: suspend (Int) -> ChatResponse = { error("not used") },
        private val onStream: (Int) -> Flow<ChatResponseEvent> = { flow { } },
    ) : LlmProvider {
        override val name: String = "fake"
        var chatCalls = 0
        var streamCalls = 0
        override suspend fun chat(request: ChatRequest): ChatResponse {
            chatCalls++
            return onChat(chatCalls)
        }

        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> {
            streamCalls++
            return onStream(streamCalls)
        }
    }

    private fun request() = ChatRequest(messages = listOf(ChatMessage.System("sys")))
    private fun ok() = ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
    private fun llmStatus(status: Int) =
        AgentException.LlmError(RuntimeException("error body"), httpStatus = status)

    @Test
    fun `transport failure without status is retried and recovers`() = runTest {
        val reset = AgentException.LlmError(RuntimeException("connection reset"))
        val provider = FakeProvider(onChat = { n -> if (n == 1) throw reset else ok() })

        val response = RetryableLlmProvider(provider).chat(request())

        assertEquals(2, provider.chatCalls)
        assertEquals("ok", response.message.content)
    }

    @Test
    fun `5xx is retried and recovers`() = runTest {
        val provider = FakeProvider(onChat = { n -> if (n == 1) throw llmStatus(503) else ok() })

        val response = RetryableLlmProvider(provider).chat(request())

        assertEquals(2, provider.chatCalls)
        assertEquals("ok", response.message.content)
    }

    @Test
    fun `4xx is not retried`() = runTest {
        for (status in listOf(400, 401, 403, 429)) {
            val provider = FakeProvider(onChat = { throw llmStatus(status) })

            val error = assertFailsWith<AgentException.LlmError> {
                RetryableLlmProvider(provider).chat(request())
            }

            assertEquals(status, error.httpStatus)
            assertEquals(1, provider.chatCalls, "HTTP $status 重试无意义，不得重试")
        }
    }

    @Test
    fun `context overflow is not retried`() = runTest {
        val overflow = AgentException.ContextOverflow("prompt is too long")
        val provider = FakeProvider(onChat = { throw overflow })

        val error = assertFailsWith<AgentException.ContextOverflow> {
            RetryableLlmProvider(provider).chat(request())
        }

        assertSame(overflow, error)
        assertEquals(1, provider.chatCalls, "溢出恢复由 ReActAgent 裁剪重建，装饰器不得重试")
    }

    @Test
    fun `invalid response and unknown exceptions are not retried`() = runTest {
        val invalid = FakeProvider(onChat = { throw AgentException.InvalidResponse("bad body") })
        assertFailsWith<AgentException.InvalidResponse> {
            RetryableLlmProvider(invalid).chat(request())
        }
        assertEquals(1, invalid.chatCalls)

        val unknown = FakeProvider(onChat = { throw IllegalStateException("weird") })
        assertFailsWith<IllegalStateException> {
            RetryableLlmProvider(unknown).chat(request())
        }
        assertEquals(1, unknown.chatCalls)
    }

    @Test
    fun `exhausted retries rethrow original exception`() = runTest {
        val boom = llmStatus(503)
        val provider = FakeProvider(onChat = { throw boom })

        val error = assertFailsWith<AgentException.LlmError> {
            RetryableLlmProvider(provider).chat(request())
        }

        assertSame(boom, error, "终局携带最后一次的原始异常")
        assertEquals(4, provider.chatCalls, "默认重试 3 次：首次 + 3 次重试")
    }

    @Test
    fun `retry backoff grows after each attempt`() = runTest {
        val times = mutableListOf<Long>()
        val provider = FakeProvider(onChat = {
            times += testScheduler.currentTime
            throw llmStatus(503)
        })

        assertFailsWith<AgentException.LlmError> {
            RetryableLlmProvider(provider).chat(request())
        }

        // 初始 500ms，每次翻倍：0 → +500 → +1000 → +2000
        assertEquals(listOf(0L, 500L, 1500L, 3500L), times, "每次重试前的等待应按梯度递增")
    }

    @Test
    fun `maxRetries zero disables retry`() = runTest {
        val provider = FakeProvider(onChat = { throw llmStatus(503) })

        assertFailsWith<AgentException.LlmError> {
            RetryableLlmProvider(provider, maxRetries = 0).chat(request())
        }

        assertEquals(1, provider.chatCalls)
    }

    @Test
    fun `cancellation is not retried`() = runTest {
        val provider = FakeProvider(onChat = { throw CancellationException("canceled") })

        assertFailsWith<CancellationException> {
            RetryableLlmProvider(provider).chat(request())
        }

        assertEquals(1, provider.chatCalls)
    }

    @Test
    fun `stream failure before any event is retried and recovers`() = runTest {
        val provider = FakeProvider(onStream = { n ->
            flow {
                if (n == 1) throw llmStatus(503)
                emit(ChatResponseEvent.ContentDelta("ok"))
                emit(ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop))
            }
        })

        val events = RetryableLlmProvider(provider).chatStream(request()).toList()

        assertEquals(2, provider.streamCalls, "尚未发出任何事件的流式失败可重试")
        assertEquals(
            listOf("ok"),
            events.filterIsInstance<ChatResponseEvent.ContentDelta>().map { it.text },
            "重试不得让收集方看到重复文本",
        )
        assertTrue(events.last() is ChatResponseEvent.Done)
    }

    @Test
    fun `stream after content delta is not retried`() = runTest {
        val provider = FakeProvider(onStream = {
            flow {
                emit(ChatResponseEvent.ContentDelta("partial"))
                throw llmStatus(503)
            }
        })

        assertFailsWith<AgentException.LlmError> {
            RetryableLlmProvider(provider).chatStream(request()).toList()
        }

        assertEquals(1, provider.streamCalls, "已发出过文本增量：重试会让收集方看到重复内容")
    }

    @Test
    fun `stream after tool call delta is not retried`() = runTest {
        val provider = FakeProvider(onStream = {
            flow {
                emit(ChatResponseEvent.ToolCallDelta(id = "call-1", name = "foo", argumentsDelta = "{}"))
                throw llmStatus(503)
            }
        })

        assertFailsWith<AgentException.LlmError> {
            RetryableLlmProvider(provider).chatStream(request()).toList()
        }

        assertEquals(1, provider.streamCalls, "工具调用增量同样属于已泄露事件")
    }

    @Test
    fun `stream context overflow is not retried`() = runTest {
        val provider = FakeProvider(onStream = {
            flow { throw AgentException.ContextOverflow("context length exceeded") }
        })

        assertFailsWith<AgentException.ContextOverflow> {
            RetryableLlmProvider(provider).chatStream(request()).toList()
        }

        assertEquals(1, provider.streamCalls)
    }

    @Test
    fun `stream 4xx is not retried`() = runTest {
        val provider = FakeProvider(onStream = { flow { throw llmStatus(401) } })

        assertFailsWith<AgentException.LlmError> {
            RetryableLlmProvider(provider).chatStream(request()).toList()
        }

        assertEquals(1, provider.streamCalls)
    }

    @Test
    fun `stream exhausted retries rethrow original exception`() = runTest {
        val boom = llmStatus(503)
        val provider = FakeProvider(onStream = { flow { throw boom } })

        val error = assertFailsWith<AgentException.LlmError> {
            RetryableLlmProvider(provider).chatStream(request()).toList()
        }

        assertSame(boom, error)
        assertEquals(4, provider.streamCalls, "流式默认同样重试 3 次")
    }

    @Test
    fun `name delegates to wrapped provider`() {
        assertEquals("fake", RetryableLlmProvider(FakeProvider()).name)
    }
}
