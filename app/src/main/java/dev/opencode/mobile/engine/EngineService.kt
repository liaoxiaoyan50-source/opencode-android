/**
 * EngineService.kt — 本地 Ubuntu 引擎(proot + opencode serve)前台服务编排
 *
 * 设计思路(P1 §5.3 输入摘要 → 逐项落地, 契约出处见行内注释):
 *   1. 引擎生命周期 = Foreground Service 生命周期。UI 通过 EngineService.start()/stop()
 *      控制, 状态经 state(EngineState) 广播给 Compose 层; EngineHandle{baseUrl, password,
 *      ocVersion} 是 UI 层唯一对接句柄(P1 §3.4/§5.3)。
 *   2. ExecCompat 探测(P1 §3.2 C2):
 *        L1  — 对 rootfs 内 /usr/bin/env 做快速探测: 0→DIRECT; EACCES 且外置 Loader 可执行→DIRECT+PROOT_LOADER;
 *              只有 Loader 不可用时才 QEMU; 新规则结果写入 .exec-mode-v2 并废弃旧缓存。
 *        L2  — 启动自愈: 健康检查 60s 超时且本轮从未 READY → 读 engine.log 尾部 4KB →
 *              命中特征串(P1 §3.2 四条 + P2b §6 正面 7 条; 负面样例 "can't sanitize binding"
 *              强制排除防误判) → 删 .exec-mode-v2 + 清 PROOT_TMP_DIR → 强制 QEMU 重试一次 →
 *              仍失败进 FAILED 终态(诊断报告 + None 远程模式引导文案)。
 *   3. 启动参数(P1 §3.6 C6): 端口 49375..49435 探测首个空闲口; env -i 全量注入 guest 环境
 *      变量; 健康检查 GET /api/info 指数退避 300ms 起上限 2s, 总超时 60s。
 *   4. 保活(P1 D8): Foreground Service(dataSync) + PARTIAL WakeLock(上限 6h 可配) +
 *      崩溃守护退避 30s→1m→2m、10 分钟窗内 3 连败进 FAILED 终态(冻结参数)。
 *   5. 安全红线: 引擎仅绑 127.0.0.1; Basic Auth 口令 = SecureRandom 32 位小写 hex(P1 §3.4),
 *      仅经 EngineHandle 内存传递, 不落盘不进日志, 重启引擎即轮换; API Key 由 ui-layer 的
 *      Keystore 解密后经 Settings.authJsonProvider 内存回调提供(引擎层不落明文)。
 *
 * 依赖: OkHttp / Kotlinx-Coroutines / SnapshotInstaller(同包)。
 * 变量说明: 字段级注释见各定义; 常量级冻结参数见 companion object。
 */
package dev.opencode.mobile.engine

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.opencode.mobile.ui.EngineBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

// ─────────────────────────── 状态与模式(P1 §5.3 状态机) ───────────────────────────

/** STOPPED → INSTALLING → STARTING → READY / FAILED(状态机图见 P3 文档 §2) */
sealed class EngineState {
    data object Stopped : EngineState()
    data class Installing(val progress: InstallProgress) : EngineState()
    data class Starting(val mode: ExecMode, val port: Int) : EngineState()
    data class Ready(val port: Int, val ocVersion: String) : EngineState()
    data class Failed(val reason: String, val diagnostics: String) : EngineState()
}

/** ExecCompat 探测结论(P1 §3.2 C2 枚举, 逐字定稿) */
enum class ExecMode { DIRECT, QEMU }

/**
 * 引擎运行句柄: UI 层据此构造 EngineClient(baseUrl + Basic Auth 用户名固定 opencode)。
 * password 生命周期 = 引擎进程生命周期, 重启引擎即轮换, 不落盘(P1 §3.4)。
 */
data class EngineHandle(val baseUrl: String, val password: String, val ocVersion: String)

// ─────────────────────────── ExecCompat(P1 §3.2 C2) ───────────────────────────

object ExecCompat {

    private const val CACHE_FILE = ".exec-mode-v2"   // 新的 Loader-aware 探测规则; 禁止沿用旧 QEMU 缓存
    private const val LEGACY_CACHE_FILE = ".exec-mode"
    private const val DIAG_FILE = ".exec-mode.diag"  // 最近一次 L1 判定依据(诊断报告引用)

    /**
     * L1 探测(带缓存)。缓存命中 → 启动零探测开销; 缓存损坏 → 视为无缓存重探。
     * 探测与 proot 内行为等价的依据: SELinux 对 execve 的拦截先于 ptrace(P1 §3.2)。
     */
    fun detect(rootfs: File, nativeDir: String, filesDir: File): ExecMode {
        // v1 缓存把 raw execve(EACCES) 直接记成 QEMU；新版本已改为优先使用
        // nativeLibraryDir 中的外置 PRoot Loader。升级后必须废弃旧结论，不能沿用旧 QEMU。
        runCatching { File(filesDir, LEGACY_CACHE_FILE).delete() }
        val cache = File(filesDir, CACHE_FILE)
        if (cache.exists()) {
            val cached = runCatching { ExecMode.valueOf(cache.readText().trim()) }.getOrNull()
            if (cached != null) return cached
            cache.delete() // 缓存内容非法 → 视为无缓存
        }
        val externalLoader = File(nativeDir, PROOT_LOADER_FILE)
        val hasExternalLoader = externalLoader.isFile && externalLoader.canExecute()
        val r = runProbe(rootfs, hasExternalLoader)
        writeDiag(filesDir, r.diagnostic)
        runCatching { cache.writeText(r.mode.name) } // 落盘失败不阻断启动
        return r.mode
    }

    /** 清缓存重探测(P1 §3.2: 设置页「重新探测」入口, ROM 升级后用户可自愈) */
    fun reprobe(rootfs: File, nativeDir: String, filesDir: File): ExecMode {
        clearCache(filesDir)
        return detect(rootfs, nativeDir, filesDir)
    }

    /** 清除探测缓存(L2 自愈处置第 1 步也复用本方法) */
    fun clearCache(filesDir: File) {
        File(filesDir, CACHE_FILE).delete()
        File(filesDir, LEGACY_CACHE_FILE).delete()
    }

    /** 最近一次 L1 探测诊断(FAILED 诊断报告引用) */
    fun readDiag(filesDir: File): String =
        runCatching { File(filesDir, DIAG_FILE).readText() }.getOrDefault("(无探测诊断)")

    private fun writeDiag(filesDir: File, text: String) {
        runCatching {
            File(filesDir, DIAG_FILE).writeText(
                "[${java.time.LocalDateTime.now().withNano(0)}] $text\n")
        }
    }

    /** L1 探测结果: 模式 + 判定依据(诊断) */
    private data class ProbeResult(val mode: ExecMode, val diagnostic: String)

    /**
     * L1 探测本体 — 逐步骤判定契约: P1 §3.2 L1 表(决策表可视化见 P3 文档 §3.1)。
     * 步骤1: {rootfs}/usr/bin/env 不存在 → QEMU + 诊断
     * 步骤2: File.setExecutable(true)
     * 步骤3: ProcessBuilder(env, --version), 5 秒超时
     * 步骤4a: 退出码 0 → DIRECT
     * 步骤4b: EACCES 且 nativeLibraryDir 外置 PRoot Loader 可执行 → DIRECT(由 PRoot Loader 加载 guest ELF);
     *         仅外置 Loader 不可用时才 QEMU。原始 ProcessBuilder 探测不代表 PRoot Loader 的执行能力。
     * 步骤4c: 其他异常(超时/崩溃/非 0 退出) → QEMU(安全兜底) + 诊断记录
     */
    private fun runProbe(rootfs: File, hasExternalLoader: Boolean): ProbeResult {
        // 步骤 1
        val env = File(rootfs, "usr/bin/env")
        if (!env.exists()) {
            return ProbeResult(ExecMode.QEMU,
                "L1 步骤1: ${env.absolutePath} 不存在 → QEMU(快照异常, 直接走兜底模式)")
        }
        // 步骤 2
        runCatching { env.setExecutable(true) }
            .onFailure {
                return ProbeResult(ExecMode.QEMU,
                    "L1 步骤2: setExecutable 失败: ${it.message} → QEMU")
            }
        // 步骤 3
        val proc = try {
            ProcessBuilder(env.absolutePath, "--version")
                .redirectErrorStream(true).start()
        } catch (e: Exception) {
            return if (isPermissionDenied(e)) {
                // raw ProcessBuilder exec 与 PRoot 内部执行不是同一条路径。
                // PRoot 从 nativeLibraryDir 启动外置 Loader，再由 Loader 映射 rootfs ELF；
                // 因此 raw exec 的 EACCES 不应在 Loader 可用时强制进入同架构 QEMU。
                val mode = execModeAfterPermissionDenied(hasExternalLoader)
                ProbeResult(
                    mode,
                    if (hasExternalLoader) {
                        "L1 步骤4b: raw exec 被 SELinux 拒绝；外置 PRoot Loader 可执行，使用 DIRECT + PROOT_LOADER"
                    } else {
                        "L1 步骤4b: exec 被拒(${e.message}) 且外置 PRoot Loader 不可用 → QEMU 兜底"
                    },
                )
            } else {
                // 步骤 4c
                ProbeResult(ExecMode.QEMU,
                    "L1 步骤4c: exec 异常: $e → QEMU(安全兜底)")
            }
        }
        try {
            return when {
                !proc.waitFor(5, TimeUnit.SECONDS) ->          // 步骤 4c: 超时
                    ProbeResult(ExecMode.QEMU, "L1 步骤4c: 执行超时(>5s) → QEMU(安全兜底)")
                proc.exitValue() == 0 ->                        // 步骤 4a
                    ProbeResult(ExecMode.DIRECT, "L1 步骤4a: 退出码 0 → DIRECT")
                else ->                                          // 步骤 4c: 非 0 退出
                    ProbeResult(ExecMode.QEMU,
                        "L1 步骤4c: 退出码 ${proc.exitValue()} → QEMU(安全兜底)")
            }
        } finally {
            proc.destroyForcibly()
        }
    }

    /** 异常链(含 cause, 最深 5 层防环)中是否含 EACCES / "Permission denied"(P1 §3.2 步骤4b) */
    private fun isPermissionDenied(e: Throwable): Boolean =
        generateSequence(e) { it.cause }.take(5)
            .mapNotNull { it.message }
            .any { m -> m.contains("EACCES", ignoreCase = true) ||
                      m.contains("Permission denied", ignoreCase = true) }
}

// ─────────────────────────── 设置桥(骨架引用点, 最小实现) ───────────────────────────

/**
 * 设置桥: 骨架 buildProotCommand()/writeAuthStub() 引用的 Settings 在 code/ 中无源文件,
 * 为满足「完整可编译」在此补最小实现; ui-layer 可整体替换或按需改写来源。
 *
 *  - proxy()        : 用户代理地址(非机密), 读 SharedPreferences, 设置页写 "proxy" 键。
 *  - authJson()     : auth.json 注入内容 —— 机密(M2-5: API Key 仅存 Keystore 加密 prefs,
 *                     dumpsys/文件系统无明文), 引擎层不落盘; ui-layer 在 startEngine 前
 *                     设置 [authJsonProvider] 内存回调, 未配置 Provider 时默认 "{}"。
 *  - wakeLockHours(): 保活时长(小时), 默认 6 = P1 D8 上限, 设置页可配(1..24 收敛)。
 */
object Settings {
    /** 由 ui-layer 注入; 返回 auth.json 文件文本(仅内存, 不落盘不进日志) */
    var authJsonProvider: (Context) -> String = { "{}" }

    fun proxy(context: Context): String = prefs(context).getString("proxy", "").orEmpty()

    fun authJson(context: Context): String =
        runCatching { authJsonProvider(context) }.getOrDefault("{}")

    fun wakeLockHours(context: Context): Int = prefs(context).getInt("wake_lock_hours", 6)

    /**
     * lite 变体快照下载的镜像前缀(P0-3)。留空则用 [SnapshotSource.DEFAULT_BASE]。
     * 国内网络可设置为 ghproxy 类镜像以加速; 非机密, 明文存 prefs。
     */
    fun snapshotMirror(context: Context): String = prefs(context).getString("snapshot_mirror", "").orEmpty()

    private fun prefs(context: Context) =
        context.getSharedPreferences("engine_settings", Context.MODE_PRIVATE)
}

// ─────────────────────────── 服务本体 ───────────────────────────

class EngineService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()

    // 引擎状态流: Compose 层订阅渲染(会话页顶部状态卡)
    val state = MutableStateFlow<EngineState>(EngineState.Stopped)
    // 引擎就绪句柄流: replay=1 保证 UI 任意时刻订阅都能拿到最近一次句柄(EngineHandle 为唯一对接句柄)。
    // 类型带 nullable: 引擎停止/启动失败时必须 emit null 收回句柄, 否则 UI 会继续用一个已死端口的
    // baseUrl + 已轮换的旧口令去连, 表现为「WebView 一直转圈/一直 401」而没有任何提示。
    val handle = MutableSharedFlow<EngineHandle?>(replay = 1, extraBufferCapacity = 1)

    // ——— 核心字段 ———
    @Volatile private var engineProcess: Process? = null      // proot 子进程句柄
    private var engineJob: Job? = null              // 守护协程(bootSequence → superviseEngine)
    // Every explicit stop bumps this; the IO supervisor checks it after blocking starts so a
    // process that was launched concurrently with stopEngine() is never left behind.
    private val stopGeneration = java.util.concurrent.atomic.AtomicLong(0)
    private var updateJob: Job? = null
    @Volatile private var updateInProgress = false
    private var pendingUpdateBackup: File? = null
    private var currentPort = 0                     // 本轮端口(49375..49435 内探测)
    private var currentMode = ExecMode.DIRECT       // 当前生效的执行模式(诊断引用)
    private var enginePassword = ""                 // 本轮 Basic Auth 口令(随机, 仅内存)
    @Volatile private var webUsesRootChroot = false
    private var webRootChrootStatus = "尚未检测"
    private var wakeLock: PowerManager.WakeLock? = null
    private val attemptHistory = mutableListOf<String>() // ExecMode 尝试历史(诊断报告字段, P1 §3.2)

    private val installer by lazy { SnapshotInstaller(this) }
    private val rootfs get() = installer.rootfsDir                       // P1 §3.5: files/rootfs
    private val workspace: File get() = File(getExternalFilesDir(null), "workspace") // P1 §3.5: 外部私有工作区
    private val nativeDir: String get() = applicationInfo.nativeLibraryDir  // P1 §3.5: 唯一可执行区
    private val authDir: File get() = File(filesDir, "oc-auth")          // P1 §3.5: 配置注入目录
    // PRoot 普通临时文件目录。可执行 loader 单独随 APK 放在 nativeLibraryDir，
    // 不得释放到这里（Android untrusted_app 的 W^X 策略禁止从 app-writable cache exec）。
    private val prootTmpDir: File get() = File(cacheDir, "proot")
    private val engineLog by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BoundedLogFile(File(filesDir, "engine.log"), maxBytes = LOG_CAP_BYTES)
    }

    // ── Service 入口 ─────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        EngineBus.attach(this) // P4 §8 静态桥: state/handle 镜像转发至 ui 层(重复 attach 以最新实例自愈)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startForegroundAndEngine()
            ACTION_STOP   -> stopEngine("用户停止")
            ACTION_UPDATE_ENGINE -> updateOpenCode(intent)
            // START_STICKY 被系统回收重建时 intent 为 null: 必须先 startForeground
            // (否则 ~5s 内 ForegroundServiceDidNotStartInTimeException 崩溃),
            // 并自动拉起引擎(快照已就绪则秒级进 Starting, 兼顾 M1-3 恢复语义)
            null          -> startForegroundAndEngine()
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        appendEngineNote("[${now()}] [service] 前台服务超时(startId=$startId, type=$fgsType)，停止引擎")
        stopEngine("前台服务超时")
        super.onTimeout(startId, fgsType)
    }

    override fun onDestroy() {
        stopGeneration.incrementAndGet()
        // 先杀引擎进程，再恢复尚未提交的更新备份，避免更新版进程继续使用已回滚文件。
        killQuietly(engineProcess)
        engineProcess = null
        // onDestroy runs on the main thread: schedule the su-based cleanup instead of blocking it.
        if (webUsesRootChroot) cleanUpStaleRootChrootServers(waitForCompletion = false)
        pendingUpdateBackup?.let { backup ->
            runCatching { OpenCodeBinaryInstaller.rollbackPrevious(rootfs, backup) }
        }
        pendingUpdateBackup = null
        wakeLock?.takeIf { it.isHeld }?.release()
        scope.cancel()
        super.onDestroy()
    }

    // ── 启动编排 ─────────────────────────────────────────────────

    private fun startForegroundAndEngine() {
        // startForegroundService() requires startForeground() before any early return.
        startAsForeground()
        if (updateInProgress) return
        if (engineJob?.isActive == true) return // 防重复启动(服务重建/重复点击)
        engineJob = scope.launch { bootSequence() }
    }

    /** 启动编排: 快照就绪 → oc-auth 注入 → PROOT_TMP_DIR 就绪 → L1 选模式 → 守护循环 */
    private suspend fun bootSequence(reason: EngineBootReason = EngineBootReason.APP_STARTUP) {
        // [P1-1 修复] 顶层异常收口。此前 allocatePort() 抛出的 IllegalStateException 会
        // 逃逸出 bootSequence → scope.launch → 被 SupervisorJob 默认处理器吞掉 →
        // state 永久停在 Starting, 不进 FAILED, 无诊断报告, 前台服务成为僵尸。
        try {
            bootSequenceInner(reason)
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t // 协作式取消不吞
            appendEngineNote("[${now()}] [FATAL] bootSequence 未预期异常: ${t.javaClass.simpleName}: ${t.message}")
            fail("引擎启动异常: ${t.javaClass.simpleName}", buildDiagnostics(currentMode))
        }
    }

    private suspend fun bootSequenceInner(reason: EngineBootReason) {
        // Probe the Web backend and reap leftover root-chroot servers BEFORE any snapshot
        // directory is renamed or deleted below. force-stopping the app and installing an App
        // upgrade terminate THIS process but not the root-owned `su` server child, which keeps
        // the CURRENT rootfs mounted. If cleanup ran later (after install), install() would
        // already have renamed the live rootfs to rootfs.old and then partially deleted it —
        // dropping the app-owned web-server.owner marker — so the stale server could never be
        // identified again and would leak forever from a half-deleted tree. Running it first
        // also lets us abort before mutating the rootfs when root is granted but chroot is not.
        val rootCapabilities = probeWebChrootCapabilities(timeoutSeconds = 20)
        val rootProbeTimedOut = rootCapabilities.diagnostic?.contains("探测超时") == true
        if (!rootCapabilities.available && (rootCapabilities.isRoot || rootProbeTimedOut)) {
            return fail(
                "KernelSU Root Chroot 不可用，已阻止降级到 PRoot",
                rootCapabilities.statusMessage + "\n" +
                    "检测到真实 UID 0，但无法建立并验证独立 mount namespace；为避免 Web Bash 再次以普通 Android UID 运行，本次启动已停止。",
            )
        }
        webUsesRootChroot = rootCapabilities.available
        webRootChrootStatus = if (webUsesRootChroot) {
            "KernelSU BusyBox unshare 已创建并通过独立 mount namespace、Root capabilities 和临时挂载验证。"
        } else {
            rootCapabilities.statusMessage
        }
        if (webUsesRootChroot) {
            currentMode = ExecMode.DIRECT
            appendEngineNote(
                "[${now()}] [preflight] WEB_BACKEND=KERNELSU_ROOT_CHROOT uid=0 " +
                    "CapEff=${rootCapabilities.effectiveCapabilitiesHex ?: "unknown"}"
            )
            // The owner marker still lives in the current rootfs at this point, so this
            // reliably reaps any server left running by a force-stop or a previous App process.
            cleanUpStaleRootChrootServers(waitForCompletion = true)
        }

        // Restore/clean any interrupted rootfs directory swap before CLI rollback or install checks.
        runCatching { installer.recoverInterruptedInstall() }
            .onFailure { return fail("快照恢复失败", it.stackTraceToString()) }

        // Only after recovery has settled does a leftover rootfs.old* become a genuine, dead
        // backup. Reclaim it with root (the app UID cannot unlink the root-owned chroot cache,
        // so every upgrade would otherwise leak ~474 MiB). Guard on a ready current rootfs so
        // we never remove a backup that recovery still needs.
        if (webUsesRootChroot && installer.installedVersion() != null) {
            purgeStaleBackupsWithRoot()
        }

        // 进程被系统直接杀掉时 onDestroy 可能不会运行；遗留备份代表 CLI 更新尚未提交。
        if (shouldRecoverPendingCliUpdate(reason) && OpenCodeBinaryInstaller.recoverPendingUpdate(rootfs)) {
            // A previous in-process update may have left this reference in a surviving Service.
            // Once the backup is consumed, clear it so onDestroy cannot try to roll it back again.
            pendingUpdateBackup = null
            appendEngineNote("[${now()}] [update] 检测到未提交更新备份，已回滚旧 CLI")
        }
        // 步骤1: 快照就绪。判定含「是否需要升级」(P0-4 修复): 此前只判 installedVersion()==null,
        //        从不比对 bundled manifest 的 snapshotVersion, App 升级带来新快照时旧 rootfs 永不替换,
        //        P6 M3-2 验收项不可能通过。
        val bundled = readBundledManifest()
        // [P1 minAppVersion] 快照要求的最低 App 版本校验(P1 §3.1 / M3-6): 旧 App 不得
        // 安装/下载不兼容的新快照, 直接阻断并引导升级。判定抽到 EngineLogic(可纯测)。
        if (bundled != null && isBlockedByMinAppVersion(appVersionName(), bundled)) {
            return fail("需升级 App",
                "快照(oc ${bundled.ocVersion})要求 App ≥ ${bundled.minAppVersion}, " +
                    "当前 App ${appVersionName()}。请升级 App 后再启动本地引擎(P1 §3.1)。")
        }
        val installed = installer.installedVersion()
        val needsInstall = needsSnapshotInstall(
            installedVersion = installed,
            bundled = bundled,
            installedSha256 = installer.installedSha256(),
            installedEngineSha256 = installer.installedEngineSha256(),
        )
        if (needsInstall) {
            if (installed != null && bundled != null) {
                appendEngineNote(
                    "[${now()}] 快照版本更新: 已装 $installed → 目标 ${bundled.snapshotVersion}, 执行升级(保留会话库)"
                )
            }
            val manifest = bundled
                ?: return fail("无可用快照",
                    "assets/snapshot/manifest.json 缺失或 schemaVersion!=1(P1 §3.1: 需升级 App)")
            runCatching { installSnapshot(manifest) }
                .onFailure { return fail("快照安装失败", it.stackTraceToString()) }
            // install() renamed the previous rootfs to rootfs.old and only best-effort deleted
            // it as the app UID, which cannot unlink the root-owned chroot cache. Reclaim the
            // freshly created backup with root now that the new rootfs is committed.
            if (webUsesRootChroot && installer.installedVersion() != null) {
                purgeStaleBackupsWithRoot()
            }
        }

        // 步骤2: oc-auth 注入目录写入(P1 §3.5 配置唯一写入者原则: App 是 auth.json 与
        //        opencode.json 的唯一写入者; 该目录 bind 到 guest /root/.config/opencode)
        runCatching { writeOcAuth() }
            .onFailure { return fail("oc-auth 注入失败", it.stackTraceToString()) }

        // PRoot remains the compatibility backend only when the device cannot prove UID 0 +
        // private mounts. The probe and webUsesRootChroot were resolved at the top of this
        // function, before any rootfs mutation, so here we only handle the fallback setup.
        if (!webUsesRootChroot) {
            appendEngineNote(
                "[${now()}] [preflight] WEB_BACKEND=PROOT_FALLBACK root_chroot_unavailable=" +
                    webRootChrootStatus.replace('\n', ' ')
            )

            // Android W^X compatibility: PRoot's external loader must be in nativeLibraryDir.
            val externalLoader = File(nativeDir, PROOT_LOADER_FILE)
            if (!externalLoader.isFile || !externalLoader.canExecute()) {
                return fail(
                    "PRoot 外置 Loader 缺失或不可执行",
                    "期望路径: ${externalLoader.absolutePath}\n" +
                        "exists=${externalLoader.exists()}, isFile=${externalLoader.isFile}, " +
                        "canRead=${externalLoader.canRead()}, canExecute=${externalLoader.canExecute()}\n" +
                        "请重新安装包含 libproot-loader.so 的 Full APK；不能从 cache 临时解包 loader。",
                )
            }
            appendEngineNote(
                "[${now()}] [preflight] PROOT_LOADER=${externalLoader.absolutePath} " +
                    "exists=true executable=true"
            )

            // PROOT_TMP_DIR only stores ordinary temporary files, never executable loaders.
            runCatching {
                if (!prootTmpDir.isDirectory && !prootTmpDir.mkdirs()) {
                    error("mkdirs 返回 false: ${prootTmpDir.absolutePath}")
                }
                check(prootTmpDir.isDirectory) { "不是目录: ${prootTmpDir.absolutePath}" }
                check(prootTmpDir.canWrite()) { "不可写: ${prootTmpDir.absolutePath}" }
                val probe = File.createTempFile("proot-preflight-", ".tmp", prootTmpDir)
                check(probe.delete()) { "无法删除临时探针文件: ${probe.absolutePath}" }
            }.onFailure {
                return fail("PRoot 临时目录不可用", it.stackTraceToString())
            }
            appendEngineNote("[${now()}] [preflight] PROOT_TMP_DIR=${prootTmpDir.absolutePath} writable=true")

            currentMode = ExecCompat.detect(rootfs, nativeDir, filesDir)
            if (currentMode == ExecMode.QEMU) {
                probeQemuHostBinary()?.let { return fail("QEMU 宿主程序自检失败", it) }
            }
        }

        // 步骤5: 本轮 Basic Auth 口令(P1 §3.4: SecureRandom 32 位小写 hex, 仅内存, 重启即轮换)
        enginePassword = randomToken(32)

        // 步骤6: 拉起守护循环(L2 自愈 + D8 崩溃退避)
        superviseEngine(currentMode)
    }

    /**
     * 安装快照(P0-3: 补全 lite 链路)。
     *   - full 变体: tar 内嵌 assets → 直接读 assets 安装。
     *   - lite 变体: 无 tar → 按 manifest 从 GitHub Release 下载 → SHA-256 校验 → 安装。
     * 两路最终都汇聚到 SnapshotInstaller.install(SHA-256 → 解压 → 原子 rename)。
     */
    private suspend fun installSnapshot(manifest: SnapshotManifest) {
        val engineFileName = manifest.engineFile
            ?: throw IllegalStateException("manifest 缺少 engineFile：需要独立的 OpenCode V2 二进制资产")
        val engineSha256 = manifest.engineSha256
            ?: throw IllegalStateException("manifest 缺少 engineSha256：拒绝安装未校验的 V2 二进制")
        require(manifest.engineSize > 0) { "manifest engineSize 无效" }

        val hasBundledAssets = runCatching {
            assets.open(SNAPSHOT_ASSET).close()
            assets.open(ENGINE_ASSET).close()
            true
        }.getOrDefault(false)

        val downloaded = mutableListOf<File>()
        try {
            val rootfsFile: File?
            val openRootfs: () -> java.io.InputStream
            val openEngineArchive: () -> java.io.InputStream

            if (hasBundledAssets) {
                rootfsFile = null
                openRootfs = SnapshotInstaller.fromAssets(this@EngineService, SNAPSHOT_ASSET)
                openEngineArchive = SnapshotInstaller.fromAssets(this@EngineService, ENGINE_ASSET)
            } else {
                // lite: rootfs 与官方 OpenCode 二进制包分开下载、分别校验。
                val base = Settings.snapshotMirror(this).ifBlank { SnapshotSource.DEFAULT_BASE }
                val dlClient = OkHttpClient.Builder()
                    .connectTimeout(15, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.SECONDS) // 大文件下载: 不设读超时
                    .build()
                val downloader = LiteSnapshotDownloader(dlClient)
                val downloadDir = File(cacheDir, "snapshot-dl")

                suspend fun fetchAsset(asset: SnapshotManifest): File {
                    val url = SnapshotSource.urlFor(base, asset.releaseTag, appVersionName(), asset.file)
                    appendEngineNote("[${now()}] [lite] 下载资产: $url")
                    return downloader.download(url, asset, downloadDir) { rb, tb ->
                        state.value = EngineState.Installing(InstallProgress.Verifying(rb, tb))
                    }.also { downloaded += it }
                }

                state.value = EngineState.Installing(InstallProgress.Verifying(0, manifest.size))
                rootfsFile = fetchAsset(manifest)
                val engineManifest = manifest.copy(
                    file = engineFileName,
                    sha256 = engineSha256,
                    size = manifest.engineSize,
                )
                state.value = EngineState.Installing(InstallProgress.Verifying(0, manifest.engineSize))
                val engineArchiveFile = fetchAsset(engineManifest)
                openRootfs = SnapshotInstaller.fromDownload(rootfsFile)
                openEngineArchive = SnapshotInstaller.fromDownload(engineArchiveFile)
            }

            installer.install(
                openStream = openRootfs,
                totalBytes = rootfsFile?.length() ?: -1L,
                manifest = manifest,
                beforeCommit = { stagingRoot ->
                    // The old rootfs remains untouched until both the rootfs tar and the
                    // separately checksummed official engine binary are installed.
                    OpenCodeBinaryInstaller.install(stagingRoot, openEngineArchive, engineSha256)
                },
                onProgress = { state.value = EngineState.Installing(it) },
            )
        } finally {
            downloaded.forEach { runCatching { it.delete() } }
        }
    }

    /** App versionName(拼 lite 下载 tag 用; 发布时 tag = v{versionName}) */
    @Suppress("DEPRECATION")
    private fun appVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "0.0.0"
    }.getOrDefault("0.0.0")

    /**
     * 引擎守护循环:
     *   拉起 → 健康检查(P1 §3.6) → READY(常驻) → 进程意外退出 → 失败处理;
     *   失败处理优先级:
     *     ① L2 启动自愈(P1 §3.2, 全生命周期仅一次): 本轮从未 READY + 当前 DIRECT +
     *        日志尾部 4KB 命中特征串 → 清缓存强制 QEMU 立即重试一次 → 仍失败 → FAILED 终态;
     *     ② D8 崩溃退避(P1 D8 冻结参数): 首败立即重启(M1-3: kill -9 后 10s 内恢复 READY,
     *        调和方案已列 P3 §10 请终裁), 次败起 30s→1m→2m 退避, 10 分钟窗内 3 连败 → FAILED 终态。
     */
    private suspend fun superviseEngine(initialMode: ExecMode) {
        var mode = initialMode
        var l2 = L2State.NONE
        var qemuDiagnosticAttempted = false
        var backoffMs = BACKOFF_INITIAL_MS
        val failureTimes = ArrayDeque<Long>()   // D8: 10 分钟滑动窗失败时间戳

        while (currentCoroutineContext().isActive) {
            // 每轮重新探测端口: 探测-占用 TOCTOU 竞态 P1 §7-5 已定稿接受(绑定失败由健康检查超时兜底)
            currentPort = allocatePort()
            currentMode = mode
            recordAttempt(mode)

            state.value = EngineState.Starting(mode, currentPort)
            val traceQemu = mode == ExecMode.QEMU && qemuDiagnosticAttempted
            val generationAtStart = stopGeneration.get()
            val proc = startEngineProcess(mode, currentPort, traceQemu)
            if (!currentCoroutineContext().isActive || stopGeneration.get() != generationAtStart) {
                // stopEngine()/onDestroy() raced with the blocking start: never adopt this proc.
                killQuietly(proc)
                if (webUsesRootChroot) cleanUpStaleRootChrootServers(waitForCompletion = true)
                return
            }
            engineProcess = proc
            val logPump = pumpEngineLog(proc, mode, currentPort)

            var wasReady = false
            val version = awaitHealthy(proc)
            if (version != null) {
                if (!currentCoroutineContext().isActive) {
                    killQuietly(proc)
                    return
                }
                wasReady = true
                warnVersionDrift(version)
                failureTimes.clear()                 // 成功即重置 D8 计数与退避
                backoffMs = BACKOFF_INITIAL_MS
                if (l2 == L2State.RETRYING) l2 = L2State.DONE
                acquireWakeLock()
                state.value = EngineState.Ready(currentPort, version)
                handle.tryEmit(EngineHandle("http://127.0.0.1:$currentPort", enginePassword, version))
                proc.waitFor()                       // 常驻运行: 进程意外退出后落回失败处理
                releaseWakeLock()
                if (!currentCoroutineContext().isActive) return
                // 进程已退出: 在守护重启之前先收回句柄, 避免 UI 在这段窗口内拿旧口令重连。
                handle.tryEmit(null)
                state.value = EngineState.Starting(mode, currentPort)
                appendEngineNote("[${now()}] 引擎进程意外退出(exit=${runCatching { proc.exitValue() }.getOrDefault("?")}) → 守护重启")
            }
            if (!wasReady) {
                killQuietly(proc)
                if (webUsesRootChroot) cleanUpStaleRootChrootServers(waitForCompletion = true)
                // Drain stdout/stderr before creating a failure report or retrying;
                // otherwise the final QEMU -strace lines can be lost to a race.
                runCatching { logPump.join() }
            }

            // 首轮 QEMU 仍失败时，只追加一次带 -strace 的诊断重试。
            // trace 结果写入 engine.log，成功后不启用 syscall trace，避免长期性能开销。
            if (!wasReady && mode == ExecMode.QEMU && !qemuDiagnosticAttempted) {
                qemuDiagnosticAttempted = true
                appendEngineNote("[${now()}] [qemu-diagnostic] 首轮 QEMU 未就绪，启动一次 -strace 诊断重试")
                continue
            }
            if (!wasReady && mode == ExecMode.QEMU && qemuDiagnosticAttempted) {
                fail("QEMU 诊断重试仍失败", buildDiagnostics(mode))
                return
            }

            // —— 失败处理 ①: L2 启动自愈(P1 §3.2) ——
            // 触发条件: 健康检查 60s 超时(进程存活或退出, wasReady=false 覆盖两者)、
            // 当前 L1 结论为 DIRECT、尚未自愈过; 曾 READY 的运行期崩溃不走 L2(属 D8 范畴)
            if (!webUsesRootChroot && !wasReady && l2 == L2State.NONE && mode == ExecMode.DIRECT) {
                val hit = SelfHeal.match(readLogTail(L2_LOG_TAIL_BYTES))
                if (hit != null) {
                    l2 = L2State.RETRYING
                    ExecCompat.clearCache(filesDir)  // 处置 1: 删除 .exec-mode 缓存
                    clearProotTmpDir()               // 处置 1b: 清 PROOT_TMP_DIR loader 残留(P2b §5-3)
                    mode = ExecMode.QEMU             // 处置 2: 强制 QEMU 模式
                    appendEngineNote("[${now()}] [L2] 健康检查失败且命中自愈特征串($hit) → 判 L1 误判, 清缓存后强制 QEMU 重试一次")
                    continue                         // 立即重试, 不走退避
                }
            }
            // L2 自愈重试轮仍失败 → FAILED 终态(P1 §3.2: 「强制以 QEMU 模式重试一次 → 仍失败进 FAILED 终态」)
            if (!wasReady && l2 == L2State.RETRYING) {
                fail("L2 自愈(QEMU 降级)重试仍失败", buildDiagnostics(mode))
                return
            }

            // —— 失败处理 ②: D8 崩溃退避(冻结参数) ——
            val t = System.currentTimeMillis()
            failureTimes.addLast(t)
            while (failureTimes.isNotEmpty() && t - failureTimes.first() > FAILURE_WINDOW_MS) {
                failureTimes.removeFirst()
            }
            if (failureTimes.size >= MAX_FAILURES_IN_WINDOW) {
                fail("崩溃守护: ${FAILURE_WINDOW_MS / 60_000} 分钟窗口内 $MAX_FAILURES_IN_WINDOW 连败",
                    buildDiagnostics(mode))
                return
            }
            // 首败立即重启(M1-3: kill -9 后 10s 内恢复 READY); 次败起按 30s→1m→2m 退避
            if (failureTimes.size >= 2) {
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(BACKOFF_MAX_MS)
            }
        }
    }

    /** L2 自愈状态机: NONE(未触发) → RETRYING(强制 QEMU 重试轮) → DONE(终局, 不再触发) */
    private enum class L2State { NONE, RETRYING, DONE }

    // ── 引擎进程与健康检查 ───────────────────────────────────────

    /** 拉起 proot 子进程; PROOT_LOADER 与 PROOT_TMP_DIR 都是宿主侧环境变量，不进 guest */
    private fun startEngineProcess(mode: ExecMode, port: Int, traceQemu: Boolean = false): Process {
        if (webUsesRootChroot) return startRootChrootEngineProcess(port)
        val process = ProcessBuilder(buildProotCommand(mode, port, traceQemu))
            .redirectErrorStream(true)
            .apply {
                // The external loader is stored in nativeLibraryDir (APK jniLibs extraction),
                // the only app-owned directory Android permits to exec under W^X.
                val processEnvironment = environment()
                processEnvironment.remove("PROOT_FORCE_FOREIGN_BINARY")
                processEnvironment.putAll(
                    prootRuntimeEnvironment(nativeDir, prootTmpDir.absolutePath, mode)
                )
            }
            .start()
        // The guest shell reads exactly one line. Close stdin afterwards so the server never
        // inherits an app-held pipe that could block on shutdown.
        runCatching {
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(enginePassword)
                writer.write("\n")
                writer.flush()
            }
        }.onFailure { error ->
            killQuietly(process)
            throw IllegalStateException("无法向 PRoot 引擎传递口令: ${error.message}", error)
        }
        return process
    }

    /**
     * Kill leftover root-chroot `opencode serve` processes owned by this app.
     *
     * Runs `su` on a dedicated single-thread executor so a call from the main thread
     * (stopEngine/onDestroy) never blocks on process I/O. The single thread also serializes
     * cleanup against a subsequent engine start: waits for the queued task before launching
     * a new server, so an older stop-cleanup cannot kill the freshly started process.
     * Failures are logged, never fatal: a device that denies root falls back to PRoot.
     */
    private fun cleanUpStaleRootChrootServers(waitForCompletion: Boolean) {
        if (!webUsesRootChroot) return
        val script = runCatching {
            WebChrootCommand.buildStaleCleanupCommand(
                rootfs = rootfs.absolutePath,
                portMin = OpenCodeV2.PORT_RANGE_START,
                portMax = OpenCodeV2.PORT_RANGE_END,
            )
        }.getOrElse {
            appendEngineNote("[${now()}] [root-chroot] 清理脚本构建失败: ${it.message}")
            return
        }
        val future = cleanupExecutor.submit {
            runCatching {
                val proc = ProcessBuilder(
                    "su", "-c", "/system/bin/sh -c ${NativeConsoleCommand.shellQuote(script)}"
                ).redirectErrorStream(true).start()
                val finished = proc.waitFor(CLEANUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    runCatching { proc.waitFor(1, TimeUnit.SECONDS) }
                    appendEngineNote("[${now()}] [root-chroot] 残留进程清理超时")
                    return@runCatching
                }
                val output = runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrDefault("")
                if (proc.exitValue() != 0) {
                    appendEngineNote("[${now()}] [root-chroot] 残留进程清理退出码=${proc.exitValue()} ${output.trim()}")
                } else {
                    appendEngineNote("[${now()}] [root-chroot] 已清理本 App rootfs 的遗留 serve 进程")
                }
            }.onFailure {
                appendEngineNote("[${now()}] [root-chroot] 残留进程清理失败: ${it.message}")
            }
        }
        if (waitForCompletion) {
            runCatching { future.get(CLEANUP_TIMEOUT_SECONDS + 2, TimeUnit.SECONDS) }
                .onFailure { appendEngineNote("[${now()}] [root-chroot] 清理任务等待超时: ${it.message}") }
        }
    }

    /**
     * Delete leftover snapshot backups (rootfs.old and rootfs.old.<timestamp>) with root.
     *
     * The chroot server writes root-owned cache under root/.local/opencode-root-cache, which
     * the app UID cannot unlink, so a post-upgrade deleteRecursivelyNoFollowLinks() always
     * leaves ~474 MiB behind and every later upgrade parks yet another copy. Removing them
     * here (real UID 0, current rootfs already ready, stale servers reaped) keeps only the
     * live rootfs. Best-effort and non-fatal: a failure just logs and retries next boot.
     */
    private fun purgeStaleBackupsWithRoot() {
        val base = filesDir.absolutePath
        val script = listOf(
            "set -eu",
            "BASE=${NativeConsoleCommand.shellQuote(base)}",
            "for d in \"${'$'}BASE\"/rootfs.old \"${'$'}BASE\"/rootfs.old.*; do",
            "  [ -e \"${'$'}d\" ] || continue",
            "  case \"${'$'}d\" in \"${'$'}BASE\"/rootfs.old|\"${'$'}BASE\"/rootfs.old.*) ;; *) continue ;; esac",
            "  rm -rf \"${'$'}d\" 2>/dev/null || true",
            "done",
            "exit 0",
        ).joinToString("\n")
        val future = cleanupExecutor.submit {
            runCatching {
                val proc = ProcessBuilder(
                    "su", "-c", "/system/bin/sh -c ${NativeConsoleCommand.shellQuote(script)}"
                ).redirectErrorStream(true).start()
                val finished = proc.waitFor(CLEANUP_TIMEOUT_SECONDS * 4, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    runCatching { proc.waitFor(1, TimeUnit.SECONDS) }
                    appendEngineNote("[${now()}] [root-chroot] 旧快照备份清理超时")
                }
            }.onFailure {
                appendEngineNote("[${now()}] [root-chroot] 旧快照备份清理失败: ${it.message}")
            }
        }
        runCatching { future.get(CLEANUP_TIMEOUT_SECONDS * 4 + 2, TimeUnit.SECONDS) }
            .onFailure { appendEngineNote("[${now()}] [root-chroot] 旧快照备份清理等待超时: ${it.message}") }
    }

    /** Probe the exact Eta-style BusyBox unshare path used by the Web Chroot launcher. */
    private fun probeWebChrootCapabilities(timeoutSeconds: Long): ChrootCapabilities {
        val command = runCatching {
            WebChrootCommand.buildProbeCommand(android.os.Process.myPid())
        }.getOrElse {
            return ChrootCapabilities(
                isRoot = false,
                hasUnshare = false,
                hasMount = false,
                hasChroot = false,
                diagnostic = "Root Chroot 探测命令无效：${it.javaClass.simpleName}",
            )
        }
        val process = runCatching {
            ProcessBuilder(command).redirectErrorStream(true).start()
        }.getOrElse {
            return ChrootCapabilities(
                isRoot = false,
                hasUnshare = false,
                hasMount = false,
                hasChroot = false,
                diagnostic = "无法启动 su/BusyBox unshare：${it.javaClass.simpleName}",
            )
        }
        return try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return ChrootCapabilities(
                    isRoot = false,
                    hasUnshare = false,
                    hasMount = false,
                    hasChroot = false,
                    diagnostic = "KernelSU BusyBox unshare 探测超时。",
                )
            }
            val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            NativeConsoleCommand.parseChrootCapabilities(process.exitValue(), output)
        } catch (error: Exception) {
            process.destroyForcibly()
            ChrootCapabilities(
                isRoot = false,
                hasUnshare = false,
                hasMount = false,
                hasChroot = false,
                diagnostic = "Root Chroot 探测失败：${error.javaClass.simpleName}",
            )
        }
    }

    /** Start the official Web server and all PTY descendants inside one real Root Chroot. */
    private fun startRootChrootEngineProcess(port: Int): Process {
        // Force-stop does not kill root-owned `opencode serve` children started through su.
        // Remove any server that belongs to this app's rootfs before starting a new one,
        // otherwise every cold start leaks a process and a port.
        cleanUpStaleRootChrootServers(waitForCompletion = true)

        val workspaceDir = workspace
        check(workspaceDir.isDirectory || workspaceDir.mkdirs()) {
            "无法创建 OpenCode workspace: ${workspaceDir.absolutePath}"
        }
        check(authDir.isDirectory || authDir.mkdirs()) {
            "无法创建 OpenCode 配置目录: ${authDir.absolutePath}"
        }

        val ptyStateDir = File(rootfs, "root/.local/state/opencode")
        val ptyTempDir = File(rootfs, "root/.local/tmp")
        check(ptyStateDir.isDirectory || ptyStateDir.mkdirs()) {
            "无法创建 OpenCode PTY 状态目录: ${ptyStateDir.absolutePath}"
        }
        check(ptyTempDir.isDirectory || ptyTempDir.mkdirs()) {
            "无法创建 OpenCode 临时目录: ${ptyTempDir.absolutePath}"
        }
        val ptySocketDir = preparePtySocketDirectory(rootfs)
        val socketPathBytes = ptySocketPathBytes(rootfs, uid = 0, guestBase = ptySocketDir)
        check(socketPathBytes <= UNIX_DOMAIN_SOCKET_PATH_MAX_BYTES) {
            "OpenCode PTY Unix socket 路径过长: ${socketPathBytes}B"
        }

        val sharedStorageRoot = resolveSharedStorageRoot()
        prepareSharedStorageMountPoint(rootfs, sharedStorageRoot)
        val launch = WebChrootCommand.buildServerCommand(
            rootfs = rootfs.absolutePath,
            workspace = workspaceDir.absolutePath,
            authDir = authDir.absolutePath,
            appPid = android.os.Process.myPid(),
            port = port,
            ptySocketDir = ptySocketDir,
            password = enginePassword,
            proxy = Settings.proxy(this),
            sharedStorageRoot = sharedStorageRoot,
        )

        val process = ProcessBuilder(launch.command)
            .redirectErrorStream(true)
            .start()
        try {
            // Keep the password out of the su command line and process environment.
            process.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(launch.stdinPayload)
                writer.flush()
            }
        } catch (error: Throwable) {
            killQuietly(process)
            throw error
        }
        appendEngineNote(
            "[${now()}] [root-chroot] su process launched; PTY descendants inherit the " +
                "same chroot and private mount namespace; /sdcard=${sharedStorageRoot != null}"
        )
        return process
    }

    /**
     * 轮询 V2 GET /api/info (V1 /api/info 已移除):
     * V2 返回 JSON server info，其中 version 用于判断服务就绪。
     * 指数退避 300ms 起、上限 2s，总超时 60s；请求使用固定用户名 opencode 的 Basic Auth。
     */
    private suspend fun awaitHealthy(process: Process): String? {
        var gap = HEALTH_INTERVAL_MIN_MS
        val deadline = System.currentTimeMillis() + HEALTH_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) {
                val exit = runCatching { process.exitValue().toString() }.getOrDefault("?")
                appendEngineNote("[${now()}] [health] 引擎进程在 /api/info 就绪前退出(exit=$exit)，结束健康检查")
                return null
            }
            runCatching {
                http.newCall(
                    Request.Builder()
                        .url(OpenCodeV2.infoUrl("http://127.0.0.1:$currentPort"))
                        .header("Authorization", Credentials.basic("opencode", enginePassword))
                        .build()
                ).execute().use { resp ->
                    if (resp.isSuccessful) {
                        OpenCodeV2.parseVersion(resp.body?.string().orEmpty())?.let { return it }
                    }
                }
            }
            delay(gap); gap = (gap * 2).coerceAtMost(HEALTH_INTERVAL_MAX_MS)
        }
        return null
    }

    // ── proot 命令构造(权威参考: P1 §3.6 C6 模板; P2b §5 调用约定) ──

    /**
     * DIRECT: {nativeDir}/libproot.so --kill-on-exit -0 -w /root -r {rootfs} \
     *           -b /dev -b /proc -b /sys \
     *           -b {workspace}:/workspace -b {authDir}:/root/.config/opencode \
     *           /usr/bin/env -i {env...} opencode serve --hostname 127.0.0.1 --port {port}
     * QEMU  : 同上, 在 -w /root 之后插入 -q {nativeDir}/libqemu_aarch64.so
     *         (P1 §3.3/P2b §5-2: -q 必须传宿主侧绝对路径, proot 不做 guest 路径翻译;
     *          两库均 NEEDED=0 静态产物, 无需 LD_LIBRARY_PATH)
     * 安全: serve 仅绑 127.0.0.1, 绝不暴露局域网(P1 §3.4/注意事项)。
     */
    private fun resolveSharedStorageRoot(): String? {
        val storageRoot = android.os.Environment.getExternalStorageDirectory()
        val granted = hasSharedStorageAccess(
            apiLevel = Build.VERSION.SDK_INT,
            hasAllFilesAccess = { android.os.Environment.isExternalStorageManager() },
            canReadExternalStorage = {
                checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            },
            canWriteExternalStorage = {
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            },
        )
        return storageRoot.absolutePath.takeIf {
            granted && storageRoot.isDirectory && storageRoot.canRead()
        }
    }

    fun buildProotCommand(mode: ExecMode, port: Int, traceQemu: Boolean = false): List<String> {
        val proot = "$nativeDir/libproot.so"
        val qemu = "$nativeDir/libqemu_aarch64.so"
        // Persistent PTY uses a private writable state/temp location. Android's /tmp may be
        // unavailable inside the app sandbox, so do not let opencode-pty put its Unix socket there.
        val ptyStateDir = File(rootfs, "root/.local/state/opencode")
        val ptyTempDir = File(rootfs, "root/.local/tmp")
        // The PTY helper appends opencode-pty-<uid>/<32-hex-digest>.sock.
        // Use a short guest path and validate the translated host sockaddr_un length.
        val ptySocketGuestDir = preparePtySocketDirectory(rootfs)
        check(ptyStateDir.isDirectory || ptyStateDir.mkdirs()) {
            "无法创建 OpenCode PTY 状态目录: ${ptyStateDir.absolutePath}"
        }
        check(ptyTempDir.isDirectory || ptyTempDir.mkdirs()) {
            "无法创建 OpenCode 临时目录: ${ptyTempDir.absolutePath}"
        }

        // guest 环境变量集: env -i 全量注入, 缺一不可(P1 §3.6 表)
        val env = listOf(
            "HOME=/root",                                // P1 §3.6
            "LANG=C.UTF-8", "LC_ALL=C.UTF-8",            // P1 §3.6: 中文乱码修复(社区实测必须)
            "PATH=/usr/local/bin:/usr/bin:/bin",         // P1 §3.6
            "XDG_DATA_HOME=/root/.local/share",          // P1 §3.6: 会话库目录锚点
            "XDG_STATE_HOME=/root/.local/state",
            "TMPDIR=/root/.local/tmp",
            "OPENCODE_PTY_SOCKET_DIR=$ptySocketGuestDir",
            "HTTP_PROXY=${Settings.proxy(this)}",        // P1 §3.6: 用户配置代理(可为空)
            "HTTPS_PROXY=${Settings.proxy(this)}",
            "NO_PROXY=127.0.0.1,localhost",              // P1 §3.6: 本机回调不走代理
        )
        val binds = mutableListOf(
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${workspace.apply { mkdirs() }.absolutePath}:/workspace",
            "-b", "${authDir.apply { mkdirs() }.absolutePath}:/root/.config/opencode",
        )
        val storageRoot = android.os.Environment.getExternalStorageDirectory()
        val sharedStorageGranted = hasSharedStorageAccess(
            apiLevel = Build.VERSION.SDK_INT,
            hasAllFilesAccess = { android.os.Environment.isExternalStorageManager() },
            canReadExternalStorage = {
                checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            },
            canWriteExternalStorage = {
                checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            },
        ) && storageRoot.isDirectory && storageRoot.canRead()
        // 共享存储挂载点准备(含遗留 /root/sdcard 符号链接清理): 逻辑抽到 EngineLogic 以便纯 JVM 单测。
        // 失败只记诊断, 绝不阻断启动 —— 否则「相册权限没给对」会表现成「App 打不开」。
        val storageBindings = prepareSharedStorageBindings(
            rootfs = rootfs,
            storageRoot = storageRoot,
            granted = sharedStorageGranted,
        )
        storageBindings.warnings.forEach { appendEngineNote("[${now()}] [storage] $it") }
        binds.addAll(storageBindings.arguments)
        // The Basic Auth password is delivered on stdin, never as an argv entry or an
        // inherited environment value: /proc/<pid>/cmdline must not contain it. The guest
        // shell reads one line, exports it for the server process only, and then execs.
        val envArgs = env.joinToString(" ") { NativeConsoleCommand.shellQuote(it) }
        val guest = listOf(
            "/bin/sh", "-c",
            "IFS= read -r OC_PW; exec /usr/bin/env -i $envArgs " +
                "OPENCODE_PASSWORD=\"\$OC_PW\" opencode serve --hostname 127.0.0.1 --port $port",
        )
        return when (mode) {
            ExecMode.DIRECT -> listOf(proot, "--kill-on-exit", "-0", "-w", "/root",
                "-r", rootfs.absolutePath, *binds.toTypedArray(), *guest.toTypedArray())
            // -q 位置契约: 插在 -w /root 之后(P1 §3.6 模板原样)
            ExecMode.QEMU -> listOf(
                proot, "--kill-on-exit", "-0", "-w", "/root",
                "-q", if (traceQemu) "$qemu -strace" else qemu,
                "-r", rootfs.absolutePath, *binds.toTypedArray(), *guest.toTypedArray(),
            )
        }
    }

    // ── oc-auth 注入目录(P1 §3.5 配置唯一写入者原则) ──────────────

    /**
     * App 启动引擎前写入(P1 §3.5 C5):
     *   auth.json     — Provider Key 注入文件, 权限 600; 内容经 Settings.authJsonProvider
     *                   内存提供(ui-layer Keystore 解密), 引擎层不落明文存储。
     *   opencode.json — 引擎配置: autoupdate=false(快照锁版, 禁止 guest 内自更新) +
     *                   share=disabled(禁分享)。
     * 该目录整体 bind 到 guest /root/.config/opencode, 是运行期配置唯一生效来源;
     * 快照内模板文件仅离线参考(P1 §3.5 定稿)。
     */
    private fun writeOcAuth() {
        authDir.mkdirs()
        val auth = File(authDir, "auth.json")
        auth.writeText(Settings.authJson(this))
        File(authDir, "opencode.json").writeText("""{"update": "disable", "share": "disabled"}""")
        restrictOwner600(auth) // P1 §3.5: auth.json 权限 600
    }

    /** 纯 Kotlin 权限收紧: owner rw-, group/other 无(等效 600); POSIX 不可用时退化 File API */
    private fun restrictOwner600(f: File) {
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(f.toPath(), setOf(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE))
        }.onFailure {
            f.setReadable(false, false); f.setReadable(true, true)
            f.setWritable(false, false); f.setWritable(true, true)
            f.setExecutable(false, false)
        }
    }

    // ── 引擎日志(L2 读尾部判定; FAILED 诊断引用; 口令永不落日志) ──

    /** 引擎 stdout/stderr → engine.log；运行期间持续限制文件体积，并保留最近日志尾部。 */
    private fun pumpEngineLog(proc: Process, mode: ExecMode, port: Int): Job =
        scope.launch(Dispatchers.IO) {
            try {
                engineLog.trimIfNeeded()
                appendEngineNote("──── [${now()}] attempt mode=$mode port=$port (Basic Auth 口令不记录) ────")
                proc.inputStream.buffered(64 * 1024).use { src ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = src.read(buffer)
                        if (count < 0) break
                        engineLog.append(buffer, count)
                    }
                }
            } catch (_: Exception) { /* 流随进程退出关闭, 正常路径 */ }
        }

    private fun appendEngineNote(line: String) {
        runCatching { engineLog.appendLine(line) }
    }

    /** 读 engine.log 尾部 n 字节(L2 自愈读 4KB, P1 §3.2) */
    private fun readLogTail(bytes: Int): String {
        val log = File(filesDir, "engine.log")
        if (!log.exists()) return ""
        return runCatching {
            val len = log.length()
            if (len <= bytes) return@runCatching log.readText()
            RandomAccessFile(log, "r").use { raf ->
                raf.seek(len - bytes)
                val buf = ByteArray(bytes); raf.readFully(buf)
                String(buf, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    // ── FAILED 终态诊断报告(P1 §3.2 定稿字段) ────────────────────

    /**
     * FAILED 诊断报告: SELinux 上下文 /proc/self/attr/current、内核版本、宿主 page size
     * (getconf PAGESIZE)、ExecMode 尝试历史、engine.log 尾部; 末尾固定附 None(远程)模式引导文案。
     */
    private fun buildDiagnostics(mode: ExecMode): String = buildString {
        appendLine("══ OpenCode 引擎诊断报告 ══")
        appendLine("生成时间 : ${now()}")
        appendLine("最终模式 : $mode (全部尝试见 ExecMode 尝试历史)")
        appendLine("Web 后端 : ${if (webUsesRootChroot) "KernelSU 真 Root Chroot" else "PRoot 兼容模式"}")
        appendLine("Root Chroot 探测 : $webRootChrootStatus")
        appendLine("SELinux  : ${procText("/proc/self/attr/current")}")
        appendLine("内核     : ${System.getProperty("os.version") ?: "unknown"}")
        appendLine("设备     : ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})")
        appendLine("PageSize : ${hostPageSize()} 字节 (宿主侧, 等效 getconf PAGESIZE)")
        appendLine("最近 L1 探测: ${ExecCompat.readDiag(filesDir).trim().lineSequence().lastOrNull().orEmpty()}")
        appendLine(".exec-mode-v2 缓存存在: ${File(filesDir, ".exec-mode-v2").exists()}")
        appendLine("旧 .exec-mode 缓存已清除: ${!File(filesDir, ".exec-mode").exists()}")
        appendLine("ExecMode 尝试历史:")
        attemptHistory.forEach { appendLine("  · $it") }
        appendLine("──── engine.log 尾部 ${L2_LOG_TAIL_BYTES}B ────")
        appendLine(readLogTail(L2_LOG_TAIL_BYTES).ifBlank { "(空)" })
        appendLine()
        appendLine("本地引擎暂不可用? 可改用 None(远程)模式: 设置 → 引擎模式 → 填入远程 opencode 服务地址")
        appendLine("(http/https, 明文 http 将有警示), 连通测试通过后即可继续使用。")
    }

    private fun procText(path: String): String =
        runCatching { File(path).readText().trim() }.getOrDefault("(不可读)")

    /** 宿主 page size: 优先 getconf PAGESIZE(P1 §3.2 原文), 不可用回退 sysconf */
    private fun hostPageSize(): String {
        runCatching {
            val p = ProcessBuilder("getconf", "PAGESIZE").redirectErrorStream(true).start()
            val ok = p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0
            val out = if (ok) p.inputStream.bufferedReader().readText().trim() else ""
            p.destroyForcibly()
            if (out.isNotEmpty()) return out
        }
        return runCatching {
            android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE).toString()
        }.getOrDefault("unknown")
    }

    /**
     * 运行期 QEMU 宿主二进制自检。该测试不经过 PRoot，也不启动 guest：
     * --version 失败表示 APK 内的 QEMU 本身无法在 Android 宿主执行；
     * 成功后再由 PRoot + -strace 诊断 guest 执行阶段。
     */
    private fun probeQemuHostBinary(): String? {
        val qemu = File(nativeDir, "libqemu_aarch64.so")
        if (!qemu.isFile || !qemu.canExecute()) {
            return "QEMU 文件不存在或不可执行: ${qemu.absolutePath}; " +
                "exists=${qemu.exists()}, canRead=${qemu.canRead()}, canExecute=${qemu.canExecute()}"
        }
        val process = runCatching {
            ProcessBuilder(qemu.absolutePath, "--version")
                .redirectErrorStream(true)
                .start()
        }.getOrElse {
            return "无法启动 QEMU --version: ${it.stackTraceToString()}"
        }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            appendEngineNote("[${now()}] [qemu-preflight] --version timeout after 5s")
            return "QEMU 宿主程序 --version 运行超过 5 秒，已终止"
        }
        val output = runCatching { process.inputStream.bufferedReader().readText().trim() }
            .getOrDefault("(无法读取输出)")
            .take(2_000)
        val exit = process.exitValue()
        appendEngineNote("[${now()}] [qemu-preflight] exit=$exit output=${output.replace('\n', ' ')}")
        return if (exit == 0) null else "QEMU 宿主程序 --version 退出码=$exit\n$output"
    }

    private fun recordAttempt(mode: ExecMode) {
        attemptHistory.add("[${now()}] mode=$mode port=$currentPort")
        if (attemptHistory.size > 16) attemptHistory.removeAt(0)
    }

    /** 版本漂移观测(P1 §3.1: health version 需与快照 ocVersion 前缀一致; 偏差仅告警不阻断) */
    private fun warnVersionDrift(healthVersion: String) {
        val expected = runCatching {
            assets.open("snapshot/manifest.json").bufferedReader().readText().let { raw ->
                Regex("\"ocVersion\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.get(1)
            }
        }.getOrNull() ?: return
        if (!healthVersion.startsWith(expected)) {
            appendEngineNote("[${now()}] [warn] /api/info version=$healthVersion 与快照 ocVersion=$expected 前缀不一致(P1 §3.1)")
        }
    }

    // ── 停止/前台/保活/工具函数 ──────────────────────────────────

    private fun stopEngine(reason: String) {
        if (updateInProgress) {
            appendEngineNote("[${now()}] [stop] 忽略停止请求：OpenCode CLI 更新中")
            return
        }
        appendEngineNote("[${now()}] [stop] $reason")
        stopGeneration.incrementAndGet()
        engineJob?.cancel()
        engineJob = null
        killQuietly(engineProcess)
        engineProcess = null
        if (webUsesRootChroot) cleanUpStaleRootChrootServers(waitForCompletion = false)
        releaseWakeLock()
        // 收回句柄: 引擎已停止, UI 不得继续持有指向已死端口的 baseUrl 与已失效口令。
        handle.tryEmit(null)
        state.value = EngineState.Stopped
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }

    /**
     * Replace the standalone CLI while retaining the previous executable until the new server
     * passes the same authenticated /api/info health check used by normal startup.
     */
    private fun updateOpenCode(intent: Intent?) {
        // startForegroundService() was used to deliver this action: call startForeground()
        // before any early return, otherwise Android kills the app for a missed FGS start.
        startAsForeground()
        if (updateJob?.isActive == true) return
        val release = runCatching {
            OpenCodeRelease(
                version = intent?.getStringExtra(EXTRA_UPDATE_VERSION).orEmpty(),
                downloadUrl = intent?.getStringExtra(EXTRA_UPDATE_URL).orEmpty(),
                sha256 = intent?.getStringExtra(EXTRA_UPDATE_SHA256).orEmpty(),
                size = intent?.getLongExtra(EXTRA_UPDATE_SIZE, -1L) ?: -1L,
            ).also(OpenCodeReleaseCatalog::validate)
        }.getOrElse {
            EngineBus.updateState.value = OpenCodeUpdateState.Failed(it.message ?: "更新版本信息无效")
            return
        }
        if (state.value !is EngineState.Ready || engineJob?.isActive != true) {
            EngineBus.updateState.value = OpenCodeUpdateState.Failed("请先启动并连接 Ubuntu 本地引擎，再执行 CLI 更新")
            return
        }

        updateInProgress = true
        updateJob = scope.launch {
            val wasRunning = engineJob?.isActive == true
            var archive: File? = null
            var backup: File? = null
            try {
                appendEngineNote("[${now()}] [update] 开始更新 OpenCode CLI: ${release.version}")
                stopGeneration.incrementAndGet()
                engineJob?.cancel()
                engineJob = null
                killQuietly(engineProcess)
                engineProcess = null
                handle.tryEmit(null)
                if (webUsesRootChroot) cleanUpStaleRootChrootServers(waitForCompletion = true)
                releaseWakeLock()
                state.value = EngineState.Stopped

                val updater = OpenCodeReleaseUpdater()
                val downloadedArchive = updater.download(release, cacheDir) { readBytes, totalBytes ->
                    EngineBus.updateState.value = OpenCodeUpdateState.Downloading(readBytes, totalBytes)
                }
                archive = downloadedArchive
                EngineBus.updateState.value = OpenCodeUpdateState.Installing
                backup = OpenCodeBinaryInstaller.install(
                    rootfs = rootfs,
                    openStream = { downloadedArchive.inputStream() },
                    expectedSha256 = release.sha256,
                    retainPrevious = true,
                ) ?: throw IllegalStateException("当前 CLI 备份不存在，拒绝无回滚更新")
                pendingUpdateBackup = backup
                archive.delete()
                archive = null

                EngineBus.updateState.value = OpenCodeUpdateState.Restarting
                // This is a controlled restart, not recovery after process death: preserve
                // opencode.previous until the new server reports the requested version.
                engineJob = scope.launch { bootSequence(EngineBootReason.CLI_UPDATE_RESTART) }
                val restarted = withTimeoutOrNull(HEALTH_TIMEOUT_MS + UPDATE_RESTART_GRACE_MS) {
                    state.first { it is EngineState.Ready || it is EngineState.Failed }
                }
                val ready = restarted as? EngineState.Ready
                if (ready == null ||
                    compareSemver(ready.ocVersion.removePrefix("v"), release.version) != 0
                ) {
                    throw IllegalStateException(
                        "新版本未通过 /api/info 健康检查或版本不匹配: ${restarted ?: "等待超时"}"
                    )
                }

                OpenCodeBinaryInstaller.commitPrevious(backup)
                pendingUpdateBackup = null
                EngineBus.updateState.value = OpenCodeUpdateState.Completed(ready.ocVersion)
                appendEngineNote("[${now()}] [update] OpenCode CLI 更新完成并通过 /api/info: ${ready.ocVersion}")
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                stopGeneration.incrementAndGet()
                engineJob?.cancel()
                engineJob = null
                killQuietly(engineProcess)
                engineProcess = null
                handle.tryEmit(null)
                if (webUsesRootChroot) cleanUpStaleRootChrootServers(waitForCompletion = true)
                releaseWakeLock()
                // Never leave a stale Ready state pointing at the process just terminated above.
                state.value = EngineState.Stopped

                var recovery = "未能自动恢复旧引擎"
                val updateBackup = backup
                var oldBinaryAvailable = updateBackup == null // Download/install failed before replacement.
                if (updateBackup != null) {
                    if (updateBackup.exists()) {
                        runCatching { OpenCodeBinaryInstaller.rollbackPrevious(rootfs, updateBackup) }
                            .onSuccess {
                                pendingUpdateBackup = null
                                oldBinaryAvailable = true
                                recovery = "已回滚到旧 CLI"
                            }
                            .onFailure {
                                // Leave the backup in place. The normal boot path below will retry
                                // recoverPendingUpdate() before starting the old server.
                                oldBinaryAvailable = updateBackup.exists()
                                recovery = "CLI 回滚首次尝试失败，将通过启动恢复重试: ${it.message}"
                            }
                    } else {
                        pendingUpdateBackup = null
                        recovery = "CLI 回滚备份不存在"
                    }
                }
                if (wasRunning && oldBinaryAvailable) {
                    engineJob = scope.launch { bootSequence(EngineBootReason.APP_STARTUP) }
                    val restored = withTimeoutOrNull(HEALTH_TIMEOUT_MS + UPDATE_RESTART_GRACE_MS) {
                        state.first { it is EngineState.Ready || it is EngineState.Failed }
                    }
                    recovery += if (restored is EngineState.Ready) {
                        "，旧版本服务已恢复(${restored.ocVersion})"
                    } else {
                        "，旧版本服务恢复失败"
                    }
                }
                val message = "${error.message ?: error.javaClass.simpleName}；$recovery"
                appendEngineNote("[${now()}] [update] FAILED: $message")
                EngineBus.updateState.value = OpenCodeUpdateState.Failed(message)
            } finally {
                archive?.delete()
                updateInProgress = false
                if (state.value is EngineState.Failed) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    startAsForeground()
                }
            }
        }
    }

    /** FAILED 终态: 状态广播 + 诊断报告落盘(engine-diagnostics.txt) + 通知栏入口(P1 §3.2) */
    private fun fail(title: String, detail: String) {
        appendEngineNote("[${now()}] [FAILED] $title")
        runCatching { File(filesDir, "engine-diagnostics.txt").writeText(detail) }
        // 收回句柄: 失败态下任何残留句柄都指向不可用服务, 留着只会让 UI 空转重连。
        handle.tryEmit(null)
        state.value = EngineState.Failed(title, detail)
        notifyFailed(title)
        // [P1-4 修复] 原实现只 stopForeground 不 stopSelf, 服务降级为常驻 started service
        // 不被回收(scope 与 OkHttpClient 一直存活)。对比 stopEngine() 是有 stopSelf 的。
        if (!updateInProgress) {
            runCatching {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun startAsForeground() {
        ensureChannel()
        val n = NotificationCompat.Builder(this, CHANNEL_ENGINE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("OpenCode 引擎运行中")
            .setContentText(
                if (updateInProgress) "正在更新 OpenCode CLI…"
                else if (currentPort > 0 && webUsesRootChroot) "127.0.0.1:$currentPort · KernelSU Root Chroot"
                else if (currentPort > 0) "127.0.0.1:$currentPort · Ubuntu PRoot 引擎"
                else "Ubuntu 快照引擎启动中"
            )
            .setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, mainActivityIntent(),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            // P1 D8: Foreground Service(dataSync)
            startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            // API 26–28: 3 参 startForeground 为 API 29+ 才存在, 必须走 2 参版本
            startForeground(NOTIFY_ID, n)
        }
    }

    /** API 26+ 必须先建 NotificationChannel, 否则通知不可见/部分 ROM 异常 */
    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            if (mgr.getNotificationChannel(CHANNEL_ENGINE) == null) {
                mgr.createNotificationChannel(
                    NotificationChannel(CHANNEL_ENGINE, "OpenCode 引擎",
                        NotificationManager.IMPORTANCE_LOW))
            }
        }
    }

    private fun notifyFailed(title: String) {
        val n = NotificationCompat.Builder(this, CHANNEL_ENGINE)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("OpenCode 引擎启动失败")
            .setContentText("$title · 点按查看诊断报告")
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 0, mainActivityIntent(),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        runCatching { NotificationManagerCompat.from(this).notify(NOTIFY_ID_FAILED, n) }
    }

    /** 通知点击落点: ui-layer MainActivity(重构类名需同步 [MAIN_ACTIVITY]) */
    private fun mainActivityIntent(): Intent = runCatching {
        Intent(this, Class.forName(MAIN_ACTIVITY))
    }.getOrElse {
        // 兜底: 打开本包启动器入口
        Intent(Intent.ACTION_MAIN).apply { setPackage(packageName); addCategory(Intent.CATEGORY_LAUNCHER) }
    }

    /** P1 D8: PARTIAL WakeLock, 上限 6h(Settings.wakeLockHours 可配 1..24), READY 后持有 */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)
            .also { it.acquire(TimeUnit.HOURS.toMillis(Settings.wakeLockHours(this).coerceIn(1, 24).toLong())) }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
    }

    /**
     * 端口分配: 49375..49435 内以 ServerSocket 探测首个空闲口(P1 §3.6 定稿范围)。
     * 探测与占用存在 TOCTOU 竞态 — P1 §7-5 已定稿接受(绑定失败由健康检查超时兜底), 仅记录不修。
     */
    private fun allocatePort(): Int =
        (PORT_MIN..PORT_MAX).firstOrNull { p ->
            runCatching {
                ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", p)) }.close(); true
            }.getOrDefault(false)
        } ?: throw IllegalStateException("$PORT_MIN..$PORT_MAX 无空闲端口")

    /** Basic Auth 口令: SecureRandom 32 位小写 hex(P1 §3.4); 仅经 EngineHandle 内存传递 */
    private fun randomToken(len: Int): String =
        SecureRandom().let { r -> CharArray(len) { HEX[r.nextInt(16)] } }.concatToString()

    /** 清理 PRoot 普通临时目录，供 L2 自愈重试使用；外置 loader 不在此目录内。 */
    private fun clearProotTmpDir() {
        runCatching { prootTmpDir.deleteRecursivelyNoFollowLinks(); prootTmpDir.mkdirs() }
    }

    private fun killQuietly(p: Process?) {
        p ?: return
        runCatching { p.destroy() }
        runCatching { if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly() }
    }

    private fun now(): String = java.time.LocalDateTime.now().withNano(0).toString()

    /** full/lite 内置 manifest 读取; schemaVersion!=1 按 P1 §3.1 拒绝(提示升级 App) */
    /** full/lite 内置 manifest 读取; split-asset schema v2 必须完整。 */
    private fun readBundledManifest(): SnapshotManifest? = runCatching {
        val raw = assets.open("snapshot/manifest.json").bufferedReader().readText()
        fun stringField(key: String): String =
            Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"([^\"]+)\"")
                .find(raw)?.groupValues?.get(1)
                ?: throw IllegalStateException("manifest 缺少字段: $key")
        fun longField(key: String): Long =
            Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(\\d+)")
                .find(raw)?.groupValues?.get(1)?.toLong()
                ?: throw IllegalStateException("manifest 缺少或无效字段: $key")

        val schema = Regex("\"schemaVersion\"\\s*:\\s*(\\d+)")
            .find(raw)?.groupValues?.get(1)?.toIntOrNull()
        require(schema == 2) { "manifest schemaVersion=$schema, 需要 split-asset V2 版本" }

        SnapshotManifest(
            snapshotVersion = stringField("snapshotVersion"),
            ocVersion = stringField("ocVersion"),
            sha256 = stringField("sha256"),
            size = longField("size"),
            file = stringField("file"),
            minAppVersion = stringField("minAppVersion"),
            engineFile = stringField("engineFile"),
            engineSha256 = stringField("engineSha256"),
            engineSize = longField("engineSize"),
            releaseTag = Regex("\"releaseTag\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.get(1).orEmpty(),
        )
    }.getOrNull()

    // ── 冻结参数与常量(出处见行内注释) ──────────────────────────

    companion object {
        const val CHANNEL_ENGINE = "engine"
        const val NOTIFY_ID = 1001
        private const val CLEANUP_TIMEOUT_SECONDS = 3L
        // Process-wide single thread: serializes stop-cleaning with the next launch's cleanup
        // and keeps main-thread callers non-blocking.
        private val cleanupExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "opencode-chroot-cleanup").apply { isDaemon = true }
            }
        private const val NOTIFY_ID_FAILED = 1002
        const val ACTION_START = "dev.opencode.mobile.engine.START"
        const val ACTION_STOP = "dev.opencode.mobile.engine.STOP"
        const val ACTION_UPDATE_ENGINE = "dev.opencode.mobile.engine.UPDATE"
        private const val EXTRA_UPDATE_VERSION = "update_version"
        private const val EXTRA_UPDATE_URL = "update_url"
        private const val EXTRA_UPDATE_SHA256 = "update_sha256"
        private const val EXTRA_UPDATE_SIZE = "update_size"

        private const val MAIN_ACTIVITY = "dev.opencode.mobile.ui.MainActivity"   // ui-layer 落点
        // full 变体资产路径。⚠ 不能以 .gz 结尾: AAPT2 会把 .gz 资产自动解压并去掉后缀
        // (打包成 oc-ubuntu-arm64.tar, 402MB 未压缩) → assets.open 找不到原名 → 误回退
        // 到 lite 网络下载而失败。故内嵌资产用 .tgz 命名(AAPT 不改动)。见 KNOWN_BUGS G-8。
        private const val SNAPSHOT_ASSET = "snapshot/oc-ubuntu-arm64.tgz"
        private const val ENGINE_ASSET = "snapshot/opencode-linux-arm64.tgz"
        private const val WAKELOCK_TAG = "opencode:engine"
        private const val HEX = "0123456789abcdef"                                // 小写 hex 字符池

        // P1 §3.6: 端口探测范围(定稿)
        private const val PORT_MIN = OpenCodeV2.PORT_RANGE_START
        private const val PORT_MAX = OpenCodeV2.PORT_RANGE_END

        // P1 §3.6: 健康检查参数(定稿)
        private const val HEALTH_TIMEOUT_MS = 60_000L
        private const val HEALTH_INTERVAL_MIN_MS = 300L
        private const val HEALTH_INTERVAL_MAX_MS = 2_000L
        private const val UPDATE_RESTART_GRACE_MS = 20_000L

        // P1 D8: 崩溃守护退避与失败窗口(冻结参数)
        private const val BACKOFF_INITIAL_MS = 30_000L
        private const val BACKOFF_MAX_MS = 120_000L
        private const val FAILURE_WINDOW_MS = 10 * 60_000L
        private const val MAX_FAILURES_IN_WINDOW = 3

        // 日志与 L2 自愈参数
        private const val LOG_CAP_BYTES = 5L * 1024 * 1024   // engine.log 上限(滚动)
        private const val L2_LOG_TAIL_BYTES = 4096           // P1 §3.2: L2 读尾部 4KB

        fun start(c: Context) = c.startForegroundService(
            Intent(c, EngineService::class.java).setAction(ACTION_START))
        fun stop(c: Context) = c.startService(
            Intent(c, EngineService::class.java).setAction(ACTION_STOP))

        fun update(c: Context, release: OpenCodeRelease) = c.startForegroundService(
            Intent(c, EngineService::class.java)
                .setAction(ACTION_UPDATE_ENGINE)
                .putExtra(EXTRA_UPDATE_VERSION, release.version)
                .putExtra(EXTRA_UPDATE_URL, release.downloadUrl)
                .putExtra(EXTRA_UPDATE_SHA256, release.sha256)
                .putExtra(EXTRA_UPDATE_SIZE, release.size))
    }
}
