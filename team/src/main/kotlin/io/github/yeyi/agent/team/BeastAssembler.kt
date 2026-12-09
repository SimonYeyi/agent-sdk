package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.memory.shared.SharedMemoryConfig
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.copy
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.copy
import io.github.yeyi.agent.toolset.ToolsetRegistry

internal class BeastAssembler(
    private val llmProvider: LlmProvider,
    private val maxMemoryRounds: Int,
    private val maxIterations: Int,
    private val toolRegistry: ToolRegistry?,
    private val lazyToolRegistry: LazyToolRegistry?,
    private val toolsetRegistry: ToolsetRegistry?,
    private val skillRegistry: SkillRegistry?,
    private val subagentRegistry: SubagentRegistry?,
    /** 跨会话共享记忆；与 boss 传同一目录即共享同一份记忆。null 表示 worker 不安装。 */
    private val sharedMemory: SharedMemoryConfig? = null,
) {
    private val basePersona: AgentPersona
        get() = AgentPersona("你是一个牛马，需努力完成任务，不可弄虚作假").personality("寡言少语")

    suspend fun assemble(selection: Selection): Beast {
        return try {
            assembleHorse(selection)
        } catch (_: SelectionUnavailable) {
            buildOx()
        }
    }

    /**
     * selection 指向的能力在注册表里不存在 —— 唯一允许降级为 Ox 的故障。
     *
     * 其它装配异常（工具重名、插件安装失败、lazy 表误绑定等）都是真 bug，必须暴露；
     * 用 [IllegalStateException] 做笼统判据会把它们静默降级成 Ox，只剩行为异常可观察。
     */
    private class SelectionUnavailable(message: String) : IllegalStateException(message)

    private suspend fun assembleHorse(selection: Selection): Horse {
        var instructions: String? = null
        var tools: List<Tool>? = null

        fun unavailable(): Nothing = throw SelectionUnavailable(
            "assembleHorse: ${selection.type} not found: ${selection.name}"
        )
        when (selection) {
            is Selection.Tool -> {
                val tool = lazyToolRegistry?.all()?.firstOrNull { it.name == selection.name }?.tool
                    ?: unavailable()
                tools = listOf(tool)
            }

            is Selection.Toolset -> {
                val toolset = toolsetRegistry?.all()?.firstOrNull { it.name == selection.name }
                    ?: unavailable()
                tools = toolset.all()
            }

            is Selection.Skill -> {
                val skill = skillRegistry?.all()?.firstOrNull { it.name == selection.name }
                    ?: unavailable()
                instructions = skill.load()
                if (skill.standalone) tools = emptyList()
            }

            is Selection.Subagent -> {
                val subagent = subagentRegistry?.all()?.firstOrNull { it.name == selection.name }
                    ?: unavailable()
                instructions = subagent.load()
                tools = subagent.tools
            }
        }

        val persona = basePersona.apply {
            instructions?.let { instructions(instructions) }
        }

        val toolRegistry: ToolRegistry?
        val lazyToolRegistry: LazyToolRegistry?
        val toolsetRegistry: ToolsetRegistry?
        // tools == null 表示无法预处理工具
        if (tools == null) {
            toolRegistry = this.toolRegistry?.copy()
            // lazy 表一表一 agent：共享池本身不能交给 worker，否则第二个 beast 装配时
            // 与第一个争同一个补装钩子。这里快照一张副本，dispatch 时刻之前的注册都可见。
            lazyToolRegistry = this.lazyToolRegistry?.copy()
            toolsetRegistry = this.toolsetRegistry
        } else {
            toolRegistry = ToolRegistry().apply { register(tools) }
            lazyToolRegistry = null
            toolsetRegistry = null
        }

        return Horse(
            llmProvider,
            persona,
            maxMemoryRounds,
            maxIterations,
            toolRegistry,
            lazyToolRegistry,
            toolsetRegistry,
            sharedMemory,
        )
    }

    private fun buildOx(): Ox = Ox(
        llmProvider = llmProvider,
        persona = basePersona,
        maxMemoryRounds = maxMemoryRounds,
        maxIterations = maxIterations,
        toolRegistry = toolRegistry?.copy(),
        lazyToolRegistry = lazyToolRegistry?.copy(),
        toolsetRegistry = toolsetRegistry,
        skillRegistry = skillRegistry,
        subagentRegistry = subagentRegistry,
        sharedMemoryConfig = sharedMemory,
    )
}
