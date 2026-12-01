package io.github.yeyi.agent.mcp

import io.github.yeyi.agent.AgentBuilder
import io.github.yeyi.agent.toolset.toolsets

/**
 * 将 MCP 服务注册表挂载到 Agent Builder。
 *
 * 与 [io.github.yeyi.agent.toolset.toolsets] **可共存,且无先后要求** —— 本 DSL 把
 * [McpRegistry] 的存储作为只读来源追加到 toolset 组合表,两个 DSL 谁先谁后都只会安装
 * 一份 `load_toolset` + `member_tool_delegate`,普通 Toolset 与 MCP 服务同挂其下。
 *
 * 追加的是注册表本体而非快照：此后向 [McpRegistry] 注册/注销的 MCP 服务动态反映到
 * 已构建的 Agent,且不会写入 Agent 的可写层。
 *
 * 示例:
 * ```kotlin
 * val mcpRegistry = McpRegistry(ClientInfo("my-agent", "1.0")).apply {
 *     register(LiveScoreMcp(httpClient))
 *     register(CalculatorMcp())
 * }
 *
 * val agent = agent {
 *     llmProvider(OpenAiProvider(...))
 *     mcps(mcpRegistry)
 * }
 * ```
 */
public fun AgentBuilder.mcps(registry: McpRegistry) {
    toolsets(registry.toolsetRegistry)
}

/**
 * 便捷扩展 —— 跟随 `tools/list` 的 `nextCursor` 分页拉取该 MCP 服务的全部工具列表。
 *
 * 本扩展不做缓存，每次调用都会发起完整的分页请求。返回结果的 `nextCursor` 始终为 null。
 */
internal suspend fun McpClient.toolsList(): ListToolsResult {
    val allTools = mutableListOf<ToolDef>()
    var cursor: String? = null
    do {
        val result = listTools(cursor)
        allTools.addAll(result.tools)
        cursor = result.nextCursor
    } while (cursor != null)
    return ListToolsResult(tools = allTools)
}
