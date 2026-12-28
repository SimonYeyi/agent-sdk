package io.github.yeyi.agent.mcp

import io.github.yeyi.agent.toolset.ToolsetRegistry
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * MCP 服务注册表。
 *
 * 持有已注册的 [Mcp] 服务（作为一种特殊的 [io.github.yeyi.agent.toolset.Toolset]
 * 复用 toolset 框架的发现与代理调用能力）。条目始终存放在**本注册表私有的表**中,
 * 不接管、也不写入任何外部注册表 —— 外部组合方通过 [combineWith] 把它挂到自己的
 * Toolset 通道, 无需感知私有存储。
 *
 * 因为存储私有：`register` / `unregisterAll` 天然动态且互不串台；多个 McpRegistry
 * 可以并存于同一能力通道,注销时互不影响。
 *
 * **生命周期归创建者**：可以把同一实例交给多个 agent 共享；[unregisterAll] 是拥有者
 * 动作（清条目并关闭连接），agent 的 shutdown 不会代为调用。连接是懒建立的 ——
 * 只有首次 [McpClient] 调用才握手,所以 [unregisterAll] 也需对"从未启动"的客户端安全。
 *
 * `register` 时把 [clientInfo] 注入到每个 [Mcp] 实例的 [McpClient]。
 *
 * @param clientInfo 注入到每个 MCP 客户端的 [ClientInfo]。
 */
public class McpRegistry(internal val clientInfo: ClientInfo) {
    /** MCP 服务的私有存储 —— 永不被他方接管, 增删请走 [register] / [unregisterAll]。 */
    internal val toolsetRegistry: ToolsetRegistry = ToolsetRegistry()

    /**
     * 把 [registry] 与私有存储组合成一个只读视图（[registry] 在前,私有存储在后）。
     *
     * 不修改任何一方: 宿主后续向 [registry] 增删、或本注册表 [register] / [unregisterAll],
     * 都会实时反映到返回视图。宿主传入 null 时只暴露私有存储的只读视图。
     *
     * 两侧同名不同实例时，视图中 [ToolsetRegistry.all] 抛出 [IllegalArgumentException]
     * （能力清单每轮读 [ToolsetRegistry.all]，冲突不会活到派发）；组合本身不做预校验。
     */
    public fun combineWith(registry: ToolsetRegistry?): ToolsetRegistry =
        ToolsetRegistry(listOfNotNull(registry, toolsetRegistry))

    /**
     * 注册单个 [Mcp] 服务；名称重复抛 [IllegalArgumentException]。
     *
     * [clientInfo] 仅在实例尚未设置时注入：同一 [Mcp] 实例可被多个注册表共享注册
     * （如全局注册表与各 agent 私有表），首次注册注入的 clientInfo 不会被后续注册覆盖。
     */
    public fun register(mcp: Mcp) {
        mcp.client.clientInfo = mcp.client.clientInfo ?: clientInfo
        toolsetRegistry.register(mcp)
    }

    /** 批量注册 [Mcp] 服务。 */
    public fun register(mcps: Iterable<Mcp>) {
        mcps.forEach(::register)
    }

    /** 按名称查找已注册的 [Mcp];未命中或类型不符返回 null。 */
    public fun getOrNull(name: String): Mcp? = toolsetRegistry.getOrNull(name) as? Mcp

    /** 按名称查找已注册的 [Mcp];存储混有普通 Toolset 时,类型不符视为未注册。 */
    public fun get(name: String): Mcp =
        getOrNull(name) ?: throw NoSuchElementException("Mcp with name '$name' not found")

    /** 返回已注册的所有 [Mcp] 服务（注册顺序快照）。 */
    public fun all(): List<Mcp> = toolsetRegistry.all().filterIsInstance<Mcp>()

    /**
     * 按名移除本注册表登记的所有 Mcp 条目（只作用于私有表）,然后异步关闭所有连接。
     * 返回关闭协程的 [Job],调用方可 `join()` 等待。
     * 移除同步完成 —— 返回后 `load_toolset` / 派发路径均查不到已注销的 Mcp。
     *
     * 幂等:首次调用已把条目清空,后续重复调用 `all()` 为空,直接返回已完成的
     * no-op [Job],不重复启动关闭协程。
     */
    public fun unregisterAll(): Job = unregister(all().map { it.name })

    /**
     * 按名移除指定 Mcp 条目（只作用于私有表）；未命中的名字忽略,其余条目不动。
     *
     * [withClose] 为 true（默认）时在移除后异步关闭连接，返回关闭协程的 [Job]，调用方可
     * `join()` 等待 —— 宣告这些实例退役并回收其连接。调用方需保证它们确实退役（不在任何仍在使用的表里被沿用）
     *
     * [withClose] 为 false 时只摘名、不触碰连接，立即返回已完成的 no-op [Job] —— 用于同一
     * 实例被多处投影的场景：从某个 scope 私有表摘名只表示「本处不再使用」，连接是否
     * 关闭由拥有者按实例统一决定（close 是实例级动作，不是投影级动作）。
     */
    @OptIn(DelicateCoroutinesApi::class)
    public fun unregister(names: Iterable<String>, withClose: Boolean = true): Job {
        val targets = names.mapNotNull { toolsetRegistry.getOrNull(it) as? Mcp }
        if (targets.isEmpty()) return Job().also { it.complete() }
        targets.forEach { toolsetRegistry.unregister(it.name) }
        if (!withClose) return Job().also { it.complete() }
        return GlobalScope.launch {
            targets.forEach { runCatching { it.client.close() } }
        }
    }
}

/**
 * 复制出一个私有表：容器独立、[Mcp] 条目按引用共享（MCP 连接是有状态资源，不复制连接），
 * 之后向任一表增删登记关系互不影响；[clientInfo] 沿用源表。注意：因条目共享同一批实例，
 * 在副本上 [unregisterAll] / [unregister]（[unregister] 的 'withClose' 默认 true）仍会
 * 关闭原表也持有的连接——copy 隔离的是「登记关系」，不隔离「连接生命周期」。
 */
public fun McpRegistry.copy(): McpRegistry {
    val source = all()
    return McpRegistry(clientInfo).apply { register(source) }
}
