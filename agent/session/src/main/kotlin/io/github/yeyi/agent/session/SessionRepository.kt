package io.github.yeyi.agent.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.datetime.Clock
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class SessionRepository(baseDir: File) {

    private val sessionsDir = File(baseDir, "agent/sessions")

    private val json = Json { ignoreUnknownKeys = true }

    private fun sanitizeForPath(s: String): String =
        s.replace(Regex("""[<>:"/\\|?*]"""), "-")

    private fun getAccountDir(accountId: String): File {
        return File(sessionsDir, sanitizeForPath(accountId)).also { it.mkdirs() }
    }

    private fun getSessionsFile(accountId: String): File {
        return File(getAccountDir(accountId), "sessions.jsonl")
    }

    /**
     * 每个 session 一个独立目录,位于 `sessions/{accountId}/{sessionId}/` 下,
     * 内部三块同级:
     * - `memory.jsonl` —— [JsonlMemory] 持久化 (Memory 接口)
     * - `conversations/page*.jsonl` —— [JsonlConversation] 分页存储 (Conversation 接口)
     * - `media/{uuid}` —— [FilesystemMediaArchive] 字节存档
     *
     * deleteSession 时整 `getSessionDir()` 目录 deleteRecursively 一并清理。
     */
    private fun getSessionDir(accountId: String, sessionId: String): File =
        File(getAccountDir(accountId), sanitizeForPath(sessionId))
            .also { it.mkdirs() }

    private fun getMemoryFile(accountId: String, sessionId: String): File =
        File(getSessionDir(accountId, sessionId), "memory.jsonl")

    private fun getConversationDir(accountId: String, sessionId: String): File =
        File(getSessionDir(accountId, sessionId), "conversations")

    private fun getMediaDir(accountId: String, sessionId: String): File =
        File(getSessionDir(accountId, sessionId), "media")

    /** 会话私有目录句柄：目录随 [deleteSession] 整目录清理。 */
    fun sessionDir(accountId: String, sessionId: String): File =
        getSessionDir(accountId, sessionId)

    private fun readSessionsFromFile(accountId: String): List<Session> {
        val file = getSessionsFile(accountId)
        if (!file.exists()) return emptyList()
        return file.readLines()
            .filter { it.isNotBlank() }
            .map { json.decodeFromString<Session>(it) }
    }

    /**
     * 创建新 session。
     *
     * @param accountId 账号标识
     * @param sessionName session 名称
     * @param agent AgentReference
     * @param sessionId 可选指定 ID，不传则自动生成 UUID
     * @param model 会话级模型覆盖，null 表示不覆盖
     * @throws IllegalArgumentException sessionId 已存在
     */
    suspend fun createSession(
        accountId: String,
        sessionName: String,
        agent: AgentReference,
        sessionId: String? = null,
        model: String? = null
    ): Session =
        withContext(Dispatchers.IO) {
            val now = Clock.System.now()
            val id = sessionId ?: UUID.randomUUID().toString()
            require(findSession(accountId, id) == null) { "Session already exists: $id" }
            val session = Session(
                id = id,
                accountId = accountId,
                name = sessionName.take(50),
                agent = agent,
                createdAt = now,
                lastActiveAt = now,
                model = model
            ).let { hydrateSession(it) }
            session.also { saveSession(it) }
        }

    /**
     * 构造:JsonlConversation 提供分页读视图([Session.conversation]);
     * JsonlMemory 作为 agent 侧完整 Memory 实现并直接暴露 MediaArchivable,
     * add() 时把同一 entry 追加到 Conversation 分页文件。
     */
    private fun hydrateSession(session: Session): Session {
        val archive = FilesystemMediaArchive(
            getMediaDir(session.accountId, session.id),
        )
        val conversation = JsonlConversation(
            getConversationDir(session.accountId, session.id),
        )
        val memory = JsonlMemory(
            getMemoryFile(session.accountId, session.id),
            archive,
            conversation,
        )
        return session.copy(
            _memory = memory,
            _conversation = conversation,
        )
    }

    /** 列出账号下所有 session。 */
    suspend fun findSessions(accountId: String): List<Session> {
        return withContext(Dispatchers.IO) {
            readSessionsFromFile(accountId).map { hydrateSession(it) }
        }
    }

    /** 按 ID 查找 session，找不到返回 null。 */
    suspend fun findSession(accountId: String, sessionId: String): Session? {
        return withContext(Dispatchers.IO) {
            findSessions(accountId).find { it.id == sessionId }
        }
    }

    /**
     * 以完整 [Session] 实体写回持久化（存在则替换，不存在则追加）。
     * 元数据文件通过临时文件 + move 整体替换，避免写入中断留下半截文件。
     */
    suspend fun saveSession(session: Session) {
        withContext(Dispatchers.IO) {
            val sessions = readSessionsFromFile(session.accountId).toMutableList()
            val index = sessions.indexOfFirst { it.id == session.id }
            if (index >= 0) {
                sessions[index] = session
            } else {
                sessions.add(session)
            }
            writeSessions(session.accountId, sessions)
        }
    }

    private fun writeSessions(accountId: String, sessions: List<Session>) {
        val file = getSessionsFile(accountId)
        val tmpFile = File(file.parentFile, file.name + ".tmp")
        try {
            tmpFile.writeText(sessions.joinToString("\n") { json.encodeToString(it) })
            try {
                Files.move(
                    tmpFile.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            tmpFile.delete()
            throw e
        }
    }

    /**
     * 删除 session 下的所有内容 (`memory.jsonl` + `conversations/` + `media/`),
     * 索引条目同步从 `sessions.jsonl` 移除。整 session 目录在 [getSessionDir]
     * 下,一行 deleteRecursively 覆盖三块。
     *
     * @return 被删除的 session(删除前状态),找不到返回 null。
     * 快照未 hydrate,访问其 [Session.memory]/[Session.conversation] 会抛
     * `IllegalStateException` —— 目录已删,这是预期行为而非缺陷
     */
    suspend fun deleteSession(accountId: String, sessionId: String): Session? {
        return withContext(Dispatchers.IO) {
            val sessions = readSessionsFromFile(accountId)
            val toDelete = sessions.firstOrNull { it.id == sessionId } ?: return@withContext null
            val remaining = sessions.filterNot { it.id == sessionId }

            writeSessions(accountId, remaining)

            val sessionDir = getSessionDir(accountId, sessionId)
            if (sessionDir.exists()) {
                sessionDir.deleteRecursively()
            }

            // 返回删除前的快照(transient memory/conversation 仍为 null —— session 已删,
            // 不重新 hydrate 避免 mkdirs() 复活 session 目录)
            toDelete
        }
    }
}
