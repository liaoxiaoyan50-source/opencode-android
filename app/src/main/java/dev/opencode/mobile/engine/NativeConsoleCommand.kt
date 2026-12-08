package dev.opencode.mobile.engine

/** Execution style for the native Ubuntu console. Independent from the background web engine. */
enum class NativeConsoleMode { PROOT, CHROOT }

data class ChrootCapabilities(
    val isRoot: Boolean,
    val hasUnshare: Boolean,
    val hasMount: Boolean,
    val hasChroot: Boolean,
    val canCreateMountNamespace: Boolean = false,
) {
    val available: Boolean
        get() = isRoot && hasUnshare && hasMount && hasChroot && canCreateMountNamespace
}

/**
 * Builds commands for the foreground native console only.
 *
 * Chroot is deliberately isolated in a private mount namespace. The temporary mounts disappear
 * when the console process exits; this code never changes the background OpenCode server.
 */
object NativeConsoleCommand {
    fun parseChrootCapabilities(exitCode: Int, output: String): ChrootCapabilities {
        if (exitCode != 0) return ChrootCapabilities(false, false, false, false)
        val lines = output.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        val isRoot = lines.firstOrNull() == "0"
        val toolPaths = lines.drop(1)
        fun hasTool(name: String): Boolean =
            toolPaths.any { it == name || it.endsWith("/$name") }
        return ChrootCapabilities(
            isRoot = isRoot,
            hasUnshare = hasTool("unshare"),
            hasMount = hasTool("mount"),
            hasChroot = hasTool("chroot"),
            canCreateMountNamespace = lines.any { it == "MOUNT_NS_OK" },
        )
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
        val command = mutableListOf(
            "$nativeDir/libproot.so",
            "--kill-on-exit",
            "-0",
            "-w",
            "/root",
        )
        if (execMode == ExecMode.QEMU) {
            command += listOf("-q", "$nativeDir/libqemu_aarch64.so")
        }
        command += listOf(
            "-r", rootfs,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "$workspace:/workspace",
            "-b", "$authDir:/root/.config/opencode",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "LANG=C.UTF-8",
            "LC_ALL=C.UTF-8",
            "PATH=/usr/local/bin:/usr/bin:/bin",
            "TERM=xterm-256color",
            "/usr/bin/script",
            "-qefc",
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
        val isolatedMountScript = """
            set -eu
            ROOTFS=${'$'}1
            WORKSPACE=${'$'}2
            AUTH_DIR=${'$'}3

            # unshare -m gave this process a private mount table. Make all mounts private
            # before creating guest mounts so nothing propagates back to Android.
            mount --make-rprivate /

            # Android app data can be mounted noexec. Give only this private bind mount
            # an exec flag; never remount the original /data filesystem.
            mkdir -p /mnt
            mount -t tmpfs -o mode=755,nosuid,nodev tmpfs /mnt
            mkdir -p /mnt/rootfs
            mount --bind "${'$'}ROOTFS" /mnt/rootfs
            mount -o remount,bind,exec /mnt/rootfs
            ROOTFS_VIEW=/mnt/rootfs
            mkdir -p "${'$'}ROOTFS_VIEW/dev" "${'$'}ROOTFS_VIEW/proc" "${'$'}ROOTFS_VIEW/sys" \
                "${'$'}ROOTFS_VIEW/workspace" "${'$'}ROOTFS_VIEW/root/.config/opencode"

            # Build a minimal, private /dev instead of bind-mounting Android's whole /dev.
            mount -t tmpfs -o mode=755,nosuid tmpfs "${'$'}ROOTFS_VIEW/dev"
            mkdir -p "${'$'}ROOTFS_VIEW/dev/pts" "${'$'}ROOTFS_VIEW/dev/shm"
            for device in null zero random urandom tty; do
                if [ -e "/dev/${'$'}device" ]; then
                    : > "${'$'}ROOTFS_VIEW/dev/${'$'}device"
                    mount --bind "/dev/${'$'}device" "${'$'}ROOTFS_VIEW/dev/${'$'}device"
                fi
            done
            mount -t devpts devpts "${'$'}ROOTFS_VIEW/dev/pts" \
                -o nosuid,noexec,mode=0620,ptmxmode=0666
            ln -s pts/ptmx "${'$'}ROOTFS_VIEW/dev/ptmx"
            ln -s /proc/self/fd "${'$'}ROOTFS_VIEW/dev/fd"
            ln -s fd/0 "${'$'}ROOTFS_VIEW/dev/stdin"
            ln -s fd/1 "${'$'}ROOTFS_VIEW/dev/stdout"
            ln -s fd/2 "${'$'}ROOTFS_VIEW/dev/stderr"
            mount -t tmpfs -o mode=1777,nosuid,nodev tmpfs "${'$'}ROOTFS_VIEW/dev/shm"

            mount -t proc -o nosuid,nodev,noexec proc "${'$'}ROOTFS_VIEW/proc"
            # sysfs is useful but not required for a command shell on kernels that deny it.
            mount -t sysfs -o ro,nosuid,nodev,noexec sysfs "${'$'}ROOTFS_VIEW/sys" 2>/dev/null || true
            mount --bind "${'$'}WORKSPACE" "${'$'}ROOTFS_VIEW/workspace"
            mount --bind "${'$'}AUTH_DIR" "${'$'}ROOTFS_VIEW/root/.config/opencode"

            exec chroot "${'                HOME=/root LANG=C.UTF-8 LC_ALL=C.UTF-8 \
                PATH=/usr/local/bin:/usr/bin:/bin TERM=xterm-256color \
                /usr/bin/script -qefc $scriptCommand /dev/null
        """.trimIndent()
        val namespaceCommand = listOf(
            "unshare", "-m", "/system/bin/sh", "-c",
            shellQuote(isolatedMountScript),
            "opencode-chroot-console",
            shellQuote(rootfs),
            shellQuote(workspace),
            shellQuote(authDir),
        ).joinToString(" ")
        return listOf("su", "-c", namespaceCommand)
    }

    /** POSIX single-quote escaping: safe for paths containing spaces, quotes or shell syntax. */
    internal fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"
}
}ROOTFS_VIEW" /usr/bin/env -i \
                HOME=/root LANG=C.UTF-8 LC_ALL=C.UTF-8 \
                PATH=/usr/local/bin:/usr/bin:/bin TERM=xterm-256color \
                /usr/bin/script -qefc $scriptCommand /dev/null
        """.trimIndent()
        val namespaceCommand = listOf(
            "unshare", "-m", "/system/bin/sh", "-c",
            shellQuote(isolatedMountScript),
            "opencode-chroot-console",
            shellQuote(rootfs),
            shellQuote(workspace),
            shellQuote(authDir),
        ).joinToString(" ")
        return listOf("su", "-c", namespaceCommand)
    }

    /** POSIX single-quote escaping: safe for paths containing spaces, quotes or shell syntax. */
    internal fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\"'\"'") + "'"
}
