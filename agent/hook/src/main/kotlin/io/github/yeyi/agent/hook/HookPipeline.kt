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

    /**
     * 注册一个 hook。
     *
     * [Hook.name] 在流水线内是唯一键：与已注册 hook 同名但不同实例时抛
     * [HookDuplicateException]；同一实例重复注册是幂等的。config 层按 name 在新旧表之间
     * 做差异同步，依赖这一约束。
     */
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
}

/**
 * 向 [HookPipeline.register] 注册与已存在 hook 同名、但实例不同的 hook 时抛出。
 *
 * [Hook.name] 在流水线内是唯一键：config 层的表同步按 name 计算差异（新增/删除/替换），
 * 依赖这一约束。同一实例重复注册不会抛异常。
 */
public class HookDuplicateException(message: String) : IllegalArgumentException(message)
