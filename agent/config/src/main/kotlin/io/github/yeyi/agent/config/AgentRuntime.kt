package io.github.yeyi.agent.config

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.mcp.Mcp
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.skill.Skill
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.Subagent
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyTool
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.Toolset
import io.github.yeyi.agent.toolset.ToolsetRegistry
import java.util.Collections
import java.util.WeakHashMap

/**
 * Agent 运行时上下文：应用级组件注册表与运行时注入项。
 *
 * 只装「可复用的运行时组件」：[resolve] 把它与 [AgentDefinition] 解析成单个 agent 的
 * [AgentScope]；解析时各注册表会复制一份给该 scope，插件与调用方的写入都落在副本上，不会写回 runtime。
 *
 * runtime 上的后续增删可通过 [sync] 按「增删同步」落到所有已解析的 scope：调用方在环境
 * 重载时构造新注册表实例传入，方法内部以 runtime 当前持有的旧表为基准做引用级 diff，把新增、
 * 删除与同名替换同步进 scope。全量 scope 跟随全部；名单 scope 只跟随名单内的名字（名单是
 * 权限边界）。增删只依据 runtime 新旧表的 diff、不读 scope 私有表；scope 自有条目只要不与
 * runtime 条目同名就不受影响。
 *
 * scope 以弱引用登记：被动同步（[sync]）只对仍被调用方持有的 scope 生效。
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
 * 的私有表）。连接生命周期随 [sync] 退役：MCP 重载必须传全新表，旧表整体退役、连接由
 * [sync] 统一关闭；spawn/shutdown 只回收内联（完整形态）MCP，不触碰全局实例。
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
    toolRegistry: ToolRegistry? = null,
    lazyToolRegistry: LazyToolRegistry? = null,
    toolsetRegistry: ToolsetRegistry? = null,
    skillRegistry: SkillRegistry? = null,
    subagentRegistry: SubagentRegistry? = null,
    mcpRegistry: McpRegistry? = null,
    public val hook: AgentHook? = null,
    public val modalityAdapter: ModalityAdapter? = null
) {
    /** 工具注册表；只能经 [sync] 换表，外部不可直接赋值绕过增删同步。 */
    public var toolRegistry: ToolRegistry? = toolRegistry
        private set
    /** 延迟加载工具注册表；只能经 [sync] 换表。 */
    public var lazyToolRegistry: LazyToolRegistry? = lazyToolRegistry
        private set
    /** 工具集注册表；只能经 [sync] 换表。 */
    public var toolsetRegistry: ToolsetRegistry? = toolsetRegistry
        private set
    /** 技能注册表；只能经 [sync] 换表。 */
    public var skillRegistry: SkillRegistry? = skillRegistry
        private set
    /** 子代理注册表；只能经 [sync] 换表。 */
    public var subagentRegistry: SubagentRegistry? = subagentRegistry
        private set
    /** 全局 MCP 注册表；只能经 [sync] 换表。 */
    public var mcpRegistry: McpRegistry? = mcpRegistry
        private set

    /**
     * 已解析的 scope，弱引用持有：不再被调用方引用后自动从集合里消失，无需显式解绑。
     */
    private val scopes: MutableSet<AgentScope> =
        Collections.newSetFromMap(WeakHashMap())

    internal fun attach(scope: AgentScope) {
        synchronized(scopes) { scopes.add(scope) }
    }

    /**
     * 把 runtime 的注册表变更（新增 / 删除 / 同名替换）同步到所有已解析的 scope。
     *
     * 按能力通道按需传入「新注册表实例」：传入哪个通道，就对该通道做一次增删同步；未传入
     * （默认 null）的通道本次不动。调用方在环境重载时构造全新注册表实例传入即可，方法内部
     * 以 runtime 当前持有的旧表为基准，与新表做**引用级 diff**（无需调用方维护 prev 快照）：
     *
     * - 新增：新表有、旧表没有该实例 → 补入 scope。
     * - 删除：旧表有、新表没有该名字 → 从 scope 移除。
     * - 替换：同名但实例不同 → 等价「删旧 + 增新」，先腾名再注册新实例。
     *
     * 名单是权限边界：全量 scope（名单 null）跟随全部；名单 scope 只跟随名单内的名字，
     * 名单外条目不增也不删。增删只依据 runtime 新旧表的 diff、不读 scope 私有表，
     * 名单内的名字按 diff 直接增删。
     *
     * 同步完成后 runtime 切到新表，作为下一次 [sync] 的旧基准。建议在回合之间调用，
     * 避免与进行中的 run 并发写注册表。
     *
     * 只覆盖仍被调用方持有的 scope（弱引用登记）：一行式 `resolve(...).spawn()` 未保留
     * scope 的 agent 不会被同步，详见 [AgentRuntime] 的持有要求。
     *
     * **MCP 契约**：[mcps] 必须是全新表（新容器 + 全新实例），不从旧表 copy 复用。旧表因此
     * 整体退役：sync 先把旧实例从所有 scope 摘名（close = false，连接是实例级动作、
     * 不随单处投影关闭），再对旧表 unregisterAll 统一回收全部连接——「全量换新对象」
     * 的重载自动关闭全部旧连接，不泄漏。这里「摘名（按名单过滤）与关连接（unregisterAll
     * 全关）两个粒度不同的动作不会错位」依赖一条不变式：resolve 严格按名单注册（名单 scope
     * 只进名单内条目、全量 scope 复制全部），sync 严格按 [AgentScope.definition] 的同一份名单
     * 摘名，二者判读一致——私有表里任一旧 Ref 实例，其名字必在该 scope 名单内（或全量），
     * 摘名必然发生，不会留下「条目在、连接死」的悬挂。若未来改动 resolve 让名单 scope
     * 也能塞入名单外实例，此不变式即被破坏。
     */
    public fun sync(
        tools: ToolRegistry? = null,
        lazyTools: LazyToolRegistry? = null,
        toolsets: ToolsetRegistry? = null,
        skills: SkillRegistry? = null,
        subagents: SubagentRegistry? = null,
        mcps: McpRegistry? = null,
    ) {
        val snapshot = synchronized(scopes) { scopes.toList() }

        syncOne(snapshot, toolRegistry, tools,
            { toolRegistry = it },
            { it.toolRegistry },
            { it.tools },
            Tool::name,
            ToolRegistry::all,
            { r, c -> r.register(c) },
            { r, n -> r.unregister(n) },
        )
        syncOne(snapshot, lazyToolRegistry, lazyTools,
            { lazyToolRegistry = it },
            { it.lazyToolRegistry },
            { it.tools },
            LazyTool::name,
            LazyToolRegistry::all,
            { r, c -> r.register(c) },
            { r, n -> r.unregister(n) },
        )
        syncOne(snapshot, toolsetRegistry, toolsets,
            { toolsetRegistry = it },
            { it.toolsetRegistry },
            { it.toolsets },
            Toolset::name,
            ToolsetRegistry::all,
            { r, c -> r.register(c) },
            { r, n -> r.unregister(n) },
        )
        syncOne(snapshot, skillRegistry, skills,
            { skillRegistry = it },
            { it.skillRegistry },
            { it.skills },
            Skill::name,
            SkillRegistry::all,
            { r, c -> r.register(c) },
            { r, n -> r.unregister(n) },
        )
        syncOne(snapshot, subagentRegistry, subagents,
            { subagentRegistry = it },
            { it.subagentRegistry },
            { it.subagents },
            Subagent::name,
            SubagentRegistry::all,
            { r, c -> r.register(c) },
            { r, n -> r.unregister(n) },
        )
        val oldMcps = mcpRegistry
        syncOne(snapshot, mcpRegistry, mcps,
            { mcpRegistry = it },
            { it.mcpRegistry },
            { it.mcps?.map { m -> m.name } },
            Mcp::name,
            McpRegistry::all,
            { r, c -> r.register(c) },
            { r, n -> r.unregister(listOf(n), close = false) },
        )
        // MCP 契约：传入的必须是全新表（新容器 + 全新实例），旧表整体退役。上面已把旧实例
        // 从所有 scope 摘名（close = false，连接是实例级动作），此处统一回收旧表全部连接。
        // 传同一张表（diff 为 no-op）时跳过，避免误关当前表。
        if (mcps != null && oldMcps != null && oldMcps !== mcps) oldMcps.unregisterAll()
    }

    /**
     * 单能力通道的增删同步：以 [snapshot] 为本次要同步的 scope 快照，[oldTable] / [newTable]
     * 分别为 runtime 当前持有的旧表与调用方传入的新表，按实例身份 diff 后落到各 scope 私有表。
     *
     * 增删只依据 runtime 新旧表的 diff，不读 scope 私有表：删除直接摘掉 removed 里的名字，
     * 新增直接注册 added 里的实例（[register] 对同实例幂等，不会因已存在同实例而冲突）。
     * 名单是唯一边界 —— 名单外的名字不增不删；scope 私有表里与 runtime 条目同名的自有条目
     * 会被一并删除或覆盖（同步以 runtime 为准）。
     *
     * [newTable] 为 null 表示该通道本次未重载，直接跳过；[oldTable] 为 null 表示首次装配，
     * 只做补入（无旧表可比对，无从删除）。
     */
    private fun <C, R> syncOne(
        snapshot: List<AgentScope>,
        oldTable: R?,
        newTable: R?,
        currentRuntimeRef: (R?) -> Unit,
        scopeTable: (AgentScope) -> R?,
        definitionNames: (AgentDefinition) -> List<String>?,
        nameOf: (C) -> String,
        all: (R) -> List<C>,
        register: (R, C) -> Unit,
        unregister: (R, String) -> Unit,
    ) {
        // 本次未重载该能力：跳过。
        if (newTable == null) return

        // 名单为 null 表示全量模式；否则只有名单内的名字才允许增删。
        fun isEnabled(names: List<String>?, name: String): Boolean = names == null || name in names

        // 首次装配（runtime 之前无此能力）：切到新表，按「只增不删」补入 scope。
        if (oldTable == null) {
            currentRuntimeRef(newTable)
            snapshot.forEach { scope ->
                val target = scopeTable(scope) ?: return@forEach
                val names = scope.definition?.let(definitionNames)
                all(newTable).forEach { c ->
                    if (isEnabled(names, nameOf(c))) {
                        register(target, c)
                    }
                }
            }
            return
        }

        // 增删同步：新旧两张表按实例身份 diff。
        val oldByName = all(oldTable).associateBy { nameOf(it) }
        val newByName = all(newTable).associateBy { nameOf(it) }
        val added = newByName.values.filter { oldByName[nameOf(it)] !== it }
        val removed = oldByName.values.filter { newByName[nameOf(it)] !== it }

        currentRuntimeRef(newTable)
        snapshot.forEach { scope ->
            val target = scopeTable(scope) ?: return@forEach
            val names = scope.definition?.let(definitionNames)
            // 先删后增：替换场景先腾出名字再注册新实例。
            removed.forEach { c ->
                val name = nameOf(c)
                if (isEnabled(names, name)) {
                    unregister(target, name)
                }
            }
            added.forEach { c ->
                if (isEnabled(names, nameOf(c))) {
                    register(target, c)
                }
            }
        }
    }
}

/**
 * 解析出单个 agent 的 [AgentScope] 并按弱引用登记：本次解析使用的定义名单成为该 scope
 * 在后续 [AgentRuntime.sync] 中的边界（名单为 null 时按全量跟随）。名单为空表示
 * 显式禁用该类能力；非空名单中当前未命中的名字只告警，注册表仍保留（可能为空），
 * 待 runtime 后续重载后由 [AgentRuntime.sync] 补入。
 */
public fun AgentRuntime.resolve(
    definition: AgentDefinition,
    agentId: String,
    memory: Memory
): AgentScope = AgentResolver.resolve(this, definition, agentId, memory).also { scope ->
    scope.definition = definition
    attach(scope)
}
