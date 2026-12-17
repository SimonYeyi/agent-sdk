package io.github.yeyi.agent

import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.RetryableLlmProvider
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.MediaArchivable
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.modality.DefaultModalityAdapter
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolRegistry
import java.util.UUID

/**
 * DSL builder for [Agent]. Obtain an instance via the top-level [agent] factory function.
 *
 * `build()` produces an [OmniAgent] configured from the current builder state.
 *
 * ## 职责边界
 *
 * 只负责组装 agent 的核心要素：LLM provider、工具、记忆与 ReAct 循环参数。
 *
 * [AgentHook] 是开放式扩展点：builder 只做“接入”，传入实例被直接使用。
 * 插件通过 [AgentPluginContext.hookPipeline] 注册的 hook 会写入该实例；
 * 若该实例被多个 agent 共享，插件注册会互相可见 —— 需要隔离时由配置方传入独立实例
 * （`agent/hook` 模块的流水线提供 `copy()`）。
 *
 * ## Validation
 *
 * - [llmProvider] must be set before calling [build]; otherwise [IllegalArgumentException] is thrown.
 * - Registering two different tools with the same name throws [IllegalStateException]
 *   at registration time (including when [tools] adopts an external registry whose contents
 *   conflict with builder-local tools).
 *
 * Plugins are NOT built in here: that concept is a higher-level composition (see
 * [plugin] for the plugin extension point). The core builder only deals with persona, tools, memory, hook, and the LLM provider.
 */
public class AgentBuilder {
    private var id: String? = null
    private var persona: AgentPersona = AgentPersona("You are a helpful assistant.")
    private var llmProvider: LlmProvider? = null
    private var memory: Memory = InMemoryMemory()
    private var maxMemoryRounds: Int = 20
    private var maxIterations: Int = 20
    private var modalityAdapter: ModalityAdapter? = null
    private var hook: AgentHook = NoOpAgentHook

    private var toolRegistry: ToolRegistry = ToolRegistry()
    private val plugins = mutableMapOf<String, AgentPlugin<*>>()

    /** 设置 agent 身份标识（默认不配置，构建时自动生成实例唯一 UUID） */
    public fun id(id: String) {
        this.id = id
    }

    /**
     * 设置 Agent 人设，按引用持有。
     *
     * 构建产物与调用方共享同一份 persona：之后对它的修改（包括 [AgentPersona.extra] 的动态
     * supplier）在下一轮渲染中可见；插件通过 [AgentPluginContext.addInstruction] 的写入也会
     * 落到它上面。因此每个 agent 应使用独立的 persona 实例，不要跨 agent 复用同一对象。
     */
    public fun persona(persona: AgentPersona) {
        this.persona = persona
    }

    /**
     * 设置 LLM Provider。必须在 [build] 前调用。
     *
     * [build] 默认在传入的 provider 外包一层 [RetryableLlmProvider]（仅重试传输层失败与 5xx；
     * 4xx、上下文溢出与其余确定性失败不重试）。传入的若已是 [RetryableLlmProvider] 则按原样使用，
     * 可借此自定义重试次数与退避。
     */
    public fun llmProvider(provider: LlmProvider) {
        llmProvider = provider
    }

    /**
     * 设置 Memory 实现及历史轮次上限。
     *
     * @param memory 对话历史存储，默认 [InMemoryMemory]
     * @param maxRounds Memory 中保留的最大对话轮数（每轮含 user+assistant），超限后旧轮次会被摘要压缩
     */
    public fun memory(memory: Memory, maxRounds: Int = 20) {
        this.memory = memory
        this.maxMemoryRounds = maxRounds
    }

    /** 设置最大迭代次数（LLM 调用次数），默认 20。 */
    public fun maxIterations(iterations: Int) {
        require(iterations > 0) { "maxIterations must be positive" }
        maxIterations = iterations
    }

    /** 设置多模态适配器。用于自定义模型对于历史消息中 media 的可见性 */
    public fun modalityAdapter(adapter: ModalityAdapter) {
        this.modalityAdapter = adapter
    }

    /**
     * @param hook 挂单个 hook，或挂一个已组合好的 hook 树。
     *
     * 按引用直接使用：插件通过 [AgentPluginContext.hookPipeline] 注册的 hook 写入该实例，
     * 之后对它的增删在下一轮事件中可见。若它被多个 agent 共享，写入会互相可见 ——
     * 需要 agent 级隔离时传入独立实例（`agent/hook` 模块的流水线提供 `copy()`）。
     */
    public fun hook(hook: AgentHook) {
        this.hook = hook
    }

    /** 注册单个工具。 */
    public fun tool(tool: Tool) {
        toolRegistry.register(tool)
    }

    /** 注册多个工具。 */
    public fun tools(tools: Iterable<Tool>) {
        toolRegistry.register(tools)
    }

    /**
     * 接管一个工具注册表：当前已注册的工具先并入 [registry]，随后本 builder 的
     * [tool] / [tools] 与插件注册都直接写入它。
     *
     * 因此构建后向该表增删工具，下一轮请求即可见。接管意味着写入会出现在传入实例上：
     * 若它被多个 agent 共享，需要隔离时由配置方传入 `ToolRegistry.copy()` 出的副本。
     * 与已注册工具重名时立即抛 [IllegalStateException]。
     */
    public fun tools(registry: ToolRegistry) {
        registry.register(toolRegistry.all())
        toolRegistry = registry
    }

    /**
     * 安装插件。
     *
     * 用法1 — 插件自带的 config + block 配置：
     * ```kotlin
     * plugin(MyPlugin()) {
     *     configItem(...)
     * }
     * ```
     *
     * 用法2 — 外部已有 config：
     * ```kotlin
     * val config = MyConfig().apply { configItem(...) }
     * plugin(MyPlugin(config))
     * ```
     *
     * configure 在 `plugin()` 注册时立即执行；install 统一在 [build] 时执行。
     *
     * @throws AgentPlugin.InstallException if a plugin with the same id is already installed.
     */
    public fun <C : Any, P : AgentPlugin<C>> plugin(plugin: P, configure: C.() -> Unit = {}) {
        if (plugin.id in plugins) {
            throw AgentPlugin.InstallException(
                "Plugin with id '${plugin.id}' is already installed. Only one plugin of each type is allowed.",
            )
        }
        plugin.configure(configure)
        plugins[plugin.id] = plugin
    }

    /** 按 id 反查已注册插件（泛型能力，不感知具体插件）。 */
    public fun findPlugin(id: String): AgentPlugin<*>? = plugins[id]

    private fun installPlugins() {
        val pluginContext = object : AgentPluginContext {
            override val hookPipeline: AgentHook get() = hook
            override fun registerTool(tool: Tool) = toolRegistry.register(tool)
            override fun addInstruction(label: String?, content: suspend () -> String?) {
                persona.extra(label, content)
            }
        }
        plugins.values.forEach { p ->
            try {
                p.install(pluginContext)
            } catch (e: Throwable) {
                throw AgentPlugin.InstallException("Plugin '${p.id}' installation failed", e)
            }
        }
    }

    /**
     * Terminal operation: snapshots the current builder state and returns a fresh [OmniAgent].
     *
     * Re-calling `build()` on the same builder produces two agents that **share** the same
     * tool registry, persona, and hook (they are handed over by reference). Plugin tool and hook
     * registrations therefore land on those shared instances and are visible to every agent using
     * them; pass a dedicated registry / pipeline (or `copy()`) if isolation is required.
     * Plugin instructions are written into the shared persona — use a dedicated persona instance
     * per agent if their instructions must not mix. Plugins are installed on every `build()`, so a
     * plugin registering a fresh tool instance fails the second build with
     * [AgentPlugin.InstallException]. The cause is whatever the plugin hit — typically
     * [IllegalStateException] from a duplicate tool name, but also plugin assembly conflicts
     * (e.g. binding an already-used registry). One builder is meant to be built once; use a fresh
     * builder for an independent agent.
     *
     * @throws IllegalArgumentException if [llmProvider] has not been set.
     */
    public fun build(): OmniAgent {
        val provider = requireNotNull(llmProvider) { "llmProvider must be set" }
        val modalityAdapter = modalityAdapter
            ?: DefaultModalityAdapter((memory as? MediaArchivable)?.mediaArchive)

        installPlugins()

        return ReActAgent(
            id = id ?: UUID.randomUUID().toString(),
            persona = persona,
            llmProvider = provider as? RetryableLlmProvider ?: RetryableLlmProvider(provider),
            memory = memory,
            maxMemoryRounds = maxMemoryRounds,
            maxIterations = maxIterations,
            modalityAdapter = modalityAdapter,
            hook = hook,
            toolRegistry = toolRegistry,
        )
    }
}

/**
 * Top-level DSL factory: builds and returns an [OmniAgent] by applying [block] to a fresh
 * [AgentBuilder] and immediately calling `build()`.
 *
 * Usage:
 * ```kotlin
 * val a = agent {
 *     persona(AgentPersona(role = "You are a helpful assistant."))
 *     llmProvider(openAiProvider)
 *     tool(WeatherTool())
 * }
 * ```
 *
 * @param block configuration block executed against a fresh [AgentBuilder].
 * @return a new [OmniAgent] ready to run.
 * @throws IllegalArgumentException if [AgentBuilder.llmProvider] is not set inside [block].
 */
public fun agent(block: AgentBuilder.() -> Unit): OmniAgent =
    AgentBuilder().apply(block).build()
