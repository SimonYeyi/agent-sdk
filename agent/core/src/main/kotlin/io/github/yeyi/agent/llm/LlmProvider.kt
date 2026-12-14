package io.github.yeyi.agent.llm

import kotlinx.coroutines.flow.Flow

/**
 * Provider implementor contract for LLM backends.
 *
 * - [chat] returns a single [ChatResponse] (non-streaming).
 * - [chatStream] returns a [Flow] of [ChatResponseEvent] that MUST eventually emit exactly one
 *   terminal event:
 *     - [ChatResponseEvent.Done] on successful completion (carries `usage` and `finishReason` when available), or
 *     - [ChatResponseEvent.Error] on parse / protocol failure.
 * - Implementations SHOULD throw [io.github.yeyi.agent.AgentException] subtypes
 *   for transport / protocol errors rather than raw Ktor exceptions.
 * - For multi-tool-call streams, each tool call begins with a [ChatResponseEvent.ToolCallDelta]
 *   whose `name` is non-null (marking the start), followed by one or more continuation
 *   [ChatResponseEvent.ToolCallDelta] events. On continuation chunks `name` carries no meaning
 *   and consumers must ignore it (it may be null or repeat the first delta's value).
 *   Every [ChatResponseEvent.ToolCallDelta] carries a non-null `id` (enforced by type); providers
 *   are responsible for filling it on continuation chunks (the consumer trusts the id is stable).
 *   Upstream protocols guarantee the id on each tool call's first chunk / start block, so a missing
 *   one is a protocol violation and decoders fail fast (non-null assertion) instead of emitting an
 *   anonymous delta.
 */
public interface LlmProvider {
    public val name: String

    public suspend fun chat(request: ChatRequest): ChatResponse
    public fun chatStream(request: ChatRequest): Flow<ChatResponseEvent>

    /**
     * 模型可覆写能力（opt-in）。
     *
     * 实现本接口的 provider 能用同一份连接配置（baseUrl / apiKey / thinking / http 配置）
     * 派生出仅 'model' 不同的新实例，供「引用全局 provider 的同时指定不同模型」的配置形态使用。
     *
     * 调用方应先通过 `provider is LlmProvider.ModelOverridable` 探测能力，再调用 [withModel]；
     * 未实现本接口的 provider 不支持模型覆盖，应 fail-fast 而非静默忽略。
     */
    public interface ModelOverridable {
        /** 派生配置相同、仅模型不同的新 [LlmProvider]（原实例不变）。 */
        public fun withModel(model: String): LlmProvider
    }
}
