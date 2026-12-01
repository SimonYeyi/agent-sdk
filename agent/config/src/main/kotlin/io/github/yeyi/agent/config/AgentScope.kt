package io.github.yeyi.agent.config

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.ClientInfo
import io.github.yeyi.agent.mcp.Mcp
import io.github.yeyi.agent.mcp.McpClient
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.HttpTransport
import io.github.yeyi.agent.mcp.StdioTransport
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.providers.anthropic.AnthropicProvider
import io.github.yeyi.agent.providers.openai.OpenAiProvider
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

/**
 * Agent 运行时上下文，封装各组件注册表及运行时注入项。
 *
 * 只装「可复用的运行时组件」：同一份 scope 可 spawn 多个 agent。
 * 会话记忆与 agent 身份不在此列——二者都是单个 agent 实例级的东西，
 * 由 [io.github.yeyi.agent.config.spawn] 的 agentId / memory 参数单独传入。
 *
 * @param toolRegistry 工具注册表
 * @param lazyToolRegistry 延迟加载工具注册表
 * @param toolsetRegistry 工具集注册表
 * @param skillRegistry 技能注册表
 * @param subagentRegistry 子代理注册表
 * @param hook 运行时观察/介入 hook，null 表示不挂（AgentBuilder 默认空操作）
 * @param modalityAdapter 历史消息 media 可见性适配器，null 表示默认策略（取 memory 归档）
 */
public class AgentScope(
    public val toolRegistry: ToolRegistry? = null,
    public val lazyToolRegistry: LazyToolRegistry? = null,
    public val toolsetRegistry: ToolsetRegistry? = null,
    public val skillRegistry: SkillRegistry? = null,
    public val subagentRegistry: SubagentRegistry? = null,
    public val hook: AgentHook? = null,
    public val modalityAdapter: ModalityAdapter? = null
) {
    /**
     * 创建 AgentResolver 实例。
     */
    public fun resolver(): AgentResolver = AgentResolver(this)
}

/**
 * 从 AgentScope 解析运行时所需的组件。
 */
public class AgentResolver internal constructor(private val scope: AgentScope) {

    /**
     * Agent 解析结果信息。
     */
    public class ResolveInfo(
        public val toolRegistry: ToolRegistry?,
        public val lazyToolRegistry: LazyToolRegistry?,
        public val toolsetRegistry: ToolsetRegistry?,
        public val skillRegistry: SkillRegistry?,
        public val subagentRegistry: SubagentRegistry?,
        public val llmProvider: LlmProvider,
        public val mcpRegistry: McpRegistry?
    )

    /**
     * 一次性解析所有组件，按正确顺序。
     */
    public fun resolve(definition: AgentDefinition): ResolveInfo {
        val (toolRegistry, lazyToolRegistry) = resolveTools(definition)
        val toolsetRegistry = resolveToolsets(definition)
        val skillRegistry = resolveSkills(definition)
        val subagentRegistry = resolveSubagents(definition)
        val llmProvider = resolveProvider(definition)
        val mcpRegistry = resolveMcps(definition)
        return ResolveInfo(
            toolRegistry = toolRegistry,
            lazyToolRegistry = lazyToolRegistry,
            toolsetRegistry = toolsetRegistry,
            skillRegistry = skillRegistry,
            subagentRegistry = subagentRegistry,
            llmProvider = llmProvider,
            mcpRegistry = mcpRegistry
        )
    }

    private fun resolveTools(definition: AgentDefinition): Pair<ToolRegistry?, LazyToolRegistry?> {
        // 全量：直接复用 scope 的表 —— 构建后向 scope 注册的工具，下一轮请求即可见。
        // 安全性来自 builder 侧：插件与 tool() 写各自本地表，tools(registry) 只追加只读，不会写回 scope。
        if (definition.tools == null) {
            return scope.toolRegistry to scope.lazyToolRegistry
        }

        // 按名挑选：一次性快照，"此刻这些工具"就是语义本身。元素仍按引用共享，
        // 其内部变化（如 toolset 成员增删）继续实时生效；集合成员不随 scope 后续增删变化。
        val resolvedToolRegistry = ToolRegistry()
        val resolvedLazyToolRegistry = LazyToolRegistry()
        definition.tools.forEach { name ->
            scope.lazyToolRegistry?.getOrNull(name)?.let {
                resolvedLazyToolRegistry.register(it)
            } ?: scope.toolRegistry?.getOrNull(name)?.let {
                resolvedToolRegistry.register(it)
            } ?: log.warn("Runtime Tool not found: $name")
        }

        return resolvedToolRegistry to resolvedLazyToolRegistry.takeUnless { it.isEmpty() }
    }

    private fun resolveToolsets(definition: AgentDefinition): ToolsetRegistry? {
        val scopeRegistry = scope.toolsetRegistry ?: return null
        // 全量：复用 scope 的表，构建后向 scope 注册的 Toolset 下一轮请求即可见。
        // MCP 走「私有表追加」，不会再写回这张共享表。
        if (definition.toolsets == null) return scopeRegistry

        val resolved = ToolsetRegistry()
        definition.toolsets.forEach { name ->
            scopeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Toolset not found: $name")
        }
        return if (resolved.isEmpty()) null else resolved
    }

    private fun resolveSkills(definition: AgentDefinition): SkillRegistry? {
        val scopeRegistry = scope.skillRegistry ?: return null
        // 全量：复用 scope 的表 —— 构建后向 scope 注册的 Skill 下一轮请求即可见。
        if (definition.skills == null) return scopeRegistry

        val resolved = SkillRegistry()
        definition.skills.forEach { name ->
            scopeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Skill not found: $name")
        }
        return if (resolved.isEmpty()) null else resolved
    }

    private fun resolveSubagents(definition: AgentDefinition): SubagentRegistry? {
        val scopeRegistry = scope.subagentRegistry ?: return null
        // 全量：复用 scope 的表 —— 构建后向 scope 注册的 Subagent 下一轮请求即可见。
        if (definition.subagents == null) return scopeRegistry

        val resolved = SubagentRegistry()
        definition.subagents.forEach { name ->
            scopeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Subagent not found: $name")
        }
        return if (resolved.isEmpty()) null else resolved
    }

    private fun resolveProvider(definition: AgentDefinition): LlmProvider {
        return when (definition.provider) {
            is AgentDefinition.Provider.OpenAi -> OpenAiProvider(
                baseUrl = definition.provider.baseUrl,
                model = definition.provider.model,
                apiKey = definition.provider.apiKey
            )

            is AgentDefinition.Provider.Anthropic -> AnthropicProvider(
                baseUrl = definition.provider.baseUrl,
                model = definition.provider.model,
                apiKey = definition.provider.apiKey
            )
        }
    }

    private fun resolveMcps(definition: AgentDefinition): McpRegistry? {
        if (definition.mcps.isNullOrEmpty()) return null
        val registry = McpRegistry(ClientInfo(definition.name, definition.version.toString()))
        definition.mcps.forEach { config ->
            val mcp = object : Mcp() {
                override val name: String = config.name
                override val description: String = config.description
                override val client: McpClient = McpClient(
                    when (val t = config.transport) {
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
            registry.register(mcp)
        }
        return registry
    }
}
