package io.github.yeyi.agent.config

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

/**
 * 单个 agent 的实例作用域：由 [AgentResolver] 解析出的运行时组件，加上本次 spawn 的
 * 身份（[agentId]）与会话记忆（[memory]）。
 *
 * 只读；同一 [AgentRuntime] 解析出的不同 scope 相互独立（注册表为各自副本，元素按引用共享）。
 *
 * **注意**：这里的 scope 指依赖注入的作用域，与协程
 * [kotlinx.coroutines.CoroutineScope] 无关。
 *
 * @param agentId agent 身份标识，典型取值为会话唯一标识（session.uniqueKey）
 * @param memory 会话记忆，本次 spawn 产出的 agent 独占
 * @param llmProvider 本次 spawn 使用的 LLM provider
 * @param toolRegistry 工具注册表
 * @param lazyToolRegistry 延迟加载工具注册表
 * @param toolsetRegistry 工具集注册表
 * @param skillRegistry 技能注册表
 * @param subagentRegistry 子代理注册表
 * @param mcpRegistry MCP 注册表；由本 spawn 从 definition 创建时，其关闭也由 spawn 负责
 * @param hook 运行时观察/介入 hook
 * @param modalityAdapter 历史消息 media 可见性适配器
 */
public class AgentScope(
    public val agentId: String,
    public val memory: Memory,
    public val llmProvider: LlmProvider,
    public val toolRegistry: ToolRegistry? = null,
    public val lazyToolRegistry: LazyToolRegistry? = null,
    public val toolsetRegistry: ToolsetRegistry? = null,
    public val skillRegistry: SkillRegistry? = null,
    public val subagentRegistry: SubagentRegistry? = null,
    public val mcpRegistry: McpRegistry? = null,
    public val hook: AgentHook? = null,
    public val modalityAdapter: ModalityAdapter? = null
)
