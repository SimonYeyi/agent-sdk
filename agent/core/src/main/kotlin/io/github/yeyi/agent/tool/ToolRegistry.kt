package io.github.yeyi.agent.tool

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.log.log
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement

/**
 * 工具注册表：Agent 运行时“有哪些工具、怎么执行”的唯一来源。
 *
 * 运行时只依赖本接口，默认实现由 [ToolRegistry] 工厂函数构造。实现方可自定义（如只读表），
 * 也可以基于 [copy] 复制出独立实例交给不同 agent。
 *
 * 实现方至少需要提供 [register]、[all]、[getOrNull]、[dispatch] 四项；批量注册重载与 [get]
 * 自带默认实现，实现方直接继承即可。
 *
 * 实现方负责保证并发读安全：运行时会每轮请求重新读取 [all] 与 [getOrNull]，
 * 注册内容可以在运行期被外部修改。
 */
public interface ToolRegistry {

    /**
     * Register a single [tool]. Throws [IllegalStateException] if a different instance with
     * the same name is already registered, since a duplicate would make LLM-dispatched tool
     * calls ambiguous. Registering the same instance again is a no-op.
     */
    public fun register(tool: Tool)

    /**
     * Register each tool in [tools] in iteration order.
     *
     * 默认实现逐个委托 [register]，不保证原子性：中途遇到重名时，此前已注册的工具会保留。
     */
    public fun register(tools: Iterable<Tool>) {
        tools.forEach(::register)
    }

    /** 返回当前所有工具的快照列表，保持注册顺序。 */
    public fun all(): List<Tool>

    /**
     * 根据名称获取工具，找不到则抛出 [AgentException.ToolNotFound]。
     *
     * 默认实现委托 [getOrNull]，失败时以 [all] 的名称作为候选。候选只是诊断信息：
     * [all] 由实现方提供，可能抛任何异常（如组合表的同名冲突），此时异常里不带候选
     * 并记一条 warn —— 查找结论始终是 not found。仅 [CancellationException] 原样重抛。
     */
    public fun get(name: String): Tool {
        getOrNull(name)?.let { return it }
        val available = try {
            all().map { it.name }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("Failed to list tool names for ToolNotFound('$name')", e)
            null
        }
        throw AgentException.ToolNotFound(name, available)
    }

    /** 根据名称获取工具，找不到返回 null —— 供能力探测（如 `is FinalizableTool`）等非抛错场景使用。 */
    public fun getOrNull(name: String): Tool?

    /** 按名称移除工具，不存在时 no-op。 */
    public fun unregister(name: String)

    /**
     * 根据工具名称分发调用。
     *
     * @param name 工具名称，对应 [Tool.name]
     * @param arguments LLM 生成的参数（JSON 结构）
     * @param context 执行时上下文
     * @return 工具执行结果；工具不存在时返回 error 结果
     */
    public suspend fun dispatch(
        name: String,
        arguments: JsonElement,
        context: ToolExecutionContext
    ): ToolExecutionResult
}

/** 构造默认实现：可注册、插入顺序稳定的内存表。 */
public fun ToolRegistry(): ToolRegistry = DefaultToolRegistry()

/**
 * 复制成一张独立的默认表。
 *
 * 容器独立、[Tool] 实例按引用共享：之后向任一表的增删互不影响。
 * 把共享注册表交给某个 agent 时，先 [copy] 再传入即可把写入隔离在该 agent 内；
 * 反之直接传共享实例，则插件/调用方的写入对共享方可见 —— 由调用方决定。
 */
public fun ToolRegistry.copy(): ToolRegistry {
    val source = all()
    return DefaultToolRegistry().apply { register(source) }
}

/**
 * Centralized store for the tools an [io.github.yeyi.agent.Agent] can invoke.
 *
 * Consumers outside this class MUST NOT hold a parallel list/map of tools: the registry
 * is the single source of truth for "which tools exist" and "what to do when the LLM
 * asks to call one". Keeping that contract lets the agent core stay a thin orchestrator
 * and lets extension modules (skill, mcp, ...) plug in by registering more tools.
 *
 * Insertion order is preserved (the underlying map is a [LinkedHashMap]) so the LLM
 * sees tools in the order the user declared them — useful for prompts that prime the
 * model toward earlier entries.
 *
 * 并发：运行期会在请求构建时读 [all] / [getOrNull]，而插件或上游可能在另一线程 [register]。
 * 注册与读取在同一把锁上互斥，[all] 返回快照；[dispatch] 取到工具后释放锁再执行，长任务
 * 不会阻塞注册。
 */
private class DefaultToolRegistry : ToolRegistry {
    private val byName: MutableMap<String, Tool> = LinkedHashMap()

    override fun register(tool: Tool) {
        synchronized(byName) {
            val existing = byName[tool.name]
            if (existing === tool) return
            if (existing != null) {
                throw IllegalStateException(
                    "Duplicate tool name: '${tool.name}'. Existing: ${byName.keys.toList()}"
                )
            }
            byName[tool.name] = tool
        }
    }

    override fun all(): List<Tool> = synchronized(byName) { byName.values.toList() }

    override fun getOrNull(name: String): Tool? = synchronized(byName) { byName[name] }

    override fun unregister(name: String) {
        synchronized(byName) { byName.remove(name) }
    }

    override suspend fun dispatch(
        name: String,
        arguments: JsonElement,
        context: ToolExecutionContext
    ): ToolExecutionResult {
        val tool = try {
            this.get(name)
        } catch (e: AgentException.ToolNotFound) {
            return ToolExecutionResult.error(e.message)
        }
        return try {
            tool.execute(arguments, context)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            val message = "Tool execute error: name=${name}, arguments=$arguments"
            log.warn(message, t)
            ToolExecutionResult.error("$message ${t.message}")
        }
    }
}
