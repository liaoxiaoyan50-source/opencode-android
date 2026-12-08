package dev.opencode.mobile.engine

/** Execution style for the native Ubuntu console. Independent from the background web engine. */
enum class NativeConsoleMode { PROOT, CHROOT }

data class ChrootCapabilities(
    val isRoot: Boolean,
    val hasUnshare: Boolean,
    val hasMount: Boolean,
    val hasChroot: Boolean,
    val canCreateMountNamespace: Boolean = false,
    val diagnostic: String? = null,
    /** "unshare" for a standalone binary, "toybox" for the Android Toybox applet. */
    val unshareCommand: String? = null,
) {
    val available: Boolean
        get() = isRoot && hasUnshare && hasMount && hasChroot &&
            canCreateMountNamespace && unshareCommand != null

    val statusMessage: String
        get() = diagnostic ?: when {
            !isRoot -> "没有检测到 Root 授权。请在 Root 管理器中允许 OpenCode 使用超级用户权限，然后点重连。"
            !hasUnshare -> "Root 已授权，但系统没有可用的 unshare 命令（独立程序或 Toybox applet）；暂时无法创建 Chroot 挂载命名空间。"
            !hasMount -> "Root 已授权，但系统找不到 mount 命令，无法挂载 Ubuntu 文件系统。"
            !hasChroot -> "Root 已授权，但系统找不到 chroot 命令。"
            !canCreateMountNamespace -> "Root 已授权，unshare 命令也存在，但系统拒绝创建或挂载私有 mount namespace。"
            else -> "Root 已授权，Chroot 所需的挂载命名空间能力可用。"
        }
}

/** Builds commands for the foreground native console only. */
object NativeConsoleCommand {
    /**
     * Parse explicit marker lines rather than relying on line order. Root managers may print
     * banners or diagnostic messages before the shell's stdout.
     */
    fun parseChrootCapabilities(exitCode: Int, output: String): ChrootCapabilities {
        val markers = output.lineSequence().map(String::trim).mapNotNull { line ->
            if (!line.startsWith("__OPENCODE_")) return@mapNotNull null
            val separator = line.indexOf('=')
            if (separator < 0) return@mapNotNull null
            line.substring(0, separator) to line.substring(separator + 1)
        }.toMap()

        val unshareCommand = markers["__OPENCODE_UNSHARE__"]
            ?.takeIf { it == "unshare" || it == "toybox" }
        val isRoot = markers["__OPENCODE_UID__"] == "0"
        val hasMount = !markers["__OPENCODE_MOUNT__"].isNullOrBlank()
        val hasChroot = !markers["__OPENCODE_CHROOT__"].isNullOrBlank()
        val canCreateMountNamespace = markers["__OPENCODE_MOUNT_NS__"] == "ok"
        val diagnostic = when {
            exitCode != 0 -> "Root 检测命令失败，退出代码 $exitCode。"
            !isRoot -> "su 未返回 UID 0（实际返回：${markers["__OPENCODE_UID__"] ?: "无"}）。"
            unshareCommand == null -> "Root 已授权，但系统找不到 unshare 或 Toybox unshare。"
            !hasMount -> "Root 已授权，但系统找不到 mount 命令。"
            !hasChroot -> "Root 已授权，但系统找不到 chroot 命令。"
            !canCreateMountNamespace -> "Root 已授权，unshare 命令也存在，但创建或挂载私有 mount namespace 失败。"
            else -> null
        }
        return ChrootCapabilities(
            isRoot = isRoot,
            hasUnshare = unshareCommand != null,
            hasMount = hasMount,
            hasChroot = hasChroot,
            canCreateMountNamespace = canCreateMountNamespace,
            diagnostic = diagnostic,
            unshareCommand = unshareCommand,
        )
    }

    /** Runs a real, temporary tmpfs mount inside a private namespace without touching /dev. */
    internal fun buildChrootProbeCommand(probePath: String): String {
        val quotedPath = shellQuote(probePath)
        val namespaceProbe = listOf(
            "mount --make-rprivate /",
            "mkdir -p \"\$1\"",
            "mount -t tmpfs tmpfs \"\$1\"",
            "umount \"\$1\"",
            "rmdir \"\$1\"",
        ).joinToString(" && ")
        return listOf(
            "set +e",
            "ROOT_UID=\"\$(id -u 2>/dev/null)\"",
            "UNSHARE_KIND=",
            "if command -v unshare >/dev/null 2>&1; then UNSHARE_KIND=unshare; " +
                "elif toybox --list 2>/dev/null | grep -qx unshare; then UNSHARE_KIND=toybox; fi",
            "MOUNT_PATH=\$(command -v mount 2>/dev/null)",
            "CHROOT_PATH=\$(command -v chroot 2>/dev/null)",
            "printf '__OPENCODE_UID__=%s\\n' \"\$ROOT_UID\"",
            "printf '__OPENCODE_UNSHARE__=%s\\n' \"\$UNSHARE_KIND\"",
            "printf '__OPENCODE_MOUNT__=%s\\n' \"\$MOUNT_PATH\"",
            "printf '__OPENCODE_CHROOT__=%s\\n' \"\$CHROOT_PATH\"",
            "MOUNT_NS=blocked",
            "if [ \"\$ROOT_UID\" = 0 ] && [ -n \"\$UNSHARE_KIND\" ] && [ -n \"\$MOUNT_PATH\" ] && [ -n \"\$CHROOT_PATH\" ]; then",
            "  if [ \"\$UNSHARE_KIND\" = toybox ]; then",
            "    toybox unshare -m /system/bin/sh -c ${shellQuote(namespaceProbe)} sh $quotedPath >/dev/null 2>&1 && MOUNT_NS=ok",
            "  else",
            "    unshare -m /system/bin/sh -c ${shellQuote(namespaceProbe)} sh $quotedPath >/dev/null 2>&1 && MOUNT_NS=ok",
            "  fi",
            "fi",
            "printf '__OPENCODE_MOUNT_NS__=%s\\n' \"\$MOUNT_NS\"",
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
        val unsharePrefix = if (unshareCommand == "toybox") "toybox unshare" else "unshare"
        val namespaceCommand = listOf(
            unsharePrefix, "-m", "/system/bin/sh", "-c",
            shellQuote(script),
            "opencode-chroot-console",
            shellQuote(rootfs), shellQuote(workspace), shellQuote(authDir),
        ).joinToString(" ")
        return listOf("su", "-c", namespaceCommand)
    }

    /** POSIX single-quote escaping for paths containing spaces, quotes or shell syntax. */
    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
