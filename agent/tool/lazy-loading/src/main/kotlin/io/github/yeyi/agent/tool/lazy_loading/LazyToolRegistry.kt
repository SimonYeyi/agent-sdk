package io.github.yeyi.agent.tool.lazy_loading

import io.github.yeyi.agent.capability.CapabilityRegistry
import io.github.yeyi.agent.capability.DefaultCapabilityRegistry

/**
 * LazyTool 的注册中心，复用 [DefaultCapabilityRegistry] 的逻辑。
 *
 * 除作为数据容器外，它同时是入口补装的触发点：agent 装配时由 [lazyTools] 通过
 * [attachOnRegister] 挂一个钩子，之后每次 [register] 都会通知钩子，让装配侧为对应 level
 * 补装 `search_tool` / `load_lazy_tool` 入口（解决了「装配时为空、之后才注册」没有入口的问题）。
 *
 * 一表一 agent：钩子是单值的，重复 [attachOnRegister] 抛 [IllegalStateException]——
 * 同一张表交给多个 agent 装配本来也会因同名入口冲突失败，这里提前暴露。
 */
public class LazyToolRegistry(
    private val delegate: DefaultCapabilityRegistry<LazyTool, Unit, SchemaLazyContext> =
        DefaultCapabilityRegistry(LazyTool.CAPABILITY_TYPE)
) : CapabilityRegistry<LazyTool, Unit, SchemaLazyContext> by delegate {

    /** 入口补装钩子；只能经 [attachOnRegister] 安装，生命周期与表相同。 */
    @Volatile
    private var onRegister: ((LazyTool) -> Unit)? = null

    override fun register(capability: LazyTool) {
        delegate.register(capability)
        onRegister?.invoke(capability)
    }

    /** 批量注册逐条委托 [register]，保证每条都触发补装钩子。 */
    override fun register(capabilities: Iterable<LazyTool>) {
        capabilities.forEach(::register)
    }

    /**
     * 挂上入口补装钩子。只允许一次：钩子与 agent 的工具表绑定，多个 agent 共用一张表
     * 会互相覆盖且入口重复注册，故直接失败。
     */
    internal fun attachOnRegister(listener: (LazyTool) -> Unit) {
        synchronized(this) {
            check(onRegister == null) {
                "LazyToolRegistry is already attached to an agent; " +
                    "use one dedicated registry per agent (copy() to isolate)"
            }
            onRegister = listener
        }
    }
}

/**
 * 复制成一张独立注册表：容器独立、[LazyTool] 实例按引用共享。
 *
 * 之后向任一表增删互不影响。把共享注册表交给某个 agent 时，先 [copy] 再传入即可隔离写入。
 * 副本不继承补装钩子：它需要由自己的 [lazyTools] 装配。
 */
public fun LazyToolRegistry.copy(): LazyToolRegistry {
    val source = all()
    return LazyToolRegistry().apply { register(source) }
}
