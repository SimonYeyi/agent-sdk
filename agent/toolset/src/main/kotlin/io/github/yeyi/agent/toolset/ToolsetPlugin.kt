package io.github.yeyi.agent.toolset

import io.github.yeyi.agent.capability.CapabilityPlugin
import io.github.yeyi.agent.tool.Tool

/**
 * Toolset 的接线模板 —— 统一委托模式（单一 `load_toolset` + 共享 `member_tool_delegate`）。
 *
 * 仅供 Toolset 模块内部 `toolsets(registry)` 扩展函数使用;
 * 外部调用方应直接使用扩展函数,不感知本类。
 *
 * [registry] 是只读组合表 —— 首次 `toolsets(...)` 安装插件，后续调用只向其追加来源，
 * 因此 MCP 等能力可以挂同一份 `load_toolset`，且各自表内的增删实时可见。
 */
internal class ToolsetPlugin internal constructor(
    internal val registry: CompositeToolsetRegistry,
) : CapabilityPlugin<Toolset, Unit, ToolsetContext>(registry, enableDelegateAdaptMode = true) {

    override fun contextFactory(): ToolsetContextFactory = ToolsetContextFactory()

    override fun auxiliaryTools(): List<Tool> = listOf(MemberToolDelegate(registry))
}
