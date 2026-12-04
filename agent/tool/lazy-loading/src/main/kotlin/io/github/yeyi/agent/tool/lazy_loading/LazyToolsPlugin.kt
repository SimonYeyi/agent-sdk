package io.github.yeyi.agent.tool.lazy_loading

import io.github.yeyi.agent.AgentPlugin
import io.github.yeyi.agent.AgentPluginContext
import io.github.yeyi.agent.capability.CapabilityRegistry

/**
 * lazy 工具装配插件 —— `lazyTools()` 的唯一登记点。
 *
 * 把入口的安装时机从「`lazyTools()` 调用时」推迟到「build 期」与「运行期注册时」：
 * - 登记不再按 level 视图是否为空决定，install 一定执行；
 * - install 时创建 [EntrypointInstaller]，已有内容的 level 立即安装入口；
 * - 同时把补装钩子挂到 [LazyToolRegistry.attachOnRegister]，此后 `register` 的 lazy 工具按 level 补装入口。
 *
 * 因此 `lazyTools()` 之后、`build()` 之前注册，以及 agent 运行期注册，都能拿到入口。
 */
internal class LazyToolsPlugin(
    private val registry: LazyToolRegistry,
) : AgentPlugin<Unit> {

    override val id: String = "lazy_tools"

    override fun configure(block: Unit.() -> Unit) = Unit

    override fun install(context: AgentPluginContext) {
        val installer = EntrypointInstaller(registry, context)
        registry.attachOnRegister(installer::onRegistered)
        installer.installReady()
    }
}

/**
 * 入口安装器：持有两个 level 的活视图、两个入口模板与共享的 [DynamicToolCaller]。
 *
 * 安装是幂等的（每个 level 至多一次），并在 [install] 上同步：`register` 可能来自任意线程，
 * 而 agent 会在每轮请求构建时读取工具表。补装建议安排在回合之间，避免与本轮请求快照交错；
 * 工具表自身的并发安全由实现方负责（默认实现已同步且保持插入顺序）。
 *
 * 生命周期：本实例经 [LazyToolRegistry.attachOnRegister] 被表强引用，而它持有
 * [AgentPluginContext]（含 persona / 工具表等装配期对象）——表的寿命就是这些对象的滞留时长。
 * 因此表必须与 agent 同生命周期，组装时不可传全局表或跨 agent 共享表。
 */
internal class EntrypointInstaller(
    registry: LazyToolRegistry,
    private val context: AgentPluginContext
) {
    private val dynamicToolCaller = DynamicToolCaller(registry)
    private val schemaView = LazyToolLevelView(registry, LazyTool.Level.SCHEMA)
    private val toolSearchView = LazyToolLevelView(registry, LazyTool.Level.TOOL)
    private val schemaPlugin = SchemaLazyPlugin(schemaView, dynamicToolCaller)
    private val toolSearchPlugin = ToolSearchPlugin(toolSearchView, dynamicToolCaller)
    private val installed = mutableSetOf<LazyTool.Level>()

    /** 为已有内容的 level 安装入口（等价于原先的「非空才安装」）。 */
    fun installReady() {
        LazyTool.Level.entries.forEach(::install)
    }

    /** 运行期钩子：新注册的 lazy 工具触发其 level 的补装。 */
    fun onRegistered(tool: LazyTool) {
        install(tool.level)
    }

    @Synchronized
    private fun install(level: LazyTool.Level) {
        if (level in installed) return
        val view = when (level) {
            LazyTool.Level.SCHEMA -> schemaView
            LazyTool.Level.TOOL -> toolSearchView
        }
        if (view.isEmpty()) return
        when (level) {
            LazyTool.Level.SCHEMA -> schemaPlugin.install(context)
            LazyTool.Level.TOOL -> toolSearchPlugin.install(context)
        }
        installed += level
    }
}

/**
 * [LazyTool] 的 level 读取视图 —— 不持有数据拷贝，[all]/[isEmpty] 实时过滤底层 registry。
 *
 * 非对称契约：仅 [all]/[isEmpty] 带 level 语义，其余方法直接委托底层 registry，
 * 不做 level 过滤或校验（如 register 任意 level 均成功，但 [all] 仅返回匹配项）。
 * 消费方只经由 [all] 与 [isEmpty]。
 */
internal class LazyToolLevelView(
    private val source: LazyToolRegistry,
    private val level: LazyTool.Level,
) : CapabilityRegistry<LazyTool, Unit, SchemaLazyContext> by source {

    private fun scoped(): List<LazyTool> = source.all().filter { it.level == level }

    override fun all(): List<LazyTool> = scoped()

    override fun isEmpty(): Boolean = scoped().isEmpty()
}
