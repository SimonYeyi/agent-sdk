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
    override fun toString(): String = buildString {
        append("agent=$agentId")
        append(" iter=$currentIteration/$maxIterations")
        if (metadata.isNotEmpty()) {
            append(" metadata=$metadata")
        }
    }
}
