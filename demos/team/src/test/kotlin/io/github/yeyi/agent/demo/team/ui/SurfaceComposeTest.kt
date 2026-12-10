package io.github.yeyi.agent.demo.team.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import io.github.yeyi.agent.AgentEvent
import io.github.yeyi.agent.llm.ToolCall
import io.github.yeyi.agent.tool.ToolExecutionResult
import kotlinx.serialization.json.JsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Compose 展示层的 JVM 测试：Robolectric 提供 Android 运行时，无需设备/模拟器。
 *
 * 断言对象是语义树而非像素，因此这里只覆盖「数据 -> 可见文本」的映射；
 * 不注入 LLM 或网络，事件用固定构造。样例数据直接取自共享记忆真机验证时的
 * 工具事件（save_shared_memory / load_shared_memory）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SurfaceComposeTest {

    @get:Rule
    val compose = createComposeRule()

    private val saveCall = ToolCall(
        id = "call-1",
        name = "save_shared_memory",
        arguments = JsonObject(emptyMap()),
    )

    @Test
    fun `tool bubble shows tool name and result`() {
        compose.setContent {
            MaterialTheme {
                ChatBubble(
                    message = ChatMessageUi(
                        role = "tool",
                        content = "Saved memory 'drink'.",
                        toolName = "save_shared_memory",
                    )
                )
            }
        }

        compose.onNodeWithText("工具：save_shared_memory").assertIsDisplayed()
        compose.onNodeWithText("Saved memory 'drink'.").assertIsDisplayed()
    }

    @Test
    fun `loading bubble shows thinking placeholder instead of content`() {
        compose.setContent {
            MaterialTheme {
                ChatBubble(message = ChatMessageUi(role = "assistant", content = "ignored", isLoading = true))
            }
        }

        compose.onNodeWithText("思考中...").assertIsDisplayed()
    }

    @Test
    fun `task event start shows tool name`() {
        compose.setContent {
            MaterialTheme { TaskEventItem(event = AgentEvent.ToolCallStart(saveCall)) }
        }

        compose.onNodeWithText("开始: save_shared_memory").assertIsDisplayed()
    }

    @Test
    fun `task event end shows result text`() {
        compose.setContent {
            MaterialTheme {
                TaskEventItem(
                    event = AgentEvent.ToolCallEnd(saveCall, ToolExecutionResult.success("Saved memory 'drink'."))
                )
            }
        }

        compose.onNodeWithText("完成: Saved memory 'drink'.").assertIsDisplayed()
    }
}
