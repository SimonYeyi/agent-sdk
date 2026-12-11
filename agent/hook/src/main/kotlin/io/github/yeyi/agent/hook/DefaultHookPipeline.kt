package io.github.yeyi.agent.hook

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentResult
import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.tool.ToolExecutionResult
import kotlinx.coroutines.CancellationException
import kotlin.reflect.KClass

/**
 * [HookPipeline] 的默认实现。
 *
 * [io.github.yeyi.agent.ReActAgent] 只接受**单个** hook 入口；实际项目里通常需要挂载多个（如日志 + 指标 + 审计），
 * 这种场景下用 [DefaultHookPipeline] 把它们串起来再传给 ReActAgent。
 *
 * [DefaultHookPipeline] 实现 [HookPipeline]（即 [AgentHook]），可直接传给 ReActAgent。
 * 内部按 priority 排序调用 sub-hooks。
 *
 * 调度语义（所有事件通用）：
 * - [HookResult.Refuse]：投票拒绝，不中断 chain；末尾聚合为单个 [HookResult.Refuse]，
 * - [HookResult.Modify]：记录修改，通过 [HookEvent.copyWith] 更新事件状态供下一个 hook 消费
 * - [HookResult.Continue]：继续下一个 hook
 * - 未匹配到任何 hook 的事件返回 [HookResult.Continue]
 *
 * 异常隔离：任意内部 hook 抛 [kotlinx.coroutines.CancellationException] 会被原样抛出；
 * 其他 [Throwable] 会被吞掉并记录，继续执行。
 */
internal class DefaultHookPipeline(
    initialHooks: List<Hook> = emptyList(),
    logging: Boolean = false,
) : HookPipeline {
    /** 本流水线注册的 hooks，始终按 priority 降序（高优先级在前），名称唯一。 */
    private val hooks = mutableListOf<Hook>()

    init {
        if (logging) register(LoggingHook())
        initialHooks.forEach { register(it) }
    }

    override fun register(hook: Hook) {
        // 同实例重复注册是幂等的：同步等路径可能重复投递同一个 hook。
        if (hooks.any { it === hook }) return
        if (hooks.any { it.name == hook.name }) {
            throw IllegalArgumentException(
                "Hook '${hook.name}' is already registered; names are unique within a pipeline"
            )
        }
        hooks.add(hook)
        hooks.sortByDescending { it.priority }
    }

    /** 按名称注销 hook。 */
    override fun unregister(hookName: String) {
        hooks.removeAll { it.name == hookName }
    }

    /** 按类型批量注销 hook。 */
    override fun unregister(hookClass: KClass<out Hook>) {
        hooks.removeAll { it::class == hookClass }
    }

    override fun getHooks(): List<Hook> = hooks.toList()

    override fun getHooks(eventClass: KClass<out HookEvent>): List<Hook> =
        hooks.filter { matches(it, eventClass) }

    override suspend fun run(event: HookEvent, context: HookContext): HookResult {
        val matchingHooks = hooks.filter { matches(it, event::class) }
        if (matchingHooks.isEmpty()) return HookResult.Continue
        return runEvents(matchingHooks, event, context)
    }

    private suspend fun runEvents(
        hooks: List<Hook>,
        event: HookEvent,
        context: HookContext
    ): HookResult {
        var currentEvent = event
        var lastModify: HookResult.Modify? = null
        val refuses = mutableListOf<HookResult.Refuse>()
        for (hook in hooks) {
            val result: HookResult = try {
                hook.execute(currentEvent, context).also {
                    if (it is HookResult.Modify) {
                        currentEvent = currentEvent.copyWith(it.newResult)
                    }
                }
            } catch (t: kotlinx.coroutines.CancellationException) {
                throw t
            } catch (t: Throwable) {
                log.warn("${hook.name} hook exception", t)
                HookResult.Continue
            }
            when (result) {
                is HookResult.Modify -> lastModify = result
                is HookResult.Refuse -> refuses += result
                is HookResult.Continue -> {}
            }
        }
        if (refuses.isNotEmpty()) {
            return HookResult.Refuse(refuses.joinToString(separator = "; ") { "[${it.reason}]" })
        }
        return lastModify ?: HookResult.Continue
    }

    private fun matches(hook: Hook, eventClass: KClass<out HookEvent>): Boolean =
        hook.events?.any { it.java.isAssignableFrom(eventClass.java) } ?: true

    // ==================== AgentHook 实现（委托给 run） ====================

    override suspend fun beforeMemoryCompress(context: AgentContext) {
        run(AgentHookEvent.BeforeMemoryCompress, HookContext(context))
    }

    override suspend fun afterMemoryCompress(
        context: AgentContext,
        summary: Summary?,
        compressed: List<MemoryEntry>,
    ) {
        run(AgentHookEvent.AfterMemoryCompress(summary, compressed), HookContext(context))
    }

    override suspend fun beforeLlmCall(
        context: AgentContext,
        request: ChatRequest,
    ): ChatRequest {
        return when (val result =
            run(AgentHookEvent.BeforeLlmCall(request), HookContext(context))) {
            is HookResult.Modify -> result.newResult as ChatRequest
            else -> request
        }
    }

    override suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse) {
        run(AgentHookEvent.AfterLlmResponse(response), HookContext(context))
    }

    override suspend fun beforeToolCall(
        context: AgentContext,
        call: ToolCall
    ): ToolExecutionResult? {
        return when (val result = run(AgentHookEvent.BeforeToolCall(call), HookContext(context))) {
            is HookResult.Refuse -> ToolExecutionResult.error(result.reason)
            else -> null
        }
    }

    override suspend fun afterToolCall(
        context: AgentContext,
        call: ToolCall,
        result: ToolExecutionResult,
        synthetic: Boolean,
        durationMs: Long
    ): ToolExecutionResult {
        val event = AgentHookEvent.AfterToolCall(call, result, synthetic, durationMs)
        return when (val pipelineResult = run(event, HookContext(context))) {
            is HookResult.Modify -> pipelineResult.newResult as ToolExecutionResult
            else -> result
        }
    }

    override suspend fun onRunStarted(context: AgentContext) {
        run(AgentHookEvent.RunStarted, HookContext(context))
    }

    override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) {
        run(AgentHookEvent.RunCompleted(result), HookContext(context))
    }

    override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
        run(AgentHookEvent.RunFailed(cause), HookContext(context))
    }

    override suspend fun onRunCanceled(context: AgentContext, cause: CancellationException) {
        run(AgentHookEvent.RunCanceled(cause), HookContext(context))
    }
}

/**
 * 创建 [HookPipeline] 实例的工厂函数。
 */
public fun HookPipeline(
    initialHooks: List<Hook> = emptyList(),
    logging: Boolean = false
): HookPipeline = DefaultHookPipeline(initialHooks, logging)

/**
 * 复制成一条独立流水线：容器独立，[Hook] 实例按引用共享。
 *
 * 之后对任一流水线 register/unregister 互不影响。把共享流水线交给某个 agent 时，
 * 先 [copy] 再传入即可把插件注册隔离在该 agent 内；反之直接传共享实例，
 * 写入对共享方可见 —— 由调用方决定。
 */
public fun HookPipeline.copy(): HookPipeline = HookPipeline(getHooks(), logging = false)
