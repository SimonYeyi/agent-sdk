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
        // 不会落到 runtime 共享表上。runtime 后续增删暂不自动跟随。
        if (definition.tools == null) {
            return runtime.toolRegistry?.copy() to runtime.lazyToolRegistry?.copy()
        }

        // 按名挑选：一次性快照，"此刻这些工具"就是语义本身。元素仍按引用共享，
        // 其内部变化（如 toolset 成员增删）继续实时生效；集合成员不随 runtime 后续增删变化。
        val resolvedToolRegistry = ToolRegistry()
        val resolvedLazyToolRegistry = LazyToolRegistry()
        definition.tools.forEach { name ->
            runtime.lazyToolRegistry?.getOrNull(name)?.let {
                resolvedLazyToolRegistry.register(it)
            } ?: runtime.toolRegistry?.getOrNull(name)?.let {
                resolvedToolRegistry.register(it)
            } ?: log.warn("Runtime Tool not found: $name")
        }

        return resolvedToolRegistry to resolvedLazyToolRegistry.takeUnless { it.isEmpty() }
    }

    private fun resolveToolsets(runtime: AgentRuntime, definition: AgentDefinition): ToolsetRegistry? {
        val runtimeRegistry = runtime.toolsetRegistry ?: return null
        // 全量：拷贝一份给本 agent —— scope 是单 agent 私有的，插件写入不落到 runtime 共享表。
        // runtime 后续增删暂不自动跟随。
        if (definition.toolsets == null) return runtimeRegistry.copy()

        val resolved = ToolsetRegistry()
        definition.toolsets.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Toolset not found: $name")
        }
        return if (resolved.isEmpty()) null else resolved
    }

    private fun resolveSkills(runtime: AgentRuntime, definition: AgentDefinition): SkillRegistry? {
        val runtimeRegistry = runtime.skillRegistry ?: return null
        // 全量：拷贝一份给本 agent —— scope 是单 agent 私有的。
        // runtime 后续增删暂不自动跟随。
        if (definition.skills == null) return runtimeRegistry.copy()

        val resolved = SkillRegistry()
        definition.skills.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Skill not found: $name")
        }
        return if (resolved.isEmpty()) null else resolved
    }

    private fun resolveSubagents(runtime: AgentRuntime, definition: AgentDefinition): SubagentRegistry? {
        val runtimeRegistry = runtime.subagentRegistry ?: return null
        // 全量：拷贝一份给本 agent —— scope 是单 agent 私有的。
        // runtime 后续增删暂不自动跟随。
        if (definition.subagents == null) return runtimeRegistry.copy()

        val resolved = SubagentRegistry()
        definition.subagents.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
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
