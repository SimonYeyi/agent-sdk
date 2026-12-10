package io.github.yeyi.agent

import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.log.log
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.tool.ToolExecutionResult

/**
 * Agent 生命周期回调。不提供默认实现（包括参数），保证下游正确感知修改。
 *
 * 契约:
 * 1. Hook 抛异常不影响主流程,会被 SDK 吞掉并 log
 * 2. Hook 不应阻塞/sleep,可能影响 agent 延迟
 * 3. Hook 不能修改 memory([AgentContext.memory] 是只读包装器,调用 add/clear 会抛异常)
 * 4. 调用顺序: beforeLlmCall → afterLlmResponse → (beforeToolCall → afterToolCall)* → onRunCompleted
 *    - beforeMemoryCompress → afterMemoryCompress (压缩或裁剪时,0 或多次;不压缩则不触发)
 * 5. 记忆压缩的 before 不保证有对应 after：压缩过程中抛出非溢出异常（如摘要生成失败）时，
 *    只触发 beforeMemoryCompress，afterMemoryCompress 不会执行
 *
 * 工具调用拦截语义(v1.1):
 * - [beforeToolCall] 返回 `null` → 继续走真实工具执行
 * - [beforeToolCall] 返回非 `null` → 跳过真实工具,该返回值作为"合成结果"注入到 memory,
 *   模型下一轮看到的是 hook 决定的内容。屏蔽工具 = 返回 `isError = true` 的合成结果。
 *   短路时仍会发出 `ToolCallStart`/`ToolCallEnd` 事件并调用 [afterToolCall](synthetic=true),
 *   以保证事件流和 hook 生命周期的完整性。
 * - [afterToolCall] 拿到上一个 hook(或真实工具)的输出,返回的值作为最终结果回传给主流程,
 *   支持逐 hook 链式改写。短路场景下 `synthetic` 为 true,`durationMs` 反映的是真实耗时，可能接近 0。
 *
 * 错误语义:
 * - onRunFailed 在主流程 emit `Failed` 事件前调用;cause 为触发失败的原始 [Throwable]
 *   (可能是 [AgentException] 家族成员,也可能是任意其他异常,由调用方自行判型)
 * - onRunFailed 不接收 CancellationException(由结构化并发保证)
 * - 工具执行错误若被 SDK 转换为 ToolExecutionResult(isError=true)不会触发 onRunFailed;只有真正
 *   抛出的异常才会触发
 *
 * 终止语义:
 * - onRunCompleted 仅在成功完成时触发(对应 AgentResult 正常返回)
 * - 若需保证终止埋点,使用调用方的 try/finally 包装 agent.run,或依赖 onRunFailed 处理失败路径
 *
 * v1 实现范围:
 * - 仅 `run` 路径触发上述回调;`runStream` 在 v1.x 中暂不触发 hook(由 v1.1 任务补齐)
 *
 * 接入方式:
 * - ReActAgent 构造器只接受单个 [AgentHook](默认 agent 模块内部的空实现);如需挂载多个 hook,
 *   使用 `hook` 模块的 `HookPipeline` 组合
 */
public interface AgentHook {
    /**
     * 记忆即将被压缩或裁剪。
     *
     * 此刻尚未决定走哪条路径（摘要压缩 / 工具消息裁剪 / 整轮截断），
     * 所以不携带任何载荷；本次实际丢失了什么由 [afterMemoryCompress] 交付。
     * 以本回调开始的这次压缩可能以裁剪结束：压缩过程中上下文溢出会降级为裁剪，
     * 由 [afterMemoryCompress] 的 summary 是否为 null 体现。
     */
    public suspend fun beforeMemoryCompress(context: AgentContext)

    /**
     * 记忆压缩完成。
     *
     * 摘要压缩与工具消息裁剪 / 整轮截断共用这一个回调 —— 裁剪也是一种压缩，只是不产出摘要，
     * 调用方无需区分类型，只关心「这次压缩掉了什么」。
     * 当前完整的摘要列表可从 `context.memory.history()` 读取。
     *
     * @param summary 本次新生成的摘要。为 null 表示本次因上下文溢出只做了裁剪
     *   （压缩自身超限降级，或 LLM 调用超限后的直接裁剪）——这是 hook 侧判断
     *   上下文已溢出的唯一信号
     * @param compressed 本次被压缩掉的历史条目，按原时间序：被摘要替代的原文、被裁掉的工具消息
     *   或整轮。摘要列表自身的容量滑出不在此列 —— 旧摘要是压缩产物而非原文，
     *   其内容已在生成它的那次回调里以 [summary] 交付过
     */
    public suspend fun afterMemoryCompress(
        context: AgentContext,
        summary: Summary?,
        compressed: List<MemoryEntry>,
    )

    /**
     * LLM 调用前的请求改写点。
     *
     * @return 主流程将使用该返回值发起 LLM 调用。多个 hook 时按注册顺序链式改写。
     */
    public suspend fun beforeLlmCall(context: AgentContext, request: ChatRequest): ChatRequest
    public suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse)

    /**
     * 工具执行前的拦截点。
     * @return 非 null 表示跳过真实工具执行,把该返回值作为"合成结果"注入 memory;
     *         null 表示按正常流程执行工具。
     */
    public suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult?

    /**
     * 工具执行后的改写点。短路场景下仍会被调用作为生命周期关闭点。
     *
     * @param result 工具执行结果(或 hook 短路时的合成结果)
     * @param synthetic 为 true 表示该结果来自 hook 短路(工具未真实执行),
     *                 为 false 表示工具已真实执行
     * @param durationMs 工具执行耗时;短路时通常极小
     * @return 主流程将使用该返回值(可与原 result 不同)。多个 hook 时按注册顺序链式改写。
     */
    public suspend fun afterToolCall(
        context: AgentContext,
        call: ToolCall,
        result: ToolExecutionResult,
        synthetic: Boolean,
        durationMs: Long,
    ): ToolExecutionResult

    public suspend fun onRunCompleted(context: AgentContext, result: AgentResult)

    public suspend fun onRunFailed(context: AgentContext, cause: Throwable)
}

/**
 * 默认无操作的 AgentHook 实现。
 *
 * 标记 `internal` — 仅供 agent 模块内部作为"未挂载 hook"的占位实现
 */
internal object NoOpAgentHook : AgentHook {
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
        response: ChatResponse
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

    override suspend fun onRunCompleted(
        context: AgentContext,
        result: AgentResult
    ) {
    }

    override suspend fun onRunFailed(
        context: AgentContext,
        cause: Throwable
    ) {
    }
}

/**
 * 调用 hook 方法的统一异常隔离包装。
 *
 * 行为:
 * - [action] 正常完成 → 返回其结果(类型 [T])
 * - [action] 抛 [kotlinx.coroutines.CancellationException] → 原样抛出(尊重结构化并发)
 * - [action] 抛其他 [Throwable] → 被吞掉,通过 [io.github.yeyi.agent.log.Logging] 记一行 WARN,返回 `null`
 *
 * 返回类型 [T?] 让调用方在 hook 抛异常时统一处理 `null`(典型做法:fallback 到某个默认值)。
 * ReActAgent 对每个 hook 回调点都用此扩展,保证单个 hook 抛异常不会破坏 agent 主流程。
 *
 * 模块级 `internal` 可见:仅供 agent 模块内部使用。
 */
internal suspend inline fun <T> AgentHook.safeInvoke(
    crossinline action: suspend AgentHook.() -> T,
): T? {
    return try {
        action()
    } catch (t: kotlinx.coroutines.CancellationException) {
        throw t
    } catch (t: Throwable) {
        log.warn("${this::class.simpleName} hook exception", t)
        null
    }
}
