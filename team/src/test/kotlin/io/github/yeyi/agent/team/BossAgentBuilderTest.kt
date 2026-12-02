@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentQuery
import io.github.yeyi.agent.AgentResult
import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import io.github.yeyi.agent.tool.ToolRegistry
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BossAgentBuilderTest {

    private class RecordingHook : AgentHook {
        var llmCalls: Int = 0
        val toolNames: MutableSet<String> = mutableSetOf()

        override suspend fun beforeMemoryCompress(context: AgentContext, summaries: List<Summary>) = Unit
        override suspend fun afterMemoryCompress(context: AgentContext, summaries: List<Summary>) = Unit
        override suspend fun beforeLlmCall(context: AgentContext, request: ChatRequest): ChatRequest {
            llmCalls++
            toolNames += request.tools.map { it.name }
            return request
        }
        override suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse) = Unit
        override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? = null
        override suspend fun afterToolCall(
            context: AgentContext,
            call: ToolCall,
            result: ToolExecutionResult,
            synthetic: Boolean,
            durationMs: Long,
        ): ToolExecutionResult = result
        override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) = Unit
        override suspend fun onRunFailed(context: AgentContext, cause: Throwable) = Unit
    }

    @Test
    fun `bossAgent DSL builds successfully`() = runTest {
        val boss = bossAgent {
            llmProvider(
                FakeLlmProvider(
                    nonStreamResponses = listOf(
                        ChatResponse(
                            message = ChatMessage.Assistant(content = "test"),
                            finishReason = FinishReason.Stop,
                        )
                    )
                )
            )
            memory(InMemoryMemory(), 20)
            maxIterations(1)
        }

        val events = boss.run(AgentQuery.text("hello")).toList()
        assertTrue(events.isNotEmpty())
        boss.shutdown()
    }

    @Test
    fun `bossAgent hook observes inner agent LLM call`() = runTest {
        val recordingHook = RecordingHook()
        val boss = bossAgent {
            llmProvider(
                FakeLlmProvider(
                    nonStreamResponses = listOf(
                        ChatResponse(
                            message = ChatMessage.Assistant(content = "test"),
                            finishReason = FinishReason.Stop,
                        )
                    )
                )
            )
            memory(InMemoryMemory(), 20)
            hook(recordingHook)
            maxIterations(1)
        }

        boss.run(AgentQuery.text("hello")).toList()

        assertEquals(1, recordingHook.llmCalls)
        boss.shutdown()
    }

    @Test
    fun `boss sees shared tools but leaves the shared registry untouched`() = runTest {
        var sharedCalls = 0
        val sharedTool = object : Tool {
            override val name: String = "shared_tool"
            override val description: String = "shared"
            override val parametersSchema: ToolParameters = ToolParameters.Empty
            override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult {
                sharedCalls++
                return ToolExecutionResult.success("ok")
            }
        }
        val shared = ToolRegistry().apply { register(sharedTool) }
        val hook = RecordingHook()

        val boss = bossAgent {
            llmProvider(
                FakeLlmProvider(
                    nonStreamResponses = listOf(
                        ChatResponse(
                            message = ChatMessage.Assistant(
                                content = "",
                                toolCalls = listOf(
                                    ToolCall(id = "c1", name = "shared_tool", arguments = JsonObject(emptyMap()))
                                ),
                            ),
                            finishReason = FinishReason.ToolCalls,
                        ),
                        ChatResponse(
                            message = ChatMessage.Assistant(content = "done"),
                            finishReason = FinishReason.Stop,
                        ),
                    )
                )
            )
            memory(InMemoryMemory(), 20)
            hook(hook)
            tools(shared)
            maxIterations(3)
        }

        boss.run(AgentQuery.text("hello")).toList()

        // boss 的工具视图 = 本地编排工具 + 共享池
        assertTrue(hook.toolNames.containsAll(setOf("publish_task", "cancel_task", "shared_tool")))
        // 共享池工具真的被执行（dispatch 路由到 shared 层）
        assertEquals(1, sharedCalls)
        // 共享池只保留调用方自己的工具，可以直接交给 worker 或其他 agent
        assertEquals(setOf("shared_tool"), shared.all().map { it.name }.toSet())

        boss.shutdown()
    }
}
