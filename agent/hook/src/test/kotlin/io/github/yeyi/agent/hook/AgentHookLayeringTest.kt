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
 * 验证 [io.github.yeyi.agent.AgentBuilder] 会自动为共享流水线派生叠加层：
 * 插件注册的 hook 不写回宿主，且仍参与 agent 执行。
 */
class AgentHookLayeringTest {

    private class CountingHook(override val name: String) : Hook {
        override val events: Set<KClass<out HookEvent>> = setOf(AgentHookEvent.BeforeLlmCall::class)
        override val priority: Int = 0
        var calls: Int = 0

        override suspend fun execute(event: HookEvent, context: HookContext): HookResult {
            calls++
            return HookResult.Continue
        }
    }

    @Test
    fun `builder auto-layers a shared pipeline and keeps plugin registrations local`() = runTest {
        val hostHook = CountingHook("host")
        val pipeline = HookPipeline(listOf(hostHook))
        val pluginHook = CountingHook("plugin")
        val registerHookPlugin = object : AgentPlugin<Unit> {
            override val id: String = "register-hook"
            override fun configure(block: Unit.() -> Unit) {}
            override fun install(context: AgentPluginContext) {
                (context.hookPipeline as HookPipeline).register(pluginHook)
            }
        }

        val a = agent {
            llmProvider(
                FakeLlmProvider(
                    listOf(
                        ChatResponse(
                            ChatMessage.Assistant(content = "ok"),
                            finishReason = FinishReason.Stop,
                        )
                    )
                )
            )
            hook(pipeline)
            plugin(registerHookPlugin)
        }
        a.run(AgentQuery.text("hi")).awaitResult()

        assertEquals(listOf("host"), pipeline.getHooks().map { it.name }, "插件注册不应写回共享流水线")
        assertEquals(1, hostHook.calls, "宿主 hook 应参与执行")
        assertEquals(1, pluginHook.calls, "插件 hook 应参与执行")
    }
}
