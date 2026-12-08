package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolDuplicateException
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolRegistry
import kotlinx.serialization.json.JsonElement

/**
 * boss 的工具视图：本地层（可写）+ 共享池（只读来源，可空）。
 *
 * boss 的编排工具与插件工具写进本地层，[shared] 不被写入 —— 该池因此始终是
 * "完全可用"的普通工具池，可直接交给 worker 与其他 agent，不需要下游再做过滤或剔除。
 *
 * [all] 每次现算（本地层在前、共享池在后），之后向 [shared] 注册的工具在 boss 的
 * 下一轮请求即可见。两层同名不同实例只在 [all] 时抛 [ToolDuplicateException]；
 * [getOrNull] 与 [dispatch] 不做冲突校验，按本地优先取单个工具——运行时每轮先 [all]
 * 生成工具菜单，因此冲突总在派发前暴露。
 */
internal class BossToolRegistry(private val shared: ToolRegistry? = null) : ToolRegistry {

    private val local: ToolRegistry = ToolRegistry()

    override fun register(tool: Tool) {
        local.register(tool)
    }

    override fun all(): List<Tool> {
        // 借用默认表的 register 契约（同名不同实例抛 ToolDuplicateException、同一实例幂等、
        // 保持插入顺序），不必在这里重复实现合并规则。
        return ToolRegistry().apply {
            register(local.all() + (shared?.all() ?: emptyList()))
        }.all()
    }

    override fun getOrNull(name: String): Tool? =
        local.getOrNull(name) ?: shared?.getOrNull(name)

    override fun unregister(name: String) {
        local.unregister(name)
    }

    override suspend fun dispatch(
        name: String,
        arguments: JsonElement,
        context: ToolExecutionContext
    ): ToolExecutionResult {
        // 按 owner 路由：本地层优先，同名时执行的是 boss 自己的实例而不是共享池里的旧实例。
        local.getOrNull(name)?.let { return local.dispatch(name, arguments, context) }
        shared?.getOrNull(name)?.let { return shared.dispatch(name, arguments, context) }
        return ToolExecutionResult.error(
            AgentException.ToolNotFound(name, all().map { it.name }).message.orEmpty()
        )
    }
}
