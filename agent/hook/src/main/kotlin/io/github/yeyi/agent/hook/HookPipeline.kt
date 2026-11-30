package io.github.yeyi.agent.hook

import io.github.yeyi.agent.AgentHook
import kotlin.reflect.KClass

/**
 * Hook 流水线接口，同时实现 [AgentHook]。
 *
 * 设计原则：
 * - [HookPipeline] 本身是一个 [AgentHook] 实现，可直接传给 [io.github.yeyi.agent.ReActAgent]
 * - 事件携带各自参数，无需通用 Context
 * - Session 事件由 session 模块通过同一流水线扩展
 */
public interface HookPipeline : AgentHook {

    /** 注册一个 hook */
    public fun register(hook: Hook)

    /** 按名称注销一个 hook */
    public fun unregister(hookName: String)

    /** 按类型批量注销所有该类型的 hook */
    public fun unregister(hookClass: KClass<out Hook>)

    /** 执行流水线。context 缺省时使用默认空上下文。 */
    public suspend fun run(event: HookEvent, context: HookContext = HookContext()): HookResult

    /** 获取所有已注册的 hooks */
    public fun getHooks(): List<Hook>

    /** 获取订阅指定事件类型的 hooks */
    public fun getHooks(eventClass: KClass<out HookEvent>): List<Hook>

    /**
     * 复制一条独立的流水线：**hook 实例共享，容器独立**。
     *
     * 副本初始 hooks = 原件当前已注册的 hooks（含构造时 `logging = true` 自动加入的 LoggingHook），
     * 因此两者行为一致；之后任一方 register / unregister 对方都不可见。
     *
     * 用途在调用方：插件在 install 里会把
     * [io.github.yeyi.agent.AgentPluginContext.hookPipeline] 强转成本接口后注册 hook。
     * 宿主流水线若是跨 agent 共享的，`hook(pipeline.copy())` 可把这些写入关在单个 agent 内；
     * 传原件则全局生效。
     */
    public fun copy(): HookPipeline
}
