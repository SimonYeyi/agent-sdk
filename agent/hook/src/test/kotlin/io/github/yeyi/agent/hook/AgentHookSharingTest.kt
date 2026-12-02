package io.github.yeyi.agent.hook

import io.github.yeyi.agent.AgentPlugin
import io.github.yeyi.agent.AgentPluginContext
import io.github.yeyi.agent.AgentQuery
import io.github.yeyi.agent.agent
import io.github.yeyi.agent.awaitResult
import io.github.yeyi.agent.fakes.FakeLlmProvider
import io.github.yeyi.agent.llm.ChatMessage
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.FinishReason
import kotlinx.coroutines.test.runTest
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 验证 hook 按引用接线：插件注册写入传入的流水线；
 * 配置方传入 `copy()` 时，注册被隔离在该 agent 内。
 */
class AgentHookSharingTest {

    private class CountingHook(override val name: String) : Hook {
        override val events: Set<KClass<out HookEvent>> = setOf(AgentHookEvent.BeforeLlmCall::class)
        override val priority: Int = 0
        var calls: Int = 0

        override suspend fun execute(event: HookEvent, context: HookContext): HookResult {
            calls++
            return HookResult.Continue
        }
    }

    private fun registerHookPlugin(hook: CountingHook) = object : AgentPlugin<Unit> {
        override val id: String = "register-hook"
        override fun configure(block: Unit.() -> Unit) {}
        override fun install(context: AgentPluginContext) {
            (context.hookPipeline as HookPipeline).register(hook)
        }
    }

    private fun fakeProvider() = FakeLlmProvider(
        listOf(
            ChatResponse(
                ChatMessage.Assistant(content = "ok"),
                finishReason = FinishReason.Stop,
            )
        )
    )

    @Test
    fun `plugin registrations land on the shared pipeline`() = runTest {
        val hostHook = CountingHook("host")
        val pipeline = HookPipeline(listOf(hostHook))
        val pluginHook = CountingHook("plugin")

        val a = agent {
            llmProvider(fakeProvider())
            hook(pipeline)
            plugin(registerHookPlugin(pluginHook))
        }
        a.run(AgentQuery.text("hi")).awaitResult()

        assertEquals(listOf("host", "plugin"), pipeline.getHooks().map { it.name })
        assertEquals(1, hostHook.calls, "宿主 hook 应参与执行")
        assertEquals(1, pluginHook.calls, "插件 hook 应参与执行")
    }

    @Test
    fun `hook(copy) isolates plugin registrations from the shared pipeline`() = runTest {
        val hostHook = CountingHook("host")
        val pipeline = HookPipeline(listOf(hostHook))
        val pluginHook = CountingHook("plugin")

        val a = agent {
            llmProvider(fakeProvider())
            hook(pipeline.copy())
            plugin(registerHookPlugin(pluginHook))
        }
        a.run(AgentQuery.text("hi")).awaitResult()

        assertEquals(listOf("host"), pipeline.getHooks().map { it.name }, "copy 后不应写回共享流水线")
        assertEquals(1, hostHook.calls, "宿主 hook 应参与执行")
        assertEquals(1, pluginHook.calls, "插件 hook 应参与执行")
    }
}
