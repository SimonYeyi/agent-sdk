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
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.memory.shared.SharedMemoryConfig
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyTool
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BossAgentBuilderTest {

    private class RecordingHook : AgentHook {
        var llmCalls: Int = 0
        val observedAgentIds: MutableSet<String> = mutableSetOf()
        val toolNames: MutableSet<String> = mutableSetOf()

        override suspend fun beforeMemoryCompress(context: AgentContext) = Unit
        override suspend fun afterMemoryCompress(
            context: AgentContext,
            summary: Summary?,
            compressed: List<MemoryEntry>,
        ) = Unit
        override suspend fun beforeLlmCall(context: AgentContext, request: ChatRequest): ChatRequest {
            llmCalls++
            observedAgentIds += context.agentId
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
        override suspend fun onRunStarted(context: AgentContext) = Unit
        override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) = Unit
        override suspend fun onRunFailed(context: AgentContext, cause: Throwable) = Unit
        override suspend fun onRunCanceled(context: AgentContext, cause: kotlinx.coroutines.CancellationException) = Unit
    }

    private val echoTool = object : Tool {
        override val name: String = "echo"
        override val description: String = "echo"
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
            ToolExecutionResult.success("echoed")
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
    fun `boss id is generated when not set`() = runTest {
        val hook = RecordingHook()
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
            hook(hook)
            maxIterations(1)
        }

        boss.run(AgentQuery.text("hello")).toList()

        // worker 的 agentId 从 boss id 派生，它必须恒有值：没显式设置也要生一个 UUID
        val bossId = hook.observedAgentIds.single()
        assertEquals(bossId, UUID.fromString(bossId).toString())
        boss.shutdown()
    }

    @Test
    fun `worker agent ids are derived from the boss id`() = runBlocking {
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    message = ChatMessage.Assistant(
                        content = "",
                        toolCalls = listOf(
                            ToolCall(
                                id = "c1",
                                name = "publish_task",
                                arguments = buildJsonObject {
                                    put("query", "run echo")
                                    putJsonArray("tasks") {
                                        add(buildJsonObject {
                                            put("ref", "t1")
                                            put("selection", buildJsonObject {
                                                put("type", "tool")
                                                put("name", "echo")
                                            })
                                            put("task", "say hello")
                                        })
                                    }
                                },
                            )
                        ),
                    ),
                    finishReason = FinishReason.ToolCalls,
                ),
                ChatResponse(message = ChatMessage.Assistant(content = "已派发"), finishReason = FinishReason.Stop),
                ChatResponse(message = ChatMessage.Assistant(content = "worker done"), finishReason = FinishReason.Stop),
                ChatResponse(message = ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop),
            )
        )
        val hook = RecordingHook()
        val boss = bossAgent {
            id("boss-x")
            llmProvider(provider)
            memory(InMemoryMemory(), 20)
            lazyTools(LazyToolRegistry().apply { register(LazyTool(echoTool)) })
            hook(hook)
            maxIterations(5)
        }

        // tasksState 不回放（replay = 0）：先以 UNDISPATCHED 建订阅，再跑用户轮
        val workerTerminated = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000) { boss.tasksState.first { it.terminated } }
        }
        boss.run(AgentQuery.text("帮我跑 echo")).toList()
        val taskId = workerTerminated.await().tasks.single().taskId

        // 同一个 bossId 既给 boss 也给每个 worker：worker 的 agentId 由 bossId 与 taskId 派生，
        // 而不是另一个独立 UUID（否则日志对不回会话与任务）
        assertEquals(setOf("boss-x", "boss-x/worker/$taskId"), hook.observedAgentIds)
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

    @Test
    fun `boss shared memory config installs the tools on the inner agent`() = runTest {
        val hook = RecordingHook()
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
            hook(hook)
            sharedMemory(SharedMemoryConfig(Files.createTempDirectory("boss-shared-memory")))
            maxIterations(1)
        }

        boss.run(AgentQuery.text("hello")).toList()

        // 插件在 buildBoss 组装时安装，boss 的工具视图因此含两个共享记忆工具
        assertTrue(
            hook.toolNames.containsAll(setOf("load_shared_memory", "save_shared_memory")),
            "boss tools: ${hook.toolNames}",
        )
        boss.shutdown()
    }

    @Test
    fun `boss shared memory config reaches dispatched workers`() = runBlocking {
        val provider = FakeLlmProvider(
            nonStreamResponses = listOf(
                ChatResponse(
                    message = ChatMessage.Assistant(
                        content = "",
                        toolCalls = listOf(
                            ToolCall(
                                id = "c1",
                                name = "publish_task",
                                arguments = buildJsonObject {
                                    put("query", "run echo")
                                    putJsonArray("tasks") {
                                        add(buildJsonObject {
                                            put("ref", "t1")
                                            put("selection", buildJsonObject {
                                                put("type", "tool")
                                                put("name", "echo")
                                            })
                                            put("task", "say hello")
                                        })
                                    }
                                },
                            )
                        ),
                    ),
                    finishReason = FinishReason.ToolCalls,
                ),
                ChatResponse(message = ChatMessage.Assistant(content = "已派发"), finishReason = FinishReason.Stop),
                ChatResponse(message = ChatMessage.Assistant(content = "worker done"), finishReason = FinishReason.Stop),
                // 兜底：报告轮或 worker 多要一轮也不至于因响应耗尽抛 check
                ChatResponse(message = ChatMessage.Assistant(content = "ok"), finishReason = FinishReason.Stop),
            )
        )
        val boss = bossAgent {
            llmProvider(provider)
            memory(InMemoryMemory(), 20)
            lazyTools(LazyToolRegistry().apply { register(LazyTool(echoTool)) })
            sharedMemory(SharedMemoryConfig(Files.createTempDirectory("boss-shared-memory-workers")))
            maxIterations(5)
        }

        // tasksState 不回放（replay = 0）：先以 UNDISPATCHED 建订阅，再跑用户轮，
        // 同步点落在「本 round 所有任务都终态」，不用墙钟轮询
        val workerTerminated = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeout(10_000) { boss.tasksState.first { it.terminated } }
        }
        boss.run(AgentQuery.text("帮我跑 echo")).toList()
        workerTerminated.await()

        // 结构化区分 boss / worker：boss 的编排工具是 publish_task，worker 没有
        val workerRequests = provider.recordedRequests.filter { request ->
            request.tools.any { it.name == "load_shared_memory" } &&
                request.tools.none { it.name == "publish_task" }
        }
        assertTrue(
            workerRequests.isNotEmpty(),
            "no worker request; recorded tools: ${provider.recordedRequests.map { r -> r.tools.map { it.name } }}",
        )
        val tools = workerRequests.first().tools.map { it.name }
        assertTrue(
            tools.containsAll(setOf("load_shared_memory", "save_shared_memory")),
            "worker tools: $tools",
        )
        boss.shutdown()
    }
}
