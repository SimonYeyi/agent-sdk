package io.github.yeyi.agent.session

import io.github.yeyi.agent.hook.HookPipeline
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * Session 管理器，直接使用 [HookPipeline] 发送生命周期事件。
 */
public class SessionManager(
    baseDir: File,
    private val hookPipeline: HookPipeline? = null
) {
    private val repository = SessionRepository(baseDir)
    private val mutex = Mutex()
    private val activeSessions = mutableMapOf<String, Session>()

    public suspend fun create(
        accountId: String,
        sessionId: String? = null,
        sessionName: String,
        agent: AgentReference,
        model: String? = null
    ): Session {
        return mutex.withLock {
            repository.createSession(accountId, sessionId, sessionName, agent, model)
        }.also {
            hookPipeline?.run(SessionHookEvent.Created(session = it))
            start(it)
        }
    }

    /**
     * 以完整 [Session] 实体为单位的原子更新：在锁内取最新实体、应用 [transform]、
     * 整条写回持久化，并同步刷新活跃会话缓存。
     *
     * [transform] 不得修改 [Session.id] / [Session.accountId]。
     *
     * @return 更新后的 Session（不可变实体，旧引用不会变化）
     * @throws NoSuchElementException session 不存在
     * @throws IllegalArgumentException transform 修改了 session 身份字段
     */
    public suspend fun update(
        session: Session,
        transform: (Session) -> Session
    ): Session = mutex.withLock {
        val active = activeSessions[session.id]?.takeIf { it.accountId == session.accountId }
        val current = active ?: repository.findSession(session.accountId, session.id)
            ?: throw NoSuchElementException("Session not found: ${session.id}")
        val updated = transform(current)
        require(updated.id == current.id && updated.accountId == current.accountId) {
            "Session id/accountId must not be changed by update"
        }
        repository.saveSession(updated)
        if (active != null) {
            activeSessions[session.id] = updated
        }
        updated
    }

    /** 查询指定 session，不存在则抛 [NoSuchElementException]。 */
    public suspend fun get(accountId: String, sessionId: String): Session {
        return mutex.withLock {
            repository.findSession(accountId, sessionId)
                ?: throw NoSuchElementException("Session not found: $sessionId")
        }
    }

    /** 查询指定 session，不存在则创建。已存在时返回原会话，[sessionName]/[agent]/[model] 仅在创建时生效。 */
    public suspend fun getOrCreate(
        accountId: String,
        sessionId: String,
        sessionName: String,
        agent: AgentReference,
        model: String? = null
    ): Session = try {
        get(accountId, sessionId)
    } catch (_: NoSuchElementException) {
        create(
            accountId = accountId,
            sessionId = sessionId,
            sessionName = sessionName,
            agent = agent,
            model = model,
        )
    }

    /** 将 session 标记为活跃（发送 [SessionHookEvent.Start]）。已在活跃状态则忽略。 */
    public suspend fun start(session: Session) {
        val newlyActive = mutex.withLock {
            activeSessions.put(session.id, session) == null
        }
        if (!newlyActive) return
        hookPipeline?.run(SessionHookEvent.Start(session))
    }

    /** 将 session 标记为非活跃（发送 [SessionHookEvent.Stop]）。已非活跃则忽略。 */
    public suspend fun stop(session: Session) {
        val wasActive = mutex.withLock {
            activeSessions.remove(session.id) != null
        }
        if (!wasActive) return
        hookPipeline?.run(SessionHookEvent.Stop(session))
    }

    /** 切换到目标 session：先停其他活跃 session，再启动目标 session。 */
    public suspend fun switchTo(session: Session) {
        actives().filter { it.id != session.id }.forEach { stop(it) }
        start(session)
    }

    /** 返回当前所有活跃 session。 */
    public suspend fun actives(): List<Session> = mutex.withLock {
        activeSessions.values.toList()
    }

    /** 返回当前活跃 session。如果存在多个，只会返回第一个。如果没有，则返回 null。 */
    public suspend fun current(): Session? = mutex.withLock {
        activeSessions.firstNotNullOfOrNull { it.value }
    }

    /** 删除指定 session。发送 [SessionHookEvent.Deleted]。 */
    public suspend fun delete(session: Session) {
        stop(session)
        mutex.withLock {
            repository.deleteSession(session.accountId, session.id)
        }?.let {
            hookPipeline?.run(SessionHookEvent.Deleted(it))
        }
    }

    /** 列出账号下所有 session（不限活跃状态）。 */
    public suspend fun list(accountId: String): List<Session> {
        return mutex.withLock {
            repository.findSessions(accountId)
        }
    }

    /**
     * 会话私有目录句柄。
     *
     * 目录随会话删除一并清理，适合应用层存放会话附属数据（如卡片持久化）；
     * 框架不感知目录内文件内容与格式，只负责目录生命周期。
     */
    public fun sessionRoot(accountId: String, sessionId: String): File {
        return repository.sessionDir(accountId, sessionId)
    }
}
