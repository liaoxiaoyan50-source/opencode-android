/**
 * EngineLogic.kt — EngineService 中可纯 JVM 测试的逻辑（G-3 测试护栏）
 *
 * 从 EngineService 抽出、不依赖 Android Service 生命周期的纯函数/常量，便于单测：
 *   - compareSemver：快照 minAppVersion 版本比对
 *   - SelfHeal：L2 启动自愈的日志特征串匹配（P1 §3.2 / P2b §6）
 *   - prepareSharedStorageBindings：共享存储挂载点准备与 -b 参数组装（P1 §3.6）
 */
package dev.opencode.mobile.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Why the engine is being booted.
 *
 * A normal app/service startup must recover a CLI update interrupted by process death.
 * An in-process restart initiated by the updater must keep the backup in place until the
 * new server passes its authenticated /api/info and version checks.
 */
internal enum class EngineBootReason {
    APP_STARTUP,
    CLI_UPDATE_RESTART,
}

internal fun shouldRecoverPendingCliUpdate(reason: EngineBootReason): Boolean =
    reason == EngineBootReason.APP_STARTUP

/** 语义化版本比较(X.Y.Z); 预发布后缀(如 -local)忽略, 非数字段按 0。返回 <0/0/>0 */
internal fun compareSemver(a: String, b: String): Int {
    fun parts(s: String) = s.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val pa = parts(a); val pb = parts(b)
    for (i in 0 until maxOf(pa.size, pb.size)) {
        val c = pa.getOrElse(i) { 0 }.compareTo(pb.getOrElse(i) { 0 })
        if (c != 0) return c
    }
    return 0
}

/**
 * Host-side paths required by the Android PRoot launcher.
 *
 * Android W^X does not allow executing a loader extracted into app-writable cache.
 * Ship the external PRoot loader as a jniLibs asset so PackageManager extracts it
 * into nativeLibraryDir, the app's executable native-library directory.
 */
internal const val PROOT_LOADER_FILE = "libproot-loader.so"

/**
 * A failed raw execve() of a guest file is not enough to require QEMU:
 * PRoot itself execs its host-side loader from nativeLibraryDir and that loader
 * maps the guest ELF. Use QEMU only when that external loader is unavailable.
 */
internal fun execModeAfterPermissionDenied(hasExternalLoader: Boolean): ExecMode =
    if (hasExternalLoader) ExecMode.DIRECT else ExecMode.QEMU

internal fun prootRuntimeEnvironment(
    nativeLibraryDir: String,
    prootTmpDir: String,
    mode: ExecMode,
): Map<String, String> = buildMap {
    put("PROOT_LOADER", File(nativeLibraryDir, PROOT_LOADER_FILE).absolutePath)
    put("PROOT_TMP_DIR", File(prootTmpDir).absolutePath)

    // Use QEMU only when the external PRoot loader is not available. In DIRECT mode,
    // PRoot executes its host-side loader from nativeLibraryDir, which then maps the
    // guest ELF; raw ProcessBuilder EACCES on a rootfs file is not a reason to bypass it.
    if (mode == ExecMode.QEMU) {
        put("PROOT_FORCE_FOREIGN_BINARY", "1")
    }
}

/**
 * bootSequence 决策(P0-4): 是否需要安装/重装快照。
 * 未安装(installed==null) 或 bundled 的 snapshotVersion 与已装不同 → 需要。
 * 从 EngineService.bootSequenceInner 抽出以便纯 JVM 单测。
 */
internal fun needsSnapshotInstall(
    installedVersion: String?,
    bundled: SnapshotManifest?,
    installedSha256: String? = null,
    installedEngineSha256: String? = null,
): Boolean {
    if (installedVersion == null) return true
    if (bundled == null) return false

    val hasCompleteFingerprints =
        installedSha256?.matches(Regex("^[0-9a-fA-F]{64}$")) == true &&
            installedEngineSha256?.matches(Regex("^[0-9a-fA-F]{64}$")) == true &&
            bundled.sha256.matches(Regex("^[0-9a-fA-F]{64}$")) &&
            bundled.engineSha256?.matches(Regex("^[0-9a-fA-F]{64}$")) == true

    // Prefer content identity to the build-date label. This prevents re-extracting the
    // ~455 MiB runtime when a daily manifest changes but both immutable assets are identical.
    if (hasCompleteFingerprints) {
        return !installedSha256.equals(bundled.sha256, ignoreCase = true) ||
            !installedEngineSha256.equals(bundled.engineSha256, ignoreCase = true)
    }

    // Legacy installs have no content hashes; retain the previous version-based behavior.
    return bundled.snapshotVersion != installedVersion
}

/**
 * bootSequence 决策(minAppVersion, P1 §3.1 / M3-6): 当前 App 是否被快照要求的最低版本阻断。
 * 仅当 manifest 存在、minAppVersion 非空、且 当前版本 < 要求版本 时为 true。
 */
internal fun isBlockedByMinAppVersion(appVersion: String, bundled: SnapshotManifest?): Boolean =
    bundled != null && bundled.minAppVersion.isNotBlank() &&
        compareSemver(appVersion, bundled.minAppVersion) < 0

/**
 * L2 启动自愈特征串匹配（P1 §3.2 四条 + P2b §6 正面样例；负面样例强制排除防误判）。
 *
 * 正面串 1-4 = P1 §3.2 四条；其余 = P2b §6 登记正面样例（§6 第 8 条为负面样例）。
 * 行级匹配：含负面串的行先剔除；「ptrace … Operation not permitted」按同行共现判定。
 * 最终清单以 M0 真机实测修订为准（P1 §2 冻结规则允许参数级修正）。
 */
internal object SelfHeal {
    val POSITIVE = listOf(
        "permission denied",                    // P1 §3.2 / P2b §6-1: noexec 或 SELinux 拒绝 exec
        "exec format error",                    // P1 §3.2 / P2b §6-2: ENOEXEC, 架构/对齐问题
        "failed to load",                       // P1 §3.2: 加载失败
        "error while loading shared libraries", // P1 §3.2 / P2b §6-3: 库文件损坏或缺库
        "mmap failed",                          // P2b §6-4: 映射失败(16KB page 遇 4KB 假设等)
        "mmap: cannot allocate memory",         // P2b §6-4: 同上
        "failed to map",                        // P2b §6-5: qemu linux-user 映射阶段
        "map_fixed",                            // P2b §6-5: MAP_FIXED 相关报错(小写化匹配)
        "qemu: uncaught target signal",         // P2b §6-6: guest 异常信号
        // P2b §6-7 「ptrace … Operation not permitted」为共现规则, 见 match()
    )

    /** 负面样例(P2b §6-8): proot 非致命警告, 正常启动即输出, 必须排除防 L2 误触发清缓存循环 */
    val NEGATIVE = listOf("can't sanitize binding")

    /** @return 命中的特征串描述(进诊断报告/引擎日志), 未命中返回 null */
    fun match(tail: String): String? {
        for (rawLine in tail.lineSequence()) {
            val line = rawLine.lowercase()
            if (NEGATIVE.any { line.contains(it) }) continue // 负面行剔除(防误判)
            for (sig in POSITIVE) if (line.contains(sig)) return sig
            if (line.contains("ptrace") && line.contains("operation not permitted")) {
                return "ptrace ... Operation not permitted" // P2b §6-7: 内核禁 ptrace, 环境级失败
            }
        }
        return null
    }
}


/**
 * Ensure that an Android shared-storage bind has a real directory target in the guest rootfs.
 * PRoot does not need this on every version, but an explicit mount point makes the bind contract
 * deterministic for both PRoot and Chroot. Never create or expose it without granted access.
 */
internal fun prepareSharedStorageMountPoint(rootfs: File, sharedStorageRoot: String?): String? {
    // Older builds persisted root/sdcard -> /sdcard inside the app-owned rootfs.
    // File.deleteRecursively() follows that symlink on Android and can erase real photos.
    // Remove the link itself (never traverse it), including when shared-storage access is revoked.
    val rootAlias = File(rootfs, "root/sdcard")
    val rootAliasPath = rootAlias.toPath()
    if (java.nio.file.Files.isSymbolicLink(rootAliasPath)) {
        check(java.nio.file.Files.deleteIfExists(rootAliasPath)) {
            "无法安全移除旧版 /root/sdcard 符号链接"
        }
    }

    val source = sharedStorageRoot?.takeIf { it.isNotBlank() } ?: return null

    fun ensureMountDirectory(directory: File, label: String) {
        val path = directory.toPath()
        if (java.nio.file.Files.isSymbolicLink(path)) {
            check(java.nio.file.Files.deleteIfExists(path)) {
                "无法安全移除冲突的 $label 符号链接"
            }
        }
        check(directory.isDirectory || (!directory.exists() && directory.mkdirs())) {
            "无法创建 Ubuntu $label 挂载点: ${directory.absolutePath}"
        }
    }

    ensureMountDirectory(File(rootfs, "sdcard"), "/sdcard")
    ensureMountDirectory(rootAlias, "/root/sdcard")
    return source
}

/** Build explicit bind arguments for both guest paths; neither path is a persistent symlink. */
internal fun buildSharedStorageBindArguments(rootfs: File, sharedStorageRoot: String?): List<String> {
    val source = prepareSharedStorageMountPoint(rootfs, sharedStorageRoot) ?: return emptyList()
    return listOf(
        "-b", "$source:/sdcard",
        "-b", "$source:/root/sdcard",
    )
}

/**
 * Prepare a short guest socket base for OpenCode's persistent PTY daemon.
 * The helper appends opencode-pty-<uid>/<32-hex-digest>.sock to this base.
 */
internal fun preparePtySocketDirectory(rootfs: File): String {
    val base = File(rootfs, "x")
    check(base.isDirectory || (!base.exists() && base.mkdirs())) {
        "无法创建 OpenCode PTY socket 目录: ${base.absolutePath}"
    }
    return "/x"
}

/** Return the longest OpenCode 2.4.2 PTY socket path length, including the NUL byte. */
internal fun ptySocketPathBytes(rootfs: File, uid: Int, guestBase: String): Int {
    require(uid >= 0) { "PTY uid must not be negative" }
    require(guestBase.startsWith("/") && guestBase.split('/').none { it == ".." }) {
        "PTY socket base must be an absolute path without '..'"
    }
    val base = File(rootfs, guestBase.removePrefix("/"))
    val socketPath = File(File(base, "opencode-pty-$uid"), "0".repeat(32) + ".sock")
    return socketPath.absolutePath.toByteArray(Charsets.UTF_8).size + 1
}

internal const val UNIX_DOMAIN_SOCKET_PATH_MAX_BYTES = 108

/** Shared storage access policy across Android releases. */
internal fun hasSharedStorageAccess(
    apiLevel: Int,
    hasAllFilesAccess: () -> Boolean,
    canReadExternalStorage: () -> Boolean,
    canWriteExternalStorage: () -> Boolean,
): Boolean = when {
    // Framework permission probes may be unavailable in Robolectric or restricted ROMs.
    // Fail closed: keep startup working, but never create an unauthorized shared-storage bind.
    apiLevel >= 30 -> runCatching { hasAllFilesAccess() }.getOrDefault(false)
    apiLevel >= 23 -> runCatching {
        canReadExternalStorage() && canWriteExternalStorage()
    }.getOrDefault(false)
    else -> true
}

/**
 * 共享存储挂载准备结果: 追加到 proot 命令的 -b 参数, 以及准备过程遇到的可容忍问题。
 *
 * [warnings] 只用于诊断日志 —— 挂载点准备失败不得阻断引擎启动。共享存储是便利功能,
 * 把它做成硬失败会让「相册权限没给对」变成「App 打不开」。
 */
internal data class SharedStorageBindings(
    val arguments: List<String>,
    val warnings: List<String>,
) {
    val mounted: Boolean get() = arguments.isNotEmpty()
}

/**
 * 准备 guest 侧的 /sdcard 与 /root/sdcard 挂载点, 并返回对应的 -b 参数。
 *
 * 两件事必须一起做:
 *   1. **清掉遗留的 /root/sdcard 符号链接**。旧版本在 rootfs 内建了
 *      `root/sdcard -> /sdcard`, 而 rootfs 清理用 Kotlin deleteRecursively()
 *      会跟随目录符号链接, 顺着它删光真实相册。这是 PR#5 修的数据丢失缺陷,
 *      必须无条件执行 —— 与本次是否授予存储权限无关, 只要链接在就要清。
 *   2. 建两个**空目录**做挂载点, 再交给 proot -b 绑定, 不再使用符号链接。
 *
 * @param rootfs            快照 rootfs 根目录
 * @param storageRoot       共享存储真实路径(仅在 [granted] 为 true 时使用)
 * @param granted           是否已获得共享存储访问权限(见 [hasSharedStorageAccess])
 */
internal fun prepareSharedStorageBindings(
    rootfs: File,
    storageRoot: File,
    granted: Boolean,
): SharedStorageBindings {
    val warnings = mutableListOf<String>()
    val rootStorageAlias = File(rootfs, "root/sdcard")

    fun removeStraySymlink(path: File, label: String) {
        val p = path.toPath()
        if (!Files.isSymbolicLink(p)) return
        if (!Files.deleteIfExists(p)) warnings += "无法移除遗留符号链接 $label: ${path.absolutePath}"
    }

    // 无条件清理: 遗留链接本身就是数据丢失源, 与权限、与本次是否挂载无关。
    removeStraySymlink(rootStorageAlias, "/root/sdcard")
    removeStraySymlink(File(rootfs, "sdcard"), "/sdcard")

    if (!granted) return SharedStorageBindings(emptyList(), warnings)

    fun ensureDirectory(dir: File, label: String): Boolean {
        if (dir.isDirectory) return true
        if (dir.exists()) {
            warnings += "$label 已存在但不是目录: ${dir.absolutePath}"
            return false
        }
        if (!dir.mkdirs() && !dir.isDirectory) {
            warnings += "无法创建 $label 挂载点: ${dir.absolutePath}"
            return false
        }
        return true
    }

    // 符号链接在真实文件系统上 isDirectory 也会返回 true, 因此上面已先做 NOFOLLOW 清理。
    val rootfsSdcard = File(rootfs, "sdcard")
    if (!ensureDirectory(rootfsSdcard, "/sdcard") ||
        !ensureDirectory(rootStorageAlias, "/root/sdcard")
    ) {
        return SharedStorageBindings(emptyList(), warnings)
    }
    if (!storageRoot.isDirectory) {
        warnings += "共享存储根目录不可用: ${storageRoot.absolutePath}"
        return SharedStorageBindings(emptyList(), warnings)
    }

    val real = storageRoot.absolutePath
    return SharedStorageBindings(
        arguments = listOf("-b", "$real:/sdcard", "-b", "$real:/root/sdcard"),
        warnings = warnings,
    )
}

/** 仅供诊断: 判断某路径当前是否仍是符号链接(旧版遗留物观测点)。 */
internal fun isStraySymlink(path: File): Boolean =
    Files.isSymbolicLink(path.toPath()) && Files.exists(path.toPath(), LinkOption.NOFOLLOW_LINKS)
