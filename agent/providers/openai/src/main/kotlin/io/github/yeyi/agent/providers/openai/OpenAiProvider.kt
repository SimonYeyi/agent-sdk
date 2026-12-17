package io.github.yeyi.agent.providers.openai

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.*
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.serialization.JsonConvertException
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * OpenAI API LLM Provider。
 *
 * 构造参数说明：
 * - [name] provider 别名，默认 "openai"。用于同协议族的不同实例判别
 * - [apiKey] OpenAI API Key（必填）
 * - [model] 模型名称，默认 [DEFAULT_MODEL]
 * - [baseUrl] API 地址，默认 [DEFAULT_BASE_URL]
 * - [thinking] 是否开启思考模式，默认 true。国内兼容厂商对"思考"的 wire 字段
 *   各不相同（`thinking` 对象 / `enable_thinking` / `reasoning_effort`），本 Provider
 *   在开启/关闭时统一带上各主流方言的对应配置，厂商识别哪个就用哪个。
 *   开启时 `thinking.type` 按模型名适配：MiniMax 只接受 "adaptive"（其余厂商为
 *   "enabled"）。按模型名而非 baseUrl 判断，是因为第三方网关转发时 baseUrl 是网关
 *   地址，模型名才会跟随 MiniMax 模型本身；显式传 false 则统一走 DISABLED。
 * - [httpConfigure] 可选的 HttpClient 配置函数，会与内部默认配置合并。
 *   内部核心配置（JSON 序列化、超时）会被强制覆盖，其余插件会被保留。
 *
 * 快捷构造：[official] 使用官方 endpoint 和默认配置。
 *
 * 示例：
 * ```
 * val provider = OpenAiProvider.official(apiKey = "sk-...")
 * // 显式关闭思考模式（DeepSeek R1 / Kimi K2 / QwQ 等默认思考的模型可省 token）
 * val provider2 = OpenAiProvider(
 *     apiKey = "sk-...",
 *     model = "deepseek-chat",
 *     baseUrl = "https://api.deepseek.com/v1",
 *     thinking = false,
 * )
 * ```
 */
public class OpenAiProvider(
    override val name: String = "openai",
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val thinking: Boolean = true,
    private val httpConfigure: (HttpClientConfig<*>.() -> Unit)? = null,
) : LlmProvider {
    private val httpClient: HttpClient by lazy {
        HttpClient(CIO) {
            httpConfigure?.invoke(this)
            // 非 2xx 不抛 Ktor 异常：由下方手动检查状态码，状态码以 LlmError(httpStatus) 结构化承载，
            // cause 只放响应体（不重复拼接 HTTP 前缀）
            expectSuccess = false
            installOrReplace(ContentNegotiation) {
                json(Json {
                    ignoreUnknownKeys = true
                    encodeDefaults = true
                    explicitNulls = false
                })
            }
            installOrReplace(HttpTimeout) {
                requestTimeoutMillis = 60_000
                socketTimeoutMillis = 60_000
            }
        }
    }

    override suspend fun chat(request: ChatRequest): ChatResponse {
        val model = request.model ?: this@OpenAiProvider.model
        val openAiReq = mapToOpenAi(
            model = model,
            request = request,
            stream = false,
            thinkingType = thinkingType(model, request.thinkingEnabled ?: thinking)
        )
        val resp: HttpResponse = try {
            httpClient.post("$baseUrl/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $apiKey")
                contentType(ContentType.Application.Json)
                setBody(openAiReq)
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            throw AgentException.LlmError(t)
        }
        if (!resp.status.isSuccess()) {
            // 读取错误体本身可能断流：按传输层失败处理（HTTP 状态未知，可重试）
            val body = try {
                resp.bodyAsText()
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                throw AgentException.LlmError(t)
            }
            throw AgentException.LlmError(RuntimeException(body), httpStatus = resp.status.value)
        }
        val parsed: OpenAiChatResponse = try {
            resp.body()
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            // 只有反序列化失败属响应格式错误（不重试）；读体阶段的 IO/超时属传输层故障，归 LlmError 重试
            if (t is JsonConvertException || t is SerializationException) {
                throw AgentException.InvalidResponse("OpenAI body parse: ${t.message}")
            }
            throw AgentException.LlmError(t)
        }
        return mapFromOpenAi(parsed)
    }

    override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = channelFlow {
        val model = request.model ?: this@OpenAiProvider.model
        val openAiReq = mapToOpenAi(
            model = model,
            request = request,
            stream = true,
            thinkingType = thinkingType(model, request.thinkingEnabled ?: thinking)
        )
        try {
            httpClient.preparePost("$baseUrl/chat/completions") {
                header(HttpHeaders.Authorization, "Bearer $apiKey")
                header(HttpHeaders.Accept, "text/event-stream")
                contentType(ContentType.Application.Json)
                setBody(openAiReq)
            }.execute { resp ->
                if (!resp.status.isSuccess()) {
                    throw AgentException.LlmError(RuntimeException(resp.bodyAsText()), httpStatus = resp.status.value)
                }
                val channel = resp.bodyAsChannel()
                val lineFlow = flow {
                    while (true) {
                        val line = channel.readLineStrict() ?: break
                        emit(line)
                    }
                }
                decodeOpenAiSseLines(lineFlow).collect { send(it) }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            if (t is AgentException) throw t
            throw AgentException.LlmError(t)
        }
    }

    /** 最终发送的 thinking 类型：thinking=false 统一走 [OpenAiThinkingType.DISABLED]；开启时 MiniMax 模型选 ADAPTIVE，其余选 ENABLED。 */
    private fun thinkingType(model: String, thinking: Boolean): OpenAiThinkingType =
        if (!thinking) OpenAiThinkingType.DISABLED
        else if (model.contains("minimax", ignoreCase = true)) OpenAiThinkingType.ADAPTIVE
        else OpenAiThinkingType.ENABLED


    public companion object {
        private const val DEFAULT_MODEL: String = "gpt-4o-mini"
        private const val DEFAULT_BASE_URL: String = "https://api.openai.com/v1"

        public fun official(
            apiKey: String,
            httpConfigure: (HttpClientConfig<*>.() -> Unit)? = null,
        ): OpenAiProvider = OpenAiProvider(
            apiKey = apiKey,
            model = DEFAULT_MODEL,
            baseUrl = DEFAULT_BASE_URL,
            httpConfigure = httpConfigure,
        )
    }
}
