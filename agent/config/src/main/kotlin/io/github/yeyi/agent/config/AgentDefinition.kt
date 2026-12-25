package io.github.yeyi.agent.config

import io.github.yeyi.agent.Agent.Shutdownable
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.mcp.HttpTransport
import io.github.yeyi.agent.mcp.Mcp
import io.github.yeyi.agent.mcp.McpClient
import io.github.yeyi.agent.mcp.StdioTransport
import io.github.yeyi.agent.providers.anthropic.AnthropicProvider
import io.github.yeyi.agent.providers.openai.OpenAiProvider
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonClassDiscriminator
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonPrimitive

@Serializable
public data class AgentDefinition(
    val name: String,
    val version: Int = 0,
    /** 角色描述，注入 [io.github.yeyi.agent.AgentPersona.role]。 */
    val persona: String? = null,
    /**
     * 附加行为指令/风格约束（如输出简明扼要），注入 [io.github.yeyi.agent.AgentPersona.instructions]。
     * 与 [persona] 分离：persona 回答「你是谁」，instructions 回答「你怎么做」。
     * 对 BossAgent 有效（角色由框架收敛，仅消费本字段）；空或 null 表示不附加。
     */
    val instructions: String? = null,
    /**
     * LLM provider 配置，两种形态（见 [LlmProvider]）：
     * - [LlmProvider.Ref]：引用形态，含名字与可选模型覆盖，从 [AgentRuntime.llmProviderRegistry]
     *   关联同名全局实例（按引用共享；带模型覆盖时由 scope 转发层注入请求，不派生实例）；
     * - [LlmProvider.Defined]：完整形态，内联厂商配置，本 agent 独享实例。
     *
     * null（缺省）表示使用 runtime 全局表的默认——注册顺序第一个
     * （[LlmProviderRegistry.getDefault]）。缺省不是「无 LLM」：全局表为空时 resolve
     * 仍 fail-fast。要指定默认是谁，就把该实例最先注册进全局表。
     */
    val provider: LlmProvider? = null,
    val maxIterations: Int = 20,
    val maxMemoryRounds: Int = 20,
    /**
     * 能力名单，与 [toolsets] / [skillBundles] / [subagents] 同构：null 表示全量跟随 runtime 表
     * （runtime 不提供则该 agent 也不提供）；空列表表示本 agent 不装该类通道；非空列表
     * 只跟随名单内的名字（未命中只告警，表保留待 update 补入）。
     */
    val tools: List<String>? = null,
    val toolsets: List<String>? = null,
    /**
     * 技能分组清单，两种条目可混排（见 [SkillBundle]）：
     * - [SkillBundle.Ref]：引用形态，只含名字，从 [AgentRuntime.skillBundleRegistry] 关联同名分组；
     * - [SkillBundle.Defined]：完整形态（名字 + 加载路径 + 可选 skills 白名单），与
     *   skill-bundles.json 条目同构，本 agent 独享。
     *
     * null 表示全量跟随全局注册表（按注册顺序合并所有分组，重名靠前优先）；空名单不装
     * skill 通道。与 'mcps' 一致：全量模式在 runtime 未提供全局表时得不到 skill 通道；
     * 引用名可由 [AgentRuntime.update] 补入。
     */
    val skillBundles: List<SkillBundle>? = null,
    val subagents: List<String>? = null,
    /**
     * MCP 清单，两种条目可混排（见 [Mcp]）：
     * - [Mcp.Ref]：引用形态，只含名字，从 [AgentRuntime.mcpRegistry] 关联同名全局配置，
     *   实例按引用共享，连接归 runtime；
     * - [Mcp.Defined]：完整形态，本 agent 独享，连接由 spawn 创建并负责关闭。
     *
     * null 表示全量跟随全局注册表；空名单不装 MCP 通道。与其他能力名单一致：
     * 全量模式在 runtime 未提供全局表时得不到 MCP 通道；非空名单恒建私有表
     * （承载完整形态条目），引用名可由 [AgentRuntime.update] 补入。与
     *   mcp-servers.json 条目同构，本 agent 独享。
     */
    val mcps: List<Mcp>? = null,
) {
    /**
     * LLM provider 条目 —— 双态：引用（名字 + 可选模型覆盖）或完整（名字 + 厂商配置）。
     *
     * JSON 里引用形态是字符串 `"my-gpt"` 或 `"my-gpt.gpt-4o"`（以第一个 `.` 分隔名字与
     * 覆盖模型）；完整形态是对象
     * `{"type": "openai", "name": "my-gpt", "baseUrl": ..., "model": ..., "apiKey": ...}`。
     * 引用条目从 [AgentRuntime.llmProviderRegistry] 关联同名全局配置。
     *
     * @see Ref 引用形态
     * @see Defined 完整形态
     */
    @Serializable(with = LlmProvider.Serializer::class)
    public sealed interface LlmProvider {
        /** 条目名字：引用形态即全局注册表里的名字；完整形态为用户自定义别名。 */
        public val name: String

        /**
         * 引用形态：关联全局同名配置。
         *
         * JSON 里是字符串，格式为 `name` 或 `name.model`，以**第一个 `.`** 为界：
         * - `name`：只引用全局 provider，不改其模型（[model] 为 null）；
         * - `name.model`：引用全局 provider 并覆盖模型，`.` 后的整段是 [model]
         *   （模型名本身可含 `.`，如 `gpt-4.5-preview`、`gemini-1.5-pro`）。
         *
         * [name] 是对 [LlmProviderRegistry] 全局同名实例的引用名。字符串形态用 `name.model` 点分隔，
         * 故「引用名不含 `.`」是点分隔语法的约定，而非运行时约束：注册表不校验 name，含点 name 的
         * provider 只能编程式引用、无法用字符串引用。反序列化按第一个 `.` 拆出 name 与 model；序列化
         * 时校验 [name] 不含 `.`（含点引用名序列化后无法无损还原，故 fail-fast）。[model] 非 null 时
         * resolve 仍返回全局同名共享实例，模型覆盖由 scope 转发层注入请求，其余连接配置沿用全局实例。
         */
        @Serializable
        public data class Ref(
            override val name: String,
            val model: String? = null,
        ) : LlmProvider

        /**
         * 完整形态：名字 + 厂商配置。JSON 里是带 `type` 判别符的对象。
         *
         * [name] 经 [toLlmProvider] 组装全局 [LlmProviderRegistry] 时是 [Ref] 的引用名，故与 [Ref] 一样
         * 不含 `.`（序列化/反序列化时校验）。
         */
        @OptIn(ExperimentalSerializationApi::class)
        @Serializable
        @JsonClassDiscriminator("type")
        public sealed interface Defined : LlmProvider {
            public val baseUrl: String
            public val model: String
            public val apiKey: String

            @Serializable
            @SerialName("openai")
            public data class OpenAi(
                override val name: String,
                override val baseUrl: String,
                override val model: String,
                override val apiKey: String,
            ) : Defined

            @Serializable
            @SerialName("anthropic")
            public data class Anthropic(
                override val name: String,
                override val baseUrl: String,
                override val model: String,
                override val apiKey: String,
            ) : Defined
        }

        /**
         * 把「引用字符串 / 完整对象」映射为双态条目的序列化器。
         * [Ref] 序列化为 JSON 字符串，[Defined] 序列化为带 `type` 判别符的 JSON 对象。
         */
        public object Serializer : KSerializer<LlmProvider> {
            override val descriptor: SerialDescriptor = buildClassSerialDescriptor("LlmProvider")

            override fun serialize(encoder: Encoder, value: LlmProvider) {
                require(encoder is JsonEncoder) { "LlmProvider only supports JSON serialization" }
                val element = when (value) {
                    is Ref -> {
                        requireValidName(value.name)
                        if (value.model == null) {
                            JsonPrimitive(value.name)
                        } else {
                            requireValidModel(value.model, value.name)
                            JsonPrimitive("${value.name}.${value.model}")
                        }
                    }

                    is Defined -> {
                        requireValidName(value.name)
                        encoder.json.encodeToJsonElement(Defined.serializer(), value)
                    }
                }
                encoder.encodeJsonElement(element)
            }

            override fun deserialize(decoder: Decoder): LlmProvider {
                require(decoder is JsonDecoder) { "LlmProvider only supports JSON deserialization" }
                val element = decoder.decodeJsonElement()
                return if (element is JsonPrimitive && element.isString) {
                    parseRef(element.content)
                } else {
                    decoder.json.decodeFromJsonElement(Defined.serializer(), element)
                        .also { requireValidName(it.name) }
                }
            }

            /** 校验引用名/定义名不含 `.`（点分隔语法要求，含点无法无损序列化还原）。 */
            private fun requireValidName(name: String) {
                require('.' !in name) { "LlmProvider name must not contain '.': '$name'" }
            }

            /** 校验引用形态的模型覆盖非空：空串会序列化成 `name.` 而无法无损还原，序列化与反序列化端对称 fail-fast。 */
            private fun requireValidModel(model: String, name: String) {
                require(model.isNotEmpty()) { "LlmProvider ref model must not be empty: '$name'" }
            }

            /** 解析引用字符串：`name` 或 `name.model`（按第一个 `.` 拆分）。 */
            private fun parseRef(raw: String): Ref {
                val dot = raw.indexOf('.')
                if (dot < 0) return Ref(raw)
                val name = raw.substring(0, dot)
                val model = raw.substring(dot + 1)
                requireValidModel(model, name)
                return Ref(name, model)
            }
        }
    }

    /**
     * MCP 条目 —— 3 态：引用（仅名字）或完整（名字 + 传输）。
     *
     * JSON 里引用形态是字符串 `"weather"`；完整形态是对象
     * `{"name": ..., "transport": {...}}`，与 mcp-servers.json 条目同构。
     * 引用条目从 [AgentRuntime.mcpRegistry] 关联同名全局配置。
     *
     * @see Ref 引用形态
     * @see Defined 完整形态
     */
    @Serializable(with = Mcp.Serializer::class)
    public sealed interface Mcp {
        /** 条目名字；引用形态即全局注册表里的名字。 */
        public val name: String

        /** 引用形态：仅名字，关联全局同名配置。JSON 里是字符串。 */
        @Serializable
        public data class Ref(override val name: String) : Mcp

        /**
         * 完整形态：名字 + 传输配置，本 agent 独享连接。
         * JSON 里是对象，结构与 mcp-servers.json 条目一致。
         **/
        @Serializable
        public data class Defined(
            override val name: String,
            val description: String,
            val transport: Transport
        ) : Mcp

        @Serializable
        public sealed interface Transport {
            @Serializable
            @SerialName("stdio")
            public data class Stdio(
                val command: String,
                val args: List<String> = emptyList(),
                val env: Map<String, String> = emptyMap(),
                val workingDirectory: String? = null
            ) : Transport

            @Serializable
            @SerialName("http")
            public data class Http(
                val url: String,
                val headers: Map<String, String> = emptyMap()
            ) : Transport
        }

        /**
         * 把「引用字符串 / 完整对象」映射为 3 态条目的序列化器。
         * [Ref] 序列化为 JSON 字符串，[Defined] 序列化为 JSON 对象。
         */
        public object Serializer : KSerializer<Mcp> {
            override val descriptor: SerialDescriptor = buildClassSerialDescriptor("Mcp")

            override fun serialize(encoder: Encoder, value: Mcp) {
                require(encoder is JsonEncoder) { "Mcp only supports JSON serialization" }
                val element = when (value) {
                    is Ref -> JsonPrimitive(value.name)
                    is Defined -> encoder.json.encodeToJsonElement(Defined.serializer(), value)
                }
                encoder.encodeJsonElement(element)
            }

            override fun deserialize(decoder: Decoder): Mcp {
                require(decoder is JsonDecoder) { "Mcp only supports JSON deserialization" }
                val element = decoder.decodeJsonElement()
                return if (element is JsonPrimitive && element.isString) {
                    Ref(element.content)
                } else {
                    decoder.json.decodeFromJsonElement(Defined.serializer(), element)
                }
            }
        }
    }

    /**
     * 技能分组条目 —— 双态：引用（仅名字）或完整（名字 + 加载路径 + 可选 skills 白名单）。
     *
     * JSON 里引用形态是字符串 `"cockpit"`；完整形态是对象
     * `{"name": ..., "path": ..., "skills": [...]}`，与 skill-bundles.json 条目同构。
     * 引用条目从 [AgentRuntime.skillBundleRegistry] 关联同名分组；完整形态内联声明本 agent
     * 独享（由路径加载器从 [Defined.path] 加载，缺省白名单时取目录下全部 skill）。
     *
     * @see Ref 引用形态
     * @see Defined 完整形态
     */
    @Serializable(with = SkillBundle.Serializer::class)
    public sealed interface SkillBundle {
        /** 条目名字；引用形态即全局注册表里的分组名。 */
        public val name: String

        /** 引用形态：仅名字，关联全局同名分组。JSON 里是字符串。 */
        @Serializable
        public data class Ref(override val name: String) : SkillBundle

        /**
         * 完整形态：名字 + 加载路径 + 可选 skills 白名单（缺省 = 目录下全部 skill）。
         * JSON 里是对象，结构与 skill-bundles.json 条目一致。
         */
        @Serializable
        public data class Defined(
            override val name: String,
            val path: String,
            val skills: List<String>? = null,
        ) : SkillBundle

        /**
         * 把「引用字符串 / 完整对象」映射为双态条目的序列化器。
         * [Ref] 序列化为 JSON 字符串，[Defined] 序列化为 JSON 对象。
         */
        public object Serializer : KSerializer<SkillBundle> {
            override val descriptor: SerialDescriptor = buildClassSerialDescriptor("SkillBundle")

            override fun serialize(encoder: Encoder, value: SkillBundle) {
                require(encoder is JsonEncoder) { "SkillBundle only supports JSON serialization" }
                val element = when (value) {
                    is Ref -> JsonPrimitive(value.name)
                    is Defined -> encoder.json.encodeToJsonElement(Defined.serializer(), value)
                }
                encoder.encodeJsonElement(element)
            }

            override fun deserialize(decoder: Decoder): SkillBundle {
                require(decoder is JsonDecoder) { "SkillBundle only supports JSON deserialization" }
                val element = decoder.decodeJsonElement()
                return if (element is JsonPrimitive && element.isString) {
                    Ref(element.content)
                } else {
                    decoder.json.decodeFromJsonElement(Defined.serializer(), element)
                }
            }
        }
    }
}

/**
 * 把完整形态的 LLM provider 条目转换为运行时 [LlmProvider] 实例。
 */
public fun AgentDefinition.LlmProvider.Defined.toLlmProvider(): LlmProvider = when (this) {
    is AgentDefinition.LlmProvider.Defined.OpenAi -> OpenAiProvider(
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model
    )

    is AgentDefinition.LlmProvider.Defined.Anthropic -> AnthropicProvider(
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model
    )
}

/**
 * 把完整形态的 MCP 条目转换为可注册的运行时 [Mcp] 实例。
 */
public fun AgentDefinition.Mcp.Defined.toMcp(): Mcp {
    val t = transport
    return object : Mcp() {
        override val name: String = this@toMcp.name
        override val description: String = this@toMcp.description
        override val client: McpClient = McpClient(
            when (t) {
                is AgentDefinition.Mcp.Transport.Stdio -> StdioTransport(
                    command = listOf(t.command) + t.args,
                    env = t.env,
                    workingDirectory = t.workingDirectory
                )

                is AgentDefinition.Mcp.Transport.Http -> HttpTransport(
                    endpoint = t.url,
                    httpHeaders = t.headers
                )
            }
        )
    }
}

/**
 * 快捷方法：解析出本定义的 [AgentScope] 并立即组装 agent。
 *
 * 缓存 `runtime.resolve(...)` 得到的 scope，是为了在 agent 运行期间继续调整运行时组件
 * （如向 `toolRegistry` 动态注册工具），改动下一轮请求即可见；需要另一个 agent 时重新
 * resolve，不要复用同一 scope 再次 [AgentScope.spawn]。
 *
 * @param runtime 运行时上下文，只含可复用的运行时组件；解析时各注册表会复制给本 agent，
 * 之后 runtime 的增删需调用 [AgentRuntime.update] 才会落到本 agent（名单是边界）。名单为空
 * 表示不装该类通道；名单中当前缺失的名字只告警，待后续同步补入（前提：resolve 时 runtime
 * 已提供该能力的表——表为 null 的通道不会再被 update 补建，只对新 resolve 的 agent 生效）。
 * 工具表恒有（空表即无工具）；MCP 非空名单恒建私有表，引用名可由 update 补入。spawn 产物存活期间
 * 自动接收同步（组装时登记、shutdown 时脱离），无需持有 scope；需要在 agent 运行期间
 * 动态调整注册表时才持有 `runtime.resolve(...)` 的结果。
 * 完整形态的 MCP 连接由本次 spawn 创建并负责关闭；引用形态关联全局注册表，实例按引用
 * 共享、连接归 runtime，spawn/shutdown 不关闭。
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey），唯一性由调用方保证。
 * @param memory 会话记忆，本次 spawn 产出的 agent 独占
 * @param model 初始实例级 model 覆盖：null 表示不指定，沿用定义中 [LlmProvider.Ref.model]
 *   （定义无覆盖则跟随基础 provider 默认）；非 null 时覆盖定义中的模型
 * @return [SpawnedAgent]，可通过 [Shutdownable.shutdown] 永久关闭并回收资源
 */
public fun AgentDefinition.spawn(
    runtime: AgentRuntime,
    agentId: String,
    memory: Memory,
    model: String? = null
): SpawnedAgent = runtime.resolve(this, agentId, memory, model).spawn()
