package io.github.yeyi.agent.realtime

import io.github.yeyi.agent.realtime.audio.MicrophoneAdapter
import io.github.yeyi.agent.realtime.audio.SpeakerAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

public interface RealtimeAppliance {
    public val delegation: RealtimeDelegation?
    public val events: Flow<RealtimeEvent>
    public suspend fun start()
    public suspend fun close()

    public companion object {
        public operator fun invoke(
            session: RealtimeSession,
            sessionConfig: SessionConfig,
            microphone: MicrophoneAdapter,
            speaker: SpeakerAdapter,
            delegation: RealtimeDelegation? = null,
        ): RealtimeAppliance = DefaultRealtimeAppliance(
            session = session,
            sessionConfig = sessionConfig,
            microphone = microphone,
            speaker = speaker,
            delegation = delegation,
        )
    }
}

private class DefaultRealtimeAppliance(
    private val session: RealtimeSession,
    private val sessionConfig: SessionConfig,
    private val microphone: MicrophoneAdapter,
    speaker: SpeakerAdapter,
    override val delegation: RealtimeDelegation? = null,
) : RealtimeAppliance {
    private var scope: CoroutineScope? = null
    private val speaker: RealtimeSpeaker = RealtimeSpeaker(speaker) { scope }

    private val delegationProcessor: DelegationProcessor? = delegation?.let {
        DelegationProcessor(
            delegation = delegation,
            scopeProvider = { scope },
            onReply = { text -> session.injectAndRespond(text) },
            onReplacementAck = { ack ->
                session.cancelResponse()
                val event = withTimeoutOrNull(500.milliseconds) {
                    session.events.first {
                        it is RealtimeEvent.ResponseCanceled
                                || it is RealtimeEvent.Error
                                || it is RealtimeEvent.UserTranscriptStarted
                    }
                }
                if (event !is RealtimeEvent.UserTranscriptStarted) {
                    session.injectAndRespond(ack)
                }
            },
        )
    }

    override val events: Flow<RealtimeEvent> = MutableSharedFlow(extraBufferCapacity = 64)

    override suspend fun start() {
        if (scope != null) return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 订阅必须先于 connect 挂载：session 事件流是不可回放的广播流，
            // Connected 等早期生命周期事件在 connect 内部已发射完毕，晚订阅必然丢失。
            scope?.launch {
                session.events.collect { event ->
                    val finalEvent = when {
                        delegationProcessor == null -> event
                        else -> delegationProcessor.process(event) ?: return@collect
                    }
                    speaker.observed(finalEvent)
                    (events as MutableSharedFlow).emit(finalEvent)
                }
            }
            val instructions = delegationProcessor
                ?.appendInstructions(sessionConfig.instructions)
                ?: sessionConfig.instructions
            session.connect(sessionConfig.copy(instructions = instructions))
            // sessionId 非空 = 接续已有对话，服务端保有上下文，检索回来供 UI 恢复
            // 初始历史气泡。放在 mic 启动之前，避免历史回流覆盖已到达的用户气泡。
            if (sessionConfig.sessionId != null) {
                session.retrieveConversations()
            }
            speaker.start(session.outputAudioFormat)
            microphone.start(session.inputAudioFormat)
            scope?.launch {
                microphone.capture().collect { pcm -> session.sendAudio(pcm) }
            }
            delegationProcessor?.start()
        } catch (e: Throwable) {
            runCatching { close() }
            throw e
        }
    }

    override suspend fun close() {
        microphone.close()
        speaker.close()
        session.close()
        scope?.coroutineContext[Job]?.cancelAndJoin()
        scope = null
    }
}
