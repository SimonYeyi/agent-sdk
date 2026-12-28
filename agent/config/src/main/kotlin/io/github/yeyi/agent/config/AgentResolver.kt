package io.github.yeyi.agent.config

import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.ClientInfo
import io.github.yeyi.agent.mcp.HttpTransport
import io.github.yeyi.agent.mcp.Mcp
import io.github.yeyi.agent.mcp.McpClient
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.StdioTransport
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.providers.anthropic.AnthropicProvider
import io.github.yeyi.agent.providers.openai.OpenAiProvider
import io.github.yeyi.agent.skill.Skill
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

/**
 * 从 [AgentRuntime] 与 [AgentDefinition] 解析出单个 agent 的 [AgentScope]。
 *
 * 只负责「definition → 组件」；agentId / memory 由调用方传入并原样放进 scope；
 * model 为初始实例级覆盖，null 时沿用定义中 [AgentDefinition.LlmProvider.Ref.model]。
 */
internal object AgentResolver {
    internal fun resolve(
        runtime: AgentRuntime,
        definition: AgentDefinition,
        agentId: String,
        memory: Memory,
        model: String?
    ): AgentScope {
        val (toolRegistry, lazyToolRegistry) = resolveTools(runtime, definition)
        val toolsetRegistry = resolveToolsets(runtime, definition)
        val skillRegistry = resolveSkills(runtime, definition)
        val subagentRegistry = resolveSubagents(runtime, definition)
        val llmProvider = resolveProvider(runtime, definition)
        val mcpRegistry = resolveMcps(runtime, definition)
        return AgentScope(
            agentId = agentId,
            memory = memory,
            llmProvider = llmProvider,
            persona = definition.persona,
            instructions = definition.instructions,
            maxIterations = definition.maxIterations,
            maxMemoryRounds = definition.maxMemoryRounds,
            toolRegistry = toolRegistry,
            lazyToolRegistry = lazyToolRegistry,
            toolsetRegistry = toolsetRegistry,
            skillRegistry = skillRegistry,
            subagentRegistry = subagentRegistry,
            mcpRegistry = mcpRegistry,
            // getter 已返回防御性副本，直接作为本 agent 私有表，无需再 copy；插件写入不落到 runtime 共享表
            hookPipeline = runtime.hookPipeline,
            // 插件式通道：配置按引用投影，安装发生在 spawn；记忆按目录共享，不需要复制
            sharedMemory = runtime.sharedMemory,
            modalityAdapter = runtime.modalityAdapter
        ).also { it.model = model ?: (definition.provider as? AgentDefinition.LlmProvider.Ref)?.model }
    }

    private fun resolveTools(
        runtime: AgentRuntime,
        definition: AgentDefinition
    ): Pair<ToolRegistry, LazyToolRegistry?> {
        // 全量：getter 已返回防御性副本，直接作为本 agent 私有表（无需再 copy）
        if (definition.tools == null) {
            return runtime.toolRegistry to runtime.lazyToolRegistry
        }

        // 空名单：不装任何工具。工具通道没有「不启用」概念，投影空表（与 null 对 agent
        // 等价：都不产生工具）；lazy 仍按 runtime 能力投影。
        if (definition.tools.isEmpty()) return ToolRegistry() to null

        // 按名挑选：未命中只告警，表仍保留（可能为空）—— 名单已声明该能力，
        // 后续 runtime 出现同名条目时由 update 补入。元素按引用共享，
        // 其内部变化（如 toolset 成员增删）继续实时生效。
        val runtimeToolRegistry = runtime.toolRegistry
        val runtimeLazyToolRegistry = runtime.lazyToolRegistry
        val resolvedToolRegistry = ToolRegistry()
        val resolvedLazyToolRegistry = LazyToolRegistry()
        definition.tools.forEach { name ->
            runtimeLazyToolRegistry?.getOrNull(name)?.let {
                resolvedLazyToolRegistry.register(it)
            } ?: runtimeToolRegistry.getOrNull(name)?.let {
                resolvedToolRegistry.register(it)
            } ?: log.warn("Runtime Tool not found: $name")
        }

        // lazy 表是 runtime 能力的投影：runtime 未提供 lazy 表 = 全局无此能力，返回 null；
        // 提供但未命中（或名单里没有 lazy 条目）才保留空表，可被 update 补入，
        // 是否安装 lazy 通道仍由 spawn 侧 lazyTools() 按表内容决定。
        // 普通工具表不区分：没有工具时空表与 null 对 agent 等价（都不产生工具）。
        return resolvedToolRegistry to resolvedLazyToolRegistry.takeIf { runtimeLazyToolRegistry != null }
    }

    private fun resolveToolsets(
        runtime: AgentRuntime,
        definition: AgentDefinition
    ): ToolsetRegistry? {
        val names = definition.toolsets
        // 空名单：不装该类通道（spawn 不安装对应插件）；先判空再取 runtime 表，避免无谓 copy
        if (names != null && names.isEmpty()) return null

        val runtimeRegistry = runtime.toolsetRegistry ?: return null
        // 全量：getter 已返回防御性副本，直接作为本 agent 私有表（无需再 copy）
        if (names == null) return runtimeRegistry

        val resolved = ToolsetRegistry()
        names.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Toolset not found: $name")
        }
        return resolved
    }

    /**
     * 解析 skill 通道：把定义名单投影成单个 agent 的扁平 [SkillRegistry]。
     *
     * 与 MCP 的「非空名单恒建私有表」不同，skill 通道**必须先有全局表**：无论
     * [AgentDefinition.SkillBundle.Ref] 还是 [AgentDefinition.SkillBundle.Defined]，最终都从
     * [AgentRuntime.skillBundleRegistry] 取分组 —— Ref 关联共享域、Defined 关联 owner 私有域
     * （其 skills 由 resolve 之前调用 `SkillBundleRegistry.register(entries, owner, loader)`
     * 预加载进 registry），两者都不自包含。全局表缺失
     * 即无此能力，直接返回 null，即使名单里含 Defined 也不内联。
     */
    private fun resolveSkills(runtime: AgentRuntime, definition: AgentDefinition): SkillRegistry? {
        // 空名单：不装 skill 通道（spawn 不安装对应插件）；先判空再取 runtime 表，避免嵌套表无谓深 copy
        val bundles = definition.skillBundles
        if (bundles != null && bundles.isEmpty()) return null

        val runtimeRegistry = runtime.skillBundleRegistry ?: return null

        val resolved = SkillRegistry()
        runtimeRegistry.projectSkills(definition).values.forEach { resolved.register(it) }
        return resolved
    }

    /**
     * 解析子代理通道。与 tools / toolsets 等能力名单的「null 全量跟随」不同，本通道定义
     * 缺省（null）与空名单均表示禁用——subagent 是委派扩展而非通用能力基线，默认不应
     * 关联任何子代理；只有显式列出名字才建私有表（未命中只告警，表保留待 update 补入）。
     */
    private fun resolveSubagents(
        runtime: AgentRuntime,
        definition: AgentDefinition
    ): SubagentRegistry? {
        if (definition.subagents.isNullOrEmpty()) return null

        val runtimeRegistry = runtime.subagentRegistry ?: return null

        val resolved = SubagentRegistry()
        definition.subagents.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Subagent not found: $name")
        }
        return resolved
    }

    /**
     * 解析 LLM provider：引用形态（[AgentDefinition.LlmProvider.Ref]）从 runtime 全局注册表按名
     * 关联同名共享实例（无论 [AgentDefinition.LlmProvider.Ref.model] 是否为 null，都直接返回
     * 共享 base 实例，模型覆盖由 scope 转发层承载）；完整形态
     * （[AgentDefinition.LlmProvider.Defined]）直接构造运行时实例；缺省（provider 为 null）取
     * 全局表的默认——注册顺序第一个（[LlmProviderRegistry.getDefault]），这是契约本身，不告警。
     *
     * LLM 是单实例（scope 持有单个 provider），引用未命中、或缺省时全局表为空即 fail-fast ——
     * 与 MCP 的「名单先声明、全局后注册，未命中只告警」不同：agent 必须有 LLM 才能运行，
     * 无法留空待补。
     */
    private fun resolveProvider(runtime: AgentRuntime, definition: AgentDefinition): LlmProvider {
        return when (val provider = definition.provider) {
            is AgentDefinition.LlmProvider.Ref ->
                runtime.llmProviderRegistry?.getOrNull(provider.name)
                    ?: throw NoSuchElementException("Runtime LlmProvider not found: ${provider.name}")

            is AgentDefinition.LlmProvider.Defined -> provider.toLlmProvider()

            null -> runtime.llmProviderRegistry?.getDefault()
                ?: throw NoSuchElementException(
                    "Definition '${definition.name}' omits provider and runtime has no LlmProvider to default to"
                )
        }
    }

    /**
     * 解析 MCP 通道：内联（完整形态）与引用（名字形态）都放进本 agent 私有的 [McpRegistry]。
     *
     * - [AgentDefinition.Mcp.Defined] → 转为运行时 [io.github.yeyi.agent.mcp.Mcp]，连接由 spawn 创建并负责关闭；
     * - [AgentDefinition.Mcp.Ref] → 从 runtime 全局注册表按 name 关联同名实例（按引用共享，
     *   连接归 runtime）。
     *
     * [AgentDefinition.mcps] 为 null 表示全量跟随全局注册表；空名单不装该通道。引用未命中
     * 的名字只告警（名单先声明、全局后注册是合法场景）：非空名单恒建私有表，因此引用名
     * 可由 [AgentRuntime.update] 补入。恒建是因为 [AgentDefinition.Mcp.Defined] 自包含（直接转
     * [io.github.yeyi.agent.mcp.Mcp]，不依赖全局表），即便 runtime 无全局表也能内联承载 ——
     * 与 skill 通道「必须先有全局表」不同。
     */
    private fun resolveMcps(runtime: AgentRuntime, definition: AgentDefinition): McpRegistry? {
        // 全量跟随：必须有全局注册表，否则无此能力（该通道不安装，update 也不会补建）；
        // getter 已返回防御性副本，直接作为本 agent 私有表（无需再 copy）
        val mcps = definition.mcps ?: return runtime.mcpRegistry

        // 空名单：不装 MCP 通道
        if (mcps.isEmpty()) return null

        // 名单：完整条目 → 内联实例；引用条目 → 从全局关联同名实例（按引用共享）
        // 仅名单含引用条目时才取全局表副本：既避免 forEach 内反复触发 getter copy，
        // 也避免纯内联名单（全为 Defined）的无谓 copy
        val runtimeRegistry = if (mcps.any { it is AgentDefinition.Mcp.Ref }) runtime.mcpRegistry else null
        val resolved = McpRegistry(ClientInfo(definition.name, definition.version.toString()))
        mcps.forEach {
            when (it) {
                is AgentDefinition.Mcp.Ref -> {
                    val mcp = runtimeRegistry?.getOrNull(it.name)
                    if (mcp != null) resolved.register(mcp)
                    else log.warn("Runtime Mcp not found: ${it.name}")
                }

                is AgentDefinition.Mcp.Defined -> resolved.register(it.toMcp())
            }
        }
        return resolved
    }
}

/**
 * 把完整形态的 LLM provider 条目转换为运行时 [LlmProvider] 实例。
 */
internal fun AgentDefinition.LlmProvider.Defined.toLlmProvider(): LlmProvider = when (this) {
    is AgentDefinition.LlmProvider.Defined.OpenAi -> OpenAiProvider(
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model
    )

    is AgentDefinition.LlmProvider.Defined.Anthropic -> AnthropicProvider(
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model
    )
}

/**
 * 把完整形态的 MCP 条目转换为可注册的运行时 [Mcp] 实例。
 */
internal fun AgentDefinition.Mcp.Defined.toMcp(): Mcp {
    val t = transport
    return object : Mcp() {
        override val name: String = this@toMcp.name
        override val description: String = this@toMcp.description
        override val client: McpClient = McpClient(
            when (t) {
                is AgentDefinition.Mcp.Transport.Stdio -> StdioTransport(
                    command = listOf(t.command) + t.args,
                    env = t.env,
                    workingDirectory = t.workingDirectory
                )

                is AgentDefinition.Mcp.Transport.Http -> HttpTransport(
                    endpoint = t.url,
                    httpHeaders = t.headers
                )
            }
        )
    }
}

/**
 * 按定义名单把 [SkillBundleRegistry] 投影成单个 agent 的扁平 skill 表。
 *
 * [AgentDefinition.skillBundles] 为 null 时全量跟随共享域（按注册顺序合并所有共享分组）；
 * 非空名单按名挑选分组，但按条目形态分流：[AgentDefinition.SkillBundle.Ref] 从共享域关联
 * 同名分组，[AgentDefinition.SkillBundle.Defined] 从私有域（owner = [AgentDefinition.name]）
 * 关联同名分组——Defined 独享，不进共享域、不参与 null 全量。未命中只告警（名单先声明、
 * 分组后注册是合法场景，表保留待 [AgentRuntime.update] 补入）。Defined 的
 * [AgentDefinition.SkillBundle.Defined.path] 不在 resolve 阶段解析：由 resolve 之前调用
 * `SkillBundleRegistry.register(entries, owner, loader)` 把 path 扫描出的分组预加载进
 * registry 私有域，保持本函数纯函数、无 I/O。
 * 合并时重名靠前优先：名单靠前分组内的同名 skill 先命中，后面的不覆盖。
 */
internal fun SkillBundleRegistry.projectSkills(definition: AgentDefinition): Map<String, Skill> {
    val bundles = definition.skillBundles
    val enabled = bundles?.mapNotNull {
        val bundle = when (it) {
            is AgentDefinition.SkillBundle.Ref -> getOrNull(null, it.name)
            is AgentDefinition.SkillBundle.Defined -> getOrNull(definition.name, it.name)
        }
        if (bundle == null) log.warn("Runtime SkillBundle not found: ${it.name}")
        bundle
    } ?: all()

    val result = LinkedHashMap<String, Skill>()
    enabled.forEach { bundle ->
        bundle.skills.all().forEach { skill ->
            if (skill.name in result) {
                log.warn("Skill '${skill.name}' in bundle '${bundle.name}' is shadowed by an earlier bundle")
            } else {
                result[skill.name] = skill
            }
        }
    }
    return result
}
