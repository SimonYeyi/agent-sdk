package io.github.yeyi.agent

import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.memory.MediaArchivable
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.modality.DefaultModalityAdapter
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.tool.CompositeToolRegistry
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
 * [AgentHook] 是开放式扩展点：builder 只做“接入”。若传入的 hook 实现 [AgentHook.Layerable]，
 * [build] 会自动派生叠加层，插件注册不会写回宿主实例，调用方无需关心层级；
 * 分层与组合的实现归 `agent/hook` 模块的 HookPipeline。
 *
 * ## Validation
 *
 * - [llmProvider] must be set before calling [build]; otherwise [IllegalArgumentException] is thrown.
 * - Registering two tools with the same name throws [io.github.yeyi.agent.tool.ToolDuplicateException]
 *   at registration time; [build] additionally validates the merged tables (builder-local plus
 *   [tools]-appended registries), so a conflicting name fails at build instead of during a run.
 *
 * Plugins are NOT built in here: that concept is a higher-level composition (see
 * [plugin] for the plugin extension point). The core builder only deals with persona, tools, memory, hook, and the LLM provider.
 */
public class AgentBuilder {
    private var id: String? = null
    private var persona: AgentPersona = AgentPersona("You are a helpful assistant.")
    private var llmProvider: LlmProvider? = null
    private var memory: Memory = InMemoryMemory()
    private var maxRounds: Int = 20
    private var maxIterations: Int = 20
    private var modalityAdapter: ModalityAdapter? = null
    private var hook: AgentHook = NoOpAgentHook

    private val toolRegistry: CompositeToolRegistry = CompositeToolRegistry()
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

    /** 设置 LLM Provider。必须在 [build] 前调用。 */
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
        this.maxRounds = maxRounds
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
     * 若它是 [AgentHook.Layerable] 的实现，[build] 会自动派生叠加层。
     * 插件通过 [AgentPluginContext.hookPipeline] 注册的 hook 落在该层，不会写回传入实例；
     * 传入实例后续增删对下一轮事件可见。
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
     * 追加一个工具注册表，只读参与读取与执行路由。
     *
     * 每次请求实时读取，因此后续增删对已构建的 agent 可见；
     * [tool] / [tools] 与插件注册始终写入 builder 自己的表，不会落到传入的 [registry] 上。
     * 与本地工具重名时，[build] 会抛出 [io.github.yeyi.agent.tool.ToolDuplicateException]。
     */
    public fun tools(registry: ToolRegistry) {
        toolRegistry.append(registry)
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

    private fun installPlugins(hook: AgentHook) {
        val pluginContext = object : AgentPluginContext {
            override val hookPipeline: AgentHook get() = hook
            override fun registerTool(tool: Tool) = toolRegistry.register(tool)
            override fun addInstruction(label: String?, content: () -> String?) {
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
     * tool registry, persona, and host hook (they are handed over by reference), so a later
     * `tool(...)` / `tools(registry)` or persona mutation on that state is visible to every agent
     * already built. Plugin tool registrations go to the builder's own table instead of the
     * injected registry, while plugin hook registrations go to the per-build overlay layer when the
     * hook implements [AgentHook.Layerable]. Plugin instructions are written into the shared persona — use
     * a dedicated persona instance per agent if their instructions must not mix.
     * Plugins are installed on every `build()`, so a plugin registering a fresh tool instance
     * fails the second build with [AgentPlugin.InstallException] (cause:
     * [io.github.yeyi.agent.tool.ToolDuplicateException]) — one builder is meant to be built once;
     * use a fresh builder for an independent agent.
     *
     * @throws IllegalArgumentException if [llmProvider] has not been set.
     */
    public fun build(): OmniAgent {
        val provider = requireNotNull(llmProvider) { "llmProvider must be set" }
        val modalityAdapter = modalityAdapter
            ?: DefaultModalityAdapter((memory as? MediaArchivable)?.mediaArchive)
        val hook = (hook as? AgentHook.Layerable)?.layer() ?: hook

        installPlugins(hook)

        // 构建期合并一次：跨来源（本地表 / tools(registry) / 插件注册）的重名在此即失败，
        // 而不是拖到运行后首次 buildRequest 才抛
        toolRegistry.all()

        return ReActAgent(
            id = id ?: UUID.randomUUID().toString(),
            persona = persona,
            llmProvider = provider,
            memory = memory,
            maxRounds = maxRounds,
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
