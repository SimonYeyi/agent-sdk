package io.github.yeyi.agent.config

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

/**
 * Agent 运行时上下文：应用级组件注册表与运行时注入项。
 *
 * 只装「可复用的运行时组件」：[resolve] 把它与 [AgentDefinition] 解析成单个 agent 的
 * [AgentScope]；解析时各注册表会复制一份给该 scope，插件与调用方的写入都落在副本上，
 * 不会写回 runtime。runtime 上的后续增删暂不自动跟随已 spawn 的 agent。
 *
 * 会话记忆与 agent 身份属于单个 agent 实例，不在此列——二者由
 * [io.github.yeyi.agent.config.spawn] 的 agentId / memory 参数传入，解析后落在 [AgentScope] 上。
 *
 * [hook] / [modalityAdapter] 仍按引用接入（无法在 config 层复制），共享实例上的插件写入对所有 agent 可见。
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
)

public fun AgentRuntime.resolve(
    definition: AgentDefinition,
    agentId: String,
    memory: Memory
): AgentScope = AgentResolver.resolve(this, definition, agentId, memory)
