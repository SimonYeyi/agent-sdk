package io.github.yeyi.agent.llm

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.isContextOverflow
import io.github.yeyi.agent.log.log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * 失败重试装饰器 —— 只对「重试有意义」的瞬时故障按同一请求重发，确定性失败直接上抛。
 *
 * 判据如下：
 * - [AgentException.LlmError] 且 `httpStatus == null`（传输层：连接失败、超时等）或 `httpStatus >= 500`
 *   （服务端瞬时故障）→ 重试；
 * - [AgentException.LlmError] 且 `httpStatus < 500`（400/401/403/429 等）→ 不重试：请求本身有问题
 *   或需等待远长于短退避的时间，重发只会再失败一次；
 * - 上下文溢出（[AgentException.ContextOverflow] 或消息命中溢出特征）→ 不重试：同一请求必然
 *   再次溢出，恢复（裁剪记忆后重建请求）是 ReActAgent 的职责；
 * - 其余异常（[AgentException.InvalidResponse]、未知异常等）→ 不重试，属确定性失败。
 *
 * 重试对调用方透明：不修改请求；相邻尝试间隔按梯度递增（默认 500ms、1s、2s），避免服务端瞬时故障
 * 期间密集重打；[chatStream] 仅当本次尝试尚未向收集方发出任何事件时重试 ——
 * 一旦发出过 [ChatResponseEvent]（文本增量或工具调用增量），重试会让收集方看到重复内容，直接上抛。
 *
 * @param delegate 被装饰的 provider
 * @param maxRetries 最大重试次数（不含首次尝试）；0 表示不重试
 * @param initialBackoff 第 1 次重试前的等待；第 n 次重试前的等待为 `initialBackoff * backoffFactor^(n-1)`
 * @param backoffFactor 退避梯度倍数（默认 2.0 即每次翻倍）；必须 >= 1.0
 */
public class RetryableLlmProvider(
    private val delegate: LlmProvider,
    private val maxRetries: Int = 3,
    private val initialBackoff: Duration = 500.milliseconds,
    private val backoffFactor: Double = 2.0,
) : LlmProvider {
    init {
        require(maxRetries >= 0) { "maxRetries must be >= 0: $maxRetries" }
        require(initialBackoff >= Duration.ZERO) { "initialBackoff must be >= 0: $initialBackoff" }
        require(backoffFactor >= 1.0) { "backoffFactor must be >= 1.0: $backoffFactor" }
    }

    override val name: String get() = delegate.name

    override suspend fun chat(request: ChatRequest): ChatResponse {
        var retries = 0
        while (true) {
            try {
                return delegate.chat(request)
            } catch (e: Throwable) {
                if (!shouldRetry(e) || retries >= maxRetries) throw e
                retries++
                val wait = backoffFor(retries)
                log.warn("llm call failed, retrying ($retries/$maxRetries) in $wait", e)
                delay(wait)
            }
        }
    }

    override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = flow {
        var retries = 0
        while (true) {
            var forwarded = 0
            try {
                delegate.chatStream(request).collect { event ->
                    forwarded++ // 先计数再转发：一旦发出去就收不回来，重试必须避开
                    emit(event)
                }
                return@flow
            } catch (e: Throwable) {
                if (forwarded > 0 || !shouldRetry(e) || retries >= maxRetries) throw e
                retries++
                val wait = backoffFor(retries)
                log.warn("llm stream failed before any event, retrying ($retries/$maxRetries) in $wait", e)
                delay(wait)
            }
        }
    }

    /** 第 [retry] 次重试（从 1 开始）前的等待：每多试一次，等待按 [backoffFactor] 放大。 */
    private fun backoffFor(retry: Int): Duration = initialBackoff * backoffFactor.pow(retry - 1)

    private fun shouldRetry(e: Throwable): Boolean = when {
        e is CancellationException -> false
        e.isContextOverflow() -> false
        e is AgentException.LlmError -> e.httpStatus?.let { it >= 500 } ?: true
        else -> false
    }
}
