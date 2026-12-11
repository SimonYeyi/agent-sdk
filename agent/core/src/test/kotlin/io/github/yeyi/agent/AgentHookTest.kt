package io.github.yeyi.agent

import io.github.yeyi.agent.fakes.EchoTool
import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.fakes.registryOf
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.llm.text
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.modality.DefaultModalityAdapter
import io.github.yeyi.agent.tool.ToolExecutionResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class AgentHookTest {

    /** 测试辅助：老风格 add(ChatMessage) 自动包装为 [MemoryEntry]。 */
    private suspend fun Memory.add(message: ChatMessage) {
        add(MemoryEntry(message))
    }

    private class RecordingHook : EmptyAgentHook() {
        val events: MutableList<String> = mutableListOf()
        override suspend fun onRunStarted(context: AgentContext) {
            events += "onRunStarted"
        }
        override suspend fun beforeLlmCall(
            context: AgentContext,
            request: ChatRequest,
        ): ChatRequest {
            events += "beforeLlmCall(${context.currentIteration})"
            return request
        }
        override suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse) {
            events += "afterLlmResponse(${context.currentIteration})"
        }
        override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? {
            events += "beforeToolCall(${call.name})"
            return null
        }
        override suspend fun afterToolCall(
            context: AgentContext,
            call: ToolCall,
            result: ToolExecutionResult,
            synthetic: Boolean,
            durationMs: Long,
        ): ToolExecutionResult {
            events += "afterToolCall(${call.name})"
            return result
        }
        override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) {
            events += "onRunCompleted(iter=${result.iterations})"
        }
        override suspend fun onRunCanceled(
            context: AgentContext,
            cause: kotlinx.coroutines.CancellationException,
        ) {
            events += "onRunCanceled(${cause.message})"
        }
    }

    @Test
    fun `hook receives events in correct order`() = runTest {
        val hook = RecordingHook()
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c1", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        agent.run(AgentQuery.text("hi")).awaitResult()
        assertEquals(
            listOf(
                "onRunStarted",
                "beforeLlmCall(1)",
                "afterLlmResponse(1)",
                "beforeToolCall(echo)",
                "afterToolCall(echo)",
                "beforeLlmCall(2)",
                "afterLlmResponse(2)",
                "onRunCompleted(iter=2)"
            ),
            hook.events
        )
    }

    @Test
    fun `runStream also fires all hooks in order`() = runTest {
        val hook = RecordingHook()
        val provider = FakeLlmProvider(
            streamScripts = listOf(
                listOf(
                    ChatResponseEvent.ToolCallDelta(id = "c1", name = "echo", argumentsDelta = ""),
                    ChatResponseEvent.ToolCallDelta(id = "c1", name = null, argumentsDelta = "{\"text\":\"x\"}"),
                    ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop)
                ),
                listOf(
                    ChatResponseEvent.ContentDelta("final"),
                    ChatResponseEvent.Done(usage = null, finishReason = FinishReason.Stop)
                )
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        agent.runStream(AgentQuery.text("hi")).awaitResult()
        assertEquals(
            listOf(
                "onRunStarted",
                "beforeLlmCall(1)",
                "afterLlmResponse(1)",
                "beforeToolCall(echo)",
                "afterToolCall(echo)",
                "beforeLlmCall(2)",
                "afterLlmResponse(2)",
                "onRunCompleted(iter=2)"
            ),
            hook.events
        )
    }

    @Test
    fun `beforeLlmCall return value is sent to provider`() = runTest {
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeLlmCall(
                context: AgentContext,
                request: ChatRequest,
            ): ChatRequest = request.copy(maxTokens = 321)
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )

        agent.run(AgentQuery.text("hi")).awaitResult()

        assertEquals(321, provider.recordedRequests.single().maxTokens)
    }

    @Test
    fun `internal context overflow retry does not duplicate LLM hooks`() = runTest {
        val hook = RecordingHook()
        // 第一次 chat() 抛 context overflow,触发 crop + 内部重试,第二次成功。
        // 关键不变量:重试收敛在 llmCallWithContextOverflowHandle 内部,对 hook 透明;
        // 1 次 ask 仍对应 1 对 beforeLlmCall/afterLlmResponse。
        val provider = object : LlmProvider {
            override val name: String = "overflow-then-ok"
            private var calls = 0
            override suspend fun chat(request: ChatRequest): ChatResponse {
                calls += 1
                if (calls == 1) throw AgentException.ContextOverflow("context length exceeded")
                return ChatResponse(
                    ChatMessage.Assistant(content = "recovered"),
                    finishReason = FinishReason.Stop,
                )
            }
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { /* not used */ }
        }
        // 预填历史,让 crop 的 truncate 有足够素材可裁剪
        // (单条非系统消息会触发 IllegalStateException,见 RoundsBoundedMemory.truncate 开头的守卫)。
        val memory = InMemoryMemory().apply {
            add(ChatMessage.User(listOf(ContentPart.Text("prev-1"))))
            add(ChatMessage.Assistant("prev-a-1"))
            add(ChatMessage.ToolResult("c0", "echo", listOf(ContentPart.Text("prev-r-1"))))
            add(ChatMessage.User(listOf(ContentPart.Text("prev-2"))))
            add(ChatMessage.Assistant("prev-a-2"))
            add(ChatMessage.ToolResult("c1", "echo", listOf(ContentPart.Text("prev-r-2"))))
        }
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = memory, modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        agent.run(AgentQuery.text("hi")).awaitResult()
        assertEquals(
            listOf(
                "onRunStarted",
                "beforeLlmCall(1)",
                "afterLlmResponse(1)",
                "onRunCompleted(iter=1)",
            ),
            hook.events,
        )
    }

    @Test
    fun `exception in hook does not crash agent`() = runTest {
        val throwingHook = object : EmptyAgentHook() {
            override suspend fun beforeLlmCall(
                context: AgentContext,
                request: ChatRequest,
            ): ChatRequest {
                throw RuntimeException("hook fail")
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = throwingHook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val result = agent.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("ok", result.message.content)
    }

    @Test
    fun `onRunFailed fires when agent throws`() = runTest {
        val errorHook = object : EmptyAgentHook() {
            val errors: MutableList<Throwable> = mutableListOf()
            override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
                errors += cause
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                )
            )
        )
        // maxIterations=1,浼氱珛鍒?emit Failed(MaxIterations)
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 1, hook = errorHook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        agent.run(AgentQuery.text("hi")).toList()
        assertTrue(errorHook.errors.size == 1)
    }

    @Test
    fun `exception in afterLlmResponse does not crash agent`() = runTest {
        val throwingHook = object : EmptyAgentHook() {
            override suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse) {
                throw RuntimeException("afterLlm fail")
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = throwingHook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val result = agent.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("ok", result.message.content)
    }

    @Test
    fun `exception in afterToolCall does not crash agent`() = runTest {
        val throwingHook = object : EmptyAgentHook() {
            override suspend fun afterToolCall(
                context: AgentContext,
                call: ToolCall,
                result: ToolExecutionResult,
                synthetic: Boolean,
                durationMs: Long,
            ): ToolExecutionResult {
                throw RuntimeException("afterTool fail")
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c1", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = throwingHook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val result = agent.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("final", result.message.content)
        assertEquals(1, result.iterationRecords.single().calls.size)
    }

    @Test
    fun `onRunFailed fires for LLM provider throw (not just MaxIterations)`() = runTest {
        val boom = AgentException.LlmError(RuntimeException("llm unavailable"))
        val errorHook = object : EmptyAgentHook() {
            val errors: MutableList<Throwable> = mutableListOf()
            override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
                errors += cause
            }
        }
        // Custom LLM provider that throws on first chat() call
        val provider = object : LlmProvider {
            override val name: String = "throwing"
            override suspend fun chat(request: ChatRequest): ChatResponse = throw boom
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { /* not used */ }
        }
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = errorHook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events = agent.run(AgentQuery.text("hi")).toList()
        assertTrue(events.last() is AgentEvent.Failed, "LLM throw must end with Failed: $events")
        assertEquals(1, errorHook.errors.size)
        assertSame(boom, errorHook.errors[0])
    }

    @Test
    fun `CancellationException does not trigger onRunFailed`() = runTest {
        val errorHook = object : EmptyAgentHook() {
            val errors: MutableList<Throwable> = mutableListOf()
            override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
                errors += cause
            }
        }
        // Custom LLM provider that throws CancellationException
        val provider = object : LlmProvider {
            override val name: String = "cancelling"
            override suspend fun chat(request: ChatRequest): ChatResponse =
                throw kotlinx.coroutines.CancellationException("cancelled")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { /* not used */ }
        }
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(), memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = errorHook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events = agent.run(AgentQuery.text("hi")).toList()
        assertTrue(events.last() is AgentEvent.Canceled, "cancel must end with Canceled: $events")
        // onRunFailed MUST NOT be called for cancellation
        assertEquals(0, errorHook.errors.size)
    }

    /**
     * 回归：失败分支的 hook 抛取消异常，终局仍必须是 Failed。
     *
     * 失败记录（error 助手消息）已落进记忆 —— 这一轮留下了失败的事实，
     * hook 处的取消不覆盖它。若这次取消被外抛，终局会落到兜底变成 Canceled，
     * 调用方拿不到原始异常，失败被静默吞掉。
     */
    @Test
    fun `cancellation thrown by onRunFailed hook still ends with Failed`() = runTest {
        val hook = object : EmptyAgentHook() {
            override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
                throw kotlinx.coroutines.CancellationException("hook cancelled")
            }
        }
        val boom = AgentException.LlmError(RuntimeException("llm unavailable"))
        val provider = object : LlmProvider {
            override val name = "throwing"
            override suspend fun chat(request: ChatRequest): ChatResponse = throw boom
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { /* not used */ }
        }
        val agent = ReActAgent(
            id = "test", persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events = agent.run(AgentQuery.text("hi")).toList()
        assertTrue(events.last() is AgentEvent.Failed, "hook 抛取消异常不得把终局改成 Canceled: $events")
        assertSame(boom, (events.last() as AgentEvent.Failed).cause)
    }

    /**
     * 取消走 onRunCanceled，不走 onRunFailed；cause 与 Canceled 事件同一个。
     */
    @Test
    fun `onRunCanceled fires on cancellation and carries the cause`() = runTest {
        val hook = RecordingHook()
        val provider = object : LlmProvider {
            override val name = "cancelling"
            override suspend fun chat(request: ChatRequest): ChatResponse =
                throw kotlinx.coroutines.CancellationException("cancelled")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { /* not used */ }
        }
        val agent = ReActAgent(
            id = "test", persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events = agent.run(AgentQuery.text("hi")).toList()
        assertEquals(
            listOf("onRunStarted", "beforeLlmCall(1)", "onRunCanceled(cancelled)"),
            hook.events,
        )
        assertTrue(events.last() is AgentEvent.Canceled)
    }

    /**
     * 取消态下 onRunCanceled 自己抛取消，不得跳过退场与 Canceled 事件。
     */
    @Test
    fun `cancellation thrown by onRunCanceled hook still ends with Canceled`() = runTest {
        val hook = object : EmptyAgentHook() {
            override suspend fun onRunCanceled(
                context: AgentContext,
                cause: kotlinx.coroutines.CancellationException,
            ) {
                throw kotlinx.coroutines.CancellationException("hook cancelled")
            }
        }
        val provider = object : LlmProvider {
            override val name = "cancelling"
            override suspend fun chat(request: ChatRequest): ChatResponse =
                throw kotlinx.coroutines.CancellationException("cancelled")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { /* not used */ }
        }
        val agent = ReActAgent(
            id = "test", persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events = agent.run(AgentQuery.text("hi")).toList()
        assertTrue(events.last() is AgentEvent.Canceled, "hook 抛取消不得吃掉 Canceled: $events")
        assertEquals("cancelled", (events.last() as AgentEvent.Canceled).cause.message)
    }

    /**
     * 回归：失败收尾阶段写错误记忆时撞上取消。
     *
     * 失败记录没落进记忆 —— 这一轮什么也没留下，终局必须转 Canceled（走
     * onRunCanceled），不得双发 Failed，也不得因 return 漏发终局。
     */
    @Test
    fun `cancellation while writing error memory diverts to Canceled`() = runTest {
        val hook = RecordingHook()
        val boom = AgentException.LlmError(RuntimeException("llm unavailable"))
        val provider = object : LlmProvider {
            override val name: String = "throwing"
            override suspend fun chat(request: ChatRequest): ChatResponse = throw boom
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow { /* not used */ }
        }
        // label == "error" 的写入抛取消：模拟 finishFailed 写错误记忆时外部取消到达
        val base = InMemoryMemory()
        val memory = object : Memory by base {
            override suspend fun add(entry: MemoryEntry) {
                if (entry.label == "error") {
                    throw kotlinx.coroutines.CancellationException("cancel during error write")
                }
                base.add(entry)
            }
        }
        val agent = ReActAgent(
            id = "test", persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = memory, modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events = agent.run(AgentQuery.text("hi")).toList()
        assertEquals(
            listOf("onRunStarted", "beforeLlmCall(1)", "onRunCanceled(cancel during error write)"),
            hook.events,
        )
        assertTrue(events.last() is AgentEvent.Canceled, "转取消后终局必须是 Canceled: $events")
        assertEquals(1, events.count { it is AgentEvent.Canceled }, "Canceled 必须恰好一次: $events")
        assertEquals(0, events.count { it is AgentEvent.Failed }, "不得双发 Failed: $events")
    }

    /**
     * runStream 与 run 走同一收口：取消时 onRunStarted → onRunCanceled 配对。
     */
    @Test
    fun `runStream fires onRunCanceled on cancellation`() = runTest {
        val hook = RecordingHook()
        val provider = object : LlmProvider {
            override val name: String = "cancelling"
            override suspend fun chat(request: ChatRequest): ChatResponse =
                throw kotlinx.coroutines.CancellationException("cancelled")
            override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> =
                flow { throw kotlinx.coroutines.CancellationException("cancelled") }
        }
        val agent = ReActAgent(
            id = "test", persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events = agent.runStream(AgentQuery.text("hi")).toList()
        assertEquals(
            listOf("onRunStarted", "beforeLlmCall(1)", "onRunCanceled(cancelled)"),
            hook.events,
        )
        assertTrue(events.last() is AgentEvent.Canceled, "runStream 取消必须以 Canceled 收尾: $events")
        assertEquals(1, events.count { it is AgentEvent.Canceled }, "Canceled 必须恰好一次: $events")
    }

    @Test
    fun `beforeToolCall returning non-null short-circuits tool execution but emits tool events`() = runTest {
        val shortCircuit = ToolExecutionResult.success("synthetic-from-hook")
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? {
                return shortCircuit
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c1", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val events2 = agent.run(AgentQuery.text("hi")).toList()
        // Short-circuited call still emits ToolCallStart/ToolCallEnd for event stream integrity.
        assertTrue(events2.any { it is AgentEvent.ToolCallStart }, "short-circuited call must emit ToolCallStart")
        assertTrue(events2.any { it is AgentEvent.ToolCallEnd }, "short-circuited call must emit ToolCallEnd")
    }

    @Test
    fun `beforeToolCall short-circuit still records the synthetic result into AgentResult`() = runTest {
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? =
                ToolExecutionResult.success("synthetic-from-hook")
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c1", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val result = agent.run(AgentQuery.text("hi")).awaitResult()
        // The synthetic result MUST land in iterationRecords (so AgentResult consumers see the call)
        // even though no events were emitted.
        assertEquals("synthetic-from-hook", result.iterationRecords.single().calls.single().result.parts.text)
    }

    @Test
    fun `beforeToolCall returning isError=true feeds synthetic error into memory`() = runTest {
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? =
                ToolExecutionResult.error("blocked by hook")
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c1", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val result = agent.run(AgentQuery.text("hi")).awaitResult()
        // The agent still completes (no throw). The synthetic error result is what the LLM saw.
        assertEquals("final", result.message.content)
        val record = result.iterationRecords.single().calls.single()
        assertEquals("blocked by hook", record.result.parts.text)
        assertTrue(record.result.isError)
    }

    @Test
    fun `afterToolCall return value overrides raw result`() = runTest {
        val rewritten = ToolExecutionResult.success("rewritten-by-hook")
        val hook = object : EmptyAgentHook() {
            override suspend fun afterToolCall(
                context: AgentContext,
                call: ToolCall,
                result: ToolExecutionResult,
                synthetic: Boolean,
                durationMs: Long,
            ): ToolExecutionResult = rewritten
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c1", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val result = agent.run(AgentQuery.text("hi")).awaitResult()
        // EchoTool normally returns JsonObject text; hook rewrote it.
        assertEquals("rewritten-by-hook", result.iterationRecords.single().calls.single().result.parts.text)
    }

    @Test
    fun `exception in beforeToolCall is swallowed and tool runs normally`() = runTest {
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? {
                throw RuntimeException("oops")
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    ChatMessage.Assistant(toolCalls = listOf(
                        ToolCall("c1", "echo", JsonObject(mapOf("text" to JsonPrimitive("x"))))
                    )),
                    finishReason = FinishReason.ToolCalls
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        val result = agent.run(AgentQuery.text("hi")).awaitResult()
        // exception in beforeToolCall 鈫?tool runs as if no hook short-circuited
        assertEquals("final", result.message.content)
        assertEquals(1, result.iterationRecords.single().calls.size)
    }

    @Test
    fun `metadata is shared between hooks`() = runTest {
        var capturedMetadata: Map<String, String>? = null
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeLlmCall(
                context: AgentContext,
                request: ChatRequest,
            ): ChatRequest {
                context.metadata["key"] = "value"
                return request
            }
            override suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse) {
                capturedMetadata = context.metadata
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop)
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        agent.run(AgentQuery.text("hi")).awaitResult()
        assertEquals("value", capturedMetadata?.get("key"))
    }

    /**
     * 回归：一轮迭代内的钩子点必须共用同一个 [AgentContext] 对象。
     *
     * [AgentContext.metadata] 是可变 map，KDoc 承诺"供后续 hooks 使用" ——
     * 若一轮迭代里各派生各的（模型钩子一份、工具钩子一份、终局钩子一份），
     * 钩子之间就传不了数据了，metadata 通道静默失效。
     */
    @Test
    fun `metadata flows across hook phases within one iteration`() = runTest {
        val seenMetadata = mutableMapOf<String, String?>()
        val llmContexts = mutableListOf<AgentContext>()
        val toolContexts = mutableListOf<AgentContext>()
        val completedContexts = mutableListOf<AgentContext>()
        val hook = object : EmptyAgentHook() {
            override suspend fun beforeLlmCall(
                context: AgentContext,
                request: ChatRequest,
            ): ChatRequest {
                llmContexts += context
                context.metadata["trace"] = "abc"
                return request
            }

            override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? {
                toolContexts += context
                seenMetadata["beforeToolCall"] = context.metadata["trace"]
                return null
            }

            override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) {
                completedContexts += context
                seenMetadata["onRunCompleted"] = context.metadata["trace"]
            }
        }
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    message = ChatMessage.Assistant(
                        content = "",
                        toolCalls = listOf(
                            ToolCall(
                                id = "c1",
                                name = "echo",
                                arguments = JsonObject(mapOf("text" to JsonPrimitive("x"))),
                            )
                        ),
                    ),
                    finishReason = FinishReason.ToolCalls,
                ),
                ChatResponse(ChatMessage.Assistant(content = "final"), finishReason = FinishReason.Stop),
            )
        )
        val agent = ReActAgent(
            id = "test",
            persona = AgentPersona(""), llmProvider = provider, toolRegistry = registryOf(EchoTool()),
            memory = InMemoryMemory(), modalityAdapter = DefaultModalityAdapter(null), maxMemoryRounds = 20, maxIterations = 5, hook = hook,
            dispatcher = StandardTestDispatcher(testScheduler)
        )
        agent.run(AgentQuery.text("hi")).awaitResult()

        // 两次迭代：第一轮出工具调用，第二轮收敛
        assertEquals(2, llmContexts.size)
        assertEquals(1, toolContexts.size)
        assertEquals(1, completedContexts.size)

        // metadata 跨钩子阶段可见（写于模型钩子，读于工具钩子与终局钩子）
        assertEquals("abc", seenMetadata["beforeToolCall"])
        assertEquals("abc", seenMetadata["onRunCompleted"])

        // 同一轮迭代内，钩子点拿到的是同一个对象
        assertSame(llmContexts[0], toolContexts[0])
        assertSame(llmContexts[1], completedContexts[0])
    }
}
