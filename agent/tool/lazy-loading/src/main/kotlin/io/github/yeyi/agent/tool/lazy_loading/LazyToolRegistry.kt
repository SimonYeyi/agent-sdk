package io.github.yeyi.agent.tool.lazy_loading

import io.github.yeyi.agent.capability.CapabilityRegistry
import io.github.yeyi.agent.capability.DefaultCapabilityRegistry

/**
 * LazyTool 的注册中心，复用 [DefaultCapabilityRegistry] 的逻辑。
 */
public class LazyToolRegistry :
    CapabilityRegistry<LazyTool, Unit, SchemaLazyContext> by DefaultCapabilityRegistry(LazyTool.CAPABILITY_TYPE)

/**
 * 复制成一张独立注册表：容器独立、[LazyTool] 实例按引用共享。
 *
 * 之后向任一表增删互不影响。把共享注册表交给某个 agent 时，先 [copy] 再传入即可隔离写入。
 */
public fun LazyToolRegistry.copy(): LazyToolRegistry {
    val source = all()
    return LazyToolRegistry().apply { register(source) }
}
