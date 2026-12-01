package io.github.yeyi.agent.hook

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentResult
import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.tool.ToolExecutionResult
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
    /** 叠加的基础流水线：读取时合并它的 hooks，写入仍只落在本层。 */
    private val base: HookPipeline? = null,
) : HookPipeline, AgentHook.Layerable {
    /** 上层注册的 hooks；读取时与 [base] 合并，写入只影响这里。 */
    private val overlay = mutableListOf<Hook>()

    init {
        if (logging) overlay.add(LoggingHook())
        overlay.addAll(initialHooks)
    }

    override fun register(hook: Hook) {
        overlay.add(hook)
    }

    /**
     * 按名称注销 hook —— 只清理**本层自己注册**的 hooks。
     *
     * 分层模型是“读取聚合、写入各自负责”：[getHooks] 与事件分发都会把 [base] 合并进来，
     * 呈现为一个聚合视图；而 [register] / unregister 只影响本层的 [overlay]。
     * 因此通过 [layer] 派生出的叠加层无法在此移除基础层的 hook，反之亦然。
     *
     * 这是有意为之：基础层通常是跨 agent 共享的实例，若允许子层删除其 hook，
     * 会波及所有已构建的 agent。要下线某个宿主 hook，请在宿主流水线自身上调用本方法
     * —— 该操作对所有叠加层实时可见。
     */
    override fun unregister(hookName: String) {
        overlay.removeAll { it.name == hookName }
    }

    /** 按类型批量注销 —— 同样只清理本层注册的 hooks，理由见上方同名方法说明。 */
    override fun unregister(hookClass: KClass<out Hook>) {
        overlay.removeAll { it::class == hookClass }
    }

    override fun getHooks(): List<Hook> = allHooks()

    override fun getHooks(eventClass: KClass<out HookEvent>): List<Hook> =
        allHooks().filter { matches(it, eventClass) }

    /**
     * 派生一个可写叠加层：写入落在新层，读取时合并本对象的 hooks。
     *
     * 构建时由 [io.github.yeyi.agent.AgentBuilder] 通过 [AgentHook.Layerable] 自动调用，调用方无需关心：
     * 把共享流水线直接传给 `hook(...)` 即可，插件注册的 hook 只落在各自 agent 的叠加层，
     * 共享流水线后续增删对所有已构建 agent 实时生效。
     *
     * 注意：本层与基础层是“聚合读取、各自写入”的关系 —— 注销只清理本层注册的 hook，
     * 继承自基础层的 hook 无法在本层移除，详见 [unregister] 同名方法的说明。
     */
    override fun layer(): HookPipeline = DefaultHookPipeline(base = this)

    /** 基础层 hooks 与上层 hooks 按 priority 合并；同优先级保持基础层在前。 */
    private fun allHooks(): List<Hook> =
        (base?.getHooks().orEmpty() + overlay).sortedByDescending { it.priority }

    override suspend fun run(event: HookEvent, context: HookContext): HookResult {
        val matchingHooks = allHooks().filter { matches(it, event::class) }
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

    override suspend fun beforeMemoryCompress(context: AgentContext, summaries: List<Summary>) {
        run(AgentHookEvent.BeforeMemoryCompress(summaries), HookContext(context))
    }

    override suspend fun afterMemoryCompress(context: AgentContext, summaries: List<Summary>) {
        run(AgentHookEvent.AfterMemoryCompress(summaries), HookContext(context))
    }

    override suspend fun beforeLlmCall(
        context: AgentContext,
        request: ChatRequest,
    ): ChatRequest {
        return when (val result = run(AgentHookEvent.BeforeLlmCall(request), HookContext(context))) {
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

    override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) {
        run(AgentHookEvent.RunCompleted(result), HookContext(context))
    }

    override suspend fun onRunFailed(context: AgentContext, cause: Throwable) {
        run(AgentHookEvent.RunFailed(cause), HookContext(context))
    }
}

/**
 * 创建 [HookPipeline] 实例的工厂函数。
 */
public fun HookPipeline(
    initialHooks: List<Hook> = emptyList(),
    logging: Boolean = false
): HookPipeline = DefaultHookPipeline(initialHooks, logging)
