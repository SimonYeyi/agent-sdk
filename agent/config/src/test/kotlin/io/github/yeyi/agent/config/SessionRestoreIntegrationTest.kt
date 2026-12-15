package io.github.yeyi.agent.config

import io.github.yeyi.agent.Agent
import io.github.yeyi.agent.memory.InMemoryMemory
import io.github.yeyi.agent.session.AgentReference
import io.github.yeyi.agent.session.Session
import io.github.yeyi.agent.session.SessionManager
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import io.github.yeyi.agent.tool.ToolRegistry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 集成测试：验证「会话恢复 → AgentReference.name → AgentRegistry → AgentRuntime → spawn」闭环。
 *
 * session 模块通过 test 依赖反向引入，不改变生产依赖方向。
 */
class SessionRestoreIntegrationTest {

    private lateinit var tempDir: File

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("session-restore-integration").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun createTool(name: String) = object : Tool {
        override val name: String = name
        override val description: String = "Tool $name"
        override val parametersSchema: ToolParameters = ToolParameters.Empty
        override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
            ToolExecutionResult.success(name)
    }

    private fun createDefinition(
        name: String = "assistant",
        tools: List<String>? = null
    ) = AgentDefinition(
        name = name,
        persona = "You are a helpful assistant",
        provider = AgentDefinition.LlmProvider.Defined.OpenAi(
            name = "openai",
            baseUrl = "http://localhost:9999",
            model = "gpt-4o-mini",
            apiKey = "test-key"
        ),
        tools = tools
    )

    @Test
    fun `session 恢复闭环：name 引用经 registry 可重复解析并组装 agent`() = runTest {
        val registry = AgentRegistry().apply { register(createDefinition(tools = listOf("greet"))) }
        val toolRegistry = ToolRegistry().apply { register(createTool("greet")) }
        val manager = SessionManager(tempDir)

        val created = manager.create("acct-1", sessionName = "会话一", agent = AgentReference(name = "assistant"))
        val restored = manager.get("acct-1", created.id)

        assertEquals("assistant", restored.agent.name)
        val definition = registry.getOrNull(restored.agent.name)
        assertNotNull(definition)

        fun rebuild(session: Session): Agent {
            val runtime = AgentRuntime(toolRegistry = toolRegistry)
            return definition!!.spawn(runtime, session.uniqueKey, session.memory, session.model)
        }

        // 创建时与恢复时各构建一次，均可成功
        assertNotNull(rebuild(created))
        assertNotNull(rebuild(restored))

        // 再次从磁盘读回仍可重建（可重复恢复）
        val restoredAgain = manager.get("acct-1", created.id)
        assertNotNull(rebuild(restoredAgain))
    }

    @Test
    fun `恢复能力集合与定义固化列表一致，不跟随注册表增量`() = runTest {
        val registry = AgentRegistry().apply { register(createDefinition(tools = listOf("greet", "search"))) }
        val toolRegistry = ToolRegistry().apply {
            register(createTool("greet"))
            register(createTool("search"))
            register(createTool("extra")) // 注册表新增项，不应进入恢复结果
        }
        val manager = SessionManager(tempDir)
        val session = manager.create("acct-1", sessionName = "会话一", agent = AgentReference(name = "assistant"))
        val restored = manager.get("acct-1", session.id)

        val runtime = AgentRuntime(toolRegistry = toolRegistry)
        val info = runtime.resolve(
            registry.getOrNull(restored.agent.name)!!,
            restored.uniqueKey,
            InMemoryMemory(),
            restored.model
        )

        assertEquals(setOf("greet", "search"), info.toolRegistry!!.all().map { it.name }.toSet())
    }

    @Test
    fun `session model override persists across restart and flows into resolve`() = runTest {
        val registry = AgentRegistry().apply { register(createDefinition()) }
        val manager = SessionManager(tempDir)
        val created = manager.create("acct-1", sessionName = "会话一", agent = AgentReference(name = "assistant"))
        val updated = manager.update(created) { it.copy(model = "session-model") }

        val reopened = SessionManager(tempDir).get("acct-1", created.id)
        assertEquals("session-model", reopened.model)
        val definition = registry.getOrNull(reopened.agent.name)!!
        val runtime = AgentRuntime()
        val scope = runtime.resolve(definition, reopened.uniqueKey, reopened.memory, reopened.model)
        assertEquals("session-model", scope.model)

        manager.update(reopened) { it.copy(model = null) }
        val cleared = SessionManager(tempDir).get("acct-1", created.id)
        assertEquals(null, cleared.model)
        val clearedScope = runtime.resolve(definition, cleared.uniqueKey, cleared.memory, cleared.model)
        // Defined provider 的模型固化在 provider 实例里，scope.model 为 null 表示不额外覆盖
        assertEquals(null, clearedScope.model)
    }
}
