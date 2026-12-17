package io.github.yeyi.agent.memory.shared

import io.github.yeyi.agent.AgentBuilder
import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.AgentPluginContext
import io.github.yeyi.agent.fakes.FakeAgentHook
import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.fakes.testAgentContext
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolRegistry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SharedMemoryPluginTest {

    private val base: Instant = Instant.parse("2026-01-01T00:00:00Z")

    private val toolContext: ToolExecutionContext = ToolExecutionContext("call-1", testAgentContext())

    private class FakePluginContext : AgentPluginContext {
        override val hookPipeline: AgentHook = FakeAgentHook
        val tools = mutableListOf<Tool>()
        val persona = AgentPersona("test")
        override fun registerTool(tool: Tool) {
            tools += tool
        }

        override fun addInstruction(label: String?, content: suspend () -> String?) {
            persona.extra(label) { content() }
        }
    }

    private fun md(
        name: String,
        description: String = "desc",
        body: String = "- $name",
        at: Instant = base,
    ): String = SharedMemory(name, description, at, at).render(body)

    private fun args(
        name: String,
        description: String? = null,
        content: String? = null,
        mode: String? = null,
        oldText: String? = null,
    ): JsonElement = buildJsonObject {
        put("name", name)
        if (description != null) put("description", description)
        if (content != null) put("content", content)
        if (mode != null) put("mode", mode)
        if (oldText != null) put("old_text", oldText)
    }

    private fun ToolExecutionResult.text(): String =
        parts.joinToString("") { (it as? ContentPart.Text)?.text ?: "" }

    /** 子串出现次数;persona 里 `<user-profile>` 必须恒为 1(原位替换,不追加)。 */
    private fun String.occurrences(needle: String): Int = split(needle).size - 1

    private fun FakePluginContext.saveTool(): Tool = tools.first { it.name == "save_shared_memory" }

    private fun FakePluginContext.loadTool(): Tool = tools.first { it.name == "load_shared_memory" }

    /** 插件在 build() 时才 install,所以工具要装完之后从 builder 的 registry 里取。 */
    private fun AgentBuilder.installedTools(): List<Tool> {
        val f = AgentBuilder::class.java.getDeclaredField("toolRegistry").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return (f.get(this) as ToolRegistry).all()
    }

    private fun providerReturning(response: String): FakeLlmProvider = FakeLlmProvider(
        nonStreamResponses = listOf(
            ChatResponse(
                message = ChatMessage.Assistant(content = response),
                finishReason = FinishReason.Stop,
            )
        )
    )

    private fun newTempMemoryDir(prefix: String): Path =
        Files.createTempDirectory(prefix).resolve("mem")

    private fun install(
        store: FakeSharedMemoryStore,
        maxFileCharSize: Int = 8_000,
        provider: LlmProvider? = null,
    ): Pair<FakePluginContext, SharedMemoryLoader> {
        val loader = SharedMemoryLoader.create(store, 5)
        val context = FakePluginContext()
        SharedMemoryPlugin(loader, maxFileCharSize, provider).install(context)
        return context to loader
    }

    // ---------- install ----------

    @Test
    fun `install registers exactly the two memory tools`() {
        val (context, _) = install(FakeSharedMemoryStore())

        assertEquals(
            setOf("load_shared_memory", "save_shared_memory"),
            context.tools.map { it.name }.toSet(),
        )
    }

    @Test
    fun `install always injects the proactive save guidance`() = runTest {
        val (context, _) = install(FakeSharedMemoryStore())

        // 不依赖用户画像是否有内容:主动保存的行为约束是静态段落
        assertTrue("<memory-guidance>" in context.persona.render())
    }

    @Test
    fun `the guidance points at the save tool instead of listing what to remember`() = runTest {
        val (context, _) = install(FakeSharedMemoryStore())

        // 该记什么/不要记什么只写在 save 描述里:guide 只提醒时机并指向工具
        val text = context.persona.render()
        assertTrue("该工具描述" in text, text)
        assertFalse("用户的个人信息" in text, text)
    }

    @Test
    fun `install does not create user md before the first render`() {
        val store = FakeSharedMemoryStore()

        install(store)

        assertNull(store.contentOf(SharedMemory.USER_PROFILE_NAME))
    }

    @Test
    fun `the first render creates an empty user template when user md is missing`() = runTest {
        val store = FakeSharedMemoryStore()
        val (context, _) = install(store)

        context.persona.render()

        val raw = assertNotNull(store.contentOf(SharedMemory.USER_PROFILE_NAME))
        assertEquals(SharedMemory.USER_PROFILE_NAME, SharedMemory.parse("user", raw).name)
        assertEquals("", SharedMemory.bodyOf(raw))
    }

    @Test
    fun `rendering never overwrites an existing user profile`() = runTest {
        val store = FakeSharedMemoryStore()
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢海鲜"))
        val (context, _) = install(store)

        context.persona.render()

        assertEquals("- 喜欢海鲜", SharedMemory.bodyOf(store.contentOf("user")!!))
    }

    @Test
    fun `a failed user template creation degrades and is retried on the next render`() = runTest {
        val store = FakeSharedMemoryStore()
        store.failOnModify = setOf(SharedMemory.USER_PROFILE_NAME)
        val (context, _) = install(store)

        val text = context.persona.render()

        assertFalse("<user-profile>" in text, text)
        assertTrue("<memory-guidance>" in text, text)
        assertNull(store.contentOf(SharedMemory.USER_PROFILE_NAME))

        store.failOnModify = emptySet()
        context.persona.render()

        assertNotNull(store.contentOf(SharedMemory.USER_PROFILE_NAME))
    }

    @Test
    fun `an empty profile is not injected into the persona`() = runTest {
        val (context, _) = install(FakeSharedMemoryStore())

        assertFalse("<user-profile>" in context.persona.render())
    }

    @Test
    fun `a non-empty profile is injected exactly once`() = runTest {
        val store = FakeSharedMemoryStore()
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢海鲜"))

        val (context, _) = install(store)

        val text = context.persona.render()
        assertEquals(1, text.occurrences("<user-profile>"))
        assertTrue("- 喜欢海鲜" in text, text)
    }

    // ---------- 运行期刷新 ----------

    @Test
    fun `a successful save on user refreshes the persona immediately`() = runTest {
        val store = FakeSharedMemoryStore()
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢海鲜"))
        val (context, _) = install(store)
        val before = context.persona.render()

        val result = context.saveTool().execute(args(name = "user", content = "- 喜欢日料"), toolContext)

        assertFalse(result.isError, result.text())
        val after = context.persona.render()
        assertTrue(after != before)
        assertTrue("- 喜欢日料" in after, after)
        assertEquals(1, after.occurrences("<user-profile>"))
    }

    @Test
    fun `consecutive saves never accumulate user-profile sections`() = runTest {
        val store = FakeSharedMemoryStore()
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢海鲜"))
        val (context, _) = install(store)

        context.saveTool().execute(args(name = "user", content = "- 喜欢日料"), toolContext)
        context.saveTool().execute(args(name = "user", content = "- 喜欢火锅"), toolContext)

        assertEquals(1, context.persona.render().occurrences("<user-profile>"))
    }

    @Test
    fun `saving another memory leaves the persona untouched`() = runTest {
        val store = FakeSharedMemoryStore()
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢海鲜"))
        val (context, _) = install(store)
        val before = context.persona.render()

        context.saveTool().execute(
            args(name = "travel", description = "旅行偏好", content = "- 喜欢海边"),
            toolContext,
        )

        assertEquals(before, context.persona.render())
    }

    @Test
    fun `a profile written by another session is visible on the next render`() = runTest {
        val store = FakeSharedMemoryStore()
        val (sessionA, _) = install(store)
        val (sessionB, _) = install(store)   // 两个会话共享同一份存储(同一目录)

        assertFalse("<user-profile>" in sessionB.persona.render())

        // A 写入,不通知 B:B 下一次渲染自己读盘
        sessionA.saveTool().execute(args(name = "user", content = "- 喜欢日料"), toolContext)

        val text = sessionB.persona.render()
        assertTrue("- 喜欢日料" in text, text)
        assertEquals(1, text.occurrences("<user-profile>"))
    }

    @Test
    fun `an external write to user md is picked up without any save in this session`() = runTest {
        val store = FakeSharedMemoryStore()
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢海鲜"))
        val (context, _) = install(store)
        assertTrue("- 喜欢海鲜" in context.persona.render())

        // 模拟宿主或其他进程直接改盘
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢火锅"))

        val text = context.persona.render()
        assertTrue("- 喜欢火锅" in text, text)
        assertFalse("- 喜欢海鲜" in text)
        assertEquals(1, text.occurrences("<user-profile>"))
    }

    @Test
    fun `a compressed user write refreshes the persona with the summary`() = runTest {
        val store = FakeSharedMemoryStore()
        store.put(SharedMemory.USER_PROFILE_NAME, md("user", body = "- 喜欢海鲜"))
        val summary = "z".repeat(50)
        val (context, _) = install(store, maxFileCharSize = 100, provider = providerReturning(summary))

        val result = context.saveTool().execute(args(name = "user", content = "y".repeat(200)), toolContext)

        assertFalse(result.isError, result.text())
        val text = context.persona.render()
        assertTrue(summary in text, text)
        assertFalse("y".repeat(20) in text, "the raw over-long input must not reach the persona")
        assertEquals(1, text.occurrences("<user-profile>"))
    }

    // ---------- DSL ----------

    @Test
    fun `the DSL rejects non-positive limits before creating the directory`() {
        val directory = newTempMemoryDir("sm-dsl")

        assertFailsWith<IllegalArgumentException> {
            AgentBuilder().sharedMemory(directory, maxFileCount = 0)
        }
        assertFalse(Files.exists(directory), "parameters must be validated before createDirectories")

        assertFailsWith<IllegalArgumentException> {
            AgentBuilder().sharedMemory(directory, maxFileCharSize = 0)
        }
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `the DSL registers both tools through the builder`() {
        val directory = newTempMemoryDir("sm-wire")
        val builder = AgentBuilder().apply {
            llmProvider(FakeLlmProvider())
            sharedMemory(directory, maxFileCount = 4)
        }

        builder.build()

        assertEquals(
            setOf("load_shared_memory", "save_shared_memory"),
            builder.installedTools().map { it.name }.toSet(),
        )
    }

    @Test
    fun `two agents on the same directory share one snapshot`() = runTest {
        val directory = newTempMemoryDir("sm-shared")
        val first = AgentBuilder().apply {
            llmProvider(FakeLlmProvider())
            sharedMemory(directory, maxFileCount = 4)
        }
        val second = AgentBuilder().apply {
            llmProvider(FakeLlmProvider())
            sharedMemory(directory, maxFileCount = 4)
        }
        first.build()
        second.build()

        val saveTool = first.installedTools().first { it.name == "save_shared_memory" }
        val result = saveTool.execute(
            args(name = "travel", description = "旅行偏好", content = "- 喜欢海边"),
            toolContext,
        )
        assertFalse(result.isError, result.text())

        val loadTool = second.installedTools().first { it.name == "load_shared_memory" }
        assertTrue("- travel：旅行偏好" in loadTool.description, loadTool.description)
    }
}
