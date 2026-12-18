/**
 * EngineBus.kt — 引擎流静态桥 + 客户端编排(AppController)
 *
 * 设计思路(契约出处见行内注释):
 *   1. EngineService.state/handle 是服务实例字段(P3 EngineService.kt L223/L225), 前台服务实例
 *      无法由 UI 直接引用 —— 本桥提供静态订阅面, P3 需在 EngineService.onCreate 里补一行
 *      EngineBus.attach(this)(状态流转的镜像转发, ≤6 行; 已列 P4 §8 请终裁)。
 *   2. AppController 负责模式编排: Ubuntu 本地 = 订阅 EngineHandle(replay=1, P3 §7.1)构造
 *      EngineClient(baseUrl=handle.baseUrl, 用户名固定 opencode, 密码=handle.password);
 *      None 远程 = 读用户配置构造同款客户端(P1 §3.4 双模式共用客户端)。
 *   3. 引擎重启 → handle 重发(replay=1) → combine 重新发射 → client 重建:
 *      旧 password 随之失效, 任何代码路径都拿不到旧句柄(P3 §7.1「勿跨引擎重启缓存旧值」)。
 */
package dev.opencode.mobile.ui

import android.content.Context
import dev.opencode.mobile.engine.EngineHandle
import dev.opencode.mobile.engine.EngineService
import dev.opencode.mobile.engine.EngineState
import dev.opencode.mobile.engine.OpenCodeUpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

/** 引擎流静态桥: P3 集成点 = EngineService.onCreate 调用 attach(this) */
object EngineBus {
    /** 镜像 EngineService.state(P3 L223): STOPPED/INSTALLING/STARTING/READY/FAILED 状态卡渲染 */
    val state = MutableStateFlow<EngineState>(EngineState.Stopped)
    val updateState = MutableStateFlow<OpenCodeUpdateState>(OpenCodeUpdateState.Idle)

    /**
     * 镜像 EngineService.handle(replay=1): UI 任意时刻订阅可得最近句柄(P3 §7.1)。
     * 类型带 nullable —— 引擎停止/崩溃/启动失败时服务侧会 emit null, 这里必须原样转发,
     * 否则 AppController 会一直用指向已死端口的 baseUrl 构造 client, WebView 只表现为一直失败。
     */
    val handle = MutableSharedFlow<EngineHandle?>(replay = 1, extraBufferCapacity = 1)

    private val mirrorScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mirrorJob: Job? = null

    /** P3 需在 EngineService.onCreate 调用; 重复 attach 以最新服务实例为准(服务重建自愈) */
    fun attach(service: EngineService) {
        mirrorJob?.cancel()
        mirrorJob = mirrorScope.launch {
            launch { service.state.collect { state.value = it } }
            launch { service.handle.collect { handle.tryEmit(it) } }
        }
    }
}

/** 引擎状态卡文案(P1 §5.3 状态机, 五态逐字) */
internal fun engineStateText(s: EngineState): String = when (s) {
    is EngineState.Stopped -> "引擎已停止"
    is EngineState.Installing -> "快照安装中: ${s.progress}"
    is EngineState.Starting -> "引擎启动中: ${s.mode} 模式 · 端口 ${s.port}"
    is EngineState.Ready -> "引擎就绪 · opencode ${s.ocVersion} @ 127.0.0.1:${s.port}"
    is EngineState.Failed -> "引擎失败: ${s.reason}(诊断与 None 远程引导见设置页)"
}

/**
 * 客户端编排器。client 流 = combine(引擎模式, 远程配置, EngineHandle):
 *   - MODE_LOCAL: handle 就绪(READY)才产出 client; 引擎重启 password 轮换 → 自动重建(P3 §7.1)
 *   - MODE_NONE : 按用户配置产出 client, 与本地引擎状态解耦(M2-3)
 * client 实例变化即"凭据变化"信号: 官方 V2 Web UI 由 WebView 承载, 本类只负责把可用的
 * 凭据交给上层; 原生聊天层已移除(见下)。
 */
class AppController(context: Context, val scope: CoroutineScope) {
    private val appCtx = context.applicationContext
    private val uiPrefs = appCtx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)

    val engineMode = MutableStateFlow(uiPrefs.getString(KEY_MODE, MODE_LOCAL) ?: MODE_LOCAL)
    val webViewScale = MutableStateFlow(
        OfficialWebViewport.clamp(
            uiPrefs.getFloat(KEY_WEBVIEW_SCALE, OfficialWebViewport.DEFAULT_SCALE)
        )
    )
    private val remote = MutableStateFlow(loadRemote())

    /** None 模式远程配置; 密码不进本类(仅 KeyVault 密文槽, P1 §3.4/M2-5) */
    data class RemoteCfg(val url: String, val user: String, val hasPassword: Boolean)

    private fun loadRemote(): RemoteCfg = RemoteCfg(
        url = uiPrefs.getString(KEY_REMOTE_URL, "").orEmpty(),
        user = uiPrefs.getString(KEY_REMOTE_USER, "").orEmpty(),
        hasPassword = KeyVault.has(appCtx, KeyVault.REMOTE_ID),
    )

    /** handle 流转 nullable: 引擎未 READY 或已停止/失败时为 null(SharedFlow 无首发值时 combine 不发射的对策) */
    private val handleOrNull: Flow<EngineHandle?> =
        EngineBus.handle.onStart { emit(null) }

    val client: StateFlow<EngineClient?> = combine(engineMode, remote, handleOrNull) { mode, cfg, handle ->
        Triple(mode, cfg, handle)
    }.transform { (mode, cfg, handle) ->
        when (mode) {
            MODE_NONE -> {
                // Only build a client for a usable remote URL; malformed or cleartext
                // remote endpoints are rejected instead of silently pairing over HTTP.
                val validated = validateRemoteUrl(cfg.url)
                if (validated == null) {
                    emit(null)
                } else {
                    // AndroidKeyStore decrypts can block on hardware-backed keys; never do
                    // that on the Main dispatcher that drives this flow.
                    val secret = withContext(Dispatchers.IO) {
                        KeyVault.get(appCtx, KeyVault.REMOTE_ID) ?: ""
                    }
                    emit(
                        EngineClient(
                            baseUrl = validated,                          // P1 §3.4: 远程必须 https
                            // 用户配置的用户名; 留空回落到 opencode(与服务端默认一致)。
                            username = cfg.user.ifBlank { DEFAULT_USER },
                            password = secret,
                            scope = scope,
                        )
                    )
                }
            }
            else -> emit(
                handle?.let {
                    // P1 §3.4/P3 §7.1: 本地引擎用户名固定 opencode, 密码 = 本轮 EngineHandle.password
                    EngineClient(baseUrl = it.baseUrl, username = DEFAULT_USER, password = it.password, scope = scope)
                }
            )
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    /** 保存 None 远程配置(密码走 KeyVault 密文, P2-5); 保存即触发 client 重建 */
    suspend fun saveRemote(url: String, user: String, password: String?) {
        val normalized = validateRemoteUrl(url)
            ?: throw IllegalArgumentException("远程地址必须是合法的 https URL")
        if (password != null && password.isNotBlank()) {
            // AndroidKeyStore encryption can block; keep it off the caller (Main) thread.
            withContext(Dispatchers.IO) {
                KeyVault.put(appCtx, KeyVault.REMOTE_ID, password)
            }
        }
        uiPrefs.edit().putString(KEY_REMOTE_URL, normalized).putString(KEY_REMOTE_USER, user.trim()).apply()
        remote.value = loadRemote()
    }

    /** Persist the official Web UI iframe scale; zoom updates do not restart pairing. */
    fun setWebViewScale(scale: Float) {
        val safeScale = OfficialWebViewport.clamp(scale)
        uiPrefs.edit().putFloat(KEY_WEBVIEW_SCALE, safeScale).apply()
        webViewScale.value = safeScale
    }

    /** 切换引擎模式(P1: Ubuntu 本地 / None 远程) */
    fun setEngineMode(mode: String) {
        uiPrefs.edit().putString(KEY_MODE, mode).apply()
        engineMode.value = mode
    }

    companion object {
        /**
         * Remote (None mode) servers must be reached over TLS: the pairing code and the
         * resulting browser session cookie are credentials, and Basic Auth is sent on every
         * request. Cleartext http is therefore rejected for non-loopback hosts.
         * Returns the normalized base URL, or null when unusable.
         */
        internal fun validateRemoteUrl(raw: String): String? {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return null
            val uri = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return null
            val host = uri.host
            if (host.isNullOrBlank() || uri.rawQuery != null || uri.rawFragment != null) return null
            if (uri.rawAuthority.orEmpty().contains('@')) return null
            val loopback = host == "127.0.0.1" || host == "localhost" || host == "::1"
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && !(scheme == "http" && loopback)) return null
            return trimmed
        }

        const val UI_PREFS = "ui_settings"
        const val KEY_MODE = "engine_mode"       // "local" | "none"
        const val KEY_REMOTE_URL = "remote_url"  // None 模式地址(非机密, 明文可存)
        const val KEY_REMOTE_USER = "remote_user"
        const val KEY_WEBVIEW_SCALE = "webview_scale"
        const val MODE_LOCAL = "local"           // P1: Ubuntu 本地引擎(proot + opencode serve)
        const val MODE_NONE = "none"             // P1: None 远程模式(用户配置 http(s)://host[:port])
        /** V2 Basic Auth 默认用户名; 本地引擎固定用它, None 模式在用户留空时回落到它 */
        const val DEFAULT_USER = "opencode"
    }
}
