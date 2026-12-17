package io.github.yeyi.agent.team

import io.github.yeyi.agent.AgentContext
import io.github.yeyi.agent.AgentHook
import io.github.yeyi.agent.AgentPersona
import io.github.yeyi.agent.AgentQuery
import io.github.yeyi.agent.AgentResult
import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.FinishReason
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.memory.MemoryEntry
import io.github.yeyi.agent.memory.Summary
import io.github.yeyi.agent.memory.shared.SharedMemoryConfig
import io.github.yeyi.agent.skill.Skill
import io.github.yeyi.agent.skill.SkillRegistry
import io.github.yeyi.agent.subagent.Subagent
import io.github.yeyi.agent.subagent.SubagentRegistry
import io.github.yeyi.agent.tool.Tool
import io.github.yeyi.agent.tool.ToolExecutionContext
import io.github.yeyi.agent.tool.ToolExecutionResult
import io.github.yeyi.agent.tool.ToolParameters
import io.github.yeyi.agent.tool.ToolRegistry
import io.github.yeyi.agent.tool.lazy_loading.LazyTool
import io.github.yeyi.agent.tool.lazy_loading.LazyToolRegistry
import io.github.yeyi.agent.toolset.Toolset
import io.github.yeyi.agent.toolset.ToolsetRegistry
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Test
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TEST_BOSS_ID = "test-boss"

private val FINAL_RESPONSE = ChatResponse(
    message = ChatMessage.Assistant(content = "done", toolCalls = emptyList()),
    usage = null,
    finishReason = FinishReason.Stop,
)

private fun fakeTool(name: String) = object : Tool {
    override val name: String = name
    override val description: String = "fake $name"
    override val parametersSchema: ToolParameters = ToolParameters.Empty
    override suspend fun execute(arguments: JsonElement, context: ToolExecutionContext): ToolExecutionResult =
        ToolExecutionResult.success("ok")
}

private fun fakeSkill(name: String, standalone: Boolean, loadResult: String) = object : Skill {
    override val name: String = name
    override val description: String = "fake skill $name"
    override val standalone: Boolean = standalone
    override suspend fun load(): String = loadResult
}

private fun fakeSubagent(name: String, subagentTools: List<Tool>?) = object : Subagent {
    override val name: String = name
    override val description: String = "fake subagent $name"
    override val tools: List<Tool>? = subagentTools
    override val maxIterations: Int? = null
    override val memory: io.github.yeyi.agent.memory.Memory? = null
    override suspend fun load(): String = "subagent instruction for $name"
}

private class RecordingWorkerHook : AgentHook {
    var llmCalls: Int = 0
    val agentIds: MutableSet<String> = mutableSetOf()
    val toolNames: MutableSet<String> = mutableSetOf()
    val afterToolNames: MutableList<String> = mutableListOf()

    override suspend fun beforeMemoryCompress(context: AgentContext) = Unit
    override suspend fun afterMemoryCompress(
        context: AgentContext,
        summary: Summary?,
        compressed: List<MemoryEntry>,
    ) = Unit
    override suspend fun beforeLlmCall(context: AgentContext, request: ChatRequest): ChatRequest {
        llmCalls++
        agentIds += context.agentId
        return request
    }

    override suspend fun afterLlmResponse(context: AgentContext, response: ChatResponse) = Unit
    override suspend fun beforeToolCall(context: AgentContext, call: ToolCall): ToolExecutionResult? {
        toolNames += call.name
        return null
    }

    override suspend fun afterToolCall(
        context: AgentContext,
        call: ToolCall,
        result: ToolExecutionResult,
        synthetic: Boolean,
        durationMs: Long,
    ): ToolExecutionResult {
        afterToolNames += call.name
        return result
    }

    override suspend fun onRunStarted(context: AgentContext) = Unit
    override suspend fun onRunCompleted(context: AgentContext, result: AgentResult) = Unit
    override suspend fun onRunFailed(context: AgentContext, cause: Throwable) = Unit
    override suspend fun onRunCanceled(context: AgentContext, cause: kotlinx.coroutines.CancellationException) = Unit
}

/**
 * 验证 BeastAssembler assembleHorse 时，根据不同 Selection 类型正确组装 Horse。
 *
 * tools 的含义:
 * - tools != null && not empty: 预处理了工具列表，Horse 直接用这些工具，registry 传 null
 * - tools == empty: standalone skill，Horse 用完整 registry
 * - tools == null: 无法预处理（non-standalone skill 或 subagent），Horse 透传所有 registry
 */
class BeastAssemblerHorseTest {

    private fun makeAssembler(
        toolRegistry: ToolRegistry? = null,
        lazyToolRegistry: LazyToolRegistry? = null,
        toolsetRegistry: ToolsetRegistry? = null,
        skillRegistry: SkillRegistry? = null,
        subagentRegistry: SubagentRegistry? = null,
        sharedMemory: SharedMemoryConfig? = null,
        hook: AgentHook? = null,
        maxIterations: Int = 1,
        llmProvider: FakeLlmProvider = FakeLlmProvider(nonStreamResponses = listOf(FINAL_RESPONSE)),
    ): BeastAssembler = BeastAssembler(
        bossId = TEST_BOSS_ID,
        llmProvider = llmProvider,
        toolRegistry = toolRegistry,
        lazyToolRegistry = lazyToolRegistry,
        toolsetRegistry = toolsetRegistry,
        skillRegistry = skillRegistry,
        subagentRegistry = subagentRegistry,
        hook = hook,
        sharedMemory = sharedMemory,
        maxIterations = maxIterations,
        maxMemoryRounds = 5,
    )

    private fun getHorseRegistries(assembler: BeastAssembler, selection: Selection): Triple<ToolRegistry?, LazyToolRegistry?, ToolsetRegistry?> {
        val horse = runBlocking { assembler.assemble(selection, "task-1") }
        assertTrue(horse is Horse, "expected Horse")
        val h = horse as Horse
        val toolRegField = Horse::class.java.getDeclaredField("toolRegistry")
        toolRegField.isAccessible = true
        val lazyToolRegField = Horse::class.java.getDeclaredField("lazyToolRegistry")
        lazyToolRegField.isAccessible = true
        val toolsetRegField = Horse::class.java.getDeclaredField("toolsetRegistry")
        toolsetRegField.isAccessible = true
        return Triple(
            toolRegField.get(h) as? ToolRegistry,
            lazyToolRegField.get(h) as? LazyToolRegistry,
            toolsetRegField.get(h) as? ToolsetRegistry,
        )
    }

    @Test
    fun toolSelectionHorseGetsSingleToolNoLazyOrToolset() = runBlocking {
        val lazyToolReg = LazyToolRegistry().apply {
            register(LazyTool(fakeTool("echo")))
            register(LazyTool(fakeTool("fetch")))
        }
        val assembler = makeAssembler(lazyToolRegistry = lazyToolReg)
        val (toolReg, lazyReg, toolsetReg) = getHorseRegistries(assembler, Selection.Tool("echo"))
        assertNotNull(toolReg)
        assertEquals(1, toolReg.all().size)
        assertEquals("echo", toolReg.all().first().name)
        assertNull(lazyReg)
        assertNull(toolsetReg)
    }

    @Test
    fun toolSelectionNotFoundReturnsOx() = runBlocking {
        val lazyToolReg = LazyToolRegistry().apply { register(LazyTool(fakeTool("echo"))) }
        val assembler = makeAssembler(lazyToolRegistry = lazyToolReg)
        val beast = assembler.assemble(Selection.Tool("nonexistent"), "task-1")
        assertTrue(beast is Ox, "expected Ox when tool not found")
    }

    @Test
    fun toolsetSelectionHorseGetsAllToolsetTools() = runBlocking {
        val toolsetReg = ToolsetRegistry().apply {
            register(Toolset("weather", "weather tools").apply {
                add(fakeTool("get_weather"))
                add(fakeTool("get_forecast"))
            })
        }
        val assembler = makeAssembler(toolsetRegistry = toolsetReg)
        val (toolReg, lazyReg, toolsetRegResult) = getHorseRegistries(assembler, Selection.Toolset("weather"))
        assertNotNull(toolReg)
        assertEquals(2, toolReg.all().size)
        assertTrue(toolReg.all().any { it.name == "get_weather" })
        assertTrue(toolReg.all().any { it.name == "get_forecast" })
        assertNull(lazyReg)
        assertNull(toolsetRegResult)
    }

    @Test
    fun skillStandaloneHorseGetsNewEmptyToolRegistry() {
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("search", standalone = true, loadResult = "search instructions"))
        }
        val toolReg = ToolRegistry().apply { register(fakeTool("search_tool")) }
        val lazyToolReg = LazyToolRegistry().apply { register(LazyTool(fakeTool("lazy_tool"))) }
        val toolsetReg = ToolsetRegistry().apply {
            register(Toolset("ts1", "ts").apply { add(fakeTool("ts_tool")) })
        }
        val assembler = makeAssembler(
            toolRegistry = toolReg,
            lazyToolRegistry = lazyToolReg,
            toolsetRegistry = toolsetReg,
            skillRegistry = skillReg,
        )
        runBlocking {
            val horse = assembler.assemble(Selection.Skill("search"), "task-1")
            assertTrue(horse is Horse)
            val h = horse as Horse
            val toolRegField = Horse::class.java.getDeclaredField("toolRegistry")
            toolRegField.isAccessible = true
            val lazyToolRegField = Horse::class.java.getDeclaredField("lazyToolRegistry")
            lazyToolRegField.isAccessible = true
            val toolsetRegField = Horse::class.java.getDeclaredField("toolsetRegistry")
            toolsetRegField.isAccessible = true
            // standalone=true, tools=emptyList() → else branch: new empty ToolRegistry, registries=null
            assertNotNull(toolRegField.get(h) as? ToolRegistry)
            assertEquals(0, (toolRegField.get(h) as ToolRegistry).all().size)
            assertNull(lazyToolRegField.get(h))
            assertNull(toolsetRegField.get(h))
        }
    }

    @Test
    fun skillNonStandaloneHorseGetsRegistriesPassed() {
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("analyzer", standalone = false, loadResult = "analyzer instructions"))
        }
        val toolReg = ToolRegistry().apply { register(fakeTool("analyzer_tool")) }
        val lazyToolReg = LazyToolRegistry().apply { register(LazyTool(fakeTool("lazy_tool"))) }
        val toolsetReg = ToolsetRegistry().apply {
            register(Toolset("ts1", "ts").apply { add(fakeTool("ts_tool")) })
        }
        val assembler = makeAssembler(
            toolRegistry = toolReg,
            lazyToolRegistry = lazyToolReg,
            toolsetRegistry = toolsetReg,
            skillRegistry = skillReg,
        )
        runBlocking {
            val horse = assembler.assemble(Selection.Skill("analyzer"), "task-1")
            assertTrue(horse is Horse)
            val h = horse as Horse
            val toolRegField = Horse::class.java.getDeclaredField("toolRegistry")
            toolRegField.isAccessible = true
            val lazyToolRegField = Horse::class.java.getDeclaredField("lazyToolRegistry")
            lazyToolRegField.isAccessible = true
            val toolsetRegField = Horse::class.java.getDeclaredField("toolsetRegistry")
            toolsetRegField.isAccessible = true
            // non-standalone, tools=null → registries passed through
            assertNotNull(toolRegField.get(h) as? ToolRegistry)
            assertNotNull(lazyToolRegField.get(h) as? LazyToolRegistry)
            assertNotNull(toolsetRegField.get(h) as? ToolsetRegistry)
        }
    }

    @Test
    fun skillSelectionNotFoundReturnsOx() = runBlocking {
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("search", standalone = true, loadResult = ""))
        }
        val assembler = makeAssembler(skillRegistry = skillReg)
        val beast = assembler.assemble(Selection.Skill("nonexistent"), "task-1")
        assertTrue(beast is Ox, "expected Ox when skill not found")
    }

    @Test
    fun subagentWithToolsHorseGetsSubagentToolsNoRegistries() = runBlocking {
        val subagentReg = SubagentRegistry().apply {
            register(fakeSubagent("reviewer", subagentTools = listOf(fakeTool("code_review"), fakeTool("lint"))))
        }
        val assembler = makeAssembler(subagentRegistry = subagentReg)
        val (toolReg, lazyReg, toolsetReg) = getHorseRegistries(assembler, Selection.Subagent("reviewer"))
        assertNotNull(toolReg)
        assertEquals(2, toolReg.all().size)
        assertTrue(toolReg.all().any { it.name == "code_review" })
        assertTrue(toolReg.all().any { it.name == "lint" })
        assertNull(lazyReg)
        assertNull(toolsetReg)
    }

    @Test
    fun subagentWithoutToolsHorseGetsRegistriesPassed() {
        val subagentReg = SubagentRegistry().apply {
            register(fakeSubagent("helper", subagentTools = null))
        }
        val toolReg = ToolRegistry().apply { register(fakeTool("tool_a")) }
        val lazyToolReg = LazyToolRegistry().apply { register(LazyTool(fakeTool("lazy_a"))) }
        val toolsetReg = ToolsetRegistry().apply {
            register(Toolset("ts1", "ts").apply { add(fakeTool("ts_a")) })
        }
        val assembler = makeAssembler(
            toolRegistry = toolReg,
            lazyToolRegistry = lazyToolReg,
            toolsetRegistry = toolsetReg,
            subagentRegistry = subagentReg,
        )
        runBlocking {
            val horse = assembler.assemble(Selection.Subagent("helper"), "task-1")
            assertTrue(horse is Horse)
            val h = horse as Horse
            val toolRegField = Horse::class.java.getDeclaredField("toolRegistry")
            toolRegField.isAccessible = true
            val lazyToolRegField = Horse::class.java.getDeclaredField("lazyToolRegistry")
            lazyToolRegField.isAccessible = true
            val toolsetRegField = Horse::class.java.getDeclaredField("toolsetRegistry")
            toolsetRegField.isAccessible = true
            assertNotNull(toolRegField.get(h) as? ToolRegistry)
            assertNotNull(lazyToolRegField.get(h) as? LazyToolRegistry)
            assertNotNull(toolsetRegField.get(h) as? ToolsetRegistry)
        }
    }

    @Test
    fun subagentSelectionNotFoundReturnsOx() = runBlocking {
        val subagentReg = SubagentRegistry().apply {
            register(fakeSubagent("reviewer", subagentTools = null))
        }
        val assembler = makeAssembler(subagentRegistry = subagentReg)
        val beast = assembler.assemble(Selection.Subagent("nonexistent"), "task-1")
        assertTrue(beast is Ox, "expected Ox when subagent not found")
    }

    @Test
    fun toolsetSelectionNotFoundReturnsOx() = runBlocking {
        val toolsetReg = ToolsetRegistry().apply {
            register(Toolset("weather", "weather tools").apply { add(fakeTool("get_weather")) })
        }
        val assembler = makeAssembler(toolsetRegistry = toolsetReg)
        val beast = assembler.assemble(Selection.Toolset("nonexistent"), "task-1")
        assertTrue(beast is Ox, "expected Ox when toolset not found")
    }

    @Test
    fun beastToolPoolIsASnapshotOfTheSharedRegistry() {
        // worker 拿到的就是调用方交给 boss 的共享池副本：boss 编排工具在 boss 的本地层，
        // 从不写进该池，因此这里不需要任何剔除逻辑
        val pool = ToolRegistry().apply { register(fakeTool("worker_tool")) }
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("analyzer", standalone = false, loadResult = "do it"))
        }
        val assembler = makeAssembler(toolRegistry = pool, skillRegistry = skillReg)

        runBlocking {
            // Horse：tools == null 分支组装时快照共享池
            val (horseTools, _, _) = getHorseRegistries(assembler, Selection.Skill("analyzer"))
            assertEquals(setOf("worker_tool"), horseTools!!.all().map { it.name }.toSet())

            // 快照语义：组装后新增对已组装 beast 不可见，下一次组装才生效
            pool.register(fakeTool("late_tool"))
            assertTrue(horseTools.all().none { it.name == "late_tool" })
            val (nextHorseTools, _, _) = getHorseRegistries(assembler, Selection.Skill("analyzer"))
            assertTrue(nextHorseTools!!.all().any { it.name == "late_tool" })

            // Ox：组装失败回退时同样拿到共享池快照
            val ox = assembler.assemble(Selection.Skill("missing"), "task-1") as Ox
            val oxTools = Ox::class.java.getDeclaredField("toolRegistry")
                .apply { isAccessible = true }
                .get(ox) as ToolRegistry
            assertTrue(oxTools.all().any { it.name == "late_tool" })

            // 共享池不被 beast 组装写入
            assertEquals(setOf("worker_tool", "late_tool"), pool.all().map { it.name }.toSet())
        }
    }

    @Test
    fun sharedLazyPoolAssemblesRepeatedBeastsWithoutConflict() = runBlocking {
        // 一表一 agent：共享池每装配一次快照一张，多个 worker 不会争同一个补装钩子
        val shared = LazyToolRegistry().apply { register(LazyTool(fakeTool("lazy_tool"))) }
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("analyzer", standalone = false, loadResult = "do it"))
        }
        val assembler = makeAssembler(lazyToolRegistry = shared, skillRegistry = skillReg)

        val first = assembler.assemble(Selection.Skill("analyzer"), "task-1")
        val second = assembler.assemble(Selection.Skill("analyzer"), "task-1")

        assertTrue(first is Horse && second is Horse, "both beasts should be Horse")
        assertNotSame(lazyTableOf(first), lazyTableOf(second))
    }

    @Test
    fun assemblyFailureOtherThanSelectionUnavailableIsNotSwallowed() {
        // 只有 selection 找不到才降级 Ox；其它装配异常是真 bug，必须冒泡
        val skillReg = SkillRegistry().apply {
            register(object : Skill {
                override val name: String = "broken"
                override val description: String = "broken skill"
                override val standalone: Boolean = false
                override suspend fun load(): String = throw IllegalStateException("load boom")
            })
        }
        val assembler = makeAssembler(skillRegistry = skillReg)

        val error = assertFailsWith<IllegalStateException> {
            runBlocking { assembler.assemble(Selection.Skill("broken"), "task-1") }
        }

        assertEquals("load boom", error.message)
    }

    @Test
    fun horseInstallsSharedMemoryForTheWorker() = runBlocking {
        // worker 与 boss 同目录：装配时安装插件，工具视图因此含两个共享记忆工具
        val provider = FakeLlmProvider(nonStreamResponses = listOf(FINAL_RESPONSE))
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("analyzer", standalone = false, loadResult = "do it"))
        }
        val assembler = makeAssembler(
            skillRegistry = skillReg,
            sharedMemory = SharedMemoryConfig(Files.createTempDirectory("beast-shared-memory")),
            llmProvider = provider,
        )

        val beast = assembler.assemble(Selection.Skill("analyzer"), "task-1")
        beast.run(AgentQuery.text("do it")).toList()
        beast.shutdown()

        val tools = provider.recordedRequests.first().tools.map { it.name }
        assertTrue(
            tools.containsAll(setOf("load_shared_memory", "save_shared_memory")),
            "worker tools: $tools",
        )
    }

    @Test
    fun oxFallbackAlsoInstallsSharedMemory() = runBlocking {
        val provider = FakeLlmProvider(nonStreamResponses = listOf(FINAL_RESPONSE))
        val assembler = makeAssembler(
            sharedMemory = SharedMemoryConfig(Files.createTempDirectory("beast-shared-memory-ox")),
            llmProvider = provider,
        )

        val beast = assembler.assemble(Selection.Tool("missing"), "task-1")
        assertTrue(beast is Ox, "expected Ox fallback")
        beast.run(AgentQuery.text("do it")).toList()
        beast.shutdown()

        val tools = provider.recordedRequests.first().tools.map { it.name }
        assertTrue(
            tools.containsAll(setOf("load_shared_memory", "save_shared_memory")),
            "worker tools: $tools",
        )
    }

    @Test
    fun workerSeesMemoriesWrittenInTheSharedDirectory() = runBlocking {
        // 「boss 写、worker 读」的磁盘侧验证：同一目录里已有的 .md 必须出现在 worker 的
        // load_shared_memory 描述里（该描述每轮按 loader 快照求值）。
        // 手写文件而不用 memory:shared 的 internal API：team 只能依赖它的公开面。
        val directory = Files.createTempDirectory("beast-shared-memory-visible")
        Files.writeString(directory.resolve("travel.md"), "- 喜欢海边")
        val provider = FakeLlmProvider(nonStreamResponses = listOf(FINAL_RESPONSE))
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("analyzer", standalone = false, loadResult = "do it"))
        }
        val assembler = makeAssembler(
            skillRegistry = skillReg,
            sharedMemory = SharedMemoryConfig(directory),
            llmProvider = provider,
        )

        val beast = assembler.assemble(Selection.Skill("analyzer"), "task-1")
        beast.run(AgentQuery.text("do it")).toList()
        beast.shutdown()

        val loadTool = provider.recordedRequests.first().tools.single { it.name == "load_shared_memory" }
        assertTrue("travel" in loadTool.description, "load tool description: ${loadTool.description}")
    }

    @Test
    fun subagentLoadReplacesDefaultRole() = runBlocking<Unit> {
        // subagent 的 load() 已是完整人设：走 role 整体替换，不能与默认「牛马」叠加。
        val subagentReg = SubagentRegistry().apply {
            register(fakeSubagent("reviewer", subagentTools = null))
        }
        val assembler = makeAssembler(subagentRegistry = subagentReg)

        val persona = personaOf(assembler.assemble(Selection.Subagent("reviewer"), "task-1"))

        assertEquals("subagent instruction for reviewer", persona.role)
        val rendered = persona.render()
        assertFalse(rendered.contains("牛马"), "persona: $rendered")
    }

    @Test
    fun skillLoadKeepsDefaultRoleAsInstructions() = runBlocking<Unit> {
        // skill 的 load() 不替换 role，只作为 instructions 叠加在默认执行器约束之上。
        val skillReg = SkillRegistry().apply {
            register(fakeSkill("analyzer", standalone = false, loadResult = "analyzer instructions"))
        }
        val assembler = makeAssembler(skillRegistry = skillReg)

        val persona = personaOf(assembler.assemble(Selection.Skill("analyzer"), "task-1"))

        assertEquals("", persona.role)
        val rendered = persona.render()
        assertTrue(
            rendered.contains("你作为一个任务执行器，务必调用工具完成任务，仅口头回复视为任务失败"),
            "persona: $rendered",
        )
        assertTrue(rendered.contains("analyzer instructions"), "persona: $rendered")
    }

    @Test
    fun workerHookObservesWorkerLlmAndToolCalls() = runBlocking<Unit> {
        // worker 自己不做 hook 配置：boss 传入的 hook 必须真的挂到 Horse 上，否则 worker
        // 的 LLM/工具调用对观测与审批完全不可见。
        val toolCallResponse = ChatResponse(
            message = ChatMessage.Assistant(
                content = "",
                toolCalls = listOf(ToolCall(id = "c1", name = "echo", arguments = JsonObject(emptyMap()))),
            ),
            usage = null,
            finishReason = FinishReason.ToolCalls,
        )
        val hook = RecordingWorkerHook()
        val lazyToolReg = LazyToolRegistry().apply { register(LazyTool(fakeTool("echo"))) }
        val assembler = makeAssembler(
            lazyToolRegistry = lazyToolReg,
            hook = hook,
            maxIterations = 2,
            llmProvider = FakeLlmProvider(nonStreamResponses = listOf(toolCallResponse, FINAL_RESPONSE)),
        )

        val beast = assembler.assemble(Selection.Tool("echo"), "task-1")
        beast.run(AgentQuery.text("hi")).toList()
        beast.shutdown()

        assertEquals(2, hook.llmCalls, "worker 的两轮 LLM 调用都应经过 hook")
        assertEquals(setOf("echo"), hook.toolNames)
        assertEquals(listOf("echo"), hook.afterToolNames)
    }

    @Test
    fun workerAgentIdIsDerivedFromBossAndTask() = runBlocking<Unit> {
        // worker 的 agentId 从 boss 派生：hook / 审批日志据此回溯到 boss 会话与具体任务，
        // 而不是一个一次性 UUID。Horse 与 Ox 降级共用同一条派生规则。
        val hook = RecordingWorkerHook()
        val lazyToolReg = LazyToolRegistry().apply { register(LazyTool(fakeTool("echo"))) }
        val assembler = makeAssembler(
            lazyToolRegistry = lazyToolReg,
            hook = hook,
            llmProvider = FakeLlmProvider(nonStreamResponses = List(2) { FINAL_RESPONSE }),
        )

        val horse = assembler.assemble(Selection.Tool("echo"), "task-42")
        horse.run(AgentQuery.text("hi")).toList()
        horse.shutdown()

        val ox = assembler.assemble(Selection.Tool("missing"), "task-43")
        assertTrue(ox is Ox, "expected Ox fallback")
        ox.run(AgentQuery.text("hi")).toList()
        ox.shutdown()

        assertEquals(
            setOf("$TEST_BOSS_ID/worker/task-42", "$TEST_BOSS_ID/worker/task-43"),
            hook.agentIds,
        )
    }

    private fun personaOf(beast: Beast): AgentPersona =
        Horse::class.java.getDeclaredField("persona")
            .apply { isAccessible = true }
            .get(beast) as AgentPersona

    private fun lazyTableOf(beast: Beast): LazyToolRegistry? =
        Horse::class.java.getDeclaredField("lazyToolRegistry")
            .apply { isAccessible = true }
            .get(beast) as? LazyToolRegistry
}
