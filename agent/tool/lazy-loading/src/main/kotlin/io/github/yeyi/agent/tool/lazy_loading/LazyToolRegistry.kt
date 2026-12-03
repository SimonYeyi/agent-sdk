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
     * 挂上入口补装钩子。只允许一次：钩子与 agent 的工具表绑定。
     *
     * 钩子被表强引用，生命周期与表相同。回调通常闭包了装配期的 [io.github.yeyi.agent.AgentPluginContext]
     * （入口安装器要借它往工具表写入口），而后者持有 persona / 工具表等构件——表比 agent 活得
     * 久时，这些构件会被反向滞留。因此表必须与 agent 同生命周期：不要挂到全局表或跨 agent
     * 共享表上，为每个 agent `copy()` 一张。
     */
    internal fun attachOnRegister(listener: (LazyTool) -> Unit) {
        synchronized(this) {
            check(onRegister == null) {
                "LazyToolRegistry is already attached to an agent; a registry serves exactly one agent " +
                    "— derive one via copy() for each additional agent"
            }
            onRegister = listener
        }
    }
}

/**
 * 派生一张「一表一 agent」的表：容器独立、[LazyTool] 实例按引用共享。
 *
 * 这是**装配约束**，不是可选的隔离优化：入口补装钩子是单值的，一张表只能交给一个 agent
 * 装配（见 [attachOnRegister]）。跨 agent 共享的池本身不绑定任何 agent，把它交给某个 agent 前
 * 必须先用本方法派生一张——直接传池会在第二个 agent 装配时因钩子已被占用而失败。
 *
 * 派生是一份快照：之后向源表增删不会反映到已派生的表；需要跟随后续变化时，由源表持有方
 * 重新派生或主动向各派生表补注册。
 * 副本不继承补装钩子：它需要由自己的 [lazyTools] 装配。
 */
public fun LazyToolRegistry.copy(): LazyToolRegistry {
    val source = all()
    return LazyToolRegistry().apply { register(source) }
}
