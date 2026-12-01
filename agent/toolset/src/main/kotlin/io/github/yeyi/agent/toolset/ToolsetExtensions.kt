package io.github.yeyi.agent.toolset

import io.github.yeyi.agent.AgentBuilder

/**
 * DSL — 将 [ToolsetRegistry] 中所有 Toolset 注册到 [AgentBuilder]。
 *
 * 与走 toolset 框架的其他 capability DSL（如 `mcps`）**可共存**：本 DSL 可重复调用,
 * 第二次起把注册表**追加**为只读来源 —— 最终仍只有一份
 * `load_toolset` + `member_tool_delegate`,所有 Toolset 挂在同一个组合表下。
 *
 * 追加只读意味着：之后向 [registry] 增删 Toolset，已构建的 Agent 下一轮请求即可见，
 * 且 Agent 自身的写入不会回落到它上面。
 *
 * Toolset 重名时抛 [IllegalArgumentException]（注册表层 fail-fast）。
 */
public fun AgentBuilder.toolsets(registry: ToolsetRegistry) {
    val existing = findPlugin(Toolset.CAPABILITY_TYPE) as? ToolsetPlugin
    if (existing == null) {
        plugin(ToolsetPlugin(CompositeToolsetRegistry(listOf(registry))))
    } else {
        existing.registry.append(registry)
    }
}
