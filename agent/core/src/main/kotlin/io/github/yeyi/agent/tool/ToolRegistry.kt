package io.github.yeyi.agent.tool

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.log.log
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement

/**
 * 工具注册表：Agent 运行时“有哪些工具、怎么执行”的唯一来源。
 *
 * 运行时只依赖本接口，因此实现可以是默认的可变表，也可以是多张表的只读组合
 * （见 [CompositeToolRegistry]）。默认实现由 [ToolRegistry] 工厂函数构造。
 *
 * 实现方负责保证并发读安全：运行时会每轮请求重新读取 [all] 与 [getOrNull]，
 * 注册内容可以在运行期被外部修改。
 */
public interface ToolRegistry {

    /**
     * Register a single [tool]. Throws [ToolDuplicateException] if a tool with the
     * same name is already registered, since a duplicate would make LLM-dispatched
     * tool calls ambiguous.
     */
    public fun register(tool: Tool)

    /** Register each tool in [tools] in iteration order. */
    public fun register(tools: Iterable<Tool>)

    /** 返回当前所有工具的快照列表，保持注册顺序。 */
    public fun all(): List<Tool>

    /**
     * 复制一份独立的注册表：**工具实例共享，容器独立**。
     *
     * 复制后两边的 `register` / `all` 互不可见，但仍注册着同一批 [Tool] 实例。
     * 需要把某一时刻的工具集冻结下来时使用。
     */
    public fun copy(): ToolRegistry

    /** 根据名称获取工具，找不到则抛出 [AgentException.ToolNotFound]。 */
    public fun get(name: String): Tool

    /** 根据名称获取工具，找不到返回 null —— 供能力探测（如 `is FinalizableTool`）等非抛错场景使用。 */
    public fun getOrNull(name: String): Tool?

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
 */
private class DefaultToolRegistry : ToolRegistry {
    private val byName: MutableMap<String, Tool> = LinkedHashMap()

    override fun register(tool: Tool) {
        val existing = byName[tool.name]
        if (existing === tool) return
        if (existing != null) throw ToolDuplicateException(tool.name, byName.keys)
        byName[tool.name] = tool
    }

    override fun register(tools: Iterable<Tool>) {
        tools.forEach(::register)
    }

    override fun all(): List<Tool> = byName.values.toList()

    override fun copy(): ToolRegistry = ToolRegistry().apply {
        // 必须写 this@DefaultToolRegistry：不带标签的 byName 会解析到 apply 的接收者（刚建的空表）
        register(this@DefaultToolRegistry.byName.values)
    }

    override fun get(name: String): Tool = byName[name]
        ?: throw AgentException.ToolNotFound(name, byName.keys)

    override fun getOrNull(name: String): Tool? = byName[name]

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

/**
 * 依次读取多个注册表，同名工具视为冲突：不同实例重名时抛 [ToolDuplicateException]
 * （与单表注册的行为一致），同一实例重复出现则合并。
 *
 * 初始化时先放入一张内部可写表，后续只能追加外部表（见 [append]）：写入永远落在第一项，
 * 读取按列表顺序进行。不缓存任何结果，各表在运行期新增/删除工具会自动反映到下一次读取；
 * [copy] 把当前合并结果冻结成一份独立快照。
 */
internal class CompositeToolRegistry : ToolRegistry {
    /** 第一项是内部可写表，其余是追加的外部表。 */
    private val registries: MutableList<ToolRegistry> = mutableListOf(ToolRegistry())

    /** 追加一个外部注册表；已有表的优先级顺序不变。 */
    internal fun append(registry: ToolRegistry) {
        registries += registry
    }

    override fun register(tool: Tool) {
        registries.first().register(tool)
    }

    override fun register(tools: Iterable<Tool>) {
        registries.first().register(tools)
    }

    override fun all(): List<Tool> = ToolRegistry().apply {
        // 复用一个临时表来合并：插入顺序、同实例幂等、不同实例重名抛异常都由它保证
        this@CompositeToolRegistry.registries.forEach { register(it.all()) }
    }.all()

    override fun copy(): ToolRegistry = ToolRegistry().apply {
        // 必须写 this@CompositeToolRegistry：不带标签的 all() 会解析到 apply 的接收者（刚建的空表）
        register(this@CompositeToolRegistry.all())
    }

    override fun get(name: String): Tool =
        getOrNull(name) ?: throw AgentException.ToolNotFound(name, all().map { it.name })

    override fun getOrNull(name: String): Tool? =
        registries.firstNotNullOfOrNull { it.getOrNull(name) }

    override suspend fun dispatch(
        name: String,
        arguments: JsonElement,
        context: ToolExecutionContext
    ): ToolExecutionResult {
        val owner = registries.firstOrNull { it.getOrNull(name) != null } ?: registries.last()
        return owner.dispatch(name, arguments, context)
    }
}
