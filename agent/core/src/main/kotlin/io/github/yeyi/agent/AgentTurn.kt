package io.github.yeyi.agent

import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicReference

/**
 * 轮次槽位 —— 持有 [AgentTurn]（[AgentTurn.Idle] 或 [AgentTurn.Active]）的唯一引用，
 * 封装两态间的全部转换、取槽读取与链尾 join；ReActAgent 只通过本类访问槽位，
 * 不再直接触碰 AtomicReference 或自行 join 任务 job。槽位本身不发事件：执行体未开始即
 * 被取消时的终局事件由 [tryOccupy] 的 [onAborted] 回调交还调用方补发。
 *
 * ## 转换
 * - 空闲 → 空闲（[appendTail]）：创建任务 job 并挂为 [AgentTurn.Idle.tail] 新链尾，
 *   任务体内先 join 旧链尾再执行工作 —— 多个任务按受理顺序 FIFO 串行；
 * - 空闲 → 活跃（[tryOccupy]）：把 [AgentTurn.Idle] 换成 [AgentTurn.Active] 并启动本轮执行体，
 *   执行体先 join 占槽时捕获的链尾再执行轮次逻辑；槽位已是活跃 → 返回 false（并发 run 被拒）；
 * - 活跃 → 空闲（[retire]）：把 [AgentTurn.Active] 换回 Idle，同时关信箱。
 *
 * 所有转换都在同一个 AtomicReference 上 CAS：空闲态任务挂接与 run 占槽抢同一引用，
 * 消除「判空通过、异步写入却落进在途回合」的 TOCTOU 窗口；CAS 失败时各自重读重试，
 * 不引入任何锁。
 */
internal class AgentTurnSlot(private val scope: CoroutineScope) {
    private val state = AtomicReference<AgentTurn>(AgentTurn.Idle())

    /** 当前活跃轮次；空闲态返回 null。用于 steer / cancel 的取槽。 */
    fun active(): AgentTurn.Active? = state.get() as? AgentTurn.Active

    /**
     * 空闲 → 空闲：在空闲态追加一个任务挂到链尾，返回该任务 job；活跃态拒绝返回 null
     * （是否已关闭由调用方判）。
     *
     * 新任务体内先 join 旧链尾（[AgentTurn.Idle.tail]）再执行 [action] —— 多个任务按受理
     * 顺序 FIFO 串行。job 以 LAZY 创建：CAS 发布为新的链尾成功才 start；CAS 失败（并发
     * 任务推进了槽位，或 run 抢走槽）则 cancel 本次未启动的 job 后重读重试，绝不落笔。
     */
    fun appendTail(action: suspend () -> Unit): Job? {
        while (true) {
            val idle = state.get() as? AgentTurn.Idle ?: return null
            val job = scope.launch(start = CoroutineStart.LAZY) {
                idle.tail?.join()
                action()
            }
            if (state.compareAndSet(idle, AgentTurn.Idle(tail = job))) {
                job.start()
                return job
            }
            job.cancel()
        }
    }

    /**
     * 空闲 → 活跃：尝试占槽并启动本轮执行体；返回 true 表示占槽成功，false 表示槽位已有
     * 活跃轮次（并发 run 被拒；未启动的 job 已取消丢弃）。
     *
     * 执行体 job 在占槽的同一 CAS 循环里创建：体内先 join 占槽时捕获的链尾
     * （[AgentTurn.Idle.tail]）—— 等链屏障刻意在 [action] 之外，[action] 内的异常处理覆盖不到它；
     * 等链期间被取消时取消异常直接出 job 体，由终局兜底收口。CAS 失败若因为并发任务换过
     * Idle（换了新链尾）则重读重试、捕获最新链尾。
     *
     * job 先登记到 [AgentTurn.Active.job] 再 CAS 占槽：否则并发 cancel 读到活跃轮次却
     * 解引用到 null job，成了静默 no-op，该轮逃过取消。CAS 成功即建立 happens-before：写 job
     * 先于写槽位（AtomicReference），经槽位观察到轮次的读者必能看到 job —— 无需 @Volatile。
     *
     * 终局兜底：执行体从未跑起来（LAZY job 在派发前被取消）、或等链期间被取消时，[action]
     * 尚未开始执行且没有终局事件，收集方将永久挂起。兜底先把仍在途的链尾一并归还
     * [AgentTurn.Idle]（后续任务 / 轮次继续排在它后面，单写者不变量不因提前退场而破），
     * 再回调 [onAborted] 由调用方补发终局事件。越过屏障后的取消（含失败分支写记忆撞取消）
     * 都在 finishCanceled 里显式收口并已退场，不会走到兜底；兜底也不调 hook：从未
     * onRunStarted 的轮次，按配对原则本就不该有终态 hook。
     *
     * 槽位仍是本轮 ⟺ 还没人还过槽 ⟺ 终局事件尚未发出：兜底还槽 + 回调补发终局事件；
     * 正常路径槽已还，判别名不成立即跳过，不会双发终局。⟹ 终局路径必须"先退场、再发终局事件"：
     * 反过来（先还槽、事件还没发就失败），判据不成立 → 兜底跳过 → 一个终局事件都没有，
     * 收集方永久挂起。走到兜底的完成态必为取消（终局路径里被原样传播的只有取消异常），
     * 故 cause 用 as 取 [CancellationException] 而非分支判断 —— 不变量被破坏时立即 CCE fail-fast。
     *
     * @param onAborted 执行体尚未开始执行 [action] 就被取消时的回调，参数为取消异常：
     *   调用时槽位已还、仍在途链尾已归还 [AgentTurn.Idle]，调用方负责补发终局事件
     *   （[AgentEvent.Canceled]）—— 槽位本身不触碰事件总线。
     */
    fun tryOccupy(
        turn: AgentTurn.Active,
        onAborted: (CancellationException) -> Unit,
        action: suspend () -> Unit,
    ): Boolean {
        while (true) {
            val idle = state.get() as? AgentTurn.Idle ?: return false
            val job = scope.launch(start = CoroutineStart.LAZY) {
                idle.tail?.join()
                action()
            }
            turn.job = job
            if (state.compareAndSet(idle, turn)) {
                job.invokeOnCompletion { cause ->
                    if (state.get() !== turn) return@invokeOnCompletion
                    // 先还槽、后补发终局事件（与三条终局路径同一顺序）；仍在途的链尾一并归还
                    retire(turn, idle.tail?.takeIf { !it.isCompleted })
                    onAborted(cause as CancellationException)
                }
                job.start()
                return true
            }
            job.cancel()
        }
    }

    /**
     * 活跃 → 空闲：轮次退场 —— 还槽（认人 CAS：Active → Idle）+ 关信箱（幂等）。
     *
     * **幂等**，调用多处：ReActAgent.finalize 在闸内调它（发终局事件之前）；
     * finishCanceled / finishFailed 在发终局事件之前调它；终局兜底也调它。两件事各自
     * 幂等（认人 CAS、信箱 close），二次调用无害。
     *
     * **退场先于终局事件**：终局事件发出即代表回合已结束、槽位已还 —— 收集方收到终局事件
     * 即可立即开下一轮（run() 必定起得来）。
     *
     * **不必在闸内**：闸护的是"终局裁决"与"投递"互斥，而退场时执行体已结束，唯一可能
     * 并发的只有投递 —— 两步之间被挤进一个投递，代价只是那轮 steer 对已死的轮返回 true。
     *
     * 先还槽、后关信箱：恒有「信箱已关 ⟹ 槽位已空」—— steer() 的重试循环靠这条必然推进，
     * 也保证「false ⟹ 可安全开新轮」。
     *
     * 关的是信箱而不是整个轮次：终局时执行体正是在跑的那个自身，打断自己会把成功轮次
     * 变成取消轮次。
     *
     * @param tail 归还空闲态时要一并带上的仍在途链尾（仅 [tryOccupy] 的终局兜底会传）：
     *   后续任务 / 轮次必须继续排在它后面，单写者不变量不能因提前退场而破。
     *   正常终局路径不传 —— 进入 loop 前链尾已 join 完成，不存在在途链尾。
     */
    fun retire(turn: AgentTurn.Active, tail: Job? = null) {
        state.compareAndSet(turn, AgentTurn.Idle(tail = tail)) // 还槽（认人）：槽位若已是新一轮则空操作
        turn.steering.close()                                 // 关信箱（幂等）
    }
}

/**
 * 轮次槽位的内容 —— 密封为两种状态：
 * - [Idle]：空闲态（无活跃回合），可携带在途任务链尾（feed 写入等）；
 * - [Active]：活跃态 —— 一轮 run 的全部状态与身份。
 *
 * 槽位本身由 [AgentTurnSlot] 封装持有（单个 AtomicReference），空闲态追加任务与 run 占槽
 * 在同一引用上做 CAS：要么把 [Idle] 换成带新链尾的 [Idle]，要么换成 [Active] —— 不存在
 * 「判空通过、异步写入却落进在途回合」的 TOCTOU 窗口。
 */
internal sealed interface AgentTurn {
    /**
     * 空闲态 —— 无活跃回合。
     *
     * @property tail 最后一条已受理的在途任务 job（如 feed 写入）。链式 join 的传递性保证：
     *   join 它即等得此前全部任务落盘。新任务挂接前先 join 旧链尾；run 占槽后执行体首次
     *   触碰 memory 前 join 槽内捕获的链尾 —— memory 的单写者不变量在空闲期也成立。
     */
    class Idle(val tail: Job? = null) : AgentTurn

    /**
     * 活跃态 —— 一轮 run —— 轮次身份，也是本轮状态的唯一所有者。
     *
     * 持有终局闸：闸保护的是"本轮的终局裁决"（判空 → 还槽 + 关信箱），
     * 终局路径调的就是 `turn.lock()` —— 语义准确；投递侧也取它
     * （见 [io.github.yeyi.agent.ReActAgent.steer]），两边取同一把闸，
     * "投递"与"终局裁决"才互斥。
     *
     * 两个成员直接公开：调用方用它们的机械能力（投递 / 排空 / 判空 / 关闭、登记 / 打断），
     * 不在 AgentTurn 上再铺一层转发方法 —— 转发只是把调用点搬家，没有多出语义。
     *
     * 本轮的执行态也归它：初始查询、调模型的方式、迭代计数、工具调用记录 ——
     * 与轮次同生共死的东西不散成并列参数。
     */
    class Active(
        /** 本轮的初始查询 —— 必需且不可变。 */
        val query: AgentQuery,

        /**
         * 本轮调模型的方式 —— 只收请求。
         *
         * 策略不必拿到本轮：需要往出口发事件的分支（流式 delta）由调用方
         * 在闭包里自引用本轮完成。
         */
        val llmCall: suspend (ChatRequest) -> ChatResponse,
    ) : AgentTurn {
        /**
         * 本轮事件总线 —— 全历史回放广播（replay = Int.MAX_VALUE，惰性倍增，无预分配）。
         *
         * emit 永不挂起（无限缓冲）：执行体速度与订阅者彻底解耦，也断了终局闸
         * 横跨挂起点的死锁窗口。任何时刻订阅都从 [AgentEvent.Initial] 开始收到完整序列。
         */
        val events = MutableSharedFlow<AgentEvent>(replay = Int.MAX_VALUE, extraBufferCapacity = 0)

        val lock = TurnLock()

        /** 本轮在途信箱 —— 纯缓冲，不取闸。 */
        val steering = SteerInbox()

        /** 本轮执行体 job —— cancel() 的打断目标与收尾句柄，runTurn 启动执行体时登记。 */
        var job: Job? = null

        /** 本轮迭代计数 —— 自产累积量，非输入，故不进构造器。 */
        var iterations: Int = 0

        /** 本轮按迭代分批的工具调用记录 —— 同上。 */
        val iterationRecords: MutableList<AgentResult.IterationRecord> = mutableListOf()

        /**
         * 本轮当前迭代的上下文 —— 一轮迭代一份，迭代内所有钩子点共用同一个对象。
         *
         * 由 agent 在每轮迭代开始时刷新（`buildContext(turn.iterations)`）。
         */
        lateinit var iterationContext: AgentContext

        /**
         * 本次 LLM 调用是否已向收集方发出过 [AgentEvent.TextDelta] —— 流式调用的「已外泄」标记。
         *
         * 由 `runStream` 的 delta 回调置位、在每次 LLM 调用入口清零，故只反映**本次调用**。
         * 重试前据此判断重发会不会让收集方看到重复文本（见 `ReActAgent.llmCall`）；
         * 批式调用不经 delta 回调，恒为 false。
         */
        var textDeltaEmitted: Boolean = false
    }
}

/**
 * 转向消息收纳 —— 本轮的信箱，纯缓冲。
 *
 * 不持闸、不取闸：闸是 agent 层的裁决机制（"投递"与"终局裁决"互斥），
 * 由取闸的两侧各自负责 —— 投递侧见 [io.github.yeyi.agent.ReActAgent.steer]，
 * 终局侧见 `finalize`。信箱只提供 Channel 上的原子操作：投递、排空、判空、关闭。
 */
internal class SteerInbox {
    private val inbox = Channel<AgentQuery>(Channel.UNLIMITED)

    /**
     * 投递在途指令。
     *
     * **调用方必须持有本轮闸** —— 闸护的是"投递"与"终局裁决"互斥：
     * 投递若与判空/还槽/关信箱交错，指令会既被接受又没被消费。
     */
    fun add(query: AgentQuery): Boolean = inbox.trySend(query).isSuccess

    /**
     * 排空在途指令。不取闸。
     *
     * 排空只由 agent 的执行体调用（串行），与投递并发也无妨 ——
     * 挤在排空之后的那条由下一个检查点（迭代头）消费，不会丢。
     */
    fun drain(): List<AgentQuery> {
        val queries = mutableListOf<AgentQuery>()
        while (true) {
            val query = inbox.tryReceive().getOrNull() ?: return queries
            queries.add(query)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun isEmpty(): Boolean = inbox.isEmpty

    fun close() = inbox.close()
}

internal class TurnLock {
    /**
     * 终局闸门 —— 互斥"抢占 Final"与"投递 steering"两个动作.
     *
     * 用 [Semaphore] 而非 [java.util.concurrent.locks.ReentrantLock]: 终局窗口内的 [AgentHook]
     * 回调是挂起点，协程恢复后可能换线程; ReentrantLock 是线程亲和的, 换线程 unlock 会抛
     * IllegalMonitorStateException —— 表现为 agent 在已发出 Final 之后又报 Failed。
     * Semaphore 的 permit 与线程无关, release 可由任意线程执行。
     *
     * 闸不跨终局事件: 终局事件在闸外发出（见 `finalize`），收集方的回调
     * 因此在无闸状态下运行。
     *
     * 代价: 不可重入 —— AgentHook 回调内同步调用 steer() 会死锁
     * (本就是硬约束, 见 [Agent.Steerable.steer] 的 KDoc)。
     */
    private val gate = Semaphore(1)
    fun lock() = gate.acquireUninterruptibly()
    fun unlock() = gate.release()
}
