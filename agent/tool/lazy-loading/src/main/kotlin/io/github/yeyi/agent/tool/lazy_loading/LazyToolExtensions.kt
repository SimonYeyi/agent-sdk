package io.github.yeyi.agent.tool.lazy_loading

import io.github.yeyi.agent.AgentBuilder

/**
 * 注册多个 [LazyTool] 到 Agent。
 *
 * 按 [LazyTool.level] 分流入口：
 * - [LazyTool.Level.SCHEMA] → `load_lazy_tool`（按名加载，返回参数 schema）
 * - [LazyTool.Level.TOOL] → `search_tool`（按描述搜索发现）+ `dynamic_tool_caller`
 *
 * 不拷贝数据：[registry] 是唯一事实源，入口持有它的 level 过滤视图（[LazyToolLevelView]），
 * [DynamicToolCaller] 持有 [registry] 本体 —— 之后向 [registry] 增删 LazyTool，三条路径
 * 全部实时生效，无需重建 Agent。
 *
 * 入口安装由 [LazyToolsPlugin] 负责，时机从「本方法调用时」推迟到「build 期 + 运行期注册时」：
 * - build 时已有内容的 level 立即安装入口；
 * - build 时为空、之后 [LazyToolRegistry.register] 的工具，其 level 的入口会在注册时补装，
 *   下一轮可见（因此 `lazyTools()` 之后、`build()` 之前注册也有效）；
 * - 两个入口共用同一个 [DynamicToolCaller] 实例。
 *
 * 入口只增不撤：[LazyToolRegistry.unregister] / [LazyToolRegistry.unregisterAll] 只改数据，
 * 不会撤回已安装的入口——某 level 被清空后入口仍留在工具表里，调用得到「未找到」类错误回执
 * （不会掀翻本轮）。[ToolRegistry][io.github.yeyi.agent.tool.ToolRegistry] 本身没有卸载通道，
 * 需要彻底移除入口只能重建 agent（新建 builder + 空表）。
 *
 * [registry] 必须与装配出的 agent 同生命周期：补装钩子挂在表上，钩子里的入口安装器持有
 * [io.github.yeyi.agent.AgentPluginContext]，后者含着装配期的 persona / 工具表等构件——表若比
 * agent 活得久（全局单例表、跨 agent 共享的表），agent 被回收后这些构件仍被表反向滞留。
 * 组装时不要传全局表：每个 agent 准备一张，跨 agent 复用的池请先 `copy()` 派生再传入
 * （直接传共享表还会在第二个 agent 装配时因钩子已存在而抛 [IllegalStateException]）。
 *
 * @param registry LazyTool 注册中心，含所有待注册的 LazyTool 实例
 */
public fun AgentBuilder.lazyTools(registry: LazyToolRegistry) {
    plugin(LazyToolsPlugin(registry))
}
