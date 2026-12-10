package io.github.yeyi.agent.demo.team

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.yeyi.agent.demo.team.ui.BossScreen
import io.github.yeyi.agent.demo.team.vm.BossViewModel
import io.github.yeyi.agent.session.SessionManager

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val context = LocalContext.current
                    // 会话持久化根目录：filesDir/agent/sessions/{accountId}/{sessionId}/
                    val sessionManager = remember { SessionManager(context.filesDir) }
                    // 跨会话共享记忆目录：app 私有固定路径（不按 session 分），所有会话与
                    // boss 派出的 worker 共用同一份
                    val sharedMemoryDir = remember { context.filesDir.resolve("shared-memory").toPath() }

                    val viewModel: BossViewModel = viewModel(
                        factory = BossViewModel.Factory(sessionManager, sharedMemoryDir)
                    )

                    val taskGroups by viewModel.taskGroups.collectAsState()
                    val messages by viewModel.messages.collectAsState()
                    val pendingInputs by viewModel.pendingInputs.collectAsState()
                    val inputText by viewModel.inputText.collectAsState()

                    BossScreen(
                        taskGroups = taskGroups,
                        messages = messages,
                        pendingInputs = pendingInputs,
                        inputText = inputText,
                        onInputChange = viewModel::onInputChange,
                        onSend = viewModel::onSend,
                        onReset = viewModel::resetSession,
                        scenarioName = "智能座舱",
                        cardAdapter = viewModel.cardAdapter,
                        onCardAction = viewModel::onCardAction,
                    )
                }
            }
        }
    }
}
