package io.github.yeyi.agent.memory.shared

import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.AgentPluginContext
import io.github.yeyi.agent.fakes.FakeAgentHook
import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.fakes.testAgentContext
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Before
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 跨实例 / 跨会话:两个**独立**的 loader(各自的 store、per-name 锁、快照)指向同一个目录。
 *
 * 与 [SharedMemoryPluginTest] 里那两个跨会话用例的区别:那边两个会话共用一个 store(同进程
 * 注入同一份内存),这里连内存状态都不共享 —— 等价于两个进程 / 两个宿主实例共享一份记忆目录,
 * 磁盘是唯一事实源。这也正是"另一个会话改了 user.md,别的会话为什么看不到"的原始场景。
 */
class SharedMemoryCrossInstanceTest {

    private lateinit var directory: Path

    private val toolContext: ToolExecutionContext = ToolExecutionContext("call-1", testAgentContext())

    @Before
    fun setup() {
        directory = Files.createTempDirectory("shared-memory-cross")
    }

    @After
    fun tearDown() {
        directory.toFile().deleteRecursively()
    }

    private class Session : AgentPluginContext {
        override val hookPipeline: AgentHook = FakeAgentHook
        val tools = mutableListOf<Tool>()
        val persona = AgentPersona("test")

        override fun registerTool(tool: Tool) {
            tools += tool
        }

        override fun addInstruction(label: String?, content: suspend () -> String?) {
            persona.extra(label) { content() }
        }

        fun saveTool(): Tool = tools.first { it.name == "save_shared_memory" }
    }

    /** 每个会话一套独立的 store + loader:不共享锁、不共享快照,只共享目录。 */
    private suspend fun newSession(): Session {
        val loader = SharedMemoryLoader.create(PathSharedMemoryStore(directory), 5)
        return Session().also {
            SharedMemoryPlugin(loader, maxFileCharSize = 8_000, llmProvider = FakeLlmProvider()).install(it)
            it.persona.render()   // 首次渲染:补建 user.md 模板
        }
    }

    private fun args(
        name: String,
        content: String? = null,
        mode: String? = null,
        oldText: String? = null,
    ): JsonElement = buildJsonObject {
        put("name", name)
        if (content != null) put("content", content)
        if (mode != null) put("mode", mode)
        if (oldText != null) put("old_text", oldText)
    }

    private fun String.occurrences(needle: String): Int = split(needle).size - 1

    @Test
    fun `a profile saved by another instance is visible on the next render`() = runTest {
        val first = newSession()
        val second = newSession()
        assertFalse("<user-profile>" in second.persona.render())

        val result = first.saveTool().execute(args(name = "user", content = "- 喜欢日料"), toolContext)
        assertFalse(result.isError, result.parts.toString())

        // 第二个实例既没收到通知,也没刷新过快照:渲染自己读盘
        val text = second.persona.render()
        assertTrue("- 喜欢日料" in text, text)
        assertEquals(1, text.occurrences("<user-profile>"))
    }

    @Test
    fun `a profile cleared by another instance stops being injected`() = runTest {
        val first = newSession()
        val second = newSession()

        first.saveTool().execute(args(name = "user", content = "- 喜欢日料"), toolContext)
        assertTrue("- 喜欢日料" in second.persona.render())

        // update + 显式空串 = 删除该条目;正文变空后段落必须整段消失,而不是留着旧值
        val removed = first.saveTool().execute(
            args(name = "user", mode = "update", oldText = "- 喜欢日料", content = ""),
            toolContext,
        )
        assertFalse(removed.isError, removed.parts.toString())

        assertFalse("<user-profile>" in second.persona.render(), second.persona.render())
    }

    @Test
    fun `reading another instance's profile never rewrites the file`() = runTest {
        val first = newSession()
        val second = newSession()
        first.saveTool().execute(args(name = "user", content = "- 喜欢日料"), toolContext)

        val before = Files.readString(directory.resolve("${SharedMemory.USER_PROFILE_NAME}.md"))
        second.persona.render()
        val after = Files.readString(directory.resolve("${SharedMemory.USER_PROFILE_NAME}.md"))

        // 渲染是纯读:不刷 lastAccessedAt、不产生写回(user 不参与淘汰,没有整新的必要)
        assertEquals(before, after)
        assertFalse(Files.exists(directory.resolve("${SharedMemory.USER_PROFILE_NAME}.md.tmp")))
    }
}
