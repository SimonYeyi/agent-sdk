package io.github.yeyi.agent.session

import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.hook.Hook
import io.github.yeyi.agent.hook.HookEvent
import io.github.yeyi.agent.hook.HookPipeline
import io.github.yeyi.agent.hook.HookResult
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertFailsWith

/** 测试辅助：老风格 add(ChatMessage) 自动包装为 [MemoryEntry]。 */
private suspend fun Memory.add(message: ChatMessage) {
    add(MemoryEntry(message))
}

class SessionManagerTest {

    private lateinit var tempDir: File

    private fun createMockPipeline(): HookPipeline = HookPipeline()

    /**
     * 构造一个带单个录制 [Hook] 的 [HookPipeline]。
     * [onEvent] 收到所有转发过来的事件,测试侧负责断言。
     */
    private fun recordingPipeline(
        onEvent: (HookEvent) -> Unit,
    ): HookPipeline {
        val hook = object : Hook {
            override val name: String = "recording"
            override suspend fun execute(
                event: HookEvent,
                context: io.github.yeyi.agent.hook.HookContext,
            ): HookResult {
                onEvent(event)
                return HookResult.Continue
            }
        }
        return HookPipeline(listOf(hook))
    }

    @Before
    fun setup() {
        tempDir = Files.createTempDirectory("session-manager-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `create should create a new session`() = runTest {
        val sessionManager = SessionManager(tempDir, createMockPipeline())
        val session = sessionManager.create("user1", sessionName = "test session", agent = AgentReference("test"))

        assertNotNull(session.id)
        assertEquals("user1", session.accountId)
        assertEquals("test session", session.name)
        assertNotNull(session.memory)
        assertEquals(session.createdAt, session.lastActiveAt)
    }

    @Test
    fun `get should return existing session`() = runTest {
        val sessionManager = SessionManager(tempDir, createMockPipeline())
        val created = sessionManager.create("user1", sessionName = "test session", agent = AgentReference("test"))
        val retrieved = sessionManager.get("user1", created.id)

        assertEquals(created.id, retrieved.id)
        assertEquals(created.accountId, retrieved.accountId)
        assertEquals(created.name, retrieved.name)
        assertNotNull(retrieved.memory)
    }

    @Test
    fun `get should throw when session not found`() = runTest {
        val sessionManager = SessionManager(tempDir, createMockPipeline())
        assertFailsWith<NoSuchElementException> {
            sessionManager.get("user1", "nonexistent")
        }
    }

    @Test
    fun `list should return all sessions for user`() = runTest {
        val sessionManager = SessionManager(tempDir, createMockPipeline())
        val session1 = sessionManager.create("user1", sessionName = "session 1", agent = AgentReference("test"))
        val session2 = sessionManager.create("user1", sessionName = "session 2", agent = AgentReference("test"))
        val session3 = sessionManager.create("user2", sessionName = "session 3", agent = AgentReference("test"))

        val user1Sessions = sessionManager.list("user1")
        val user2Sessions = sessionManager.list("user2")

        assertEquals(2, user1Sessions.size)
        assertEquals(1, user2Sessions.size)
        assertTrue(user1Sessions.any { it.id == session1.id })
        assertTrue(user1Sessions.any { it.id == session2.id })
        assertTrue(user2Sessions.any { it.id == session3.id })
    }

    @Test
    fun `delete should remove session`() = runTest {
        val sessionManager = SessionManager(tempDir, createMockPipeline())
        val session = sessionManager.create("user1", sessionName = "test session", agent = AgentReference("test"))
        sessionManager.delete(session)

        assertFailsWith<NoSuchElementException> {
            sessionManager.get("user1", session.id)
        }
        assertTrue(sessionManager.list("user1").isEmpty())
    }

    @Test
    fun `memory should persist messages`() = runTest {
        val sessionManager = SessionManager(tempDir, createMockPipeline())
        val session = sessionManager.create("user1", sessionName = "test session", agent = AgentReference("test"))
        val memory = session.memory

        memory.add(ChatMessage.User(listOf(ContentPart.Text("Hello"))))
        memory.add(ChatMessage.Assistant(content = "Hi there!"))

        val history = memory.history()
        assertEquals(2, history.size)
        assertEquals("Hello", (history[0].message as ChatMessage.User).parts[0].let { (it as ContentPart.Text).text })
    }

    // --- Session events via HookPipeline ---

    @Test
    fun `hook onSessionCreated is called when creating session`() = runTest {
        val events = mutableListOf<String>()
        val pipeline = recordingPipeline { event ->
            if (event is SessionHookEvent.Created) {
                events.add("onSessionCreated(${event.session.id},${event.session.name})")
            }
        }
        val manager = SessionManager(tempDir, pipeline)
        val session = manager.create("user1", sessionName = "my session", agent = AgentReference("test"))
        assertEquals(listOf("onSessionCreated(${session.id},my session)"), events)
    }

    @Test
    fun `hook onSessionDeleted is called when deleting session`() = runTest {
        val events = mutableListOf<String>()
        val pipeline = recordingPipeline { event ->
            if (event is SessionHookEvent.Deleted) {
                events.add("onSessionDeleted(${event.session.accountId},${event.session.id})")
            }
        }
        val manager = SessionManager(tempDir, pipeline)
        val session = manager.create("user1", sessionName = "my session", agent = AgentReference("test"))
        manager.delete(session)
        assertEquals(listOf("onSessionDeleted(user1,${session.id})"), events)
    }

    @Test
    fun `get and list do NOT trigger hooks`() = runTest {
        val events = mutableListOf<String>()
        val pipeline = recordingPipeline { event ->
            if (event is SessionHookEvent.Created || event is SessionHookEvent.Deleted) {
                events.add(event::class.simpleName ?: "")
            }
        }
        val manager = SessionManager(tempDir, pipeline)
        manager.create("user1", sessionName = "my session", agent = AgentReference("test"))
        events.clear()
        manager.get("user1", manager.list("user1").first().id)
        manager.list("user1")
        assertTrue("get/list should not trigger hooks", events.isEmpty())
    }

    @Test
    fun `create persists optional model`() = runTest {
        val manager = SessionManager(tempDir, createMockPipeline())
        val session = manager.create(
            accountId = "user1",
            sessionName = "test session",
            agent = AgentReference("test"),
            model = "gpt-4o"
        )

        assertEquals("gpt-4o", session.model)
        assertEquals("gpt-4o", manager.get("user1", session.id).model)
        assertEquals("gpt-4o", SessionManager(tempDir).get("user1", session.id).model)
    }

    @Test
    fun `getOrCreate passes optional model only when creating`() = runTest {
        val manager = SessionManager(tempDir, createMockPipeline())
        val created = manager.getOrCreate(
            "user1",
            "fixed-id",
            "test session",
            AgentReference("test"),
            model = "gpt-4o"
        )

        assertEquals("gpt-4o", created.model)
        assertEquals("gpt-4o", manager.get("user1", "fixed-id").model)

        val existing = manager.getOrCreate(
            "user1",
            "fixed-id",
            "ignored name",
            AgentReference("other"),
            model = "other-model"
        )
        assertEquals("test session", existing.name)
        assertEquals("gpt-4o", existing.model)
    }

    @Test
    fun `update writes whole session and refreshes active cache`() = runTest {
        val manager = SessionManager(tempDir, createMockPipeline())
        val created = manager.create("user1", sessionName = "test session", agent = AgentReference("test"))
        assertEquals(null, created.model)

        val updated = manager.update(created) { it.copy(model = "gpt-4o") }
        assertEquals("gpt-4o", updated.model)
        assertEquals("gpt-4o", manager.get("user1", created.id).model)
        assertEquals("gpt-4o", manager.current()?.model)
        assertEquals("gpt-4o", manager.actives().single().model)

        val cleared = manager.update(updated) { it.copy(model = null) }
        assertEquals(null, cleared.model)
        assertEquals(null, manager.current()?.model)
        assertEquals(null, SessionManager(tempDir).get("user1", created.id).model)
    }

    @Test
    fun `update throws when session is missing and rejects identity changes`() = runTest {
        val manager = SessionManager(tempDir, createMockPipeline())
        val created = manager.create("user1", sessionName = "test session", agent = AgentReference("test"))

        assertFailsWith<IllegalArgumentException> {
            manager.update(created) { it.copy(accountId = "other") }
        }
        manager.delete(created)
        assertFailsWith<NoSuchElementException> {
            manager.update(created) { it.copy(model = "gpt-4o") }
        }
    }
}
