/**
 * MainActivity.kt — 应用入口与导航（官方 V2 Web UI ↔ 设置 ↔ 终端）
 *
 * Android 原生层负责 PRoot/Ubuntu 运行时、引擎生命周期、凭据注入与 WebView 容器；
 * 聊天、会话、模型设置等主交互由 OpenCode V2 Server 自带的官方 Web UI 提供。
 * EngineClient 在该入口仅用于 V2 服务信息探测和配对码请求；不再驱动 V1 原生聊天页。
 *
 * 包名和 MainActivity 类名保持稳定，EngineService 的通知点击依赖该入口。
 */
package dev.opencode.mobile.ui

import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.content.Intent
import android.net.Uri
import android.view.Window
import android.view.WindowInsets as AndroidWindowInsets
import android.view.WindowInsetsController
import androidx.core.view.WindowCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.opencode.mobile.engine.EngineService
import dev.opencode.mobile.engine.EngineState
import dev.opencode.mobile.engine.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class MainActivity : ComponentActivity() { // P3 MAIN_ACTIVITY(L798) 通知点击落点: 类名勿改

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var app: AppController
    private lateinit var notificationPermissionLauncher: ActivityResultLauncher<String>
    private lateinit var storagePermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var webFileChooserLauncher: ActivityResultLauncher<Intent>
    private lateinit var webFileChooserChromeClient: WebFileChooserChromeClient
    private var storageSettingsOpened = false
    private var batterySettingsOpened = false
    private var engineStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        notificationPermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { beginStartupPermissionFlow() }
        storagePermissionLauncher = registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { continuePermissionFlow() }
        webFileChooserLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            webFileChooserChromeClient.onActivityResult(result.resultCode, result.data)
        }
        webFileChooserChromeClient = WebFileChooserChromeClient { intent ->
            webFileChooserLauncher.launch(intent)
        }

        // P3 §7.1 注入点①: startEngine 前设置 authJsonProvider(onCreate 早于下方 start 调用);
        // 回调返回 Keystore 解密的 auth.json 文本, 引擎层写 oc-auth(P1 §3.5 唯一写入者原则)
        Settings.authJsonProvider = { ctx -> KeyVault.buildAuthJson(ctx) }

        app = AppController(applicationContext, appScope)

        setContent { OpenCodeTheme { AppRoot(app, webFileChooserChromeClient) } }
        // Apply immersive mode only after the first content view is installed and attached.
        window.decorView.post {
            if (hasWindowFocus() && !isFinishing && !isDestroyed) {
                configureImmersiveStatusBar(window)
            }
        }
        // Request notification permission first; then gate startup on storage and battery settings.
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        } else {
            beginStartupPermissionFlow()
        }
    }

    private fun beginStartupPermissionFlow() {
        // 共享存储访问只服务于本地 Ubuntu 引擎(把 /sdcard bind 进 guest)。
        // None(远程)模式完全用不到它, 无条件索取 MANAGE_EXTERNAL_STORAGE 只会让用户在
        // 每次冷启动被踢进系统设置页, 属于越权索取 —— 这里按模式短路。
        if (app.engineMode.value != AppController.MODE_LOCAL) {
            startEngineAfterPermissions()
            return
        }
        ensureStorageAccess()
    }

    override fun onResume() {
        super.onResume()
        if (storageSettingsOpened) {
            storageSettingsOpened = false
            continuePermissionFlow()
        } else if (batterySettingsOpened) {
            batterySettingsOpened = false
            startEngineAfterPermissions()
        }
    }

    private fun ensureStorageAccess() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            if (!Environment.isExternalStorageManager()) {
                storageSettingsOpened = true
                runCatching {
                    startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")))
                }.onFailure { storageSettingsOpened = false; continuePermissionFlow() }
            } else continuePermissionFlow()
        } else if (android.os.Build.VERSION.SDK_INT >= 23) {
            val perms = arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (perms.any { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }) {
                storagePermissionLauncher.launch(perms)
            } else continuePermissionFlow()
        } else continuePermissionFlow()
    }

    private fun continuePermissionFlow() {
        val prefs = getSharedPreferences("startup_permissions", MODE_PRIVATE)
        val power = getSystemService(PowerManager::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 23 && !power.isIgnoringBatteryOptimizations(packageName)
            && !prefs.getBoolean("battery_prompted", false)) {
            prefs.edit().putBoolean("battery_prompted", true).apply()
            batterySettingsOpened = true
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")))
            }.onFailure { batterySettingsOpened = false; startEngineAfterPermissions() }
        } else startEngineAfterPermissions()
    }

    private fun startEngineAfterPermissions() {
        if (engineStarted) return
        engineStarted = true
        if (app.engineMode.value == AppController.MODE_LOCAL &&
            EngineBus.state.value is EngineState.Stopped) {
            EngineService.start(this)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !isFinishing && !isDestroyed) {
            // Re-apply after returning from system UI / permission dialogs.
            window.decorView.post {
                if (hasWindowFocus() && !isFinishing && !isDestroyed) {
                    configureImmersiveStatusBar(window)
                }
            }
        }
    }

    override fun onDestroy() {
        webFileChooserChromeClient.cancelPending()
        appScope.cancel() // 级联取消 client SSE/REST 协程; 引擎服务不受影响(独立生命周期)
        super.onDestroy()
    }

    private companion object {
        const val REQ_POST_NOTIFICATIONS = 100
    }
}

// ─────────────────────────── 导航 ───────────────────────────

private sealed class Nav {
    data object Web : Nav()
    data object Settings : Nav()
    data object Console : Nav()
}

@Composable
internal fun AppRoot(app: AppController, webFileChooserChromeClient: WebFileChooserChromeClient) {
    val client by app.client.collectAsState()
    val engineState by EngineBus.state.collectAsState()
    val webViewScale by app.webViewScale.collectAsState()
    var nav by remember { mutableStateOf<Nav>(Nav.Web) }

    BackHandler(enabled = nav != Nav.Web) {
        nav = when (nav) {
            Nav.Console -> Nav.Settings
            Nav.Settings, Nav.Web -> Nav.Web
        }
    }

    // Hide only the top status-bar inset; keep the bottom system navigation/gesture area clear.
    Box(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.navigationBars)
            .imePadding(),
    ) {
        when (nav) {
            Nav.Web -> OfficialWebScreen(
                client = client,
                engineState = engineState,
                pageScale = webViewScale,
                onOpenSettings = { nav = Nav.Settings },
                webFileChooserChromeClient = webFileChooserChromeClient,
            )
            Nav.Settings -> SettingsScreen(
                app = app,
                onBack = { nav = Nav.Web },
                onOpenConsole = { nav = Nav.Console },
            )
            Nav.Console -> TerminalScreen(
                context = LocalContext.current,
                onBack = { nav = Nav.Settings },
            )
        }
    }
}

// ─────────────────────────── 通用小组件 / 主题 ───────────────────────────

/** 轻量顶栏(actions 用文本按钮, 零 icon 依赖) */
@Composable
internal fun SimpleTopBar(title: String, onBack: (() -> Unit)?, actions: @Composable (() -> Unit)? = null) {
    Column {
        Row(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
        ) {
            if (onBack != null) TextButton(onClick = onBack) { Text("‹ 返回") }
            Text(
                title,
                Modifier.padding(start = 6.dp),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            actions?.invoke()
        }
        androidx.compose.material3.HorizontalDivider(
            color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f),
        )
    }
}

/**
 * 主题: 跟随系统浅色/深色。
 * [P2-3 修复] 此前硬编码 lightColorScheme 从未构造 darkColorScheme —— 而 Manifest 声明
 * configChanges 含 uiMode, 拦截了系统深色切换(不重建 Activity), 于是深色模式永远不生效。
 * 现依据 isSystemInDarkTheme() 选择配色, 由 Compose recomposition 驱动(uiMode 变化仍会触发)。
 */
@Composable
internal fun OpenCodeTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    MaterialTheme(
        colorScheme = if (dark) {
            darkColorScheme(
                primary = Color(0xFFAFC4FF),
                onPrimary = Color(0xFF142B59),
                secondary = Color(0xFFC3CBE0),
                background = Color(0xFF0E121B),
                onBackground = Color(0xFFE8ECF5),
                surface = Color(0xFF171D29),
                onSurface = Color(0xFFE8ECF5),
                surfaceVariant = Color(0xFF252E3D),
                onSurfaceVariant = Color(0xFFBBC5D7),
                outline = Color(0xFF465269),
                error = Color(0xFFFFB4AB),
                errorContainer = Color(0xFF690005),
            )
        } else {
            lightColorScheme(
                primary = Color(0xFF365CCB),
                onPrimary = Color(0xFFFFFFFF),
                secondary = Color(0xFF53617A),
                background = Color(0xFFF3F5FA),
                onBackground = Color(0xFF191D27),
                surface = Color(0xFFFFFFFF),
                onSurface = Color(0xFF191D27),
                surfaceVariant = Color(0xFFE9EDF5),
                onSurfaceVariant = Color(0xFF566174),
                outline = Color(0xFFD3DAE7),
                error = Color(0xFFBA1A1A),
                errorContainer = Color(0xFFFFDAD6),
            )
        },
        content = content,
    )
}

/** Hide the status bar for an edge-to-edge official Web UI; keep navigation bar available. */
internal fun configureImmersiveStatusBar(window: Window) {
    // Do not let the decor view reserve a blank status-bar strip when the bar is hidden.
    // Compose adds back only navigation-bar insets at the AppRoot boundary.
    WindowCompat.setDecorFitsSystemWindows(window, false)
    if (android.os.Build.VERSION.SDK_INT >= 30) {
        window.insetsController?.let { controller ->
            controller.hide(AndroidWindowInsets.Type.statusBars())
            controller.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    } else {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        )
    }
}
