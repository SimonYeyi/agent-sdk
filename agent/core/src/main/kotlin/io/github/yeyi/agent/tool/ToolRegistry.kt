package io.github.yeyi.agent.tool

import io.github.yeyi.agent.AgentException
import io.github.yeyi.agent.log.log
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement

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
public class ToolRegistry : ToolDispatcher {
    private val byName: MutableMap<String, Tool> = LinkedHashMap()

    /**
     * Register a single [tool]. Throws [IllegalArgumentException] if a tool with the
     * same name is already registered, since a duplicate would make LLM-dispatched
     * tool calls ambiguous.
     */
    public fun register(tool: Tool) {
        val existing = byName[tool.name]
        if (existing == tool) return
        if (existing != null) throw ToolDuplicateException(tool.name, byName.keys)
        byName[tool.name] = tool
    }

    /** Register each tool in [tools] in iteration order. */
    public fun register(tools: Iterable<Tool>) {
        tools.forEach(::register)
    }

    /** 返回所有已注册工具的快照列表，保持注册顺序。 */
    public fun all(): List<Tool> = byName.values.toList()

    /**
     * 复制一份独立的注册表：**工具实例共享，容器独立**。
     *
     * 复制后两边的 `register` / `all` 互不可见，但仍注册着同一批 [Tool] 实例。
     *
     * 用途在调用方而不在框架内部：[io.github.yeyi.agent.AgentBuilder.tools] 会接管传入的
     * registry（后续 DSL 注册、插件注册、运行时增删都作用在同一实例上）。如果那张表是跨 agent
     * 共享的全局表，传 `copy()` 就能把写入关在副本里；不复制则一切写入对所有持有者可见。
     */
    public fun copy(): ToolRegistry = ToolRegistry().apply {
        // 必须写 this@ToolRegistry：不带标签的 byName 会解析到 apply 的接收者（刚建的空表）
        register(this@ToolRegistry.byName.values)
    }

    /** 根据名称获取工具，找不到则抛出 [AgentException.ToolNotFound]。 */
    public fun get(name: String): Tool = byName[name]
        ?: throw AgentException.ToolNotFound(name, byName.keys)

    /** 根据名称获取工具，找不到返回 null —— 供能力探测（如 `is FinalizableTool`）等非抛错场景使用。 */
    public fun getOrNull(name: String): Tool? = byName[name]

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
