package io.github.yeyi.agent.config

import io.github.yeyi.agent.Agent.Shutdownable
import io.github.yeyi.agent.memory.Memory
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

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
    val provider: Provider,
    val maxIterations: Int = 20,
    val maxMemoryRounds: Int = 20,
    val tools: List<String>? = null,
    val toolsets: List<String>? = null,
    val skills: List<String>? = null,
    val subagents: List<String>? = null,
    val mcps: List<Mcp>? = null,
) {
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @JsonClassDiscriminator("name")
    public sealed interface Provider {
        public val baseUrl: String
        public val model: String
        public val apiKey: String

        @Serializable
        @SerialName("openai")
        public data class OpenAi(
            override val baseUrl: String,
            override val model: String,
            override val apiKey: String
        ) : Provider

        @Serializable
        @SerialName("anthropic")
        public data class Anthropic(
            override val baseUrl: String,
            override val model: String,
            override val apiKey: String
        ) : Provider
    }

    @Serializable
    public data class Mcp(
        val name: String,
        val description: String,
        val transport: Transport
    ) {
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
    }
}

/**
 * 快捷方法：解析出本定义的 [AgentScope] 并立即组装 agent。
 *
 * 缓存 `runtime.resolve(...)` 得到的 scope，是为了在 agent 运行期间继续调整运行时组件
 * （如向 `toolRegistry` 动态注册工具），改动下一轮请求即可见；需要另一个 agent 时重新
 * resolve，不要复用同一 scope 再次 [AgentScope.spawn]。
 *
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey），唯一性由调用方保证。
 * @param memory 会话记忆，本次 spawn 产出的 agent 独占
 * @param runtime 运行时上下文，只含可复用的运行时组件；解析时各注册表会复制给本 agent，
 * 之后 runtime 的增删需调用 [AgentRuntime.syncScopes] 才会补入（名单是边界）。名单为空
 * 表示禁用该类能力；名单中当前缺失的名字只告警，待后续同步补入。该便捷方法不保留 scope，
 * 因此不具备被动同步；需要时请持有 `runtime.resolve(...)` 的结果。
 * @return [SpawnedAgent]，可通过 [Shutdownable.shutdown] 永久关闭并回收资源
 */
public fun AgentDefinition.spawn(agentId: String, memory: Memory, runtime: AgentRuntime): SpawnedAgent =
    runtime.resolve(this, agentId, memory).spawn()
