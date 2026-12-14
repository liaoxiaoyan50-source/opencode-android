package dev.opencode.mobile.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import dev.opencode.mobile.engine.ChrootCapabilities
import dev.opencode.mobile.engine.NativeConsoleMode
import dev.opencode.mobile.engine.NativeConsoleSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A native Ubuntu command console. PRoot works on ordinary devices; Chroot is offered only after
 * a successful root and mount-namespace capability probe. This console is separate from the
 * background OpenCode HTTP server, which continues to run in PRoot.
 */
@Composable
fun TerminalScreen(context: Context, onBack: () -> Unit) {
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    val preferences = remember {
        appContext.getSharedPreferences("native_console", Context.MODE_PRIVATE)
    }
    val savedMode = remember {
        runCatching {
            NativeConsoleMode.valueOf(preferences.getString("mode", NativeConsoleMode.PROOT.name).orEmpty())
        }.getOrDefault(NativeConsoleMode.PROOT)
    }

    var mode by remember { mutableStateOf(savedMode) }
    var chrootCapabilities by remember { mutableStateOf<ChrootCapabilities?>(null) }
    var rootProbeFinished by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<NativeConsoleSession?>(null) }
    var starting by remember { mutableStateOf(false) }
    var command by remember { mutableStateOf("") }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current

    val outputFlow = remember(session) { session?.output ?: MutableStateFlow("") }
    val output by outputFlow.collectAsState()
    val runningFlow = remember(session) { session?.running ?: MutableStateFlow(false) }
    val running by runningFlow.collectAsState()
    val scrollState = rememberScrollState()

    fun connect(targetMode: NativeConsoleMode) {
        if (targetMode == NativeConsoleMode.CHROOT && chrootCapabilities?.available != true) {
            errorMessage = chrootCapabilities?.statusMessage
                ?: "Root 权限和挂载能力尚未检测完成，请点重连后再试。"
            return
        }
        session?.close()
        session = null
        starting = true
        errorMessage = null
        scope.launch {
            try {
                val created = withContext(Dispatchers.IO) {
                    NativeConsoleSession.start(appContext, targetMode, scope)
                }
                session = created
            } catch (error: Exception) {
                errorMessage = error.message ?: error.javaClass.simpleName
            } finally {
                starting = false
            }
        }
    }

    DisposableEffect(session) {
        // Capture the session associated with this effect key. Reading the delegated state
        // inside onDispose would see the NEW session when the key changes from null to a process,
        // immediately closing the process we just started.
        val sessionToDispose = session
        onDispose { sessionToDispose?.close() }
    }

    LaunchedEffect(Unit) {
        notice = "正在通过 su 验证 Root，并在独立临时目录中测试 mount namespace…"
        val capabilities = withContext(Dispatchers.IO) {
            NativeConsoleSession.probeChrootCapabilities()
        }
        chrootCapabilities = capabilities
        rootProbeFinished = true

        if (mode == NativeConsoleMode.CHROOT && !capabilities.available) {
            mode = NativeConsoleMode.PROOT
            preferences.edit().putString("mode", NativeConsoleMode.PROOT.name).apply()
            notice = "${capabilities.statusMessage} 已安全切回 PRoot。"
            connect(NativeConsoleMode.PROOT)
        } else {
            connect(mode)
        }
    }

    LaunchedEffect(output.length) {
        scrollState.animateScrollTo(scrollState.maxValue)
    }

    fun submitCommand() {
        val value = command
        if (value.isBlank()) return
        try {
            session?.sendLine(value)
            command = ""
            focusManager.clearFocus()
        } catch (error: Exception) {
            errorMessage = error.message ?: "发送命令失败"
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SimpleTopBar(
            title = "Ubuntu 原生控制台",
            onBack = onBack,
            actions = {
                TextButton(
                    enabled = !starting && rootProbeFinished,
                    onClick = { connect(mode) },
                ) { Text("重连") }
            },
        )

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RadioButton(
                selected = mode == NativeConsoleMode.PROOT,
                enabled = !starting,
                onClick = {
                    mode = NativeConsoleMode.PROOT
                    preferences.edit().putString("mode", mode.name).apply()
                    connect(mode)
                },
            )
            Text("PRoot")
            Spacer(Modifier.weight(1f))
            RadioButton(
                selected = mode == NativeConsoleMode.CHROOT,
                enabled = !starting && chrootCapabilities?.available == true,
                onClick = {
                    if (chrootCapabilities?.available == true) {
                        mode = NativeConsoleMode.CHROOT
                        preferences.edit().putString("mode", mode.name).apply()
                        connect(mode)
                    }
                },
            )
            Text(
                "Chroot",
                color = if (chrootCapabilities?.available == true) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }

        Text(
            when {
                !rootProbeFinished -> "正在检查 Root 授权与挂载命令…"
                chrootCapabilities?.available == true -> "Root 已授权：可在 PRoot / Chroot 之间切换。"
                else -> chrootCapabilities?.statusMessage ?: "Chroot 环境检测失败；PRoot 仍可使用。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        notice?.let { message ->
            Text(message, style = MaterialTheme.typography.bodySmall)
        }

        Text(
            "控制台用于执行 Ubuntu 命令和脚本。完整 AI 对话请使用官方 Web UI；全屏 TUI 的显示兼容性有限。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (errorMessage != null) {
            Text(
                errorMessage.orEmpty(),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                enabled = running,
                onClick = { session?.sendControl(3) },
            ) { Text("Ctrl+C") }
            OutlinedButton(
                enabled = running,
                onClick = { session?.sendControl(4) },
            ) { Text("Ctrl+D") }
            OutlinedButton(
                enabled = running,
                onClick = { session?.sendControl(9) },
            ) { Text("Tab") }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp))
                .padding(10.dp),
        ) {
            Text(
                text = when {
                    starting && output.isBlank() -> "正在启动 Ubuntu…"
                    output.isBlank() -> "控制台输出会显示在这里。"
                    else -> output
                },
                Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                enabled = running,
                label = { Text("Ubuntu 命令") },
                placeholder = { Text("例如：ls -la") },
                shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { submitCommand() }),
            )
            Button(
                enabled = running && command.isNotBlank(),
                onClick = { submitCommand() },
            ) { Text("执行") }
        }
        Spacer(Modifier.height(2.dp))
    }
}
