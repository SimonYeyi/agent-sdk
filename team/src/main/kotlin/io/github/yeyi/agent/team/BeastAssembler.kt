package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentHook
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
    /** boss 的 agentId；worker 的 id 由它派生，见 [assemble]。 */
    private val bossId: String,
    private val llmProvider: LlmProvider,
    private val maxMemoryRounds: Int,
    private val maxIterations: Int,
    private val toolRegistry: ToolRegistry?,
    private val lazyToolRegistry: LazyToolRegistry?,
    private val toolsetRegistry: ToolsetRegistry?,
    private val skillRegistry: SkillRegistry?,
    private val subagentRegistry: SubagentRegistry?,
    private val hook: AgentHook?,
    /** 跨会话共享记忆；与 boss 传同一目录即共享同一份记忆。null 表示 worker 不安装。 */
    private val sharedMemory: SharedMemoryConfig?,
) {

    suspend fun assemble(selection: Selection, taskId: String): Beast {
        // 身份从 boss 派生：每次派发一个独立 worker，hook / 审批日志里的 agentId
        // 既能回溯到哪个 boss 会话，也能对上具体任务，而不是一次性 UUID。
        val agentId = "$bossId/worker/$taskId"
        return try {
            assembleHorse(selection, agentId)
        } catch (_: SelectionUnavailable) {
            buildOx(agentId)
        }
    }

    /**
     * selection 指向的能力在注册表里不存在 —— 唯一允许降级为 Ox 的故障。
     *
     * 其它装配异常（工具重名、插件安装失败、lazy 表误绑定等）都是真 bug，必须暴露；
     * 用 [IllegalStateException] 做笼统判据会把它们静默降级成 Ox，只剩行为异常可观察。
     */
    private class SelectionUnavailable(message: String) : IllegalStateException(message)

    private suspend fun assembleHorse(selection: Selection, agentId: String): Horse {
        var role: String? = null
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
                // skill 是 SOP 指令包，不参与工具选择：预加载主体正文（不含引用文件），
                // tools 保持 null 继承全部共享工具，worker 才能读引用文件、跑脚本。
                instructions = skill.load()
            }

            is Selection.Subagent -> {
                val subagent = subagentRegistry?.all()?.firstOrNull { it.name == selection.name }
                    ?: unavailable()
                role = subagent.load()
                tools = subagent.tools
            }
        }

        val persona = basePersona(role, instructions)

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
            agentId = agentId,
            persona = persona,
            llmProvider = llmProvider,
            maxMemoryRounds = maxMemoryRounds,
            maxIterations = maxIterations,
            toolRegistry = toolRegistry,
            lazyToolRegistry = lazyToolRegistry,
            toolsetRegistry = toolsetRegistry,
            hook = hook,
            sharedMemoryConfig = sharedMemory,
        )
    }

    private fun buildOx(agentId: String): Ox = Ox(
        agentId = agentId,
        persona = basePersona(),
        llmProvider = llmProvider,
        maxMemoryRounds = maxMemoryRounds,
        maxIterations = maxIterations,
        toolRegistry = toolRegistry?.copy(),
        lazyToolRegistry = lazyToolRegistry?.copy(),
        toolsetRegistry = toolsetRegistry,
        skillRegistry = skillRegistry,
        subagentRegistry = subagentRegistry,
        hook = hook,
        sharedMemoryConfig = sharedMemory,
    )

    /**
     * 按 selection 拼装人设。
     *
     * [role] 来自 subagent 的 `load()`：它就是完整的人设文本，因此**替换**默认的「牛马」角色，
     * 不再叠加，否则同一段任务说明会出现两次。
     * [instructions] 来自 skill 的 `load()`：叠加在角色之上，作为行为要求。
     */
    private fun basePersona(role: String? = null, instructions: String? = null): AgentPersona =
        AgentPersona(role ?: "")
            .personality("寡言少语")
            .instructions("你作为一个任务执行器，务必调用工具完成任务，仅口头回复视为任务失败")
            .apply { instructions?.let { instructions(it) } }
}
