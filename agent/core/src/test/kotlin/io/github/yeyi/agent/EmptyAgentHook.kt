package io.github.yeyi.agent

import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.tool.ToolExecutionResult

/**
 * 测试用 [AgentHook] 骨架,提供全部回调的空实现。
 *
 * 用于让测试只覆盖关心的方法,其余委托给本类的 no-op,
 * 避免在每个 `object : AgentHook` 处重复全部空 override。
 */
internal open class EmptyAgentHook : AgentHook {
    override suspend fun beforeMemoryCompress(context: AgentContext) {
    }

    override suspend fun afterMemoryCompress(
        context: AgentContext,
        summary: Summary?,
        compressed: List<MemoryEntry>,
    ) {
    }

    override suspend fun beforeLlmCall(
        context: AgentContext,
        request: ChatRequest,
    ): ChatRequest = request

    override suspend fun afterLlmResponse(
        context: AgentContext,
        response: ChatResponse,
    ) {
    }

    override suspend fun beforeToolCall(
        context: AgentContext,
        call: ToolCall
    ): ToolExecutionResult? = null

    override suspend fun afterToolCall(
        context: AgentContext,
        call: ToolCall,
        result: ToolExecutionResult,
        synthetic: Boolean,
        durationMs: Long
    ): ToolExecutionResult = result

    override suspend fun onRunStarted(context: AgentContext) {
    }

    override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) {
    }

    override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
    }

    override suspend fun onRunCanceled(context: AgentContext, cause: kotlinx.coroutines.CancellationException) {
    }
}
