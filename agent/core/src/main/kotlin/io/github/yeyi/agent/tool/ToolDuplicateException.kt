package io.github.yeyi.agent.tool

/**
 * 重复注册同名 [Tool] 时抛出。
 *
 * 通常在 Agent 构建期抛出（`AgentBuilder.tool(...)` / `ToolRegistry.register(...)` /
 * `AgentBuilder.build` 的合并校验）；若外部注册表在构建之后才加入重名工具，
 * 也会在组合注册表下一次读取（`CompositeToolRegistry.all()`）时抛出。
 * 它不是 [io.github.yeyi.agent.AgentException] 家族成员——那是运行期领域异常的根类型。
 */
public class ToolDuplicateException(
    public val toolName: String,
    public val existingNames: Collection<String>,
) : IllegalStateException("Duplicate tool name: '$toolName'. Existing: $existingNames")
