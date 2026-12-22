package io.github.yeyi.agent.memory

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.isContextOverflow
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.text
import io.github.yeyi.agent.llm.toTextMessage
import io.github.yeyi.agent.log.log
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal class RoundsBoundedMemory(
    private val underlying: Memory,
    private val maxRounds: Int = 20,
    private val llmProvider: LlmProvider,
) : Memory {
    private val retainRatio: Double = 0.3
    private var summaries: MutableList<Summary>? = null

    private var hook: AgentHook? = null
    private lateinit var agentContext: AgentContext

    fun attachHook(hook: AgentHook, agentContext: AgentContext) {
        this.hook = hook
        this.agentContext = agentContext
    }

    override suspend fun add(entry: MemoryEntry) = add(entry, checkCompress = true)

    /**
     * 可选是否执行压缩检查的写入入口 —— `checkCompress = false` 为空闲期（feed）专用：只追加、
     * 跳过「轮数 > maxRounds → 压缩」检查。
     *
     * 免检只对**非轮首**追加生效：轮首（带 turnId）是压缩的唯一触发点，不允许因
     * `checkCompress = false` 跳过检查，否则越界的轮首会漏压，迟到的下一轮才补压。
     *
     * 追加是即时的；被推迟的是压缩：压缩以「发请求前把历史压进预算」为目的，只在轮内发生才语义完整
     * （hook 已挂、事件落在活轮次、压缩异常归 turn 的失败/取消收口）。feed 不带 turnId 不推进轮数；
     * 轮首 query（带 turnId）在下一轮 loop 开头写入时触发压缩（那一步在 buildRequest 之前），
     * 首个请求拿到的仍是压缩后的历史。
     */
    internal suspend fun add(entry: MemoryEntry, checkCompress: Boolean) {
        underlying.add(entry)
        // 免检仅限不带 turnId 的追加：带 turnId 的轮首始终走压缩检查
        if (!checkCompress && entry.turnId == null) return
        ensureInitialized()

        // 只有轮首（带 turnId 的 run query）写入时才检查压缩
        if (entry.turnId != null) {
            val currentRounds = countRounds(underlying.history())
            if (currentRounds > maxRounds) compress()
        }
    }

    override suspend fun history(): List<MemoryEntry> {
        ensureInitialized()
        return underlying.history()
    }

    /**
     * 历史中最大的 turnId（无则 0），供下一轮续号使用。
     *
     * turnId 属于记忆层的轮次概念，扫描逻辑归本层所有；最新轮首总在保留窗口内，
     * 故压缩/裁剪后 max 不丢失（单写者前提）。
     */
    internal suspend fun maxTurnId(): Long =
        underlying.history().mapNotNull { it.turnId }.maxOrNull() ?: 0L

    override suspend fun rebuild(entries: List<MemoryEntry>) = underlying.rebuild(entries)

    private suspend fun ensureInitialized() {
        if (summaries != null) return
        summaries = getSummaries(underlying.history()).toMutableList()
    }

    private fun createSummaryEntry(summaries: List<Summary>): MemoryEntry {
        val container = SummaryContainer(summaries)
        return MemoryEntry(
            message = ChatMessage.System(Json.encodeToString(container)),
            label = SUMMARY_LABEL,
        )
    }

    private fun getSummaries(history: List<MemoryEntry>): List<Summary> {
        return history
            .filter { it.label == SUMMARY_LABEL }
            .firstNotNullOfOrNull { entry ->
                (entry.message as ChatMessage.System)
                    .let { Json.decodeFromString<SummaryContainer>(it.content).summaries }
            } ?: emptyList()
    }

    private suspend fun compress(retainWindow: Int = (maxRounds * retainRatio).toInt()) {
        val summaries = this.summaries!!.toMutableList()
        val history = underlying.history()

        // 1. 从后往前找到保留窗口索引
        val retainedIndices = extractRetainedIndices(history, retainWindow)

        // 2. 计算压缩窗口
        val compressedIndices = getCompressWindowIndices(history, retainedIndices)

        if (compressedIndices.isEmpty()) return

        compressWithHook {
            // 3. 原文压缩生成摘要；超容量/超字数则滑出最旧，不做二次压缩。
            //    压缩 LLM 超限时降级裁剪工具消息腾出上下文，让本轮流程继续，下一轮 add 重新触发压缩；
            //    删不动工具消息时 crop 内部再退到硬裁（truncate）。
            val compressedMessages =
                history.filterIndexed { index, _ -> index in compressedIndices }
            val summary = try {
                compressOriginal(compressedMessages.map { it.message })
            } catch (e: Throwable) {
                if (e.isContextOverflow().not()) throw e
                log.warn("memory overflow during compression, performing crop", e)
                // 降级裁剪：本层已由外层 before 打开，只需把裁剪结局交回同一个 after
                val compressed = crop(withHook = false)
                return@compressWithHook CompressResult(summary = null, compressed = compressed)
            }

            summaries.add(summary)
            evictOldestSummary(summaries)

            // 4. 重建 underlying —— 基于 MemoryEntry 操作，保留窗口消息的元数据跨重建存活
            rebuildUnderlying(history, retainedIndices, summaries)

            this.summaries = summaries

            CompressResult(summary = summary, compressed = compressedMessages)
        }
    }

    /**
     * 原文压缩：窗口原文 → 单条摘要，留 8%，全系统唯一的压缩调用点。
     * 下限 800 防极小窗口算出几十字预算、退化成无意义摘要；
     * 上限 = 压缩窗口轮数 × 250 字/轮保真度，产出 ≤175×maxRounds 字，
     * maxTokens=350×maxRounds，现实档位（≤100）距任何模型输出硬限都有数倍余量，
     * 无需知道模型输出上限。
     * maxTokens = 预算 ×2，不设全局上限：它是保险丝不是输出考核线——头寸贴换算率
     * （中文 1 字 ≈ 1~1.5 token）会让正常波动误触发截断；全局封顶既救不了小输出限
     * provider（请求照样超限），反而把能写满额的大输出限 provider 砍成静默截断。
     */
    private suspend fun compressOriginal(messages: List<ChatMessage>): Summary {
        val rendered = messages.map { it.toTextMessage() }
        val chars = rendered.sumOf { message ->
            when (message) {
                is ChatMessage.User -> message.parts.text.length
                is ChatMessage.Assistant -> (message.content?.length ?: 0) +
                        message.toolCalls.sumOf { it.name.length + it.arguments.toString().length }

                is ChatMessage.ToolResult -> message.parts.text.length
                is ChatMessage.System -> message.content.length
            }
        }
        val minimum = 800
        val maximum = (maxRounds * (1 - retainRatio) * 250).toInt().coerceAtLeast(minimum)
        val length = (chars * 0.08).toInt().coerceIn(minimum, maximum)
        val request = ChatRequest(
            messages = buildList {
                add(
                    ChatMessage.System(
                        "请将以下对话内容压缩为一份${length}字以内的摘要。要求：先跨回合归纳话题，再将每个话题压缩为：\n" +
                                "用户话题：<归一化的用户话题>\n" +
                                "推理过程：<关键执行与决策步骤，含文件路径与代码位置、配置与数值变更、失败方案及原因>\n" +
                                "助手回复：<最终结论>\n"
                    )
                )
                addAll(rendered)
            },
            temperature = 0.3,
            maxTokens = length * 2
        )

        val summaryText = llmProvider.chat(request).message.content
            ?: throw IllegalStateException("LLM summary generation failed: empty response")
        return Summary(summaryText)
    }

    /**
     * 摘要滑出：条数超 10 或总字数超 1750×maxRounds（= 10 × original 单条 cap
     * = 0.175 × 预估窗口，1 万字/轮）时移出最旧，零 LLM 调用。
     * 取消归并的理由：归并是唯一要求模型单次写 remaining=1225×maxRounds 字的调用点，
     * 删掉它即删掉对模型输出上限的依赖——剩余的原文压缩产出 ≤175×maxRounds 字，
     * maxTokens=350×maxRounds，现实档位（≤100）距任何输出硬限都有数倍余量。
     * 代价与好处：历史地平线有限 ≈ 0.3×maxRounds（保留窗口）+ 10×0.7×maxRounds = 7.3×maxRounds 轮，
     * 第 11 条进来时第 1 条被真实遗忘；换来滑出前每条摘要只经过一次压缩、无归并链式损耗。
     *
     * 滑出属于摘要列表自身的容量回收，不随 [CompressResult.compressed] 上报：旧摘要是压缩产物而非
     * 被压缩掉的原文，其内容已在生成它的那次压缩里以 [AgentHook.afterMemoryCompress] 的 summary 交付过。
     */
    private fun evictOldestSummary(summaries: MutableList<Summary>) {
        val maxSummaries = 10
        val summaryBudget = maxRounds * 1750
        while (summaries.size > maxSummaries) summaries.removeAt(0)
        // 字数护栏：累积漂移靠移出最旧收口
        while (summaries.sumOf { it.content.length } > summaryBudget) {
            summaries.removeAt(0)
        }
    }

    private suspend fun rebuildUnderlying(
        history: List<MemoryEntry>,
        retainedIndices: List<Int>,
        summaries: List<Summary>
    ) {
        val roundsEntries = history.filterIndexed { index, _ -> index in retainedIndices }

        val summaryEntry = summaries.let {
            if (it.isNotEmpty()) createSummaryEntry(it) else null
        }

        val toRebuild = buildList {
            summaryEntry?.let { add(it) }
            addAll(roundsEntries)
        }

        rebuild(toRebuild)
    }

    /**
     * 从后往前按有效轮首找保留窗口的起点：每个有效轮首一轮，取最后 [retainWindow] 轮；
     * 窗口至少保留最后一个有效轮首（当前新增轮），故 retainWindow 为 0 或 1 时都只保留它；
     * retainWindow > 1 时，尾部未答轮（最后一个有效轮首之后无非 User 条目）额外保留、不占窗口；
     * 轮首上方紧邻的连续 User（无论是否带 turnId）都归入该轮一起保留。
     */
    private fun extractRetainedIndices(
        history: List<MemoryEntry>,
        retainWindow: Int
    ): List<Int> {
        val turnHeads = effectiveTurnHeads(history)
        val tailHead = turnHeads.lastOrNull()
        val tailFree = retainWindow > 1 && tailHead != null &&
                history.subList(tailHead + 1, history.size).all { it.message is ChatMessage.User }
        val keepRounds = (retainWindow + if (tailFree) 1 else 0).coerceAtLeast(1)
        val boundary = turnHeads.getOrNull(turnHeads.size - keepRounds) ?: 0
        var start = boundary
        while (start > 0 && history[start - 1].message is ChatMessage.User) start--
        return (start..history.lastIndex).toList()
    }

    /**
     * 有效轮首索引（升序）：每个轮首向前收编紧邻的连续 User（无论是否带 turnId）。
     * 同一连续 User 块中的多个 turnId（例如取消后重 run、模型一直未回复）只算一轮，
     * 取块内最后一个 turnId 条目作为该轮的轮首。
     */
    private fun effectiveTurnHeads(history: List<MemoryEntry>): List<Int> {
        val heads = mutableListOf<Int>()
        var blockHasLaterTurn = false
        for (index in history.indices.reversed()) {
            val entry = history[index]
            if (entry.message !is ChatMessage.User) {
                blockHasLaterTurn = false
            } else if (entry.turnId != null) {
                if (!blockHasLaterTurn) heads.add(index)
                blockHasLaterTurn = true
            }
        }
        return heads.asReversed()
    }

    /** 按有效轮首统计轮次（与保留窗口同一收编口径）。 */
    private fun countRounds(history: List<MemoryEntry>): Int = effectiveTurnHeads(history).size

    /**
     * 获取压缩窗口的索引（排除保留窗口的部分）。
     */
    private fun getCompressWindowIndices(
        history: List<MemoryEntry>,
        retainedIndices: List<Int>
    ): Set<Int> {
        return history.indices.toMutableSet().also {
            it.removeAll(retainedIndices.toSet())
            it.removeAll { index -> history[index].label == SUMMARY_LABEL }
        }
    }

    /**
     * 开合 hook 并交付结局：before 只有上下文（此时尚未决定走哪条路径），
     * after 拿到新摘要（裁剪路径为 null）与本次真实被压缩掉的条目。
     */
    private suspend fun compressWithHook(compression: suspend () -> CompressResult) {
        hook?.beforeMemoryCompress(agentContext)
        val result = compression()
        hook?.afterMemoryCompress(agentContext, result.summary, result.compressed)
    }

    /**
     * 两层兜底裁剪的唯一入口：先删压缩窗口内的工具消息，删不动再退到整轮截断。
     *
     * @param withHook 是否开合 hook。压缩自身超限的降级路径传 false —— 它的 before 已由外层打开，
     *   只需把返回的条目交给同一个 after。
     * @return 本次从记忆中移除的条目
     */
    internal suspend fun crop(withHook: Boolean): List<MemoryEntry> {
        var compressed: List<MemoryEntry> = emptyList()
        val compression: suspend () -> CompressResult = {
            compressed = dropToolMessages().ifEmpty { truncate() }
            CompressResult(summary = null, compressed = compressed)
        }
        if (withHook) compressWithHook(compression) else compression()
        return compressed
    }

    /**
     * 移除压缩窗口内的工具消息（Assistant.toolCalls + ToolResult），
     * 保留窗口内的消息不动。用于 context 超限时的第一层兜底。
     * @return 被移除的条目；空列表时调用方应退到第二层 truncate
     */
    private suspend fun dropToolMessages(retainWindow: Int = (maxRounds * retainRatio).toInt()): List<MemoryEntry> {
        val history = underlying.history()
        val retainedIndices = extractRetainedIndices(history, retainWindow)
        val compressIndices = getCompressWindowIndices(history, retainedIndices)

        if (compressIndices.isEmpty()) return emptyList()

        // 保留：User、Assistant（无toolCalls）、System
        // 移除：Assistant（有toolCalls）、ToolResult
        val dropIndices = compressIndices.filter { index ->
            when (val message = history[index].message) {
                is ChatMessage.User -> false
                is ChatMessage.Assistant -> message.toolCalls.isNotEmpty()
                is ChatMessage.ToolResult -> true
                is ChatMessage.System -> false
            }
        }
        if (dropIndices.isEmpty()) return emptyList()

        val dropped = dropIndices.sorted().map { history[it] }
        rebuild(history.filterIndexed { index, _ -> index !in dropIndices })
        return dropped
    }

    /**
     * 按轮次裁剪旧消息，系数默认 0.3，硬裁剪不调 LLM。
     * 裁剪完整的一轮（按有效轮首划分：每个有效轮首到下一个有效轮首之前归属该轮；
     * 轮首上方紧邻的连续 User 无论是否带 turnId 都向前收编，不另起一轮）。
     * 用于 context 超限时的第二层兜底。
     *
     * @return 本次被丢弃的条目（不含保留下来的摘要条目：它的内容会被重建保留）；
     *   非 System 消息只剩一条（无轮可裁）时返回空列表，与 [dropToolMessages] 的「空 = 无进展」同语义
     */
    private suspend fun truncate(coefficient: Double = 0.3): List<MemoryEntry> {
        val history = underlying.history()
        // 只剩一条非 System 消息（如全新会话的首条超大 query）：无轮可裁，报无进展而非抛异常
        if (history.count { it.message !is ChatMessage.System } <= 1) {
            log.warn("Cannot truncate by coefficient: only one user message.")
            return emptyList()
        }
        val currentRounds = countRounds(history)
        val toRemove = (currentRounds * coefficient).toInt().coerceAtLeast(1)
        val toRetain = currentRounds - toRemove

        // 只剩一轮对话的情况
        if (toRetain < 1) {
            val kept =
                history.filter { it.message is ChatMessage.System || it.message is ChatMessage.User }
            val dropped =
                history.filterNot { it.message is ChatMessage.System || it.message is ChatMessage.User }
            rebuild(kept)
            return dropped
        }

        // 用 extractRetainedIndices 从后往前保留 toRetain 轮
        val retainedIndices = extractRetainedIndices(history, toRetain)
        // 先固化丢弃条目再重建：上报集合不依赖 rebuild 之后 history() 仍返回原快照
        val dropped = history.filterIndexed { index, entry ->
            index !in retainedIndices && entry.label != SUMMARY_LABEL
        }
        rebuildUnderlying(history, retainedIndices, summaries!!)
        return dropped
    }
}

/** 一次压缩的产出：[summary] 为本次新生成的摘要（裁剪路径为 null），[compressed] 为被压缩掉的条目。 */
private data class CompressResult(val summary: Summary?, val compressed: List<MemoryEntry>)

/** 摘要条目统一打上的 tag，便于记忆层/UI 识别摘要来源。 */
private const val SUMMARY_LABEL: String = "summary"

@Serializable
public data class Summary(val content: String)

@Serializable
private data class SummaryContainer(val summaries: List<Summary>)
