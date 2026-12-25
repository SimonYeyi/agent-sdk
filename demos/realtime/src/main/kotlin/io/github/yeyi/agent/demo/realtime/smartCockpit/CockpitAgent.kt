package io.github.yeyi.agent.demo.realtime.smartCockpit

import io.github.yeyi.agent.config.AgentDefinition
import io.github.yeyi.agent.config.AgentRegistry
import io.github.yeyi.agent.config.AgentRuntime
import io.github.yeyi.agent.config.SkillBundle
import io.github.yeyi.agent.config.SkillBundleRegistry
import io.github.yeyi.agent.demo.realtime.BuildConfig
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.team.BossAgent
import io.github.yeyi.agent.team.spawnBoss
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyTool
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

/**
 * Smart Cockpit BossAgent — 配置驱动 spawn 模型。
 *
 * 配置与运行时分离：
 * - [definition] 声明完整 [AgentDefinition]（persona / provider / 能力名称列表），注册进 [AgentRegistry]
 * - [runtime] 组装运行时上下文 [AgentRuntime]：注册表全集（记忆由 spawn 参数单独传入，来自 session 持久化）
 * - [create] 通过 [spawnBoss] 构建 [BossAgent]，供全双工语音委托共享同一实例
 */
object CockpitAgent {

    /** 定义注册名，session 元数据中的 AgentReference 与之一致，保证恢复时重新 spawn。 */
    public const val NAME: String = "cockpit"

    private val registry = AgentRegistry().apply { register(definition()) }

    /**
     * 配置驱动定义：能力按名称声明，运行时由 [AgentRuntime.resolver] 从 runtime 注册表投影。
     *
     * persona 在 boss 场景由框架收敛（角色固定为团队老板），必须留空；
     * 行为风格约束经 [AgentDefinition.instructions] 配置，由 [io.github.yeyi.agent.team.spawnBoss]
     * 以 extra 段落写入 system prompt。
     */
    private fun definition(): AgentDefinition = AgentDefinition(
        name = NAME,
        version = 1,
        instructions = "回复简洁",
        provider = providerFromBuildConfig(),
        maxIterations = 40,
        maxMemoryRounds = 40,
        tools = listOf("control_music", "get_time", "get_date", "get_car_status", "get_energy"),
        toolsets = listOf("comfort_control", "cabin_environment", "driving_assist"),
        skillBundles = listOf(AgentDefinition.SkillBundle.Ref("")),
        subagents = listOf("media_expert", "navigation_expert"),
    )

    /** 运行时上下文：注册表全集。记忆由 spawn 参数单独传入。 */
    private fun runtime(): AgentRuntime = AgentRuntime(
        toolRegistry = ToolRegistry().apply {
            register(MusicControlTool())
            register(GetTimeTool())
            register(GetDateTool())
        },
        lazyToolRegistry = LazyToolRegistry().apply {
            register(LazyTool(GetCarStatusTool()))
            register(LazyTool(GetEnergyTool(), LazyTool.Level.TOOL))
        },
        toolsetRegistry = ToolsetRegistry().apply {
            register(comfortControlToolset)
            register(cabinEnvironmentToolset)
            register(drivingAssistToolset)
        },
        skillBundleRegistry = SkillBundleRegistry().apply {
            register(SkillBundle("", SkillRegistry().apply {
                register(DrivingModeSkill())
                register(RestModeSkill())
                register(MovieModeSkill())
                register(GoHomeSkill())
            }))
        },
        subagentRegistry = SubagentRegistry().apply {
            register(CockpitSubagents.MediaExpertSubagent())
            register(CockpitSubagents.NavigationExpertSubagent())
        },
    )

    /**
     * 构建共享 Boss。
     *
     * @param agentId agent 身份标识，通常取 session.uniqueKey
     * @param memory 会话记忆（持久化 Memory 时重启可续聊）
     * @param model 会话级模型覆盖，null 跟随定义中的 provider 配置
     */
    fun create(agentId: String, memory: Memory, model: String? = null): BossAgent {
        val definition = requireNotNull(registry.getOrNull(NAME)) {
            "CockpitAgent definition not registered"
        }
        return definition.spawnBoss(runtime(), agentId, memory, model)
    }

    private fun providerFromBuildConfig(): AgentDefinition.LlmProvider {
        val provider = BuildConfig.MODEL_PROVIDER
        val baseUrl = BuildConfig.MODEL_BASE_URL
        val apiKey = BuildConfig.MODEL_API_KEY
        val model = BuildConfig.MODEL_NAME

        require(baseUrl.isNotEmpty()) { "MODEL_BASE_URL is required (set it in local.properties)" }
        require(apiKey.isNotEmpty()) { "MODEL_API_KEY is required (set it in local.properties)" }
        require(model.isNotEmpty()) { "MODEL_NAME is required (set it in local.properties)" }

        val providerType = when {
            provider.isNotEmpty() -> provider
            baseUrl.contains("anthropic", ignoreCase = true) -> "anthropic"
            else -> "openai"
        }
        return when (providerType) {
            "anthropic" -> AgentDefinition.LlmProvider.Defined.Anthropic(
                name = "anthropic",
                baseUrl = baseUrl,
                model = model,
                apiKey = apiKey
            )

            "openai" -> AgentDefinition.LlmProvider.Defined.OpenAi(
                name = "openai",
                baseUrl = baseUrl,
                model = model,
                apiKey = apiKey
            )

            else -> error("Unsupported MODEL_PROVIDER: '$providerType'. Use 'openai' or 'anthropic'.")
        }
    }
}
