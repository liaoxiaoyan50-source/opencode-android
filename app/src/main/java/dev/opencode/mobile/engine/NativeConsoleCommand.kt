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
) {
    val available: Boolean
        get() = isRoot && hasUnshare && hasMount && hasChroot && canCreateMountNamespace
}

/** Builds commands for the foreground native console only. */
object NativeConsoleCommand {
    fun parseChrootCapabilities(exitCode: Int, output: String): ChrootCapabilities {
        val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val isRoot = lines.firstOrNull() == "0"
        val toolPaths = lines.drop(1)
        fun hasTool(name: String): Boolean = toolPaths.any { it == name || it.endsWith("/$name") }
        val hasUnshare = hasTool("unshare")
        val hasMount = hasTool("mount")
        val hasChroot = hasTool("chroot")
        val canCreateMountNamespace = lines.any { it == "MOUNT_NS_OK" }
        val diagnostic = when {
            exitCode != 0 -> "Root 探测命令退出，代码 $exitCode：$output"
            !isRoot -> "su 未返回 UID 0：${lines.firstOrNull() ?: "无输出"}"
            !hasUnshare -> "Root 已授权，但系统找不到 unshare 命令"
            !hasMount -> "Root 已授权，但系统找不到 mount 命令"
            !hasChroot -> "Root 已授权，但系统找不到 chroot 命令"
            !canCreateMountNamespace -> "Root 已授权，但私有 mount namespace 挂载测试失败"
            else -> null
        }
        return ChrootCapabilities(isRoot, hasUnshare, hasMount, hasChroot, canCreateMountNamespace, diagnostic)
    }

    internal fun buildChrootProbeCommand(probePath: String): String {
        val quotedPath = shellQuote(probePath)
        return listOf(
            "set -eu",
            "id -u",
            "command -v unshare",
            "command -v mount",
            "command -v chroot",
            "PROBE_DIR=$quotedPath",
            "mkdir -p \"\$PROBE_DIR\"",
            "if unshare -m /system/bin/sh -c 'mount --make-rprivate / && mount -t tmpfs tmpfs \"\$1\" && umount \"\$1\"' sh \"\$PROBE_DIR\" >/dev/null 2>&1; then",
            "  echo MOUNT_NS_OK",
            "else",
            "  echo MOUNT_NS_FAILED",
            "fi",
            "rmdir \"\$PROBE_DIR\" 2>/dev/null || true",
        ).joinToString("\\n")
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
        rows: Int = 24,
        columns: Int = 80,
    ): List<String> {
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
        val namespaceCommand = listOf(
            "unshare", "-m", "/system/bin/sh", "-c",
            shellQuote(script),
            "opencode-chroot-console",
            shellQuote(rootfs), shellQuote(workspace), shellQuote(authDir),
        ).joinToString(" ")
        return listOf("su", "-c", namespaceCommand)
    }

    /** POSIX single-quote escaping for paths containing spaces, quotes or shell syntax. */
    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
