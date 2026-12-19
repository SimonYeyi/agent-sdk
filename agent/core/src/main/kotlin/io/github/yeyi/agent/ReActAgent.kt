package io.github.yeyi.agent

import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ContentPart
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.LlmProvider
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.llm.Usage
import io.github.yeyi.agent.log.log
import io.github.yeyi.agent.memory.Memory
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.ReadOnlyMemory
import io.github.yeyi.agent.memory.RepairedMemory
import io.github.yeyi.agent.memory.RoundsBoundedMemory
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.memory.addToMemory
import io.github.yeyi.agent.memory.toChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.yeyi.agent.modality.ModalityAdapter
import io.github.yeyi.agent.tool.FinalizableTool
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.transformWhile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import java.util.concurrent.atomic.AtomicReference

/**
 * ReAct 循环 agent —— 本实现同一时刻至多一轮在跑，并发 [run] 被拒
 * （[IllegalStateException]，"Concurrent run not supported"）。
 */
public class ReActAgent internal constructor(
    private val id: String,
    private val persona: AgentPersona,
    private val llmProvider: LlmProvider,
    memory: Memory,
    private val maxMemoryRounds: Int,
    private val maxIterations: Int,
    private val modalityAdapter: ModalityAdapter,
    private val hook: AgentHook = NoOpAgentHook,
    private val toolRegistry: ToolRegistry,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : OmniAgent {
    private val memory = RoundsBoundedMemory(RepairedMemory(memory), maxMemoryRounds, llmProvider)

    /**
     * agent 私有执行 scope —— 回合生命周期归 agent，订阅只是观察。
     *
     * SupervisorJob：单回合失败只杀本轮 job，不废 agent；同时兼任关闭信号 ——
     * isActive 即"未关闭"，cancel 原子幂等触发关闭，无需独立 shutdownSignal 字段。
     * dispatcher 是 internal 注入口，仅供同模块测试注入 StandardTestDispatcher 保
     * runTest 虚拟时间；生产恒 Dispatchers.Default。
     */
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /**
     * 轮次槽位 —— 保存 [AgentTurn.Idle]（空闲，可带在途 feed 链尾）或 [AgentTurn.Active]（活跃轮次）。
     *
     * 轮次身份（[AgentTurn]）是槽位的**内容**：槽位里有轮次，轮次不持有槽位。
     * 空闲态也占位而不是 null：feed 受理与 run 占槽抢同一个引用做 CAS，
     * 消除「先判空、再异步写入」的 TOCTOU 窗口；所有 memory 写入（feed 之间、feed 与轮次之间）
     * 按链尾 join 严格串行，恢复 memory 装饰器的单写者不变量。
     */
    private val turnSlot = AtomicReference<AgentTurn>(AgentTurn.Idle())

    /**
     * 批式执行本轮 —— 轮次语义见 [Agent.run]。
     *
     * 终局事件（[AgentEvent.Final] / [AgentEvent.Failed] / [AgentEvent.Canceled]）
     * 是本轮流的最后一个事件 —— 收到它即流结束；且终局事件发出时本轮已退场
     * （槽位已还）。故三者等价：**收到终局事件 == 流结束 == 可以开新一轮**，
     * 紧接着再调本方法必定起得来。
     *
     * 已知边界：还槽与终局事件发出之间没有挂起点（还槽是 CAS + 关信箱，
     * 终局事件走无界缓冲不挂起），新轮的创建理论上能挤进这条缝。但新轮的
     * Initial 要等其执行体被调度才发得出，而旧轮的终局事件紧跟在还槽之后
     * 发出 —— 串行轮次情况下，实际观测顺序恒为"旧轮终局事件先于新轮 Initial"。
     */
    override fun run(query: AgentQuery): Flow<AgentEvent> =
        runTurn(AgentTurn.Active(query) { req -> llmProvider.chat(req) })

    /** 流式执行本轮 —— 轮次语义与 [run] 一致。 */
    override fun runStream(query: AgentQuery): Flow<AgentEvent> {
        val streaming = StreamingRunner(llmProvider)
        lateinit var turn: AgentTurn.Active
        turn = AgentTurn.Active(query) { req ->
            streaming.run(req) {
                // 置位先于 emit：一旦发出去就收不回来，重试必须避开
                turn.textDeltaEmitted = true
                turn.events.emit(AgentEvent.TextDelta(it))
            }
        }
        return runTurn(turn)
    }

    /**
     * 投递在途指令 —— 与终局裁决互斥：[AgentTurn.Active.lock] 序列化"投递"与
     * "判空 → 还槽 + 关信箱"，堵死"指令被接受却没被消费"的窗口
     * （投递若挤进终局窗口，指令会被 Final 带走）。
     *
     * 投递失败契约：返回 false ⟺ 无活跃 run ⟺ 调用方可安全开新轮
     * （[Agent.run] 必定起得来 —— 空闲时 run 把 [AgentTurn.Idle] 换成 [AgentTurn.Active]；
     * 若槽位带在途 feed 链尾，run 会在轮内先等链尾落盘，调用方无需额外处理；
     * 终局路径先还槽再发终局事件，槽位先于 false 空出）。
     *
     * 投递成功（返回 true）只是**签收**：指令进了信箱，此刻还没进对话。
     * 指令被消费、写入记忆时，该轮事件流发出 [AgentEvent.Steering]（入卷）。
     *
     * 纪律：闸内允许且仅允许 onRunCompleted 一个已知挂起点（终局事件已在闸外发出），
     * 严禁其他 suspend——持闸挂起会阻塞其他线程的投递，编译器不拦，只能靠约定。
     * 死锁硬约束：AgentHook 回调内严禁同步调用 steer()（闸门不可重入）；
     * collector 回调内不受此限 —— 终局事件在闸外发出，此刻既不持闸、槽位也已还。
     */
    override fun steer(query: AgentQuery): Boolean {
        // 读槽位与投递之间轮次可能刚好终结（信箱已关）→ 投递失败时重读槽位再试；
        // 只有确认「此刻无活跃轮次」才返回 false —— 契约：false ⟹ 调用方可安全开新轮。
        // 终止性：trySend 只在信箱已关时失败，而信箱已关的轮次必定已不在槽位里 → 每轮迭代必然推进。
        while (true) {
            val turn = turnSlot.get() as? AgentTurn.Active ?: return false
            // 投递在闸内：与终局裁决互斥 —— 投递若挤进"判空 → 还槽 + 关信箱"那个窗口，
            // 指令会既被接受又没被消费（steer 返回 true，指令却被 Final 带走）。
            turn.lock.lock()
            val delivered = try {
                turn.steering.add(query)
            } finally {
                turn.lock.unlock()
            }
            // 投递失败 = 信箱已关 = 那一轮已退场 —— 此刻可能已有新一轮占着槽位，
            // 故不能就此返回 false（false 的契约是"无活跃轮次，可安全开新轮"）；
            // 重读槽位再试，指令才能落到新一轮上。
            if (delivered) return true
        }
    }

    /**
     * 投喂 —— 非活跃期注入：仅在无活跃回合时写一条消息进记忆，随下一轮推理生效；
     * 不启动回合、也不注入在途回合。
     *
     * 与 [steer] 对称：steer 管活跃期在途注入（带 [AgentEvent.Steering] 事件，随下一步推理
     * 生效），本方法管非活跃期注入（写记忆、随下一轮推理生效）。取槽 CAS 判定：槽位是
     * [AgentTurn.Active] 时拒绝注入返回 null —— 直写可能会插进在途回合「工具调用 → 工具结果」
     * 这对紧邻记忆之间，拆散其成对关系、破坏下一轮可读历史。已关闭同样返回 null。
     *
     * 并发串行：受理时的 CAS 把槽位从 [AgentTurn.Idle] 换成带新链尾的 Idle，写入任务先 join
     * 旧链尾再落笔 —— 多个 feed 按受理顺序 FIFO 串行；紧随的 [run] 占槽时捕获链尾，在轮内
     * 首次触碰 memory 前 join，因此 feed 写入不会与任何轮次写入并发。
     *
     * 只追加不触发压缩（`RoundsBoundedMemory.add(entry, checkCompress = false)`）：空闲期追加把 User 条数推过上限时，
     * 压缩推迟到下一轮 loop 开头的 query add 触发 —— 那时 hook 已挂、事件落在活轮次、
     * 压缩异常归本轮失败/取消收口，且 add 在 buildRequest 之前，首个请求看到的仍是压缩后历史。
     */
    override fun feed(query: AgentQuery): Job? {
        if (!scope.isActive) return null
        while (true) {
            // 仅空闲态可受理；active 直接拒绝（含锁等待重试：CAS 失败重读最新槽位）。
            val idle = turnSlot.get() as? AgentTurn.Idle ?: return null
            // LAZY：先 CAS 入槽（发布）再 start —— 未发布成功的 job 绝不落笔；
            // 发布后 run 可能立即捕获它并 join，start 在其后紧跟执行。
            val writeJob = scope.launch(start = CoroutineStart.LAZY) {
                idle.feedTail?.join()
                val archived = modalityAdapter.archive(ChatMessage.User(query.parts))
                memory.add(MemoryEntry(archived, label = query.label), checkCompress = false)
            }
            if (turnSlot.compareAndSet(idle, AgentTurn.Idle(feedTail = writeJob))) {
                writeJob.start()
                return writeJob
            }
            // CAS 失败：被并发 feed（换了 Idle）或 run（换成 Active）抢走 —— 丢弃未启动的 job 重试。
            writeJob.cancel()
        }
    }

    /**
     * 打断当前回合 —— 只终止 agent 自身的执行，收集方协程不受影响
     * （回合以 [AgentEvent.Canceled] 终局事件收尾，收集方照常结束）。
     *
     * 启动即执行：cancel 恒打断在途执行体。回合若恰好已自然终局（job 已完成），
     * cancel 是无害空操作 —— 终局仍以 Final/Failed 呈现，不会伪造 Canceled。
     *
     * @param cause 打断原因（诊断用途）—— [AgentEvent.Canceled] 载荷携带该原因；
     *   为 null 时使用默认取消原因，见 [Agent.Cancelable.cancel]。
     *
     * @return 该轮执行体 job —— join 它即等旧轮退场（槽位已还、信箱已关），之后可安全地再次 run()；
     *   无活跃轮次时返回 null（幂等 no-op）。调用方可以 join 它等旧轮退场，
     *   也可以不等待 —— 不等待时收尾完成前再次 run() 仍可能撞上并发拒绝。
     */
    override fun cancel(cause: String?): Job? {
        val turn = turnSlot.get() as? AgentTurn.Active ?: return null // 无活跃轮次 → no-op（幂等）
        // 收尾句柄就是执行体 job：活跃轮次的 job 恒非 null（先建 job 再 CAS 占槽），
        // join(job) 返回即执行体彻底结束 —— 槽位已还、信箱已关。
        return turn.job?.also { it.cancel(CancellationException(cause)) }
    }

    /**
     * 永久关闭 Agent —— 终态操作。取消 [scope]：活跃回合以 NonCancellable 发完
     * [AgentEvent.Canceled]（"Agent is shut down"）后退场，agent 私有执行域随之终止。
     * 幂等：重复调用无副作用。之后 [run]、[runStream] 抛 [ShutdownError]。
     */
    override fun shutdown() {
        scope.cancel(CancellationException(null, Agent.Shutdownable.ShutdownError())) // 幂等：重复调用无副作用
    }

    /**
     * 回合的公共骨架：占活跃槽位 → 在 agent scope 内启动执行体 → 返回广播流。
     * 启动即执行，收尾在执行体 —— 与订阅彻底解耦（孤儿回合语义）。
     *
     * 占槽是 CAS：只有槽位为 [AgentTurn.Idle] 才能换成本轮。CAS 失败若因为并发 feed
     * 换过 Idle（换了新链尾）则重读重试、捕获最新链尾；只有槽位已是 [AgentTurn.Active]
     * 才判定并发 run 并拒绝。成功时从 [AgentTurn.Idle] 接管的链尾在执行体触碰 memory 前
     * join —— 比本轮的 feed 写入全部先落盘（排队式，而非拒绝式）。
     *
     * feed 链尾的持久归属只有 [AgentTurn.Idle.feedTail] 一处（Active 不缓存 feed job）：
     * 占槽时取一份快照、在 runTurn 局部变量里持有并 join；若等链期间被取消，
     * 退场时把仍在途的链尾归还给 [AgentTurn.Idle]。
     *
     * job 必须先登记到 [AgentTurn.Active.job]、再让轮次出现在 [turnSlot]：否则并发
     * [cancel] 读到活跃轮次却解引用到 null job，成了静默 no-op，该轮逃过取消。
     * 故用 [CoroutineStart.LAZY] 建 job（体不启动）→ 登记 job → CAS 占槽
     * （失败重试）→ 捕获链尾快照 → 注册兜底 → start()。CAS 成功即建立 happens-before：
     * 写 job 先于写槽位（AtomicReference），经 [turnSlot] 观察到轮次的读者必能看到 job ——
     * 无需 @Volatile。顺序不可颠倒：CAS 之后才写 job，并发 [cancel] 会在窗口里读到
     * null job 静默落空。并发 run 被拒路径无害：job 尚未 start，cancel 即丢弃。
     *
     * 等链期间取消：本轮尚未触碰 memory（也没发 Initial / 没调 hook），取消异常原样上抛到
     * job 终局兜底 —— 只还槽 + 补发 Canceled，不调 repairOrphans（会写 memory，与仍在途的
     * feed 撞上）。兜底还槽时把仍在途的 feed 链尾一并归还 [AgentTurn.Idle]，
     * 后续 feed / run 继续排在它后面，单写者不变量不因提前退场而破。
     */
    private fun runTurn(turn: AgentTurn.Active): Flow<AgentEvent> {
        if (!scope.isActive) throw Agent.Shutdownable.ShutdownError()
        // 占槽时从 Idle 接管的 feed 链尾快照 —— 只是 runTurn 的局部控制流：
        // 链尾的持久归属只有 Idle.feedTail 一处，Active 不缓存 feed job。
        var pendingFeeds: Job? = null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            // 等链屏障：先等在槽位捕获的 feed 写入链尾全部落盘，再触碰 memory。
            // 刻意放在 loop 的 try 之外：此处被取消时取消异常直接出 job 体，由 invokeOnCompletion
            // 兜底收口（未触碰 memory / 未发 Initial / 未调 hook，只还槽 + 补发 Canceled，不调 repairOrphans）；
            // 一旦进入 loop 的 try，必已越过屏障（join 返回后到 loop 内首次挂起点之间无挂起点，
            // 取消只会在其后被观察 ⇒ Initial 已入队、onRunStarted 已调），取消一律交 finishCanceled 完整收口。
            pendingFeeds?.join()
            // 取消与 Final 不会双发：终局协议（还槽 → emit(Final)）到 job 结束之间
            // 没有挂起点（retireTurn 只是 CAS / close，emit 走无限缓冲不挂起），
            // job 不可能在此窗口被取消。
            // 回合级异常处理只此一层：loop 纯逻辑不自包 try-catch，
            // 取消/错误统一在此收口并事件化。
            try {
                loop(turn)
            } catch (e: CancellationException) {
                finishCanceled(turn, e)
            } catch (e: Throwable) {
                finishFailed(turn, e)
            }
        }
        turn.job = job
        // CAS 失败（并发 feed 换了新链尾，或并发 run 占了槽）→ 落到下一轮重读重试，
        // 直到占槽成功或确认已有活跃轮次。
        while (true) {
            val current = turnSlot.get()
            if (current !is AgentTurn.Idle) {
                job.cancel()
                error("Concurrent run not supported: another run is active, rejected: ${turn.query}")
            }
            if (turnSlot.compareAndSet(current, turn)) {
                // CAS 成功后才定值：job 尚未 start，读者只有 start 之后的执行体与完成回调，
                // 经 start / 完成回调建立 happens-before；无需在 CAS 发布前写入。
                pendingFeeds = current.feedTail
                break
            }
        }
        // 终局兜底：执行体从未跑起来（LAZY job 在派发前被取消）、或等链期间被取消时补发
        // Canceled —— 此时没有终局事件，收集方将永久挂起。执行体越过等链屏障后的取消
        // （含失败分支写记忆撞取消）都在 finishCanceled 里显式收口，不会走到这里；
        // 因此本兜底也不调 hook：从未 onRunStarted 的轮次，按配对原则本就不该有终态 hook。
        // 槽位仍是本回合 ⟺ 还没人还过槽 ⟺ 终局事件尚未发出：补发终局 + 还槽；
        // 正常路径槽已还，判别名不成立即跳过，不会双发终局。
        // ⟹ 终局路径必须"先 retireTurn、再发终局事件"：反过来（先还槽、事件还没发
        // 就失败），判据不成立 → 兜底跳过 → 一个终局事件都没有，收集方永久挂起。
        // 走到这里的完成态必为取消（终局路径里被原样传播的只有取消异常），
        // 故 cause 必为取消异常 —— 用 as 而非 is 分支，不变量被破坏时立即 CCE fail-fast。
        job.invokeOnCompletion { cause ->
            if (turnSlot.get() !== turn) return@invokeOnCompletion
            // 先还槽、后发终局事件（与三条终局路径同一顺序）；仍在途的链尾一并归还
            retireTurn(turn, pendingFeeds?.takeIf { !it.isCompleted })
            turn.events.tryEmit(AgentEvent.Canceled(cause as CancellationException))
        }
        job.start()
        return turn.events.transformWhile { event -> emit(event); !event.isTerminal }
    }

    /**
     * 取消收口 —— 修复孤儿记忆 → onRunCanceled → 退场 → Canceled 事件。
     *
     * 两条来源共用: 执行体抛取消(正常取消路径)、失败分支写错误记忆时撞上取消
     * (失败记录没落进记忆, 这一轮什么也没留下)。后者不走终局兜底 —— 兜底是同步
     * 回调, 无法调用 suspend 的 [AgentHook.onRunCanceled]。
     *
     * 全程 [NonCancellable]: 取消态下挂起调用会立即抛取消, 收口必须落地。
     */
    private suspend fun finishCanceled(turn: AgentTurn.Active, cause: CancellationException) {
        withContext(NonCancellable) {
            // 修复失败只记日志：终局事件优先，不能因修复异常丢掉它。
            runCatching { RepairedMemory.repairOrphans(memory, RepairedMemory.CANCELLED) }
                .getOrElse { log.warn("repair orphans on cancel failed", it) }
            // 与失败路径同序：先让 hook 收口，再退场、发终局事件。
            // 已是取消路径，hook 自身抛出的取消（如清理超时）不构成新信息，静默吞掉。
            runCatching { hook.safeInvoke { onRunCanceled(turn.iterationContext, cause) } }
            // 先还槽、后发终局事件：终局事件发出即代表回合已结束、槽位已还，
            // 收集方收到 Canceled 即可立即开下一轮。
            retireTurn(turn)
            turn.events.emit(AgentEvent.Canceled(cause))
        }
    }

    /**
     * 失败收口 —— 错误写入记忆 → onRunFailed → 退场 → Failed 事件。
     *
     * 与 [finishCanceled] 对称。写入错误记忆时撞上取消, 改由 [finishCanceled] 收尾
     * (失败记录没落进记忆, 这一轮什么也没留下)。工具执行错误已被 registry 转成
     * isError 结果, 不会走到这里。
     */
    private suspend fun finishFailed(turn: AgentTurn.Active, cause: Throwable) {
        // 错误伪装成 Assistant 消息写入记忆：错误发生在助手侧执行链路，模型第二轮
        // 看到的是「我上一轮输出了错误」，可据此重试/澄清；UI 按 "error" label 渲染错误气泡。
        // 写入失败只记日志：终局事件优先，不能因写记忆失败丢掉它。
        try {
            ChatMessage.Assistant(cause.message ?: cause.toString()).addToMemory(memory, "error")
        } catch (t: CancellationException) {
            // 取消优先于失败：写记忆时撞上取消 → 失败记录没落进记忆，
            // 这一轮什么也没留下 → 以 Canceled 收尾。显式收口而非外抛依赖
            // 终局兜底：兜底是同步回调，无法调用 suspend 的 onRunCanceled。
            finishCanceled(turn, t)
            return
        } catch (t: Throwable) {
            log.warn("write error message to memory failed", t)
        }
        // 失败记录已落进记忆 → 这一轮留下了失败的事实 → 终局必须是 Failed：
        // hook 处的取消（hook 体内的挂起点被取消投递）不覆盖已成立的失败。
        // hook 必须在 retireTurn 之前调 —— 若挪到 retireTurn 之后，
        // 终局兜底的判据（槽位仍是本轮）不成立，终局事件一个都不发。
        try {
            hook.safeInvoke { onRunFailed(turn.iterationContext, cause) }
        } catch (t: CancellationException) {
            // 终局事件优先：吞掉这次取消，Failed 仍要送达
            // （emit 走无界缓冲，不挂起、不看取消态）。
            log.warn("onRunFailed hook cancelled", t)
        }
        retireTurn(turn)
        turn.events.emit(AgentEvent.Failed(cause))
    }

    /**
     * 轮次退场 —— 还槽（认人）+ 关信箱。
     *
     * **幂等**，调用多处：
     * - [finalize] 在闸内调它（**发终局事件之前**）—— 投递被挡在闸外，
     *   故 `steer() == false` 蕴含"信箱已关、槽位已空"；
     * - [finishCanceled] / [finishFailed] 在发终局事件之前调它；
     * - 执行体从未启动的兜底路径（见 [runTurn] 的终局兜底分支）调它。
     * 两件事各自幂等（认人 CAS、信箱 close），二次调用无害。
     *
     * **退场先于终局事件**：终局事件发出即代表回合已结束、槽位已还 ——
     * 收集方收到终局事件即可立即开下一轮（run() 必定起得来）。
     *
     * **不必在闸内**：闸护的是"终局裁决"与"投递"互斥，而退场时执行体已结束，
     * 唯一可能并发的只有投递 —— 两步之间被挤进一个投递，代价只是那轮 steer
     * 对已死的轮返回 true（与"cancel 之后 steer 仍可能返回 true"同一语义）。
     *
     * 先还槽、后关信箱：恒有「信箱已关 ⟹ 槽位已空」——
     * steer() 的重试循环靠这条必然推进，也保证「false ⟹ 可安全开新轮」。
     *
     * 关的是信箱而不是 turn.close()：终局时执行体正是在跑的那个自身，打断自己会
     * 把成功轮次变成取消轮次。
     *
     * @param feedTail 归还空闲态时要一并带上的仍在途 feed 链尾（仅「等链期间取消」的
     *   终局兜底会传）：后续 feed / run 必须继续排在它后面，单写者不变量不能因提前退场而破。
     *   正常终局路径不传 —— 进入 loop 前链尾已 join 完成，不存在在途链尾。
     */
    private fun retireTurn(turn: AgentTurn.Active, feedTail: Job? = null) {
        turnSlot.compareAndSet(turn, AgentTurn.Idle(feedTail = feedTail)) // 还槽（认人）：槽位若已是新一轮则空操作
        turn.steering.close()                   // 关信箱（幂等）
    }

    private suspend fun loop(turn: AgentTurn.Active) {
        // 进入本方法前 runTurn 已越过等链屏障（pendingFeeds 已 join）—— 此后本轮独占 memory 写入。
        // 本轮上下文：循环外的第 0 次 —— 第一次迭代之前就得有一个可读的。
        // 记忆压缩钩子挂在轮次开头，紧随其后的 query 归档写入就可能触发压缩
        // （老对话已超 maxMemoryRounds 时是常事），钩子要拿 context；
        // 失败路径同理 —— 迭代之前就失败时 onRunFailed 也要有。
        // 循环内每轮迭代由 loopOnce 刷新成当轮的上下文。
        turn.iterationContext = buildContext(turn.iterations)

        turn.events.emit(AgentEvent.Initial(turn.query))

        // 开始事件先入队、再调 hook（与 ToolCallStart / MemoryCompressing 同一方向）
        hook.safeInvoke { onRunStarted(turn.iterationContext) }

        memory.attachHook(
            MemoryCompressProxyHook(hook) { turn.events.emit(it) },
            turn.iterationContext
        )
        modalityAdapter.archive(ChatMessage.User(turn.query.parts))
            .addToMemory(memory, turn.query.label)

        while (turn.iterations < maxIterations) {
            turn.iterations++
            loopOnce(turn)?.let { return }
        }

        throw AgentException.MaxIterations(maxIterations)
    }

    private suspend fun loopOnce(turn: AgentTurn.Active): AgentResult? {
        // 检查点①：迭代头注入。Instruct 在此进入 memory，本轮 buildRequest 即生效
        if (!turn.steering.isEmpty()) consumeSteering(turn, null)

        val context = buildContext(turn.iterations).also {
            // 上下文挂到轮次上：一轮迭代一份，迭代内的钩子点共用同一个对象 ——
            // AgentContext.metadata 是可变 map，拆开就传不了数据了。
            turn.iterationContext = it
        }

        var request = buildRequest(turn.iterations)
        hook.safeInvoke { beforeLlmCall(context, request) }?.also { request = it }
        val response = llmCall(request, turn)
        hook.safeInvoke { afterLlmResponse(context, response) }

        response.message.addToMemory(memory)

        if (response.message.toolCalls.isEmpty()) {
            // 正常终结契约：非短路路径的 Final 必须携带非空正文。LLM 既无工具调用又无正文
            // 属于异常输出，直接 fail-fast；content 为 null 的 Final 事件在整个库中仅由
            // 下方可终结短路路径构造，外部消费者见到 null 即可断定来自可终结工具终结。
            // 这是内部不变式而非调用方参数问题，故用 check 抛 IllegalStateException。
            check(response.message.content.isNullOrBlank().not()) {
                "Final event must carry non-blank content: LLM returned a response with neither tool calls nor content."
            }
            return finalize(turn, response)
        }

        callTools(turn, response)

        // 可终结短路：裁决权完全在工具——本轮全部工具均为可终结工具，且各工具
        // finalizable(arguments, result) 基于自己本轮的执行结果与原始入参裁定可终结
        // （如失败拒绝终结、或按入参决定是否产卡），则直接进入终局协议，不再触发下一轮推理。
        // ReActAgent 不判断结果，只原样回传。
        // 各工具的执行结果反查自本次迭代记录（callTools 已追加）；入参取自本轮 tool call，
        // 与执行时 dispatch 的入参一致。
        val iterationCalls = turn.iterationRecords.last().calls
        val allToolFinalizable = response.message.toolCalls.all { call ->
            val tool = toolRegistry.getOrNull(call.name)
            val result = iterationCalls.lastOrNull { it.callId == call.id }?.result
            tool is FinalizableTool && result != null && tool.finalizable(call.arguments, result)
        }
        if (allToolFinalizable) {
            val emptyResponse = ChatResponse(ChatMessage.Assistant(), null, FinishReason.Stop)
            emptyResponse.message.addToMemory(memory)
            return finalize(turn, emptyResponse)
        }

        return null
    }

    private suspend fun callTools(turn: AgentTurn.Active, response: ChatResponse) {
        val content = response.message.content?.takeIf { it != "" }
        turn.events.emit(
            AgentEvent.ToolCallExplanation(
                text = content,
                toolCalls = response.message.toolCalls,
            )
        )

        val records = mutableListOf<AgentResult.ToolCallRecord>()
        for (call in response.message.toolCalls) {
            turn.events.emit(AgentEvent.ToolCallStart(call))
            val synthetic = hook.safeInvoke { beforeToolCall(turn.iterationContext, call) }
            val startMs = System.currentTimeMillis()
            val raw = synthetic?.copy(isError = true) ?: toolRegistry.dispatch(
                call.name,
                call.arguments,
                ToolExecutionContext(call.id, turn.iterationContext)
            )
            val durMs = System.currentTimeMillis() - startMs
            val final = hook.safeInvoke {
                afterToolCall(turn.iterationContext, call, raw, synthetic != null, durMs)
            } ?: raw

            records += AgentResult.ToolCallRecord(
                callId = call.id,
                toolName = call.name,
                arguments = call.arguments,
                result = final,
                timestamp = java.time.Instant.now(),
            )

            modalityAdapter.archive(
                ChatMessage.ToolResult(
                    toolCallId = call.id,
                    toolName = call.name,
                    parts = final.parts,
                    isError = final.isError,
                )
            ).addToMemory(memory, metadata = final.metadata)

            turn.events.emit(AgentEvent.ToolCallEnd(call, final))
        }
        turn.iterationRecords += AgentResult.IterationRecord(content, records)
    }

    /**
     * 终局协议：steer 检查点 → onRunCompleted → 退场 → Final。
     * 正常收敛与可终结短路共用，保证协议一致性。
     * 若在途指令 (steer) 非空，放弃终局返回 null，强制再跑一轮让 LLM 带着指令重新作答。
     */
    private suspend fun finalize(turn: AgentTurn.Active, response: ChatResponse): AgentResult? {
        val result = AgentResult(
            message = response.message,
            iterations = turn.iterations,
            iterationRecords = turn.iterationRecords.toList(),
            usage = response.usage,
        )
        // 终局：Final 抢占 + 终局。与 steer() 闸门下互斥。
        turn.lock.lock()
        if (!turn.steering.isEmpty()) {
            turn.lock.unlock()
            // 指令已注入 memory，抢占 Final，强制再跑一轮让 LLM 带着新指令重新作答
            consumeSteering(turn, if (response.message.content == null) null else result)
            return null
        }
        try {
            hook.safeInvoke { onRunCompleted(turn.iterationContext, result) }
            // 终局：还槽 + 关门（闸内）。
            // 顺序：**先还槽、后发终局事件** —— 终局事件一旦发出就代表回合已结束、
            // 槽位已还，收集方收到它即可立即开下一轮（run() 必定起得来）。
            // 闸护的仍是"投递"与"终局裁决"互斥：信箱在终局事件之前就关了，
            // 投递既进不了已死的轮，也不会出现"指令被接受却没被消费"。
            retireTurn(turn)   // 还槽 + 关信箱
        } finally {
            // 闸门必须归还：finally 覆盖 hook —— hook 抛 CancellationException 时
            // safeInvoke 原样抛出，闸若不还，后续 steer() 会永久阻塞在这把闸上。
            turn.lock.unlock()
        }
        // 终局事件在闸外发出：闸不跨 emit 持有，收集方的回调因此在无闸状态下运行。
        turn.events.emit(AgentEvent.Final(result))
        return result
    }

    /**
     * 消费在途指令 —— 排空信箱,逐条写入记忆,一次发出单个 [AgentEvent.Steering]。
     *
     * 写入即"纳入推理"：指令进了本轮对话，随下一次模型请求生效。[preemptedResult] 携带
     * 本轮被抢占的产出（正常收敛路径非空，检查点①与短路路径为 null），随指令一并发出让
     * 前端不丢这段已入记忆但未发 [AgentEvent.Final] 的文本。
     */
    private suspend fun consumeSteering(turn: AgentTurn.Active, preemptedResult: AgentResult?) {
        val queries = turn.steering.drain().takeIf { it.isNotEmpty() } ?: return
        queries.forEach { query ->
            modalityAdapter.archive(ChatMessage.User(query.parts))
                .addToMemory(memory, label = query.label)
        }
        turn.events.emit(AgentEvent.Steering(queries, preemptedResult))
    }

    /**
     * 本轮 LLM 调用的统一入口 —— 只做上下文溢出兜底；瞬时故障的重试由
     * [io.github.yeyi.agent.llm.RetryableLlmProvider]（装配在 provider 外层的装饰器）承担，
     * 重试过程对 hook 透明：成功路径上一轮迭代仅对应一对 [AgentHook.beforeLlmCall] /
     * [AgentHook.afterLlmResponse]；重试耗尽或取消时 before 不会跟随 after，
     * 由 onRunFailed / onRunCanceled 收口，与 [AgentHook] 契约第 5 条一致。
     *
     * 两条规则按序：
     * 1. **取消不重试** —— [CancellationException] 原样上抛，由 `finishCanceled` 收口；
     * 2. **上下文溢出裁剪重试** —— 裁剪后按新历史重建请求再试；`crop` 本次什么也没裁掉
     *    （返回空）时即终止，不会空转。
     *
     * 其余异常原样上抛（瞬时性判断已由 [io.github.yeyi.agent.llm.RetryableLlmProvider] 完成）。
     *
     * 重试守卫：仅当本次调用尚未向收集方吐出过 [AgentEvent.TextDelta]
     * （`AgentTurn.Active.textDeltaEmitted` 为 false）才重发 —— 流式一旦吐过文本，重发会让收集方
     * 看到重复内容。批式调用不经 delta 回调，恒为 false，不受此限。溢出实际发生在请求期、
     * 恒先于任何 delta，此处守卫仅作防御。
     */
    private suspend fun llmCall(
        request: ChatRequest,
        turn: AgentTurn.Active,
    ): ChatResponse {
        turn.textDeltaEmitted = false // 每次调用独立：标记只反映本次调用
        return try {
            turn.llmCall(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // 已外泄文本：任何重试都会让收集方看到重复内容
            if (turn.textDeltaEmitted || e.isContextOverflow().not()) throw e
            log.warn("memory overflow, performing crop", e)
            // 每轮裁剪都上报：各轮丢的内容不同（先工具消息、后整轮），静默后续轮次会让 hook 以为只裁了一次
            if (memory.crop(withHook = true).isEmpty()) throw e // 无进展：再试也是同样的请求
            return llmCall(buildRequest(turn.iterations), turn)
        }
    }

    private suspend fun buildRequest(iteration: Int): ChatRequest {
        val messages = modalityAdapter.resolve(memory.history()).map { it.toChatMessage() }
        return ChatRequest(
            messages = buildList {
                add(ChatMessage.System(persona.render()))
                addAll(messages)
                convergenceWarning(iteration)?.let { add(it) }
            },
            tools = toolRegistry.all().map(Tool::toDefinition)
        )
    }

    /**
     * 临近迭代上限时的收敛提醒 —— 模型对 [maxIterations] 无感知，不提醒会一路调工具
     * 直到被硬截断。这里在最后 3 轮按剩余次数注入，最后一轮要求直接给结论；作为运行态
     * 提示注入请求末尾、不写入记忆，避免污染对话历史。
     */
    private fun convergenceWarning(iteration: Int): ChatMessage.User? {
        val remaining = maxIterations - iteration
        if (remaining !in 0..2) return null
        val text = when (remaining) {
            0 -> "这是最后一次迭代机会，请立即停止调用工具，直接基于已有信息给出最终结论。"
            1 -> "剩余 1 次迭代机会，请尽快收敛并给出结论。"
            else -> "剩余 2 次迭代机会，请开始收敛，减少不必要的工具调用。"
        }
        return ChatMessage.User(listOf(ContentPart.Text("<warning>$text</warning>")))
    }

    private fun buildContext(currentIteration: Int) = AgentContext(
        agentId = id,
        persona = persona,
        maxIterations = maxIterations,
        currentIteration = currentIteration,
        memory = ReadOnlyMemory(memory),
        maxMemoryRounds = maxMemoryRounds,
        llmProvider = llmProvider,
        tools = toolRegistry.all(),
        hook = hook,
    )

    private class MemoryCompressProxyHook(
        private val hook: AgentHook,
        private val emit: suspend (AgentEvent) -> Unit
    ) : AgentHook by hook {

        override suspend fun beforeMemoryCompress(context: AgentContext) {
            // 事件对包裹 hook 对：开始事件先于 before hook，与 ToolCallStart 一致
            emit(AgentEvent.MemoryCompressing)
            hook.safeInvoke { beforeMemoryCompress(context) }
        }

        override suspend fun afterMemoryCompress(
            context: AgentContext,
            summary: Summary?,
            compressed: List<MemoryEntry>,
        ) {
            hook.safeInvoke { afterMemoryCompress(context, summary, compressed) }
            emit(AgentEvent.MemoryCompressed(summary, compressed))
        }
    }

    private class StreamingRunner(private val llmProvider: LlmProvider) {
        suspend fun run(request: ChatRequest, onDelta: suspend (String) -> Unit): ChatResponse {
            val accumulatedText = StringBuilder()
            val callOrder: LinkedHashSet<String> = linkedSetOf()
            val callNames: MutableMap<String, String> = mutableMapOf()
            val argumentsBuffers: MutableMap<String, StringBuilder> = mutableMapOf()
            var finishReason: FinishReason? = null
            var usage: Usage? = null

            llmProvider.chatStream(request).collect { event ->
                when (event) {
                    is ChatResponseEvent.ContentDelta -> {
                        accumulatedText.append(event.text)
                        onDelta(event.text)
                    }

                    is ChatResponseEvent.ToolCallDelta -> {
                        if (callNames[event.id] == null) {
                            callOrder.add(event.id)
                            // 首个 delta 必须携带 name 标记开始(契约);缺失属 provider 违约,显式失败而非静默空串
                            callNames[event.id] = requireNotNull(event.name) {
                                "First ToolCallDelta for call '${event.id}' must carry a non-null name to mark the start"
                            }
                        }
                        argumentsBuffers.getOrPut(event.id) { StringBuilder() }
                            .append(event.argumentsDelta)
                    }

                    is ChatResponseEvent.Done -> {
                        finishReason = event.finishReason
                        usage = event.usage
                    }

                    is ChatResponseEvent.Error -> throw event.cause
                }
            }

            val toolCalls: List<ToolCall> = callOrder.map { id ->
                val arguments = argumentsBuffers[id]?.toString()
                    ?.let { Json.parseToJsonElement(it) }
                    ?: JsonNull
                ToolCall(id = id, name = callNames[id]!!, arguments = arguments)
            }
            return ChatResponse(
                message = ChatMessage.Assistant(
                    content = accumulatedText.toString(),
                    toolCalls = toolCalls,
                ),
                usage = usage,
                finishReason = finishReason!!,
            )
        }
    }
}
