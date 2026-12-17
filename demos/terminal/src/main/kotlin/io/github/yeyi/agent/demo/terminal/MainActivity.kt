package io.github.yeyi.agent.demo.terminal

import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import io.github.yeyi.agent.log.LogDelegate
import io.github.yeyi.agent.log.LogLevel
import io.github.yeyi.agent.log.Logging
import io.github.yeyi.agent.terminal.api.ExecRequest
import io.github.yeyi.agent.terminal.api.ProvisionState
import io.github.yeyi.agent.terminal.proot.GlobalInstallDirSetup
import io.github.yeyi.agent.terminal.proot.ProotTerminalRuntime
import io.github.yeyi.agent.terminal.proot.RootfsProvisioner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logging.setDelegate(LogDelegate { level, tag, msg ->
            Log.println(level.toAndroidLogLevel(), tag, msg)
        })
        val runtime = buildTerminalRuntime(applicationContext)
        val workspace = File(applicationContext.filesDir, "workspace").apply { mkdirs() }
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    TerminalScreen(runtime = runtime, workspace = workspace)
                }
            }
        }
    }
}

private fun LogLevel.toAndroidLogLevel(): Int = when (this) {
    LogLevel.DEBUG -> Log.DEBUG
    LogLevel.INFO -> Log.INFO
    LogLevel.WARN -> Log.WARN
    LogLevel.ERROR -> Log.ERROR
}

private fun buildTerminalRuntime(context: Context): ProotTerminalRuntime {
    val dataDir = context.filesDir
    val nativeLibDir = File(context.applicationInfo.nativeLibraryDir)
    val provisioner = RootfsProvisioner(
        rootfsUrl = "https://github.com/SimonYeyi/agent-sdk/releases/latest/download/rootfs-arm64.bin",
        prootUrl = "",
        expectedRootfsSha256 = "8e992936bcfeb14e092adfa649d54498db59e00795fbceb938ec5a917fecf8ed",
        expectedProotSha256 = "",
        dnsServersProvider = { currentDnsServers(context) },
        rootfsVersion = "wolfi-1",
        nativeProotAvailable = { File(nativeLibDir, "libproot.so").exists() },
    ).apply {
        assetProvider = { assetPath -> runCatching { context.assets.open(assetPath) }.getOrNull() }
    }
    return ProotTerminalRuntime(
        dataDir = dataDir,
        nativeLibDir = nativeLibDir,
        provisioner = provisioner,
        globalInstallDirSetup = GlobalInstallDirSetup(),
        appContext = context.applicationContext,
    )
}

private fun currentDnsServers(context: Context): List<String> {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return emptyList()
    val network = cm.activeNetwork ?: return emptyList()
    val linkProps = cm.getLinkProperties(network) ?: return emptyList()
    return linkProps.dnsServers.mapNotNull { it.hostAddress }
}

@Composable
private fun TerminalScreen(runtime: ProotTerminalRuntime, workspace: File) {
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val output = remember { mutableStateListOf<String>() }
    val listState = rememberLazyListState()
    var command by remember { mutableStateOf(TextFieldValue("python3 --version")) }
    var ready by remember { mutableStateOf<ProvisionState?>(null) }

    // 输入框获得焦点时全选，便于直接覆盖重输
    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    LaunchedEffect(isFocused) {
        if (isFocused) {
            command = command.copy(selection = TextRange(0, command.text.length))
        }
    }

    LaunchedEffect(Unit) {
        ready = withContext(Dispatchers.IO) { runtime.ensureReady() }
    }

    LaunchedEffect(output.size) {
        if (output.isNotEmpty()) listState.animateScrollToItem(output.size - 1)
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text(text = "Terminal Demo", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(4.dp))
        val status = ready
        Text(
            text = when (status) {
                null -> "proot 正在初始化..."
                is ProvisionState.Ready -> "就绪：可输入命令执行"
                is ProvisionState.NotReady -> "未就绪：${status.reason}"
            },
            style = MaterialTheme.typography.bodySmall,
            color = when (status) {
                is ProvisionState.NotReady -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(output) { line ->
                Text(text = line, style = MaterialTheme.typography.bodySmall)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text("命令") },
                interactionSource = interactionSource,
            )
            Spacer(Modifier.width(12.dp))
            Button(
                onClick = {
                    focusManager.clearFocus()
                    val cmd = command.text
                    output.add("$ $cmd")
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runtime.exec(
                                ExecRequest(
                                    id = "demo",
                                    command = cmd,
                                    cwd = workspace,
                                )
                            )
                        }
                        if (result.stdout.isNotBlank()) output.add(result.stdout)
                        if (result.stderr.isNotBlank()) output.add(result.stderr)
                        output.add("exit=${result.exitCode}${if (result.timedOut) " (超时)" else ""}")
                    }
                },
                enabled = ready is ProvisionState.Ready,
            ) {
                Text("运行")
            }
        }
    }
}
