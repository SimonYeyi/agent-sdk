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
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

/**
 * 从 [AgentRuntime] 与 [AgentDefinition] 解析出单个 agent 的 [AgentScope]。
 *
 * 只负责「definition → 组件」；agentId / memory 由 spawn 传入并原样放进 scope。
 */
public class AgentResolver internal constructor(private val runtime: AgentRuntime) {

    /**
     * 一次性解析所有组件，组装成该 agent 的 [AgentScope]。
     */
    public fun resolve(definition: AgentDefinition, agentId: String, memory: Memory): AgentScope {
        val (toolRegistry, lazyToolRegistry) = resolveTools(definition)
        val toolsetRegistry = resolveToolsets(definition)
        val skillRegistry = resolveSkills(definition)
        val subagentRegistry = resolveSubagents(definition)
        val llmProvider = resolveProvider(definition)
        val mcpRegistry = resolveMcps(definition)
        return AgentScope(
            agentId = agentId,
            memory = memory,
            llmProvider = llmProvider,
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

    private fun resolveTools(definition: AgentDefinition): Pair<ToolRegistry?, LazyToolRegistry?> {
        // 全量：直接复用 runtime 的表 —— 构建后向 runtime 注册的工具，下一轮请求即可见。
        // 安全性来自 builder 侧：插件与 tool() 写各自本地表，tools(registry) 只追加只读，不会写回 runtime。
        if (definition.tools == null) {
            return runtime.toolRegistry to runtime.lazyToolRegistry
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

    private fun resolveToolsets(definition: AgentDefinition): ToolsetRegistry? {
        val runtimeRegistry = runtime.toolsetRegistry ?: return null
        // 全量：复用 runtime 的表，构建后向 runtime 注册的 Toolset 下一轮请求即可见。
        // MCP 走「私有表追加」，不会再写回这张共享表。
        if (definition.toolsets == null) return runtimeRegistry

        val resolved = ToolsetRegistry()
        definition.toolsets.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Toolset not found: $name")
        }
        return if (resolved.isEmpty()) null else resolved
    }

    private fun resolveSkills(definition: AgentDefinition): SkillRegistry? {
        val runtimeRegistry = runtime.skillRegistry ?: return null
        // 全量：复用 runtime 的表 —— 构建后向 runtime 注册的 Skill 下一轮请求即可见。
        if (definition.skills == null) return runtimeRegistry

        val resolved = SkillRegistry()
        definition.skills.forEach { name ->
            runtimeRegistry.getOrNull(name)?.let { resolved.register(it) }
                ?: log.warn("Runtime Skill not found: $name")
        }
        return if (resolved.isEmpty()) null else resolved
    }

    private fun resolveSubagents(definition: AgentDefinition): SubagentRegistry? {
        val runtimeRegistry = runtime.subagentRegistry ?: return null
        // 全量：复用 runtime 的表 —— 构建后向 runtime 注册的 Subagent 下一轮请求即可见。
        if (definition.subagents == null) return runtimeRegistry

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
