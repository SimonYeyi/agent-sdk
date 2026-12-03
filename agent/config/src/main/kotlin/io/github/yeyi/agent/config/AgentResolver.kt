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
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.skill.copy
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.subagent.copy
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.copy
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.copy
import io.github.yeyi.agent.toolset.ToolsetRegistry
import io.github.yeyi.agent.toolset.copy

/**
 * 从 [AgentRuntime] 与 [AgentDefinition] 解析出单个 agent 的 [AgentScope]。
 *
 * 只负责「definition → 组件」；agentId / memory 由 spawn 传入并原样放进 scope。
 */
internal object AgentResolver {
    internal fun resolve(
        runtime: AgentRuntime,
        definition: AgentDefinition,
        agentId: String,
        memory: Memory
    ): AgentScope {
        val (toolRegistry, lazyToolRegistry) = resolveTools(runtime, definition)
        val toolsetRegistry = resolveToolsets(runtime, definition)
        val skillRegistry = resolveSkills(runtime, definition)
        val subagentRegistry = resolveSubagents(runtime, definition)
        val llmProvider = resolveProvider(definition)
        val mcpRegistry = resolveMcps(definition)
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
            hook = runtime.hook,
            modalityAdapter = runtime.modalityAdapter
        )
    }

    private fun resolveTools(
        runtime: AgentRuntime,
        definition: AgentDefinition
    ): Pair<ToolRegistry?, LazyToolRegistry?> {
        // 全量：拷贝一份给本 agent —— scope 是单 agent 私有的，插件与调用方的写入
        if (definition.tools == null) {
            return runtime.toolRegistry?.copy() to runtime.lazyToolRegistry?.copy()
        }

        // 空名单 = 显式禁用：不安装工具通道
        if (definition.tools.isEmpty()) return null to null

        // 按名挑选：未命中只告警，表仍保留（可能为空）—— 名单已声明该能力，
        // 后续 runtime 出现同名条目时由 syncScopes 补入。元素按引用共享，
        // 其内部变化（如 toolset 成员增删）继续实时生效。
        val resolvedToolRegistry = ToolRegistry()
        val resolvedLazyToolRegistry = LazyToolRegistry()
        definition.tools.forEach { name ->
            runtime.lazyToolRegistry?.getOrNull(name)?.let {
                resolvedLazyToolRegistry.register(it)
            } ?: runtime.toolRegistry?.getOrNull(name)?.let {
                resolvedToolRegistry.register(it)
            } ?: log.warn("Runtime Tool not found: $name")
        }

        // lazy 表是 runtime 能力的投影：runtime 未提供 lazy 表 = 全局无此能力，返回 null；
        // 提供但未命中（或名单里没有 lazy 条目）才保留空表，可被 syncScopes 补入，
        // 是否安装 lazy 通道仍由 spawn 侧 lazyTools() 按表内容决定。
        // 普通工具表不区分：没有工具时空表与 null 对 agent 等价（都不产生工具）。
        return resolvedToolRegistry to resolvedLazyToolRegistry.takeIf { runtime.lazyToolRegistry != null }
    }

    private fun resolveToolsets(
        runtime: AgentRuntime,
        definition: AgentDefinition
    ): ToolsetRegistry? {
        val runtimeRegistry = runtime.toolsetRegistry ?: return null
        // 全量：拷贝一份给本 agent —— scope 是单 agent 私有的，插件写入不落到 runtime 共享表。
        if (definition.toolsets == null) return runtimeRegistry.copy()

        // 空名单 = 显式禁用：不安装该类通道
        if (definition.toolsets.isEmpty()) return null

        val resolved = ToolsetRegistry()
        definition.toolsets.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Toolset not found: $name")
        }
        return resolved
    }

    private fun resolveSkills(runtime: AgentRuntime, definition: AgentDefinition): SkillRegistry? {
        val runtimeRegistry = runtime.skillRegistry ?: return null
        // 全量：拷贝一份给本 agent —— scope 是单 agent 私有的。
        if (definition.skills == null) return runtimeRegistry.copy()

        // 空名单 = 显式禁用：不安装该类通道
        if (definition.skills.isEmpty()) return null

        val resolved = SkillRegistry()
        definition.skills.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Skill not found: $name")
        }
        return resolved
    }

    private fun resolveSubagents(
        runtime: AgentRuntime,
        definition: AgentDefinition
    ): SubagentRegistry? {
        val runtimeRegistry = runtime.subagentRegistry ?: return null
        // 全量：拷贝一份给本 agent —— scope 是单 agent 私有的。
        if (definition.subagents == null) return runtimeRegistry.copy()

        // 空名单 = 显式禁用：不安装该类通道
        if (definition.subagents.isEmpty()) return null

        val resolved = SubagentRegistry()
        definition.subagents.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Subagent not found: $name")
        }
        return resolved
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
