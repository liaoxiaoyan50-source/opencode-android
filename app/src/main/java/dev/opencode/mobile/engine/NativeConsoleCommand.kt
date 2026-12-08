package dev.opencode.mobile.engine

import java.math.BigInteger

/** Execution style for the native Ubuntu console. Independent from the background web engine. */
enum class NativeConsoleMode { PROOT, CHROOT }

data class ChrootCapabilities(
    val isRoot: Boolean,
    val hasUnshare: Boolean,
    val hasMount: Boolean,
    val hasChroot: Boolean,
    val canCreateMountNamespace: Boolean = false,
    val diagnostic: String? = null,
    val unshareCommand: String? = null,
    val usesExistingPrivateMountNamespace: Boolean = false,
    val mountNamespaceError: String? = null,
    val hasSysAdmin: Boolean = false,
    val hasSysChroot: Boolean = false,
    val effectiveCapabilitiesHex: String? = null,
) {
    val available: Boolean
        get() = isRoot && hasSysAdmin && hasSysChroot && hasMount && hasChroot &&
            (usesExistingPrivateMountNamespace || (hasUnshare && canCreateMountNamespace))

    val statusMessage: String
        get() = when {
            !available -> diagnostic ?: "Chroot 环境不可用；PRoot 仍可使用。"
            usesExistingPrivateMountNamespace -> "KernelSU 已为 OpenCode 提供独立 mount namespace，可以使用 Chroot。"
            else -> "Root 已授权，mount namespace 可用，可以使用 Chroot。"
        }
}

/** Builds commands for the foreground native console only. */
object NativeConsoleCommand {
    fun parseChrootCapabilities(exitCode: Int, output: String): ChrootCapabilities {
        val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        fun marker(name: String): String? = lines.firstNotNullOfOrNull { line ->
            line.takeIf { it.startsWith(name) }?.substringAfter('=')
        }
        val taggedUid = marker("__OPENCODE_UID__")
        val isRoot = (taggedUid ?: lines.firstOrNull()) == "0"
        val effectiveCapabilitiesHex = marker("__OPENCODE_CAP_EFF__")
            ?.removePrefix("0x")
            ?.takeIf { it.matches(Regex("^[0-9a-fA-F]+$")) }
        val capabilityMask = effectiveCapabilitiesHex?.let {
            runCatching { BigInteger(it, 16) }.getOrNull()
        }
        val hasSysAdmin = capabilityMask?.testBit(CAP_SYS_ADMIN) == true
        val hasSysChroot = capabilityMask?.testBit(CAP_SYS_CHROOT) == true
        val unshareCommand = marker("__OPENCODE_UNSHARE__")?.takeIf(String::isNotBlank)?.let { value -> if (value == "toybox" || value.endsWith("/toybox")) "toybox" else "unshare" }
        val hasUnshare = unshareCommand != null || lines.drop(1).any { it == "unshare" || it.endsWith("/unshare") }
        val hasMount = marker("__OPENCODE_MOUNT__")?.isNotBlank() == true || lines.drop(1).any { it == "mount" || it.endsWith("/mount") }
        val hasChroot = marker("__OPENCODE_CHROOT__")?.isNotBlank() == true || lines.drop(1).any { it == "chroot" || it.endsWith("/chroot") }
        val namespaceMarker = marker("__OPENCODE_MOUNT_NS__")
        val usesExistingPrivateMountNamespace = namespaceMarker == "existing"
        val canCreateMountNamespace = namespaceMarker == "ok" || namespaceMarker == "created" ||
            lines.any { it == "MOUNT_NS_OK" }
        val mountNamespaceError = marker("__OPENCODE_MOUNT_NS_ERROR__")?.takeIf(String::isNotBlank)
        val capabilitySummary = effectiveCapabilitiesHex?.let { "CapEff=0x$it" } ?: "CapEff 不可读取"
        val diagnostic = when {
            exitCode != 0 -> "Root 探测命令退出，代码 $exitCode：$output"
            !isRoot -> "未能通过 su 获得 UID 0；请检查 Root 管理器中的 OpenCode 授权记录。"
            capabilityMask == null -> "Root 已授权，但无法读取 su 进程的 effective capabilities（/proc/self/status: CapEff）。为避免不安全挂载，暂不启用 Chroot。"
            !hasSysAdmin -> "Root 已授权，但 KernelSU 的 OpenCode Root App Profile 没有授予 CAP_SYS_ADMIN（$capabilitySummary）。CAP_SYS_ADMIN 是 mount/unshare 必需权限；请在该 Profile 的 Capabilities 中启用它。无需再次修改“挂载命名空间”。"
            !hasSysChroot -> "Root 已授权，但 KernelSU 的 OpenCode Root App Profile 没有授予 CAP_SYS_CHROOT（$capabilitySummary）。CAP_SYS_CHROOT 是执行 chroot 必需权限；请在该 Profile 的 Capabilities 中启用它。"
            !hasMount -> "Root 已授权，但系统找不到 mount 命令。"
            !hasChroot -> "Root 已授权，但系统找不到 chroot 命令。"
            !usesExistingPrivateMountNamespace && !canCreateMountNamespace ->
                "Root 已授权，CAP_SYS_ADMIN/CAP_SYS_CHROOT 已具备，但当前 su 进程仍无法取得可挂载的私有 mount namespace。检查内核的 KernelSU namespace 支持和 SELinux 拒绝记录。"
            else -> null
        }
        val detailedDiagnostic = if (diagnostic != null && mountNamespaceError != null) {
            "$diagnostic 系统返回：$mountNamespaceError"
        } else diagnostic
        return ChrootCapabilities(
            isRoot = isRoot,
            hasUnshare = hasUnshare,
            hasMount = hasMount,
            hasChroot = hasChroot,
            canCreateMountNamespace = canCreateMountNamespace,
            diagnostic = detailedDiagnostic,
            unshareCommand = unshareCommand,
            usesExistingPrivateMountNamespace = usesExistingPrivateMountNamespace,
            mountNamespaceError = mountNamespaceError,
            hasSysAdmin = hasSysAdmin,
            hasSysChroot = hasSysChroot,
            effectiveCapabilitiesHex = effectiveCapabilitiesHex,
        )
    }

    private const val CAP_SYS_CHROOT = 18
    private const val CAP_SYS_ADMIN = 21

    internal fun buildChrootProbeCommand(probePath: String): String {
        val d = "\$"
        val quotedPath = shellQuote(probePath)
        val namespaceProbe = shellQuote(
            "mount --make-rprivate / && mkdir -p \"${d}1\" && mount -t tmpfs tmpfs \"${d}1\" && umount \"${d}1\" && rmdir \"${d}1\""
        )
        return listOf(
            "PROBE_DIR=$quotedPath",
            "UNSHARE_KIND=",
            "if command -v unshare >/dev/null 2>&1; then UNSHARE_KIND=unshare; elif command -v toybox >/dev/null 2>&1 && toybox --list 2>/dev/null | grep -qx unshare; then UNSHARE_KIND=toybox; fi",
            "MOUNT_PATH=${d}(command -v mount 2>/dev/null || true)",
            "CHROOT_PATH=${d}(command -v chroot 2>/dev/null || true)",
            "CAP_EFF=${d}(awk '/^CapEff:/ { print ${d}2; exit }' /proc/self/status 2>/dev/null || true)",
            "echo __OPENCODE_UID__=${d}(id -u)",
            "echo __OPENCODE_CAP_EFF__=${d}CAP_EFF",
            "echo __OPENCODE_UNSHARE__=${d}UNSHARE_KIND",
            "echo __OPENCODE_MOUNT__=${d}MOUNT_PATH",
            "echo __OPENCODE_CHROOT__=${d}CHROOT_PATH",
            "mkdir -p \"${d}PROBE_DIR\" 2>/dev/null || true",
            "ROOT_NS=${d}(readlink /proc/1/ns/mnt 2>/dev/null || true)",
            "SELF_NS=${d}(readlink /proc/self/ns/mnt 2>/dev/null || true)",
            "ROOT_PROPAGATION=private",
            "if grep -Eq '(^|[[:space:]])(shared|master|propagate_from):' /proc/self/mountinfo 2>/dev/null; then ROOT_PROPAGATION=shared; fi",
            "MOUNT_NS=blocked",
            "DIRECT_MOUNT_ERROR=",
            "UNSHARE_ERROR=",
            "if [ -n \"${d}SELF_NS\" ] && [ -n \"${d}ROOT_NS\" ] && [ \"${d}SELF_NS\" != \"${d}ROOT_NS\" ] && [ \"${d}ROOT_PROPAGATION\" = private ]; then",
            "  if DIRECT_MOUNT_ERROR=${d}(mount -t tmpfs tmpfs \"${d}PROBE_DIR\" 2>&1); then",
            "    if umount \"${d}PROBE_DIR\" 2>/dev/null; then MOUNT_NS=existing; else umount \"${d}PROBE_DIR\" >/dev/null 2>&1 || true; fi",
            "  fi",
            "fi",
            "if [ \"${d}MOUNT_NS\" = blocked ]; then",
            "  if [ \"${d}UNSHARE_KIND\" = toybox ]; then",
            "    UNSHARE_ERROR=${d}(toybox unshare -m /system/bin/sh -c $namespaceProbe sh \"${d}PROBE_DIR\" 2>&1) && MOUNT_NS=ok",
            "  elif [ \"${d}UNSHARE_KIND\" = unshare ]; then",
            "    UNSHARE_ERROR=${d}(unshare -m /system/bin/sh -c $namespaceProbe sh \"${d}PROBE_DIR\" 2>&1) && MOUNT_NS=ok",
            "  else",
            "    UNSHARE_ERROR=\"unshare command unavailable\"",
            "  fi",
            "fi",
            "MOUNT_NS_ERROR=${d}DIRECT_MOUNT_ERROR",
            "if [ -n \"${d}UNSHARE_ERROR\" ]; then MOUNT_NS_ERROR=\"${d}MOUNT_NS_ERROR; ${d}UNSHARE_ERROR\"; fi",
            "echo __OPENCODE_MOUNT_NS__=${d}MOUNT_NS",
            "MOUNT_NS_ERROR=${d}(printf '%s' \"${d}MOUNT_NS_ERROR\" | tr '\\n' ' ' | tr '\\r' ' ')",
            "echo __OPENCODE_MOUNT_NS_ERROR__=${d}MOUNT_NS_ERROR",
            "rmdir \"${d}PROBE_DIR\" 2>/dev/null || true",
            "exit 0",
        ).joinToString("\n")
    }
    fun buildProotCommand(
        nativeDir: String,
        rootfs: String,
        workspace: String,
        authDir: String,
        execMode: ExecMode,
        rows: Int = 24,
        columns: Int = 80,
    ): List<String> {
        val safeRows = rows.coerceIn(10, 100)
        val safeColumns = columns.coerceIn(30, 240)
        val command = mutableListOf(nativeDir + "/libproot.so", "--kill-on-exit", "-0", "-w", "/root")
        if (execMode == ExecMode.QEMU) command += listOf("-q", "$nativeDir/libqemu_aarch64.so")
        command += listOf(
            "-r", rootfs,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "$workspace:/workspace",
            "-b", "$authDir:/root/.config/opencode",
            "/usr/bin/env", "-i",
            "HOME=/root", "LANG=C.UTF-8", "LC_ALL=C.UTF-8",
            "PATH=/usr/local/bin:/usr/bin:/bin", "TERM=xterm-256color",
            "/usr/bin/script", "-qefc",
            "stty rows $safeRows cols $safeColumns; exec /bin/bash -i",
            "/dev/null",
        )
        return command
    }

    fun buildChrootCommand(
        rootfs: String,
        workspace: String,
        authDir: String,
        unshareCommand: String = "unshare",
        rows: Int = 24,
        columns: Int = 80,
        useExistingPrivateMountNamespace: Boolean = false,
    ): List<String> {
        require(unshareCommand == "unshare" || unshareCommand == "toybox") {
            "Unsupported unshare command"
        }
        val safeRows = rows.coerceIn(10, 100)
        val safeColumns = columns.coerceIn(30, 240)
        val guestShell = "stty rows $safeRows cols $safeColumns; exec /bin/bash -i"
        val scriptCommand = shellQuote(guestShell)
        val d = "${'$'}"
        val script = listOf(
            "set -eu",
            "ROOTFS=${d}1",
            "WORKSPACE=${d}2",
            "AUTH_DIR=${d}3",
            "mount --make-rprivate /",
            "# Keep exec permission local to this private mount namespace.",
            "mkdir -p /mnt",
            "mount -t tmpfs -o mode=755,nosuid,nodev tmpfs /mnt",
            "mkdir -p /mnt/rootfs",
            "mount --bind \"${d}ROOTFS\" /mnt/rootfs",
            "mount -o remount,bind,exec /mnt/rootfs",
            "ROOTFS_VIEW=/mnt/rootfs",
            "mkdir -p \"${d}ROOTFS_VIEW/dev\" \"${d}ROOTFS_VIEW/proc\" \"${d}ROOTFS_VIEW/sys\" \"${d}ROOTFS_VIEW/workspace\" \"${d}ROOTFS_VIEW/root/.config/opencode\"",
            "mount -t tmpfs -o mode=755,nosuid tmpfs \"${d}ROOTFS_VIEW/dev\"",
            "mkdir -p \"${d}ROOTFS_VIEW/dev/pts\" \"${d}ROOTFS_VIEW/dev/shm\"",
            "for device in null zero random urandom tty; do",
            "  if [ -e \"/dev/${d}device\" ]; then",
            "    : > \"${d}ROOTFS_VIEW/dev/${d}device\"",
            "    mount --bind \"/dev/${d}device\" \"${d}ROOTFS_VIEW/dev/${d}device\"",
            "  fi",
            "done",
            "mount -t devpts devpts \"${d}ROOTFS_VIEW/dev/pts\" -o nosuid,noexec,mode=0620,ptmxmode=0666",
            "ln -s pts/ptmx \"${d}ROOTFS_VIEW/dev/ptmx\"",
            "ln -s /proc/self/fd \"${d}ROOTFS_VIEW/dev/fd\"",
            "ln -s fd/0 \"${d}ROOTFS_VIEW/dev/stdin\"",
            "ln -s fd/1 \"${d}ROOTFS_VIEW/dev/stdout\"",
            "ln -s fd/2 \"${d}ROOTFS_VIEW/dev/stderr\"",
            "mount -t tmpfs -o mode=1777,nosuid,nodev tmpfs \"${d}ROOTFS_VIEW/dev/shm\"",
            "mount -t proc -o nosuid,nodev,noexec proc \"${d}ROOTFS_VIEW/proc\"",
            "mount -t sysfs -o ro,nosuid,nodev,noexec sysfs \"${d}ROOTFS_VIEW/sys\" 2>/dev/null || true",
            "mount --bind \"${d}WORKSPACE\" \"${d}ROOTFS_VIEW/workspace\"",
            "mount --bind \"${d}AUTH_DIR\" \"${d}ROOTFS_VIEW/root/.config/opencode\"",
            "exec chroot \"${d}ROOTFS_VIEW\" /usr/bin/env -i HOME=/root LANG=C.UTF-8 LC_ALL=C.UTF-8 PATH=/usr/local/bin:/usr/bin:/bin TERM=xterm-256color /usr/bin/script -qefc $scriptCommand /dev/null",
        ).joinToString("\n")
        val commandPrefix = if (useExistingPrivateMountNamespace) {
            listOf("/system/bin/sh", "-c")
        } else {
            val unsharePrefix = if (unshareCommand == "toybox") "toybox unshare" else "unshare"
            listOf(unsharePrefix, "-m", "/system/bin/sh", "-c")
        }
        val namespaceCommand = (
            commandPrefix + listOf(
                shellQuote(script),
                "opencode-chroot-console",
                shellQuote(rootfs), shellQuote(workspace), shellQuote(authDir),
            )
        ).joinToString(" ")
        return listOf("su", "-c", namespaceCommand)
    }

    /** POSIX single-quote escaping for paths containing spaces, quotes or shell syntax. */
    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
