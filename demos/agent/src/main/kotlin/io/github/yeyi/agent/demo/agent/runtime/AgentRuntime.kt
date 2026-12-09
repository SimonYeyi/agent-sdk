package io.github.yeyi.agent.demo.agent.runtime

import android.content.Context
import io.github.yeyi.agent.Agent
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.OmniAgent
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.approval.ApprovalHook
import io.github.yeyi.agent.demo.agent.BuildConfig
import io.github.yeyi.agent.demo.agent.runtime.approval.AgentApprover
import io.github.yeyi.agent.demo.agent.runtime.mcp.CalculatorMcp
import io.github.yeyi.agent.demo.agent.runtime.mcp.IotHaMcp
import io.github.yeyi.agent.demo.agent.runtime.skills.NewsSkill
import io.github.yeyi.agent.demo.agent.runtime.skills.WeatherSkill
import io.github.yeyi.agent.demo.agent.runtime.subagents.ExternalHelpSubagent
import io.github.yeyi.agent.demo.agent.runtime.subagents.WeatherExpertSubagent
import io.github.yeyi.agent.demo.agent.runtime.tools.ChooseCityTool
import io.github.yeyi.agent.demo.agent.runtime.tools.GetDateTimeTool
import io.github.yeyi.agent.demo.agent.runtime.tools.GetLocationTool
import io.github.yeyi.agent.demo.agent.runtime.tools.WebSearchTool
import io.github.yeyi.agent.demo.agent.log.HttpLogger
import io.github.yeyi.agent.demo.agent.runtime.tools.WeatherCardTool
import io.github.yeyi.agent.demo.agent.ui.registerDemoCardTemplates
import io.github.yeyi.agent.genui.adapter.UiRenderAdapter
import io.github.yeyi.agent.genui.adapter.default.DefaultRenderAdapter
import io.github.yeyi.agent.genui.adapter.default.registerDefaultComponents
import io.github.yeyi.agent.genui.tool.GenUiTool
import io.github.yeyi.agent.hook.HookPipeline
import io.github.yeyi.agent.hook.copy
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.mcp.ClientInfo
import io.github.yeyi.agent.mcp.McpRegistry
import io.github.yeyi.agent.mcp.mcps
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.shared.sharedMemory
import io.github.yeyi.agent.providers.anthropic.AnthropicProvider
import io.github.yeyi.agent.providers.openai.OpenAiProvider
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.skill.skills
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.subagent.subagents
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.copy
import io.github.yeyi.agent.tool.lazy_loading.LazyTool
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.copy
import io.github.yeyi.agent.tool.lazy_loading.lazyTools
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import java.io.File

/**
 * 全局运行时：持有各 registry，按需组装出一个配好 Tool 与
 * 默认 LLM Provider 的 [Agent]。
 *
 * 与会话无关的 registry 是单例字段：所有 agent 复用同一份，而不是每次重建。
 *
 * 前台组件（产卡工具、审批器）是 agent 私有的：随 [buildAgent] 现场构造。
 */
object AgentRuntime {

    init {
        io.github.yeyi.agent.log.Logging.setDelegate { level, tag, msg ->
            android.util.Log.println(level.toAndroidLevel(), tag, msg)
        }
    }

    /**
     * 默认 LLM Provider：从 `local.properties` 读配置后建一次，所有 agent 共用。
     */
    private val provider: LlmProvider = createProvider()

    /**
     * Application Context：只有共享记忆要用它定位应用私有目录，其余装配不依赖 Android 环境。
     *
     * 之所以在 object 上持有一份而不顺着工厂签名往下传：ViewModel 是纯 JVM 类拿不到 Context，
     * 而共享目录是“按进程固定”的，本来也不是会话级参数。
     */
    private lateinit var appContext: Context

    /** 由 Activity 在首次访问 ChatViewModel 之前调用。 */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * hook 流水线模板：日志 hook 与审批策略都不需要 agent 私有数据，因此全局装配一份。
     *
     * 每次 build 时经 `copy()` 派生一条副本交给 agent：插件在 install 里注册的 hook 只落在
     * 该 agent 的副本上，不会串到其他会话。副本是快照——此后向本模板追加的 hook 只对之后
     * 新建的会话生效，已组装的 agent 不会跟随。
     * 将来接审批 UI 时，per-agent 的是**出口**（审批请求投到哪个会话），届时换成按 agent 构造的 ApprovalHook 即可。
     */
    val hookPipeline: HookPipeline = HookPipeline(listOf(ApprovalHook(AgentApprover())), logging = true)

    /**
     * 全局工具注册表：不依赖 agent 身份、可跨 agent 共享的工具，全 agent 共用一份。
     *
     * 当前为空——demo 现有工具都要产卡，故都随 agent 构造。
     * 这里保留位置，是为了让「与 agent 无关的工具」有个明确的落点，而不是混进按 agent 构造的那批。
     */
    private val toolRegistry = ToolRegistry().apply {
        register(GetLocationTool())
        register(GetDateTimeTool())
        register(ChooseCityTool())
        // 模型现场排版的通用卡片：内容不定型时用它，不必为每种内容各写一个工具
        register(GenUiTool())
    }

    /**
     * 全局懒加载工具注册表：同样只放不依赖 agent 身份、可跨 agent 共享的 [LazyTool]，当前为空。
     */
    private val lazyToolRegistry = LazyToolRegistry().apply {
        register(LazyTool(WeatherCardTool()))
        register(LazyTool(WebSearchTool(), LazyTool.Level.TOOL))
    }

    private val skillRegistry = SkillRegistry().apply {
        register(NewsSkill())
        register(WeatherSkill())
    }

    private val subagentRegistry = SubagentRegistry().apply {
        register(WeatherExpertSubagent())
        register(ExternalHelpSubagent())
    }

    private val mcpRegistry = McpRegistry(
        ClientInfo(BuildConfig.APPLICATION_ID, BuildConfig.VERSION_NAME)
    ).apply {
        // Local MCP server
        register(CalculatorMcp())
        register(IotHaMcp(httpClientConfigure()))
    }

    /**
     * 卡片渲染后端：demo 全局唯一装配点，iOS 风格组件 + 演示工具组件注册一次，
     * 所有 agent/会话共用。UI 层经 [UiRenderAdapter.RenderCard] 消费卡片流，对后端差异无感。
     */
    val cardAdapter: UiRenderAdapter = DefaultRenderAdapter().apply {
        registerDefaultComponents()
        registerDemoCardTemplates()
    }

    /**
     * 构建一个配好演示 Tool 与默认 LLM Provider 的 Agent。
     *
     * @param agentId agent 身份标识
     * @param memory 会话记忆
     */
    fun buildAgent(agentId: String, memory: Memory): OmniAgent {
        // 共享记忆目录固定在应用私有目录下：跨会话复用的是它，而不是 agent 本身。
        // 切会话 / "New" 只换 agent，目录不变，所以新会话里 load_shared_memory 仍能读到上次存的记忆。
        val sharedMemoryDir = File(appContext.filesDir, SHARED_MEMORY_DIR).toPath()
        return agent {
            id(agentId)
            persona(AgentPersona(role = "你是一个全能助手。"))
            memory(memory)
            llmProvider(provider)
            tools(toolRegistry.copy())
            // lazy 表一表一 agent：每次装配快照一张，切会话 / New 重建 agent 不会争同一个
            // 补装钩子（共享池本身不绑定任何 agent）
            lazyTools(lazyToolRegistry.copy())
            skills(skillRegistry)
            mcps(mcpRegistry)
            hook(hookPipeline.copy())
            subagents(registry = subagentRegistry, dynamic = true)
            // 跨会话的 markdown 记忆：与上一行的 memory(...)（短期会话历史）正交
            sharedMemory(sharedMemoryDir)
        }
    }
}

/**
 * 按 `local.properties` 的配置建默认 LLM Provider。
 *
 * **Provider 解析优先级**:
 * 1. `MODEL_PROVIDER` 非空 → 必须严格等于 `openai` 或 `anthropic`
 * 2. `MODEL_PROVIDER` 为空 → `baseUrl.contains("anthropic", ignoreCase = true)`
 *    命中则 Anthropic,否则 OpenAI
 *
 * **核心配置校验**:`MODEL_API_KEY` / `MODEL_BASE_URL` / `MODEL_NAME` 必填,
 * 任一为空 → 抛 [IllegalStateException];`MODEL_PROVIDER` 显式给了非法值
 * 也抛。`baseUrl` 是不是合法 URL、API key 是不是有效,留给 LLM provider 运行时
 * 暴露,构建过程不做猜测性校验。
 */
private fun createProvider(): LlmProvider {
    val providerRaw = BuildConfig.MODEL_PROVIDER
    val apiKey = BuildConfig.MODEL_API_KEY.requireNonEmpty("MODEL_API_KEY")
    val baseUrl = BuildConfig.MODEL_BASE_URL.requireNonEmpty("MODEL_BASE_URL")
    val model = BuildConfig.MODEL_NAME.requireNonEmpty("MODEL_NAME")

    val provider: String = when {
        providerRaw.isNotEmpty() -> {
            check(providerRaw in setOf(PROVIDER_OPENAI, PROVIDER_ANTHROPIC)) {
                "Unsupported MODEL_PROVIDER: '$providerRaw'. " +
                        "Use 'openai' or 'anthropic' (or leave empty to infer from MODEL_BASE_URL)."
            }
            providerRaw
        }

        baseUrl.contains(PROVIDER_ANTHROPIC, ignoreCase = true) -> PROVIDER_ANTHROPIC
        else -> PROVIDER_OPENAI
    }

    return if (provider == PROVIDER_ANTHROPIC) {
        AnthropicProvider(
            apiKey = apiKey,
            model = model,
            baseUrl = baseUrl,
            httpConfigure = httpClientConfigure()
        )
    } else {
        OpenAiProvider(
            apiKey = apiKey,
            model = model,
            baseUrl = baseUrl,
            httpConfigure = httpClientConfigure()
        )
    }
}

private const val PROVIDER_OPENAI = "openai"
private const val PROVIDER_ANTHROPIC = "anthropic"

/** 共享记忆在应用私有目录下的子目录名。 */
private const val SHARED_MEMORY_DIR = "shared-memory"

private fun String.requireNonEmpty(fieldName: String): String {
    check(isNotEmpty()) { "$fieldName is required (set it in local.properties)" }
    return this
}

private fun httpClientConfigure(): (HttpClientConfig<*>.() -> Unit) = {
    install(Logging) {
        logger = HttpLogger()
        level = LogLevel.ALL
    }
}

private fun io.github.yeyi.agent.log.LogLevel.toAndroidLevel(): Int = when (this) {
    io.github.yeyi.agent.log.LogLevel.DEBUG -> android.util.Log.DEBUG
    io.github.yeyi.agent.log.LogLevel.INFO -> android.util.Log.INFO
    io.github.yeyi.agent.log.LogLevel.WARN -> android.util.Log.WARN
    io.github.yeyi.agent.log.LogLevel.ERROR -> android.util.Log.ERROR
}
