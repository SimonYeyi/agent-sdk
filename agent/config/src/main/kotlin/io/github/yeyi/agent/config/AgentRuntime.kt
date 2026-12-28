package io.github.yeyi.agent.config

import io.github.yeyi.agent.hook.Hook
import io.github.yeyi.agent.hook.HookPipeline
import io.github.yeyi.agent.hook.copy
import io.github.yeyi.agent.mcp.Mcp
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.copy
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.shared.SharedMemoryConfig
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.subagent.Subagent
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.subagent.copy
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.copy
import io.github.yeyi.agent.tool.lazy_loading.LazyTool
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.copy
import io.github.yeyi.agent.toolset.Toolset
import io.github.yeyi.agent.toolset.ToolsetRegistry
import io.github.yeyi.agent.toolset.copy
import java.util.Collections
import java.util.WeakHashMap

/**
 * Agent 运行时上下文：应用级组件注册表与运行时注入项。
 *
 * 只装「可复用的运行时组件」：[resolve] 把它与 [AgentDefinition] 解析成单个 agent 的
 * [AgentScope]；解析时各注册表会复制一份给该 scope，插件与调用方的写入都落在副本上，不会写回 runtime。
 *
 * **构造即防御性 copy**：构造器对传入的注册表先 copy 再持有、getter 再 copy 出，
 * 此后外部对原实例的原地增删不影响 runtime。copy 是浅拷贝——复制表容器、隔离注册关系，
 * 能力对象（条目）按引用共享，防止注册表绕过 [update] 自行修改而破坏 runtime 内部状态。
 * [skillBundleRegistry] 是嵌套表（bundle 内还有 skills 表），copy 会复制全部表容器
 * （外层表、SkillBundle 实例、skills 容器），仅最里层能力对象
 * [io.github.yeyi.agent.skill.Skill] 仍按引用共享。
 *
 * runtime 注册表的后续变更通过 [update] 更新：调用方在环境重载时构造新注册表实例传入，
 * 方法替换 runtime 自身持有的表；换表后若已有 scope 与本 runtime 关联，再把新旧表的差异
 * 同步到这些 scope（全量 scope 跟随全部；名单 scope 只跟随名单内的名字，名单是权限边界）。
 * 差异只依据 runtime 新旧表计算、不读 scope 私有表；scope 自有条目只要不与 runtime 条目
 * 同名就不受影响。
 *
 * **能力缺失（表为 null）**：null 只有一个语义——不提供该能力。runtime 上是全局不提供
 * （本进程没有该能力），scope 上是局部不提供（这个 agent 没有该通道）；后者是 resolve
 * 投影的结果：runtime 缺省或定义名单不要，都会让 scope 得到 null（spawn 不安装该类通道）。
 * 能力边界在 resolve 时定型：此后再 [update] 传入该通道的表，也不会为已解析的 scope
 * 补建，只有之后 resolve 的 scope 才能获得。例外是 [toolRegistry] 与 [hookPipeline]：
 * 二者没有「不提供」概念，恒存在（默认空表，空表即无工具 / 无 hooks），因此没有 null 态。
 * MCP 与其它通道同受此约束（runtime 无表 → 该 agent 无 MCP 能力），只是非空名单为承载
 * 内联条目恒建私有表、引用名可由 [update] 补入，属实现细节（见 [mcpRegistry]）。LLM 是
 * 单槽而非表：Ref 形态在全局表为 null 时 resolve 直接失败，不存在「不提供」的可用形态；
 * 定义省略 provider（null）时 resolve 取全局表默认（[LlmProviderRegistry.getDefault]，
 * 注册顺序第一个），[update] 换表后跟随新表默认，无默认可选时才失败。
 *
 * scope 的关联显式管理：[AgentScope.spawn] 组装时把 scope 登记进本 runtime（[add]），
 * 产物 shutdown 时自动移出（[remove]）——登记是强持有，跟随产物生命周期，
 * `resolve(...).spawn()` 一行式产物存活期间持续接收 [update] 的差异同步。未登记的
 * scope 以弱引用跟踪：存活期间同样接收同步（resolve 与 spawn 之间没有盲区），但不被
 * 强持有、可被正常回收；自定义组装路径由调用方自行 add / remove。
 *
 * 会话记忆与 agent 身份属于单个 agent 实例，不在此列——二者由
 * [io.github.yeyi.agent.config.spawn] 的 agentId / memory 参数传入，解析后落在 [AgentScope] 上。
 *
 * [hookPipeline] 走与工具/MCP 等表相同的同步通道：resolve 时每个 scope 复制一份私有
 * 流水线，插件注册落在副本上（各 agent 互不可见、不回流 runtime）；
 * [update] 换表后按 name 做引用级 diff 推到已跟踪 scope，已解析、已组装的 agent 同样跟随。
 * 其余外置扩展点 [modalityAdapter] 仍按引用接入，无法在 config 层复制。
 *
 * [sharedMemory] 是插件式通道（安装时注册工具与 system prompt 段落），没有可 diff 的表：
 * 配置在 spawn 组装时安装，[update] 不涉及它——已组装的 agent 不会被改写，改配置需新建
 * runtime 并重新 resolve。同一个 [SharedMemoryConfig] 传给多个 agent 时，按目录共享的记忆
 * 仍只有一份。
 *
 * @param toolRegistry 工具注册表，恒存在（默认空表，空表即无工具）；工具通道没有
 *   「不启用」概念，不提供时按空表处理
 * @param lazyToolRegistry 延迟加载工具注册表；null 表示不提供 lazy 能力（该通道不安装，
 *   此后的 [update] 也不会为已解析的 scope 补建）
 * @param toolsetRegistry 工具集注册表；null 语义同 lazyToolRegistry（不提供该能力）
 * @param skillBundleRegistry 技能分组注册表；null 语义同 lazyToolRegistry
 * @param subagentRegistry 子代理注册表；null 语义同 lazyToolRegistry
 * @param mcpRegistry 全局 MCP 注册表；[AgentDefinition.mcps] 为 null 时全量跟随，
 *   名单引用条目从中按 name 选取。null 时全量模式得不到 MCP 通道；非空名单仍会建
 *   私有表（承载完整形态条目），引用名可由 [update] 补入
 * @param llmProviderRegistry 全局 LLM provider 注册表；[AgentDefinition.LlmProvider.Ref]
 *   引用条目在 resolve 时按 name 关联实例，[update] 重载时按同名替换落到已跟踪 scope
 *   （含未 spawn）的槽；定义省略 provider 时取本表默认（注册顺序第一个）
 * @param hookPipeline 运行时观察/介入 hook 的基础表，恒存在（默认空表，空表即无 hooks）；
 *   resolve 时每个 scope 复制一份私有流水线，[update] 按 name 同步差异
 * @param sharedMemory 跨会话共享记忆配置；null 表示不安装该插件（所有 agent 都没有共享
 *   记忆通道）。只在 resolve 时定型，[update] 不涉及它
 * @param modalityAdapter 历史消息 media 可见性适配器，null 表示默认策略（取 memory 归档）
 */
public class AgentRuntime(
    toolRegistry: ToolRegistry = ToolRegistry(),
    lazyToolRegistry: LazyToolRegistry? = null,
    toolsetRegistry: ToolsetRegistry? = null,
    skillBundleRegistry: SkillBundleRegistry? = null,
    subagentRegistry: SubagentRegistry? = null,
    mcpRegistry: McpRegistry? = null,
    llmProviderRegistry: LlmProviderRegistry? = null,
    hookPipeline: HookPipeline = HookPipeline(),
    public val sharedMemory: SharedMemoryConfig? = null,
    public val modalityAdapter: ModalityAdapter? = null
) {
    /**
     * 工具注册表，恒存在（默认空表，空表即无工具）；只能经 [update] 换表，外部不可直接
     * 赋值绕过与已关联 scope 的差异同步。getter 返回防御性副本，原地增删不会写回 runtime。
     */
    public var toolRegistry: ToolRegistry = toolRegistry.copy()
        get() = field.copy()
        private set

    /** 延迟加载工具注册表；只能经 [update] 换表，getter 返回防御性副本。null 表示不提供 lazy 能力（[update] 不会为已解析 scope 补建）。 */
    public var lazyToolRegistry: LazyToolRegistry? = lazyToolRegistry?.copy()
        get() = field?.copy()
        private set

    /** 工具集注册表；只能经 [update] 换表，getter 返回防御性副本。null 表示不提供该能力（[update] 不会为已解析 scope 补建）。 */
    public var toolsetRegistry: ToolsetRegistry? = toolsetRegistry?.copy()
        get() = field?.copy()
        private set

    /** 技能分组注册表；只能经 [update] 换表，getter 返回防御性副本。null 表示不提供该能力（[update] 不会为已解析 scope 补建）。 */
    public var skillBundleRegistry: SkillBundleRegistry? = skillBundleRegistry?.copy()
        get() = field?.copy()
        private set

    /** 子代理注册表；只能经 [update] 换表，getter 返回防御性副本。null 表示不提供该能力（[update] 不会为已解析 scope 补建）。 */
    public var subagentRegistry: SubagentRegistry? = subagentRegistry?.copy()
        get() = field?.copy()
        private set

    /** 全局 MCP 注册表；只能经 [update] 换表，getter 返回防御性副本。null 时全量跟随得不到 MCP 通道；非空名单仍会建私有表（承载完整形态条目），引用名可由 [update] 补入。副本只隔离登记关系、不隔离连接生命周期：条目按引用共享，在副本上 unregisterAll / unregister（默认 withClose）仍会关闭 runtime 内部表持有的连接。 */
    public var mcpRegistry: McpRegistry? = mcpRegistry?.copy()
        get() = field?.copy()
        private set

    /**
     * 全局 LLM provider 注册表；[AgentDefinition.LlmProvider.Ref] 引用条目在 resolve 时按
     * name 关联同名实例（按引用共享）。scope 侧是单实例槽（[AgentScope.llmProvider]）而非
     * 私有表：[update] 重载本表时按各 scope 定义查新表——Ref 按名替换，定义省略 provider
     * 则跟本表默认（[LlmProviderRegistry.getDefault]），查无时保持旧实例（LLM 是运行必需
     * 组件，移除不跟随）。槽的 setter 为 internal，写入入口仅 [update]。本身为 null 时
     * Ref 与缺省两种形态在 resolve 即失败（LLM 无「不提供」的可用形态）；Defined（内联）
     * 不依赖本表。getter 返回防御性副本，原地增删不会写回 runtime。
     */
    public var llmProviderRegistry: LlmProviderRegistry? = llmProviderRegistry?.copy()
        get() = field?.copy()
        private set

    /**
     * 运行时观察/介入 hook 的基础表，恒存在（默认空表，空表即无 hooks）；只能经 [update] 换表。
     *
     * 与其它注册表同一机制：resolve 时每个 scope 复制一份私有流水线，
     * [update] 以旧表为基准按 name 做引用级 diff（新增补入、删除摘名、同名替换）推到已跟踪
     * scope。插件注册落在私有副本，不回流本表；外部配置（如 hooks.json）重载后构造新表
     * 传入 [update] 即可。
     *
     * 与工具表一致：本表只作为 resolve 时的快照源，原地 [HookPipeline.register] /
     * [HookPipeline.unregister] 只对之后 resolve 的 scope 生效；已解析的 scope 要跟随
     * 必须构造新表传 [update]。getter 返回防御性副本，原地增删不会写回 runtime。
     */
    public var hookPipeline: HookPipeline = hookPipeline.copy()
        get() = field.copy()
        private set

    /**
     * 已关联进本 runtime 的 scope，强引用持有：关联与解除显式管理——[AgentScope.spawn]
     * 组装时自动关联、产物 shutdown 时自动解除；自定义组装路径由调用方经 [add] / [remove]
     * 自行处理。同时作为自身与 [resolvedAgentScopes] 的同步锁。
     */
    private val agentScopes: MutableSet<AgentScope> = mutableSetOf()

    /**
     * resolve 出、尚未登记（未 spawn / 未 [add]）的 scope，弱引用跟踪：存活期间照常接收
     * [update] 的差异同步，但不阻止回收——resolve 与 spawn 之间因此没有盲区（含删除），
     * 也不需要额外的基线快照。[add] 时移入 [agentScopes]，[remove] 时一并移出。
     *
     * 标准库没有弱引用 Set，用 [Collections.newSetFromMap] 包装弱 map 的 key 集合。
     */
    private val resolvedAgentScopes: MutableSet<AgentScope> = Collections.newSetFromMap(WeakHashMap())

    /**
     * 由 [resolve] 调用：把新解析出的 scope 挂进弱跟踪集合，等 [add] 提升为强持有。
     *
     * 与 [update] 拍快照共用同一把锁，顺带保证 resolve 期间写入的 scope 状态（如
     * [AgentScope.definition]）对随后读它的同步线程可见——勿改成无锁集合。
     */
    internal fun track(scope: AgentScope) {
        synchronized(agentScopes) { resolvedAgentScopes.add(scope) }
    }

    /**
     * 把 scope 关联进本 runtime：此后 [update] 换表时按该 scope 的名单边界把差异同步到它，
     * 并在本 runtime 存活期间强持有它（[remove] 前不会被回收）。
     * [AgentScope.spawn] 组装时自动调用；自定义组装路径由调用方在组装后自行调用。
     *
     * 这里只负责「提升为强持有」：scope 从 resolve 起已在弱跟踪集合里，[update] 的差异
     * 从不因未登记而漏掉；[remove] 才真正切断同步。切断期间错过的差异不会在再次 [add]
     * 时重放——需要完整对齐时重新 resolve。
     *
     * scope 必须来自**本 runtime 的 [resolve]**：update 按名单摘名依赖「resolve 按名单
     * 注册」的同源判读，登记到非来源 runtime 是未定义行为。
     */
    public fun add(scope: AgentScope) {
        synchronized(agentScopes) {
            resolvedAgentScopes.remove(scope)
            agentScopes.add(scope)
        }
    }

    /**
     * 把 scope 与本 runtime 解除关联：此后 [update] 换表不再把差异同步到它，也不再强持有。
     * [AgentScope.spawn] 产物的 shutdown 已自动调用；常驻 scope 不再需要同步时应显式
     * 移出——本 runtime 以强引用持有已登记的 scope，不移出会阻止其回收。幂等。
     */
    public fun remove(scope: AgentScope) {
        synchronized(agentScopes) {
            agentScopes.remove(scope)
            // 未登记就 remove 的 scope 也要切断：resolve 后它已在弱跟踪集合里
            resolvedAgentScopes.remove(scope)
        }
    }

    /**
     * 更新 runtime 的注册表：把传入通道的表替换为 runtime 当前持有的表。
     *
     * 核心是更新 runtime 自身——传入哪个通道，就替换该通道的表；未传入（默认 null）的
     * 通道本次不动。参数为 null 只表示本次不更新，与 runtime 未提供该能力是两回事。
     * 调用方在环境重载时构造全新注册表实例传入即可。
     *
     * 换表后，把新旧表的差异同步到已跟踪的 scope（resolve 即弱跟踪，[add] 只是提升为
     * 强持有）：以替换前捕获的旧表为基准做**引用级 diff**（无需调用方维护 prev 快照），
     * 差异语义为：
     *
     * - 新增：新表有、旧表没有该实例 → 补入 scope。
     * - 删除：旧表有、新表没有该名字 → 从 scope 移除。
     * - 替换：同名但实例不同 → 等价「删旧 + 增新」，先腾名再注册新实例。
     *
     * **同步是附带动作**：主责是换表，差异投影按条目 best-effort。若 scope 自有同名实例
     * 与新表要补入的实例不同（撞名），该条目被跳过并告警，scope 保留自有实例——不会静默
     * 删除或覆盖，也不阻塞换表与其它条目。多个通道各自独立，一次调用不是跨通道事务。
     *
     * 同步覆盖已登记（[add]，强持有）与已 resolve 但未登记的 scope：后者存活期间照常
     * 接收差异，只是不被强持有、可被回收。因此「resolve 后、spawn 前」的换表不会丢，
     * 包括删除——删除当次就落到它，不需要事后补。shutdown 后已移出的 scope 不再接收。
     * 名单是权限边界——全量 scope（名单 null）跟随全部，名单 scope 只跟随名单内的名字，
     * 名单外条目不增也不删。差异只依据 runtime 新旧表计算、不读 scope 私有表；scope 自有
     * 条目只要不与 runtime 同名就不受影响。
     *
     * 对 scope 端表为 null 的通道（resolve 时 runtime 未提供该能力），差异无法投影——
     * scope 未持有该表，[update] 不会补建，只有之后 resolve 的 scope 才具备。
     *
     * 建议在回合之间调用，避免与进行中的 run 并发写注册表。
     *
     * **MCP 契约**：[mcps] 必须是全新表（新容器 + 全新实例），不从旧表 copy 复用。旧表因此
     * 整体退役：update 先把旧实例从所有 scope 摘名（close = false，连接是实例级动作、
     * 不随单处投影关闭），再对旧表 unregisterAll 统一回收全部连接——「全量换新对象」
     * 的重载自动关闭全部旧连接，不泄漏。这里「摘名（按名单过滤）与关连接（unregisterAll
     * 全关）两个粒度不同的动作不会错位」依赖一条不变式：resolve 严格按名单注册（名单 scope
     * 只进名单内条目、全量 scope 复制全部），update 严格按 [AgentScope.definition] 的同一份名单
     * 摘名，二者判读一致——私有表里任一旧 Ref 实例，其名字必在该 scope 名单内（或全量），
     * 摘名必然发生，不会留下「条目在、连接死」的悬挂。若未来改动 resolve 让名单 scope
     * 也能塞入名单外实例，此不变式即被破坏。
     *
     * **LLM 单槽契约**：[llmProviders] 同样传全新表，但 scope 侧是单实例槽而非私有表，
     * 不做增删——按各 scope 定义查新表：`Ref` 按名命中共享 base 实例（模型覆盖由 scope
     * 转发层承载，不派生实例）、定义未指定 provider（null）则取新表默认
     * （[LlmProviderRegistry.getDefault]，注册顺序第一个）；命中即写入槽，
     * 不做身份比较（赋同一实例是无害 no-op；下一轮请求经 [AgentScope.llmProvider] 返回的
     * 转发对象生效）；查无该名字/默认时保持旧实例不摘槽——LLM 是运行必需组件，全局移除
     * 不跟随，agent 继续用旧实例；`Defined`（内联独享）不跟随全局表。
     * LLM 无连接资源，旧表无需退役回收。
     *
     * **[hooks] 表**：与其它表同构——resolve 时复制私有副本，换表后按 name 做引用级
     * diff（新增补入、删除摘名、同名替换）。hook 没有名单概念，全量跟随；
     * [HookPipeline.register] 以 name 为唯一键，scope 私有同名实例与新表条目不同实例时
     * 按撞名跳过、保留私有。
     *
     * **skill 契约**：[skillBundles] 与其它表通道同构，整表替换。skill 表混着 owner 私有
     * 分组（[SkillBundle.owner] 非空的 Defined 内联分组，由各 agent 加载器分别填充），scope
     * 侧是「按名单从多分组投影合并」的扁平表且重名靠前优先，故同步逐 scope 重算全量投影做
     * 增删（而非单 bundle 局部 diff）；删除由「新表缺少该分组」自然表达。与其它通道一致，
     * 调用方在调用侧 [SkillBundleRegistry.copy] 出独立容器、增删后整表传入。runtime 未提供
     * skill 表（null）时首次传表即建表（lazy enable，只影响后续 resolve）。
     */
    public fun update(
        tools: ToolRegistry? = null,
        lazyTools: LazyToolRegistry? = null,
        toolsets: ToolsetRegistry? = null,
        skillBundles: SkillBundleRegistry? = null,
        subagents: SubagentRegistry? = null,
        mcps: McpRegistry? = null,
        llmProviders: LlmProviderRegistry? = null,
        hooks: HookPipeline? = null,
    ) {
        // 同步目标 = 强持有的已登记 scope + 弱持有但存活的未登记 scope：resolve 之后、
        // spawn 之前的换表同样落到该 scope，不存在需要事后补齐的窗口。
        val agentScopes = synchronized(agentScopes) { (agentScopes + resolvedAgentScopes).toList() }

        // MCP 处理整体置于其它通道之前：校验、换表、sync、退役聚合一处，不在中间穿插——
        // 校验 fail-fast 时其它通道尚未替换，不留下「只改一半」的中间状态。MCP 重载必须传
        // 全新表（新容器 + 全新实例）、不得复用旧实例——复用会在下方 unregisterAll 关闭旧
        // 连接后，让 scope 留下「条目在、连接死」的悬挂。校验仅保证相邻两代不共享实例：
        // 跨代复用（如 update(r1)→update(r2)→update(r1)，r1 已被退役关闭）不在防护范围，
        // 属极端误用，不做实例生命周期追踪。
        mcps?.let { newTable ->
            val oldTable = mcpRegistry
            if (oldTable != null) {
                val oldInstances = oldTable.all()
                val reused = newTable.all().filter { new -> oldInstances.any { it === new } }
                require(reused.isEmpty()) {
                    "MCP reload must use fresh instances, not reuse old ones: ${reused.joinToString { it.name }}"
                }
            }
            mcpRegistry = newTable.copy()
            sync(
                agentScopes, oldTable, newTable,
                { it.mcpRegistry },
                { it.mcps?.map { m -> m.name } },
                Mcp::name,
                McpRegistry::all,
                { r, c -> r.register(c) },
                { r, n -> r.unregister(listOf(n), withClose = false) },
            )
            // MCP 契约：传入的必须是全新表（新容器 + 全新实例），旧表整体退役。上面已把旧
            // 实例从所有 scope 摘名（close = false，连接是实例级动作），此处统一回收旧表
            // 全部连接。
            oldTable?.unregisterAll()
        }

        tools?.let { newTable ->
            val oldTable = toolRegistry
            toolRegistry = newTable.copy()
            sync(
                agentScopes, oldTable, newTable,
                { it.toolRegistry },
                { it.tools },
                Tool::name,
                ToolRegistry::all,
                { r, c -> r.register(c) },
                { r, n -> r.unregister(n) },
            )
        }
        lazyTools?.let { newTable ->
            val oldTable = lazyToolRegistry
            lazyToolRegistry = newTable.copy()
            sync(
                agentScopes, oldTable, newTable,
                { it.lazyToolRegistry },
                { it.tools },
                LazyTool::name,
                LazyToolRegistry::all,
                { r, c -> r.register(c) },
                { r, n -> r.unregister(n) },
            )
        }
        toolsets?.let { newTable ->
            val oldTable = toolsetRegistry
            toolsetRegistry = newTable.copy()
            sync(
                agentScopes, oldTable, newTable,
                { it.toolsetRegistry },
                { it.toolsets },
                Toolset::name,
                ToolsetRegistry::all,
                { r, c -> r.register(c) },
                { r, n -> r.unregister(n) },
            )
        }
        skillBundles?.let { newTable ->
            val oldTable = skillBundleRegistry
            skillBundleRegistry = newTable.copy()
            syncSkillBundles(agentScopes, oldTable, newTable)
        }
        subagents?.let { newTable ->
            val oldTable = subagentRegistry
            subagentRegistry = newTable.copy()
            sync(
                agentScopes, oldTable, newTable,
                { it.subagentRegistry },
                { it.subagents },
                Subagent::name,
                SubagentRegistry::all,
                { r, c -> r.register(c) },
                { r, n -> r.unregister(n) },
            )
        }

        // LLM 单槽通道：scope 侧是单实例槽（AgentScope.llmProvider）而非私有表，不走
        // 表 diff——替换 runtime 表后按各 scope 定义查新表，命中即写入槽（不做
        // 身份比较，赋同一实例是无害 no-op；下一轮请求经转发对象生效）；查无该名字时
        // 保持旧实例不摘槽——LLM 是运行必需组件，全局移除不跟随，agent 继续用旧实例；
        // Defined（内联独享）不跟随全局表。
        // 定义未指定 provider（null）时跟随新表的默认（注册顺序第一个），与 resolve 侧的
        // 缺省语义一致——否则 update 后默认槽停在旧实例，新旧 agent 会用上不同模型。
        llmProviders?.let { newTable ->
            llmProviderRegistry = newTable.copy()
            agentScopes.forEach { scope ->
                val newLlmProvider = when (val definition = scope.definition.provider) {
                    is AgentDefinition.LlmProvider.Ref -> newTable.getOrNull(definition.name)
                    null -> newTable.getDefault()
                    // Defined 是内联独享实例，不参与全局表
                    is AgentDefinition.LlmProvider.Defined -> null
                }
                scope.llmProvider = newLlmProvider ?: return@forEach
            }
        }

        // hook 表：与其它通道同构，按 name 引用级 diff 推到各 scope 私有流水线。hook
        // 没有名单概念（definitionNames 恒 null），全量跟随。null 表示本次不更新。
        hooks?.let { newTable ->
            val oldTable = hookPipeline
            hookPipeline = newTable.copy()
            sync(
                agentScopes, oldTable, newTable,
                { it.hookPipeline },
                { null },
                Hook::name,
                HookPipeline::getHooks,
                { r, c -> r.register(c) },
                { r, n -> r.unregister(n) },
            )
        }
    }

    /**
     * 单能力通道的差异同步：把 [newTable]（刚替换进 runtime 的表）相对 [oldTable] 的增删
     * 落到同步目标（已登记与弱跟踪的未登记 scope）的私有表。只在 [update] 换表后调用
     * （快照为空时自然无操作）；判空与换表由 [update] 负责。
     *
     * 增删只依据 runtime 新旧表的 diff，不读 scope 私有表：删除直接摘掉 removed 里的名字，
     * 新增直接注册 added 里的实例（[register] 对同实例幂等，不会因已存在同实例而冲突）。
     * 名单是唯一边界 —— 名单外的名字不增不删。
     *
     * 同步是 [update] 的附带动作（主责是换表），按条目 best-effort：scope 自有的同名条目
     * 不在 diff 的推导范围内，若它与 [newTable] 的同名实例不同，register 会抛异常——这里
     * 只跳过该条目并保留异常信息，scope 保留自有实例，不静默覆盖，也不中断其它条目。
     * 差异在遍历 scope 前算好（组合表 [all] 的冲突在此抛出、尚未写入），循环内逐个注册、
     * 逐个隔离失败。
     *
     * [oldTable] 为 null 表示首次装配（runtime 此前无此能力），按空表参与 diff：只补入、
     * 无从删除。
     */
    private fun <C, R> sync(
        agentScopes: List<AgentScope>,
        oldTable: R?,
        newTable: R,
        scopeTable: (AgentScope) -> R?,
        definitionNames: (AgentDefinition) -> List<String>?,
        nameOf: (C) -> String,
        all: (R) -> List<C>,
        register: (R, C) -> Unit,
        unregister: (R, String) -> Unit,
    ) {
        // 名单为 null 表示全量模式；否则只有名单内的名字才允许增删。
        fun isEnabled(names: List<String>?, name: String): Boolean = names == null || name in names

        // 增删同步：新旧两张表按实例身份 diff。oldTable 为 null（runtime 此前无此能力）
        // 视作空表：added 即全部新条目，removed 为空，等价于「首次装配只增不删」。
        val oldByName = oldTable?.let { all(it) }.orEmpty().associateBy { nameOf(it) }
        val newByName = all(newTable).associateBy { nameOf(it) }
        val added = newByName.values.filter { oldByName[nameOf(it)] !== it }
        val removed = oldByName.values.filter { newByName[nameOf(it)] !== it }

        agentScopes.forEach { scope ->
            val target = scopeTable(scope) ?: return@forEach
            val names = definitionNames(scope.definition)
            // 先删后增：替换场景先腾出名字再注册新实例。
            removed.forEach { c ->
                val name = nameOf(c)
                if (isEnabled(names, name)) unregister(target, name)
            }
            added.forEach { c ->
                val name = nameOf(c)
                if (isEnabled(names, name)) {
                    // 同步是附带动作：注册失败（如同名不同实例）只跳过该条目，保留 scope
                    // 自有实例；异常消息沿用注册表自己的报错。
                    try {
                        register(target, c)
                    } catch (e: Exception) {
                        log.warn("Skip syncing '$name': ${e::class.simpleName}: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * skill 通道的整表同步：把 [newTable]（刚替换进 runtime 的快照）相对 [oldTable] 的差异
     * 落到各 scope 的私有 skill 表。scope 的 skill 表是「按定义名单从多分组投影合并」的扁平表
     * 且重名靠前优先——删除靠前分组会让靠后同名 skill 补位，无法做单名精确 diff，故逐 scope
     * 重算全量投影后按引用级 diff 增删。投影判定与 [projectSkills] 同源，保证 resolve 与
     * update 判读一致；私有 owner 过滤、Defined 独享、null 全量跟随都内聚在投影里，无需
     * 额外按 owner 筛 scope。
     *
     * [oldTable] 为 null（runtime 此前无此能力）时，此前已 resolve 的 scope 其
     * [AgentScope.skillRegistry] 均为 null，同步循环直接跳过、不会补建私有表；新表只对
     * 后续新 resolve 的 scope 生效（与类级「能力边界在 resolve 定型」一致）。只影响持有
     * skill 表的 scope（[AgentScope.skillRegistry] 非 null）；scope 自有
     * 条目（非分组投影而来）不受影响：删除侧只摘仍指向旧投影实例的条目，新增侧注册失败只跳过，
     * 自有同名不同实例不会被覆盖或误删。与通用 [sync] 一致：同步是 [update] 的
     * 附带动作，按条目 best-effort，注册失败（如 scope 自有同名不同实例）只跳过并告警，
     * 不中断其它条目。
     */
    private fun syncSkillBundles(
        agentScopes: List<AgentScope>,
        oldTable: SkillBundleRegistry?,
        newTable: SkillBundleRegistry,
    ) {
        agentScopes.forEach { scope ->
            val target = scope.skillRegistry ?: return@forEach
            val oldProjection = oldTable?.projectSkills(scope.definition).orEmpty()
            val newProjection = newTable.projectSkills(scope.definition)

            // 先删后增：替换场景先腾出名字再注册新实例。删除只摘「仍指向旧投影实例」的
            // 条目 —— 若名字已被 scope 自有实例替换（不同实例），保留自有，不误删。
            oldProjection.filter { (name, skill) -> newProjection[name] !== skill }
                .forEach { (name, skill) ->
                    if (target.getOrNull(name) === skill) target.unregister(name)
                }
            newProjection.filter { (name, skill) -> oldProjection[name] !== skill }
                .forEach { (name, skill) ->
                    try {
                        target.register(skill)
                    } catch (e: Exception) {
                        log.warn("Skip syncing skill '$name': ${e::class.simpleName}: ${e.message}")
                    }
                }
        }
    }
}

/**
 * 解析出单个 agent 的 [AgentScope]：本次解析使用的定义名单成为该 scope 在后续
 * [AgentRuntime.update] 中的边界（名单为 null 时按全量跟随）。名单为空表示不装该类
 * 通道；非空名单中当前未命中的名字只告警，注册表仍保留（可能为空），待 runtime 后续
 * 重载后由 [AgentRuntime.update] 补入——前提是 resolve 时 runtime 已提供该能力的表：
 * 表为 null 的通道在 scope 上也是 null，[AgentRuntime.update] 不会补建，只能重新 resolve。
 * 工具表与 hook 表例外，恒投影（含空表）：二者没有「不启用」概念（runtime 无 hook 时
 * 投影空表，[AgentRuntime.update] 首次传入可补齐）。
 *
 * 解析即进入弱引用跟踪集合：存活期间接收 [AgentRuntime.update] 的差异（resolve 与
 * spawn 之间没有盲区），但不被强持有、可被正常回收。[AgentScope.spawn] 组装时把
 * scope 提升为强持有（[AgentRuntime.add]），产物 shutdown 时移出（[AgentRuntime.remove]）；
 * 自定义组装路径用 [AgentRuntime.add] / [AgentRuntime.remove] 自行管理。
 *
 * @param model 初始实例级 model 覆盖：null 表示不指定，沿用定义中
 *   [AgentDefinition.LlmProvider.Ref.model]（定义无覆盖则跟随基础 provider 默认）；
 *   非 null 时覆盖定义中的模型，之后仍可通过 [AgentScope.model] 动态调整。
 */
public fun AgentRuntime.resolve(
    definition: AgentDefinition,
    agentId: String,
    memory: Memory,
    model: String? = null
): AgentScope = AgentResolver.resolve(this, definition, agentId, memory, model).also { scope ->
    scope.runtime = this
    scope.definition = definition
    // 立刻弱跟踪：resolve 与 spawn 之间发生的 update 也要落到本 scope。
    track(scope)
}
