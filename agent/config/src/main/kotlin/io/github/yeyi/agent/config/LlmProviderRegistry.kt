package io.github.yeyi.agent.config

import io.github.yeyi.agent.llm.LlmProvider

/**
 * 全局 LLM provider 注册表。
 *
 * 持有已注册的 [LlmProvider] 运行时实例，按 [LlmProvider.name] 索引。[AgentDefinition.LlmProvider.Ref]
 * 引用条目在 resolve 时经此表按名关联实例（按引用共享）。
 *
 * 与 [io.github.yeyi.agent.mcp.McpRegistry] 不同：LLM 是无状态纯配置实例，不持有连接，故没有连接回收逻辑 ——
 * 注销只摘名、不触碰实例。条目存放在**本注册表私有的表**中，不接管、也不写入任何外部注册表。
 *
 * **生命周期归创建者**：同一实例可注册进多张表（如全局注册表与各 scope 私有表）；注销只摘本表条目。
 * 同一协议可注册多个实例：以不同 [LlmProvider.name] 区分，互不冲突。
 */
public class LlmProviderRegistry {
    /** provider 私有存储，按注册顺序保持。 */
    private val providers: LinkedHashMap<String, LlmProvider> = LinkedHashMap()

    /** 注册单个 [LlmProvider]；名字重复（且非同一实例）抛 [IllegalArgumentException]。 */
    public fun register(provider: LlmProvider) {
        val existing = providers[provider.name]
        require(existing == null || existing === provider) {
            "LlmProvider with name '${provider.name}' is already registered"
        }
        providers[provider.name] = provider
    }

    /** 批量注册 [LlmProvider]。 */
    public fun register(providers: Iterable<LlmProvider>) {
        providers.forEach(::register)
    }

    /** 按名字查找已注册的 [LlmProvider]；未命中返回 null。 */
    public fun getOrNull(name: String): LlmProvider? = providers[name]

    /** 按名字查找已注册的 [LlmProvider]；未命中抛 [NoSuchElementException]。 */
    public fun get(name: String): LlmProvider =
        getOrNull(name) ?: throw NoSuchElementException("LlmProvider with name '$name' not found")

    /**
     * 取默认 provider —— 注册顺序的第一个（[copy] 保序）。
     *
     * 默认是**顺序契约**而非名字契约：未指定 provider 的 [AgentDefinition] 在 resolve 时
     * 回退到这里，因此注册顺序即优先级，谁先注册谁当默认。
     * [unregister] 摘掉当前默认会让默认顺延到下一个（或变回 null）。
     *
     * 空表返回 null，由调用方决定如何失败：LLM 是运行必需组件，resolve 侧对「无默认」
     *  fail-fast，而不是在注册表里抛。
     */
    public fun getDefault(): LlmProvider? = providers.values.firstOrNull()

    /** 返回已注册的所有 [LlmProvider]（注册顺序快照）。 */
    public fun all(): List<LlmProvider> = providers.values.toList()

    /** 按名移除条目；未命中忽略。 */
    public fun unregister(name: String) {
        providers.remove(name)
    }
}

/**
 * 复制出一个私有表：条目按引用共享（LLM 是无状态实例，不复制），
 * 之后向任一表增删互不影响。
 */
public fun LlmProviderRegistry.copy(): LlmProviderRegistry {
    val source = all()
    return LlmProviderRegistry().apply { register(source) }
}
