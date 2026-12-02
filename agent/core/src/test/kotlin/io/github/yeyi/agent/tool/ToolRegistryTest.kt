package io.github.yeyi.agent.tool

import io.github.yeyi.agent.AgentException
import kotlinx.serialization.json.JsonElement
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun testTool(name: String) = object : Tool {
    override val name: String = name
    override val description: String = "fake $name"
    override val parametersSchema: ToolParameters = ToolParameters.Empty
    override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
        ToolExecutionResult.success("ok")
}

/** 只负责回答 all() 的实现，用来模拟实现方在枚举时失败。 */
private fun readOnlyRegistry(load: () -> List<Tool>): ToolRegistry = object : ToolRegistry {
    override fun register(tool: Tool) = throw UnsupportedOperationException("read-only")
    override fun all(): List<Tool> = load()
    override fun getOrNull(name: String): Tool? = null
    override suspend fun dispatch(
        name: String,
        arguments: JsonElement,
        context: ToolExecutionContext
    ): ToolExecutionResult = error("unused")
}

class ToolRegistryTest {

    @Test
    fun `default get lists registered names when the tool is missing`() {
        val registry = ToolRegistry().apply {
            register(testTool("alpha"))
            register(testTool("beta"))
        }

        val error = assertFailsWith<AgentException.ToolNotFound> { registry.get("missing") }

        assertTrue("missing" in error.message, error.message)
        assertTrue("alpha" in error.message && "beta" in error.message, error.message)
    }

    @Test
    fun `default get reports not found when candidate enumeration conflicts`() {
        // 组合表的冲突校验在 all() 上；异常与本次查找无关，不应改写 not found 结论。
        val registry = readOnlyRegistry { throw ToolDuplicateException("dup", listOf("dup")) }

        val error = assertFailsWith<AgentException.ToolNotFound> { registry.get("missing") }

        assertTrue("missing" in error.message, error.message)
        assertFalse("Available" in error.message, error.message)
    }

    @Test
    fun `default get reports not found when candidate enumeration fails unexpectedly`() {
        // all() 是交给实现方的扩展点，任何异常都可能出现；候选只是诊断附加信息。
        val registry = readOnlyRegistry { throw IllegalStateException("boom") }

        val error = assertFailsWith<AgentException.ToolNotFound> { registry.get("missing") }

        assertTrue("missing" in error.message, error.message)
        assertFalse("Available" in error.message, error.message)
    }
}
