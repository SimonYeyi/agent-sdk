package io.github.yeyi.agent.hook

import io.github.yeyi.agent.AgentResult
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.tool.ToolExecutionResult
import kotlinx.coroutines.CancellationException

/**
 * Agent 生命周期事件。
 */
public sealed interface AgentHookEvent : HookEvent {
    /**
     * 内存压缩前触发。
     *
     * 此刻尚未决定走哪条路径（摘要压缩 / 工具消息裁剪 / 整轮截断），故不携带载荷；
     * 本次实际压缩掉了什么由 [AfterMemoryCompress] 交付。
     * 压缩过程中上下文溢出会降级为裁剪，因此这次压缩可能以裁剪结束。
     */
    public data object BeforeMemoryCompress : AgentHookEvent

    /**
     * 内存压缩完成后触发（裁剪也是一种压缩，只是不产出摘要）。
     *
     * @param summary 本次新生成的摘要。为 null 表示因上下文溢出只做了裁剪
     *   （压缩自身超限降级，或 LLM 调用超限后的直接裁剪）
     * @param compressed 本次被压缩掉的条目（被摘要替代的原文、被裁掉的工具消息或整轮），
     *   按原时间序；摘要列表自身的容量滑出不在此列
     */
    public data class AfterMemoryCompress(
        val summary: Summary?,
        val compressed: List<MemoryEntry>,
    ) : AgentHookEvent

    /** 每次 LLM 调用前触发。 */
    public data class BeforeLlmCall(
        val request: ChatRequest
    ) : AgentHookEvent {
        override fun copyWith(newResult: Any): HookEvent =
            copy(request = newResult as ChatRequest)
    }

    /** 每次 LLM 响应后触发，response 含 LLM 本次回复内容。 */
    public data class AfterLlmResponse(
        val response: ChatResponse
    ) : AgentHookEvent

    /** 每次工具调用前触发，返回非 null 可短路真实工具执行。 */
    public data class BeforeToolCall(
        val toolCall: ToolCall
    ) : AgentHookEvent

    /**
     * 每次工具调用后触发。
     *
     * @param synthetic true 表示该结果为合成占位（BeforeToolCall Refuse 短路产生），false 为真实工具执行结果
     * @param durationMs 工具实际执行耗时
     */
    public data class AfterToolCall(
        val toolCall: ToolCall,
        val result: ToolExecutionResult,
        val synthetic: Boolean,
        val durationMs: Long
    ) : AgentHookEvent {
        override fun copyWith(newResult: Any): HookEvent =
            copy(result = newResult as ToolExecutionResult)
    }

    /** Agent 一轮 run 开始时触发。 */
    public data object RunStarted : AgentHookEvent

    /** Agent 成功完成时触发，对应 [AgentResult] 正常返回。 */
    public data class RunCompleted(
        val result: AgentResult
    ) : AgentHookEvent

    /** Agent 执行失败时触发，error 为触发失败的原始异常。 */
    public data class RunFailed(
        val error: Throwable
    ) : AgentHookEvent

    /**
     * Agent 一轮 run 被取消时触发。
     *
     * 与本事件同批回调在 NonCancellable 上下文中执行，应尽快返回，避免延迟终端事件。
     *
     * @param cause 取消异常，与 [io.github.yeyi.agent.AgentEvent.Canceled] 携带的是同一个
     */
    public data class RunCanceled(
        val cause: CancellationException
    ) : AgentHookEvent
}
