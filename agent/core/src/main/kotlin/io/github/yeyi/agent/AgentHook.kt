package io.github.yeyi.agent

import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.log.log
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.tool.ToolExecutionResult
import kotlinx.coroutines.CancellationException

/**
 * Agent 生命周期回调。不提供默认实现（包括参数），保证下游正确感知修改。
 *
 * 契约:
 * 1. Hook 抛异常不影响主流程,会被 SDK 吞掉并 log
 * 2. Hook 不应阻塞/sleep,可能影响 agent 延迟
 * 3. Hook 不能修改 memory([AgentContext.memory] 是只读包装器,调用 add/clear 会抛异常)
 * 4. 调用顺序: onRunStarted → beforeLlmCall → afterLlmResponse → (beforeToolCall → afterToolCall)*
 *    → onRunCompleted / onRunFailed / onRunCanceled 三选一
 *    - beforeMemoryCompress → afterMemoryCompress (压缩或裁剪时,0 或多次;不压缩则不触发)
 *    - 与事件流的相对位置（指 Agent 内部的调用/入队顺序，不是收集方的观察顺序）：开始事件先入队
 *      再调 before hook，结束事件在 after hook 返回后才入队，携带其最终结果 ——
 *      [AgentEvent.ToolCallStart] → beforeToolCall → 执行 → afterToolCall → [AgentEvent.ToolCallEnd]；
 *      [AgentEvent.MemoryCompressing] → beforeMemoryCompress → afterMemoryCompress →
 *      [AgentEvent.MemoryCompressed]；整轮同理：[AgentEvent.Initial] → onRunStarted 开场，
 *      onRunCompleted / onRunFailed / onRunCanceled 之后发 [AgentEvent.Final] /
 *      [AgentEvent.Failed] / [AgentEvent.Canceled] 收尾。事件经通道异步投递，
 *      收集方的观察时刻取决于调度 —— 需要与执行严格同步的语义时用 hook，不要依赖事件的到达时机
 * 5. before 不保证有对应 after：执行中途抛异常时，已触发的 before 不会跟随 after，
 *    异常统一由 onRunFailed 收口，取消由 [onRunCanceled] 收口。例如：beforeLlmCall 之后
 *    LLM 调用抛非溢出异常、beforeMemoryCompress 之后摘要生成抛异常。工具是例外 ——
 *    工具执行的异常会被 ToolRegistry 转为 isError 结果，afterToolCall 与 ToolCallEnd
 *    仍会执行，只有取消才跳过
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
 * - onRunFailed 不接收 CancellationException(由结构化并发保证),取消走 [onRunCanceled]
 * - 工具执行错误若被 SDK 转换为 ToolExecutionResult(isError=true)不会触发 onRunFailed;只有真正
 *   抛出的异常才会触发
 *
 * 取消语义:
 * - onRunCanceled 接收取消异常,在 [AgentEvent.Canceled] 发出前调用;与 [onRunCompleted] /
 *   [onRunFailed] 三选一
 * - 本回调在 NonCancellable 上下文中执行: hook 内的挂起点不会因取消被打断,但此时 run
 *   已结束,应尽快返回,避免延迟 Canceled 事件送达
 * - 轮次在开场序列([AgentEvent.Initial] 入队 + [onRunStarted])之前被取消时只发 Canceled
 *   事件,不触发本回调。两种形态: 执行体从未启动(LAZY job 在派发前被取消); 执行体已启动
 *   但停在等链屏障(等待在途 feed 写入落盘)处被取消
 *
 * 终止语义:
 * - 已发出 [AgentEvent.Initial] 的轮次: onRunStarted 一次,终态三选一一次
 * - onRunCompleted 仅在成功完成时触发(对应 AgentResult 正常返回)
 *
 * v1 实现范围:
 * - `run` 与 `runStream` 均触发上述回调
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

    /**
     * 一轮 run 开始 —— 在本轮任何实际工作之前触发,适合开 tracing span、初始化
     * MDC / 计时器这类需要与执行严格同步的准备动作。
     *
     * 事件侧对应 [AgentEvent.Initial]: Initial 先入队,本回调随后执行。
     */
    public suspend fun onRunStarted(context: AgentContext)

    public suspend fun onRunCompleted(context: AgentContext, result: AgentResult)

    public suspend fun onRunFailed(context: AgentContext, cause: Throwable)

    /**
     * 一轮 run 被取消 —— 与 [onRunCompleted] / [onRunFailed] 三选一。
     *
     * @param cause 取消异常,与 [AgentEvent.Canceled] 携带的是同一个
     */
    public suspend fun onRunCanceled(context: AgentContext, cause: CancellationException)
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

    override suspend fun onRunStarted(context: AgentContext) {
    }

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

    override suspend fun onRunCanceled(
        context: AgentContext,
        cause: CancellationException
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
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        log.warn("${this::class.simpleName} hook exception", t)
        null
    }
}
