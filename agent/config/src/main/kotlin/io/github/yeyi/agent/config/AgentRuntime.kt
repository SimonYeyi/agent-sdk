package io.github.yeyi.agent.config

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry
import java.util.Collections
import java.util.WeakHashMap

/**
 * Agent 运行时上下文：应用级组件注册表与运行时注入项。
 *
 * 只装「可复用的运行时组件」：[resolve] 把它与 [AgentDefinition] 解析成单个 agent 的
 * [AgentScope]；解析时各注册表会复制一份给该 scope，插件与调用方的写入都落在副本上，不会写回 runtime。
 *
 * runtime 上的后续增删可通过 [syncScopes] 按「只增不删」补进所有已解析的 scope：
 * 直接读取 runtime 注册表把 scope 缺少的条目补入。全量 scope 补入全部新增；名单 scope
 * 只补名单内新出现的条目（名单是权限边界）。scope 自己的条目（插件工具等）不会被覆盖或删除。
 *
 * scope 以弱引用登记：被动同步（[syncScopes]）只对仍被调用方持有的 scope 生效。
 * 想让 agent 随环境变化被动获得新能力，必须与 spawn 出来的 agent 同等生命周期地持有
 * resolve 返回的 scope（例如放进会话表）；`resolve(...).spawn()` 这类一行式写法没有
 * 外部引用，scope 随时可能被回收，该 agent 此后不再接收同步（已装配的注册表本身仍可用）。
 * 不再持有时自动脱离同步，无需显式解绑。
 *
 * 会话记忆与 agent 身份属于单个 agent 实例，不在此列——二者由
 * [io.github.yeyi.agent.config.spawn] 的 agentId / memory 参数传入，解析后落在 [AgentScope] 上。
 *
 * [hook] / [modalityAdapter] 仍按引用接入（无法在 config 层复制），共享实例上的插件写入对所有 agent 可见。
 *
 * **全局 MCP**：[mcpRegistry] 不复制——MCP 连接是有状态资源，复制语义与
 * 「关闭连接」的拥有者动作冲突。名单引用与全量跟随均按引用共享全局实例（关联进各 scope
 * 的私有表），连接归本 runtime 的创建方（关闭由应用负责），spawn/shutdown 不代为关闭。
 *
 * @param toolRegistry 工具注册表
 * @param lazyToolRegistry 延迟加载工具注册表
 * @param toolsetRegistry 工具集注册表
 * @param skillRegistry 技能注册表
 * @param subagentRegistry 子代理注册表
 * @param mcpRegistry 全局 MCP 注册表；[AgentDefinition.mcps] 为 null 时全量跟随，
 *   名单引用条目从中按 name 选取
 * @param hook 运行时观察/介入 hook，null 表示不挂（AgentBuilder 默认空操作）
 * @param modalityAdapter 历史消息 media 可见性适配器，null 表示默认策略（取 memory 归档）
 */
public class AgentRuntime(
    public val toolRegistry: ToolRegistry? = null,
    public val lazyToolRegistry: LazyToolRegistry? = null,
    public val toolsetRegistry: ToolsetRegistry? = null,
    public val skillRegistry: SkillRegistry? = null,
    public val subagentRegistry: SubagentRegistry? = null,
    public val mcpRegistry: McpRegistry? = null,
    public val hook: AgentHook? = null,
    public val modalityAdapter: ModalityAdapter? = null
) {
    /**
     * 已解析的 scope，弱引用持有：不再被调用方引用后自动从集合里消失，无需显式解绑。
     */
    private val scopes: MutableSet<AgentScope> =
        Collections.newSetFromMap(WeakHashMap())

    internal fun attach(scope: AgentScope) {
        synchronized(scopes) { scopes.add(scope) }
    }

    /**
     * 把 runtime 当前的注册表内容按「只增不删」补进所有已解析的 scope。
     *
     * 逐个条目判断：scope 没有同名条目才注册，已有的（含插件写入）优先保留、不覆盖、不删除。
     * 全量 scope 补入全部新增；名单 scope 只补名单内新出现的条目——名单是权限边界，
     * 解析时被排除的存量与之后新增的名单外条目都不会补入。
     * 环境变化后调用一次即可；建议在回合之间调用，避免与进行中的 run 并发写注册表。
     *
     * MCP 与其他能力名单一致：null 全量跟随，runtime 新增的全局 MCP 全部补入 scope 快照；
     * 非 null 名单只补名单内的名字——Ref 引用条目「先声明、全局后注册」时由本同步补入，
     * Defined 完整条目 resolve 时已内联注册、同名不覆盖；空名单显式禁用不补入。
     *
     * 只覆盖仍被调用方持有的 scope（弱引用登记）：一行式 `resolve(...).spawn()` 未保留
     * scope 的 agent 不会被同步，详见 [AgentRuntime] 的持有要求。
     */
    public fun syncScopes() {
        val snapshot = synchronized(scopes) { scopes.toList() }
        snapshot.forEach { scope ->
            val definition = scope.definition
            scope.toolRegistry?.let { target ->
                toolRegistry?.all().orEmpty().forEach { tool ->
                    if (isEnabled(definition?.tools, tool.name) && target.getOrNull(tool.name) == null) {
                        target.register(tool)
                    }
                }
            }
            scope.lazyToolRegistry?.let { target ->
                lazyToolRegistry?.all().orEmpty().forEach { tool ->
                    if (isEnabled(definition?.tools, tool.name) && target.getOrNull(tool.name) == null) {
                        target.register(tool)
                    }
                }
            }
            scope.toolsetRegistry?.let { target ->
                toolsetRegistry?.all().orEmpty().forEach { toolset ->
                    if (isEnabled(definition?.toolsets, toolset.name) && target.getOrNull(toolset.name) == null) {
                        target.register(toolset)
                    }
                }
            }
            scope.skillRegistry?.let { target ->
                skillRegistry?.all().orEmpty().forEach { skill ->
                    if (isEnabled(definition?.skills, skill.name) && target.getOrNull(skill.name) == null) {
                        target.register(skill)
                    }
                }
            }
            scope.subagentRegistry?.let { target ->
                subagentRegistry?.all().orEmpty().forEach { subagent ->
                    if (isEnabled(definition?.subagents, subagent.name) && target.getOrNull(subagent.name) == null) {
                        target.register(subagent)
                    }
                }
            }
            // MCP 与其他能力一致：null 全量跟随补入全部新增；名单只补名单内名字——
            // Ref 引用「先声明、全局后注册」时由此补入，Defined 已内联注册、同名不覆盖。
            scope.mcpRegistry?.let { target ->
                val mcpNames = definition?.mcps?.map { it.name }
                mcpRegistry?.all().orEmpty().forEach { mcp ->
                    if (isEnabled(mcpNames, mcp.name) && target.getOrNull(mcp.name) == null) {
                        target.register(mcp)
                    }
                }
            }
        }
    }

    /** 名单为 null 表示全量模式；否则只有名单内的名字才允许补入。 */
    private fun isEnabled(names: List<String>?, name: String): Boolean = names == null || name in names
}

/**
 * 解析出单个 agent 的 [AgentScope] 并按弱引用登记：本次解析使用的定义名单成为该 scope
 * 在后续 [AgentRuntime.syncScopes] 中的边界（名单为 null 时按全量跟随）。名单为空表示
 * 显式禁用该类能力；非空名单中当前未命中的名字只告警，注册表仍保留（可能为空），
 * 待 runtime 后续注册后由 [AgentRuntime.syncScopes] 补入。
 */
public fun AgentRuntime.resolve(
    definition: AgentDefinition,
    agentId: String,
    memory: Memory
): AgentScope = AgentResolver.resolve(this, definition, agentId, memory).also { scope ->
    scope.definition = definition
    attach(scope)
}
