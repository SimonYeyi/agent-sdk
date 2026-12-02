package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.ToolsetRegistry

internal class BeastAssembler(
    private val llmProvider: LlmProvider,
    private val toolRegistry: ToolRegistry?,
    private val lazyToolRegistry: LazyToolRegistry?,
    private val toolsetRegistry: ToolsetRegistry?,
    private val skillRegistry: SkillRegistry?,
    private val subagentRegistry: SubagentRegistry?,
    private val maxIterations: Int,
    private val maxRounds: Int,
) {
    private val basePersona: AgentPersona
        get() = AgentPersona("你是一个牛马，需努力完成任务，不可弄虚作假").personality("寡言少语")

    suspend fun assemble(selection: Selection): Beast {
        return try {
            assembleHorse(selection)
        } catch (_: IllegalStateException) {
            buildOx()
        }
    }

    private suspend fun assembleHorse(selection: Selection): Horse {
        var instructions: String? = null
        var tools: List<Tool>? = null

        val notFoundError =
            { error("assembleHorse: ${selection.type} not found: ${selection.name}") }
        when (selection) {
            is Selection.Tool -> {
                val tool = lazyToolRegistry?.all()?.firstOrNull { it.name == selection.name }?.tool
                    ?: notFoundError.invoke()
                tools = listOf(tool)
            }

            is Selection.Toolset -> {
                val toolset = toolsetRegistry?.all()?.firstOrNull { it.name == selection.name }
                    ?: notFoundError.invoke()
                tools = toolset.all()
            }

            is Selection.Skill -> {
                val skill = skillRegistry?.all()?.firstOrNull { it.name == selection.name }
                    ?: notFoundError.invoke()
                instructions = skill.load()
                if (skill.standalone) tools = emptyList()
            }

            is Selection.Subagent -> {
                val subagent = subagentRegistry?.all()?.firstOrNull { it.name == selection.name }
                    ?: notFoundError.invoke()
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
            toolRegistry = this.toolRegistry?.beast()
            lazyToolRegistry = this.lazyToolRegistry
            toolsetRegistry = this.toolsetRegistry
        } else {
            toolRegistry = ToolRegistry().apply { register(tools) }
            lazyToolRegistry = null
            toolsetRegistry = null
        }

        return Horse(
            llmProvider,
            persona,
            toolRegistry,
            lazyToolRegistry,
            toolsetRegistry,
            maxIterations,
            maxRounds
        )
    }

    private fun buildOx(): Ox = Ox(
        llmProvider = llmProvider,
        persona = basePersona,
        toolRegistry = toolRegistry?.beast(),
        lazyToolRegistry = lazyToolRegistry,
        toolsetRegistry = toolsetRegistry,
        skillRegistry = skillRegistry,
        subagentRegistry = subagentRegistry,
        maxIterations = maxIterations,
        maxRounds = maxRounds,
    )

    /**
     * 复制共享工具池给 worker，并剔除 boss 专属编排工具（[BossInternalTool]）。
     *
     * boss 与 worker 共用调用方的工具池，boss 构建时会把 publish_task / cancel_task
     * 写进该池；worker 只应看到普通工具。worker 几乎一次性，组装时快照即可 ——
     * 之后共享池的增删对下一次组装生效，原池不受影响。
     */
    private fun ToolRegistry?.beast(): ToolRegistry? {
        val pool = this ?: return null
        return ToolRegistry().apply {
            register(pool.all().filterNot { it is BossInternalTool })
        }
    }
}
