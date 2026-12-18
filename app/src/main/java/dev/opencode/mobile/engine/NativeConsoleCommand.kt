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
            usesExistingPrivateMountNamespace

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
        val appMountNamespace = marker("__OPENCODE_APP_MOUNT_NS__")?.takeIf(String::isNotBlank)
        val selfMountNamespace = marker("__OPENCODE_SELF_MOUNT_NS__")?.takeIf(String::isNotBlank)
        val sharedMounts = marker("__OPENCODE_SHARED_MOUNTS__")
        val isolationError = when {
            appMountNamespace == null || selfMountNamespace == null ->
                "无法读取 OpenCode App 与 su 的 mount namespace，拒绝启用 Chroot"
            appMountNamespace == selfMountNamespace ->
                "su 与 OpenCode 官方 Web 引擎共用 mount namespace；为防止 Chroot 改动 Web 的挂载，已阻止启动"
            sharedMounts == "yes" ->
                "su 的 mount namespace 仍包含 shared mount，Chroot 挂载可能传播到其他进程，已阻止启动"
            sharedMounts != "no" ->
                "无法确认 su 的 mount propagation 已隔离，已阻止启动"
            else -> null
        }
        val usesExistingPrivateMountNamespace =
            namespaceMarker == "existing" && isolationError == null
        val canCreateMountNamespace = namespaceMarker == "ok" || namespaceMarker == "created" ||
            lines.any { it == "MOUNT_NS_OK" }
        val mountNamespaceError = marker("__OPENCODE_MOUNT_NS_ERROR__")?.takeIf(String::isNotBlank)
            ?: isolationError
        val capabilitySummary = effectiveCapabilitiesHex?.let { "CapEff=0x$it" } ?: "CapEff 不可读取"
        val diagnostic = when {
            exitCode != 0 -> "Root 探测命令退出，代码 $exitCode：$output"
            !isRoot -> "未能通过 su 获得 UID 0；请检查 Root 管理器中的 OpenCode 授权记录。"
            capabilityMask == null -> "Root 已授权，但无法读取 su 进程的 effective capabilities（/proc/self/status: CapEff）。为避免不安全挂载，暂不启用 Chroot。"
            !hasSysAdmin -> "Root 已授权，但 KernelSU 的 OpenCode Root App Profile 没有授予 CAP_SYS_ADMIN（$capabilitySummary）。CAP_SYS_ADMIN 是 mount/unshare 必需权限；请在该 Profile 的 Capabilities 中启用它。无需再次修改“挂载命名空间”。"
            !hasSysChroot -> "Root 已授权，但 KernelSU 的 OpenCode Root App Profile 没有授予 CAP_SYS_CHROOT（$capabilitySummary）。CAP_SYS_CHROOT 是执行 chroot 必需权限；请在该 Profile 的 Capabilities 中启用它。"
            !hasMount -> "Root 已授权，但系统找不到 mount 命令。"
            !hasChroot -> "Root 已授权，但系统找不到 chroot 命令。"
            !usesExistingPrivateMountNamespace ->
                "Root 已授权且 CAP_SYS_ADMIN/CAP_SYS_CHROOT 已具备，但 KernelSU 没有为 OpenCode 的 su 进程提供可用的独立 mount namespace。此版本只复用 KernelSU 已建立的私有命名空间，不会再调用不兼容的 Android mount 长选项；请检查 KernelSU 的 su 日志、App Profile 是否实际应用，以及内核 CONFIG_MNT_NS 支持。"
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

    internal fun buildChrootProbeCommand(probePath: String, appPid: Int = 1): String {
        require(appPid > 0) { "appPid must be a positive process id" }
        val d = "\$"
        val quotedPath = shellQuote(probePath)
        return listOf(
            "PROBE_DIR=$quotedPath",
            "APP_PID=$appPid",
            "MOUNT_PATH=${d}(command -v mount 2>/dev/null || true)",
            "CHROOT_PATH=${d}(command -v chroot 2>/dev/null || true)",
            "CAP_EFF=${d}(awk '/^CapEff:/ { print ${d}2; exit }' /proc/self/status 2>/dev/null || true)",
            "echo __OPENCODE_UID__=${d}(id -u)",
            "echo __OPENCODE_CAP_EFF__=${d}CAP_EFF",
            "echo __OPENCODE_MOUNT__=${d}MOUNT_PATH",
            "echo __OPENCODE_CHROOT__=${d}CHROOT_PATH",
            "mkdir -p \"${d}PROBE_DIR\" 2>/dev/null || true",
            "ROOT_NS=${d}(readlink /proc/1/ns/mnt 2>/dev/null || true)",
            "APP_NS=${d}(readlink /proc/${d}APP_PID/ns/mnt 2>/dev/null || true)",
            "SELF_NS=${d}(readlink /proc/self/ns/mnt 2>/dev/null || true)",
            "ROOT_NS=${d}(readlink /proc/1/ns/mnt 2>/dev/null || true)",
            "SHARED_MOUNTS=${d}(awk '{ for (i=7; i<=NF; i++) if (${d}i ~ /^shared:[0-9]+$/) found=1 } END { print found ? \"yes\" : \"no\" }' /proc/self/mountinfo 2>/dev/null || echo unknown)",
            "ROOT_MOUNT_LINE=${d}(awk '${d}5==\"/\" { print; exit }' /proc/self/mountinfo 2>/dev/null || true)",
            "ROOT_PRIVATE=no",
            "if [ -n \"${d}ROOT_MOUNT_LINE\" ]; then ROOT_PRIVATE=yes; case \" ${d}ROOT_MOUNT_LINE \" in *\" shared:\"*|*\" master:\"*|*\" propagate_from:\"*) ROOT_PRIVATE=no ;; esac; fi",
            "MOUNT_NS=blocked",
            "MOUNT_NS_ERROR=",
            "if [ -z \"${d}SELF_NS\" ] || [ -z \"${d}ROOT_NS\" ]; then",
            "  MOUNT_NS_ERROR=\"cannot read mount namespace identity\"",
            "elif [ -z \"${d}APP_NS\" ]; then",
            "  MOUNT_NS_ERROR=\"cannot read OpenCode app mount namespace\"",
            "elif [ \"${d}SELF_NS\" = \"${d}APP_NS\" ]; then",
            "  MOUNT_NS_ERROR=\"su shares OpenCode app mount namespace\"",
            "elif [ \"${d}SELF_NS\" = \"${d}ROOT_NS\" ]; then",
            "  MOUNT_NS_ERROR=\"su is still in PID 1 mount namespace\"",
            "elif [ \"${d}SHARED_MOUNTS\" != no ]; then",
            "  MOUNT_NS_ERROR=\"shared mount propagation detected or could not be checked\"",
            "elif [ \"${d}ROOT_PRIVATE\" != yes ]; then",
            "  MOUNT_NS_ERROR=\"root mount is still shared or mountinfo could not be read\"",
            "elif MOUNT_NS_ERROR=${d}(mount -t tmpfs tmpfs \"${d}PROBE_DIR\" 2>&1); then",
            "  if umount \"${d}PROBE_DIR\" 2>/dev/null; then MOUNT_NS=existing; else MOUNT_NS_ERROR=\"temporary tmpfs mount succeeded but umount failed\"; umount \"${d}PROBE_DIR\" >/dev/null 2>&1 || true; fi",
            "fi",
            "MOUNT_NS_ERROR=${d}(printf '%s' \"${d}MOUNT_NS_ERROR\" | tr '\\n' ' ' | tr '\\r' ' ')",
            "echo __OPENCODE_APP_MOUNT_NS__=${d}APP_NS",
            "echo __OPENCODE_SELF_MOUNT_NS__=${d}SELF_NS",
            "echo __OPENCODE_SHARED_MOUNTS__=${d}SHARED_MOUNTS",
            "echo __OPENCODE_MOUNT_NS__=${d}MOUNT_NS",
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
        sharedStorageRoot: String? = null,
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
        )
        if (!sharedStorageRoot.isNullOrBlank()) {
            command += listOf(
                "-b", "$sharedStorageRoot:/sdcard",
                "-b", "$sharedStorageRoot:/root/sdcard",
            )
        }
        command += listOf(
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
        useExistingPrivateMountNamespace: Boolean,
        sharedStorageRoot: String? = null,
        appPid: Int = 1,
    ): List<String> {
        require(appPid > 0) { "appPid must be a positive process id" }
        require(useExistingPrivateMountNamespace) {
            "Chroot requires a KernelSU-provided private mount namespace"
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
            "STORAGE_ROOT=${d}4",
            "APP_PID=$appPid",
            "# Re-check the actual su process namespace immediately before the first mount.",
            "APP_NS=${d}(readlink /proc/${d}APP_PID/ns/mnt 2>/dev/null || true)",
            "SELF_NS=${d}(readlink /proc/self/ns/mnt 2>/dev/null || true)",
            "ROOT_NS=${d}(readlink /proc/1/ns/mnt 2>/dev/null || true)",
            "SHARED_MOUNTS=${d}(awk '{ for (i=7; i<=NF; i++) if (${d}i ~ /^shared:[0-9]+$/) found=1 } END { print found ? \"yes\" : \"no\" }' /proc/self/mountinfo 2>/dev/null || echo unknown)",
            "ROOT_MOUNT_LINE=${d}(awk '${d}5==\"/\" { print; exit }' /proc/self/mountinfo 2>/dev/null || true)",
            "ROOT_PRIVATE=no",
            "if [ -n \"${d}ROOT_MOUNT_LINE\" ]; then ROOT_PRIVATE=yes; case \" ${d}ROOT_MOUNT_LINE \" in *\" shared:\"*|*\" master:\"*|*\" propagate_from:\"*) ROOT_PRIVATE=no ;; esac; fi",
            "if [ -z \"${d}APP_NS\" ] || [ -z \"${d}SELF_NS\" ] || [ -z \"${d}ROOT_NS\" ] || [ \"${d}APP_NS\" = \"${d}SELF_NS\" ] || [ \"${d}ROOT_NS\" = \"${d}SELF_NS\" ] || [ \"${d}SHARED_MOUNTS\" != no ] || [ \"${d}ROOT_PRIVATE\" != yes ]; then",
            "  echo '[Chroot] Chroot refusing: mount namespace is not isolated from the OpenCode Web app'",
            "  exit 125",
            "fi",
            "# Keep exec permission local to this private mount namespace.",
            "mkdir -p /mnt",
            "mount -t tmpfs -o mode=755,nosuid,nodev tmpfs /mnt",
            "mkdir -p /mnt/rootfs",
            "mount \"${d}ROOTFS\" /mnt/rootfs",
            "mount -o remount,bind,exec /mnt/rootfs",
            "ROOTFS_VIEW=/mnt/rootfs",
            "mkdir -p \"${d}ROOTFS_VIEW/dev/pts\" \"${d}ROOTFS_VIEW/proc\" \"${d}ROOTFS_VIEW/sys\" \"${d}ROOTFS_VIEW/workspace\" \"${d}ROOTFS_VIEW/sdcard\" \"${d}ROOTFS_VIEW/root/sdcard\" \"${d}ROOTFS_VIEW/root/.config/opencode\"",
            "# Android Toybox auto-detects directory-to-directory bind mounts.",
            "# Binding /dev/null onto a regular file makes Toybox try a loop device.",
            "mount /dev \"${d}ROOTFS_VIEW/dev\"",
            "mount /dev/pts \"${d}ROOTFS_VIEW/dev/pts\"",
            "mount -t proc -o ro,nosuid,nodev,noexec proc \"${d}ROOTFS_VIEW/proc\"",
            "mount -t sysfs -o ro,nosuid,nodev,noexec sysfs \"${d}ROOTFS_VIEW/sys\" 2>/dev/null || true",
            "mount \"${d}WORKSPACE\" \"${d}ROOTFS_VIEW/workspace\"",
            "mount \"${d}AUTH_DIR\" \"${d}ROOTFS_VIEW/root/.config/opencode\"",
            "if [ -n \"${d}STORAGE_ROOT\" ] && [ -d \"${d}STORAGE_ROOT\" ]; then",
            "  if mount \"${d}STORAGE_ROOT\" \"${d}ROOTFS_VIEW/sdcard\"; then",
            "    if mount \"${d}STORAGE_ROOT\" \"${d}ROOTFS_VIEW/root/sdcard\"; then echo '[Chroot] /sdcard 与 /root/sdcard 已挂载'; else echo '[Chroot] ERROR: /root/sdcard 挂载失败'; exit 126; fi",
            "  else echo '[Chroot] ERROR: /sdcard 挂载失败'; exit 126; fi",
            "fi",
            "cd \"${d}ROOTFS_VIEW\"",
            "exec chroot \"${d}ROOTFS_VIEW\" /usr/bin/env -i HOME=/root LANG=C.UTF-8 LC_ALL=C.UTF-8 PATH=/usr/local/bin:/usr/bin:/bin TERM=xterm-256color /usr/bin/script -qefc $scriptCommand /dev/null",
        ).joinToString("\n")
        val commandPrefix = listOf("/system/bin/sh", "-c")
        val namespaceCommand = (
            commandPrefix + listOf(
                shellQuote(script),
                "opencode-chroot-console",
                shellQuote(rootfs), shellQuote(workspace), shellQuote(authDir),
                shellQuote(sharedStorageRoot.orEmpty()),
            )
        ).joinToString(" ")
        return listOf("su", "-c", namespaceCommand)
    }

    /** POSIX single-quote escaping for paths containing spaces, quotes or shell syntax. */
    internal fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
