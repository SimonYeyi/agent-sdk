package io.github.yeyi.agent

import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.tool.Tool

/**
 * Agent 运行时上下文，供 [Tool.execute]、[AgentHook] 使用。
 *
 * @param agentId agent 身份标识（恒非空必传）
 * @param persona 当前 persona
 * @param maxIterations 最大迭代次数
 * @param currentIteration 当前迭代序号（从 1 开始）
 * @param memory 只读 memory，hooks 应只调用 history()
 * @param maxMemoryRounds memory 保留的最大 user 消息轮次
 * @param llmProvider 当前 agent 使用的 LLM provider，供 hooks 与 delegate tool 访问
 * @param tools agent tools
 * @param hook 当前 agent 挂载的 hook
 * @param metadata 扩展数据，hooks 可自由写入供后续 hooks 使用
 */
public class AgentContext(
    public val agentId: String,
    public val persona: AgentPersona,
    public val maxIterations: Int,
    public val currentIteration: Int,
    public val memory: Memory,
    public val maxMemoryRounds: Int,
    public val llmProvider: LlmProvider,
    public val tools: List<Tool>,
    public val hook: AgentHook,
    public val metadata: MutableMap<String, String> = mutableMapOf(),
) {
    /**
     * 摘要形式的调试输出：每个字段都出场，但非数据对象只输出轻量标识——
     * 类名 / 数量 / 名称列表，不调用它们自己的 [toString]（persona 渲染全文、
     * memory 与 hook 实现带状态且可能被重写），也不调用 [Memory.history] 等 suspend
     * 方法。长值折叠换行并截断，metadata 只展开前几条，避免每条 hook 日志膨胀。
     *
     * 输出形如：
     * `AgentContext(agent=a, iter=1/40, persona='…', memory=JsonlMemory,
     * maxMemoryRounds=40, llmProvider=openai, tools=5[get_time, get_date, get_car_status, +2],
     * hook=DefaultHookPipeline, metadata={k=v})`
     */
    override fun toString(): String = buildString {
        append("AgentContext(")
        append("agent=").append(agentId)
        append(", iter=").append(currentIteration).append('/').append(maxIterations)
        append(", persona=").append(quoted(persona.role))
        append(", memory=").append(typeName(memory))
        append(", maxMemoryRounds=").append(maxMemoryRounds)
        append(", llmProvider=").append(llmProvider.name)
        append(", tools=").append(toolsSummary())
        append(", hook=").append(typeName(hook))
        if (metadata.isNotEmpty()) {
            append(", metadata=").append(metadataSummary())
        }
        append(')')
    }

    /** 工具只列前几个名字，其余折叠为 `+N`；空表输出 0。 */
    private fun toolsSummary(): String {
        if (tools.isEmpty()) return "0"
        val head = tools.take(MAX_TOOL_NAMES).joinToString(", ") { it.name }
        val rest = tools.size - MAX_TOOL_NAMES
        return if (rest <= 0) "${tools.size}[$head]" else "${tools.size}[$head, +$rest]"
    }

    /** metadata 只展开前几条，其余折叠为 `+N`；单值折叠换行并截断。 */
    private fun metadataSummary(): String {
        val head = metadata.entries.take(MAX_METADATA_ENTRIES)
            .joinToString(", ") { (key, value) -> "$key=${value.oneLine().truncate(MAX_VALUE_LENGTH)}" }
        val rest = metadata.size - MAX_METADATA_ENTRIES
        return if (rest <= 0) "{$head}" else "{$head, +$rest}"
    }

    /** role 按单行文本展示；空 role 用空引号标明“有该字段但无内容”。 */
    private fun quoted(value: String): String {
        val single = value.oneLine()
        return if (single.isEmpty()) "\"\"" else "'" + single.truncate(MAX_PERSONA_ROLE_LENGTH) + "'"
    }

    private fun typeName(value: Any): String = value::class.simpleName ?: "<anonymous>"

    private fun String.oneLine(): String = replace(WHITESPACE, " ").trim()

    private fun String.truncate(max: Int): String = if (length <= max) this else take(max) + "…"

    private companion object {
        const val MAX_PERSONA_ROLE_LENGTH = 24
        const val MAX_TOOL_NAMES = 3
        const val MAX_METADATA_ENTRIES = 4
        const val MAX_VALUE_LENGTH = 40
        val WHITESPACE = Regex("\\s+")
    }
}
