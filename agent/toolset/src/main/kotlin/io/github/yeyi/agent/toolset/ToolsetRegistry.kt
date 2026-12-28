package io.github.yeyi.agent.toolset

import io.github.yeyi.agent.capability.CapabilityRegistry
import io.github.yeyi.agent.capability.DefaultCapabilityRegistry

/**
 * 工具集注册中心 — 管理多个 [Toolset]。
 *
 * 复用能力框架生成 `load_toolset`（委托模式）或 `toolset_<name>`（一一映射模式），
 * 配合 [MemberToolDelegate] 做成员 Tool 代理调用。
 *
 * 运行时只依赖本接口，因此实现可以是默认的可变表，也可以是多张表的只读组合
 * （见 internal 的 `CompositeToolsetRegistry`）。默认实现由 [ToolsetRegistry] 工厂函数构造。
 *
 * 与 Tool 注册表一样，读取方每轮实时读取 [all] / [getOrNull]，可实现“构建后注册、
 * 下一轮请求可见”的动态语义。
 *
 * 用法：
 * ```kotlin
 * val registry = ToolsetRegistry().apply {
 *     register(Toolset("weather", "天气工具集").apply { add(GetWeatherTool()) })
 *     register(Toolset("search", "搜索工具集").apply { add(WebSearchTool()) })
 * }
 *
 * val agent = agent {
 *     llmProvider(...)
 *     toolsets(registry)
 * }
 * ```
 */
public interface ToolsetRegistry : CapabilityRegistry<Toolset, Unit, ToolsetContext>

/** 构造默认实现：可注册、线程安全的内存表。 */
public fun ToolsetRegistry(): ToolsetRegistry = DefaultToolsetRegistry()

/**
 * 复制成一张独立的默认可写表：容器独立、[Toolset] 实例按引用共享。
 *
 * 之后向任一表增删互不影响。把共享注册表交给某个 agent 时，先 [copy] 再传入即可隔离写入。
 *
 * copy 把 [all] 的快照落进一张新的默认可写表，因此对非默认可写实现是「扁平化」：
 * 只读组合视图（多来源实时联动、只读保护）与自定义动态实现（构建后注册、下一轮可见）
 * 在副本上都不保留——副本只是一份静态快照，来源表的后续增删不再反映。
 */
public fun ToolsetRegistry.copy(): ToolsetRegistry {
    val source = all()
    return ToolsetRegistry().apply { register(source) }
}

/**
 * 构造只读组合视图：按 [registries] 顺序合并读取。
 *
 * 组合本身不可写 —— 写入请落到各自的来源表；它只负责把多张表的当前内容合并展示。
 * 各表运行期的增删实时反映到读取结果，重名抛 [IllegalArgumentException]。
 * 用于「一份能力通道同时展示多张来源表」的场景（如调用方 Toolset + MCP 私有表）。
 */
public fun ToolsetRegistry(registries: List<ToolsetRegistry>): ToolsetRegistry =
    CompositeToolsetRegistry(registries)

private class DefaultToolsetRegistry :
    ToolsetRegistry,
    CapabilityRegistry<Toolset, Unit, ToolsetContext> by DefaultCapabilityRegistry(
        Toolset.CAPABILITY_TYPE
    )

/**
 * 依次读取多张注册表，同名 Toolset 视为冲突，与单表 `register` 的 fail-fast 语义一致。
 *
 * 纯只读：内部不持可写表，`register` / `unregister*` 一律抛 [UnsupportedOperationException]。
 * 读取不缓存，各来源表运行期增删会自动反映到下一次读取。
 *
 * 重名冲突只在合并读取（[all]）时查：能力清单每轮都经 [all] 生成，冲突在请求发出前就会抛；
 * [getOrNull] 只做顺序解析，不重复校验。何时 fail-fast 由装配方决定
 * （与 [io.github.yeyi.agent.tool.ToolRegistry] 一致：`AgentBuilder.build()` 里调用一次 `all()`）。
 */
internal class CompositeToolsetRegistry(registries: List<ToolsetRegistry> = emptyList()) :
    ToolsetRegistry {
    override val capabilityType: String = Toolset.CAPABILITY_TYPE

    private val registries: MutableList<ToolsetRegistry> = registries.toMutableList()

    /** 追加一个只读来源；重复追加同一实例视为幂等，与其他来源重名则立即抛错。 */
    internal fun append(registry: ToolsetRegistry) {
        if (registries.any { it === registry }) return
        // 以当前合并视图为基准预检，校验失败时不落表。
        val known = all().associateBy { it.name }
        registry.all().forEach { toolset ->
            val existing = known[toolset.name]
            require(existing == null || existing === toolset) {
                "$capabilityType with name '${toolset.name}' is already registered"
            }
        }
        registries += registry
    }

    override fun register(capability: Toolset) {
        throw UnsupportedOperationException(
            "$capabilityType composite registry is read-only; register on the source registry instead"
        )
    }

    override fun register(capabilities: Iterable<Toolset>) {
        throw UnsupportedOperationException(
            "$capabilityType composite registry is read-only; register on the source registry instead"
        )
    }

    override fun all(): List<Toolset> {
        val merged = LinkedHashMap<String, Toolset>()
        registries.forEach { registry ->
            registry.all().forEach inner@{ toolset ->
                val existing = merged[toolset.name]
                // 同一实例被多个来源共享视为幂等，同名不同实例才是冲突。
                if (existing === toolset) return@inner
                require(existing == null) {
                    "$capabilityType with name '${toolset.name}' is already registered"
                }
                merged[toolset.name] = toolset
            }
        }
        return merged.values.toList()
    }

    override fun get(name: String): Toolset = getOrNull(name)
        ?: throw NoSuchElementException("$capabilityType with name '$name' not found")

    /**
     * 按来源顺序解析；不做重名校验（由 [all] 在每轮能力清单构建时兜住），冲突状态下返回靠前的来源。
     */
    override fun getOrNull(name: String): Toolset? =
        registries.firstNotNullOfOrNull { it.getOrNull(name) }

    override fun isEmpty(): Boolean = registries.all { it.isEmpty() }

    override fun unregister(name: String) {
        throw UnsupportedOperationException(
            "$capabilityType composite registry is read-only; unregister on the source registry instead"
        )
    }

    override fun unregisterAll() {
        throw UnsupportedOperationException(
            "$capabilityType composite registry is read-only; unregister on the source registry instead"
        )
    }
}
