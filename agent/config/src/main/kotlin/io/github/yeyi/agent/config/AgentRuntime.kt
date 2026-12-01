package io.github.yeyi.agent.config

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

/**
 * Agent 运行时上下文：进程/应用级共享的组件注册表与运行时注入项。
 *
 * 只装「可复用的运行时组件」：同一份 runtime 可 spawn 多个 agent，[resolver] 把它与
 * [AgentDefinition] 解析成单个 agent 的 [AgentScope]。
 *
 * 会话记忆与 agent 身份属于单个 agent 实例，不在此列——二者由
 * [io.github.yeyi.agent.config.spawn] 的 agentId / memory 参数传入，解析后落在 [AgentScope] 上。
 *
 * @param toolRegistry 工具注册表
 * @param lazyToolRegistry 延迟加载工具注册表
 * @param toolsetRegistry 工具集注册表
 * @param skillRegistry 技能注册表
 * @param subagentRegistry 子代理注册表
 * @param hook 运行时观察/介入 hook，null 表示不挂（AgentBuilder 默认空操作）
 * @param modalityAdapter 历史消息 media 可见性适配器，null 表示默认策略（取 memory 归档）
 */
public class AgentRuntime(
    public val toolRegistry: ToolRegistry? = null,
    public val lazyToolRegistry: LazyToolRegistry? = null,
    public val toolsetRegistry: ToolsetRegistry? = null,
    public val skillRegistry: SkillRegistry? = null,
    public val subagentRegistry: SubagentRegistry? = null,
    public val hook: AgentHook? = null,
    public val modalityAdapter: ModalityAdapter? = null
) {
    /** 创建解析器：把 [AgentDefinition] 解析成单个 agent 的 [AgentScope]。 */
    public fun resolver(): AgentResolver = AgentResolver(this)
}
