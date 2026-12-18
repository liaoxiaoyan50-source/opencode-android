package dev.opencode.mobile.engine

/**
 * Builds the privileged launcher for the official OpenCode Web server.
 *
 * KernelSU grants the real UID 0 process. Its BusyBox unshare creates a private
 * mount namespace before any mount is performed. The server, detached PTY
 * daemon and every shell it creates inherit this namespace and the chroot.
 */
internal data class WebChrootLaunch(
    val command: List<String>,
    val stdinPayload: String,
)

internal object WebChrootCommand {
    private val busyBoxCandidates = listOf(
        "/data/adb/magisk/busybox",
        "/data/adb/ksu/bin/busybox",
        "/data/adb/ap/bin/busybox",
        "/system/xbin/busybox",
        "/system/bin/busybox",
    )

    private fun busyBoxDiscoveryScript(): String {
        val candidates = busyBoxCandidates.joinToString(" ") { NativeConsoleCommand.shellQuote(it) }
        return "eta_busybox=''; " +
            "for eta_candidate in $candidates; do " +
            "if [ -x \"\$eta_candidate\" ]; then eta_busybox=\"\$eta_candidate\"; break; fi; " +
            "done; " +
            "if [ -z \"\$eta_busybox\" ] && command -v busybox >/dev/null 2>&1; then " +
            "eta_busybox=\$(command -v busybox); fi"
    }

    private fun isolatedProbeScript(appPid: Int): String {
        val d = '$'
        return listOf(
            "set -eu",
            "APP_PID=$appPid",
            "PROBE_DIR=/data/local/tmp/opencode-web-mount-probe-$appPid",
            "mkdir -p \"${d}PROBE_DIR\"",
            "MOUNT_PATH=${d}(command -v mount 2>/dev/null || true)",
            "CHROOT_PATH=${d}(command -v chroot 2>/dev/null || true)",
            "CAP_EFF=${d}(awk '/^CapEff:/ { print ${d}2; exit }' /proc/self/status 2>/dev/null || true)",
            "echo __OPENCODE_UID__=${d}(id -u)",
            "echo __OPENCODE_CAP_EFF__=${d}CAP_EFF",
            "echo __OPENCODE_MOUNT__=${d}MOUNT_PATH",
            "echo __OPENCODE_CHROOT__=${d}CHROOT_PATH",
            "APP_NS=${d}(readlink /proc/${d}APP_PID/ns/mnt 2>/dev/null || true)",
            "SELF_NS=${d}(readlink /proc/self/ns/mnt 2>/dev/null || true)",
            "ROOT_NS=${d}(readlink /proc/1/ns/mnt 2>/dev/null || true)",
            "SHARED_MOUNTS=${d}(awk '{ for (i=7; i<=NF; i++) if (${d}i ~ /^shared:[0-9]+$/) found=1 } END { print found ? \"yes\" : \"no\" }' /proc/self/mountinfo 2>/dev/null || echo unknown)",
            "ROOT_MOUNT_LINE=${d}(awk '${d}5==\"/\" { print; exit }' /proc/self/mountinfo 2>/dev/null || true)",
            "ROOT_PRIVATE=no",
            "if [ -n \"${d}ROOT_MOUNT_LINE\" ]; then",
            "  ROOT_PRIVATE=yes",
            "  case \" ${d}ROOT_MOUNT_LINE \" in *\" shared:\"*|*\" master:\"*|*\" propagate_from:\"*) ROOT_PRIVATE=no ;; esac",
            "fi",
            "MOUNT_NS=blocked",
            "MOUNT_NS_ERROR=",
            "if [ \"${d}(id -u)\" != 0 ]; then",
            "  MOUNT_NS_ERROR='su did not provide UID 0'",
            "elif [ -z \"${d}CAP_EFF\" ] || [ -z \"${d}MOUNT_PATH\" ] || [ -z \"${d}CHROOT_PATH\" ]; then",
            "  MOUNT_NS_ERROR='required capabilities or mount/chroot commands are unavailable'",
            "elif [ -z \"${d}APP_NS\" ] || [ -z \"${d}SELF_NS\" ] || [ -z \"${d}ROOT_NS\" ]; then",
            "  MOUNT_NS_ERROR='cannot read mount namespace identity'",
            "elif [ \"${d}SELF_NS\" = \"${d}APP_NS\" ] || [ \"${d}SELF_NS\" = \"${d}ROOT_NS\" ]; then",
            "  MOUNT_NS_ERROR='unshare did not create an isolated mount namespace'",
            "elif [ \"${d}SHARED_MOUNTS\" != no ] || [ \"${d}ROOT_PRIVATE\" != yes ]; then",
            "  MOUNT_NS_ERROR='shared mount propagation detected or cannot be verified'",
            "elif mount -t tmpfs tmpfs \"${d}PROBE_DIR\" 2>/dev/null; then",
            "  if umount \"${d}PROBE_DIR\" 2>/dev/null; then MOUNT_NS=existing; else MOUNT_NS_ERROR='temporary tmpfs mount succeeded but umount failed'; umount \"${d}PROBE_DIR\" >/dev/null 2>&1 || true; fi",
            "else",
            "  MOUNT_NS_ERROR='private mount namespace cannot create a temporary tmpfs mount'",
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

    fun buildProbeCommand(appPid: Int): List<String> {
        require(appPid > 0) { "appPid must be a positive process id" }
        val outerScript = listOf(
            "set -eu",
            "echo __OPENCODE_UID__=\$(id -u)",
            "echo __OPENCODE_CAP_EFF__=\$(awk '/^CapEff:/ { print \$2; exit }' /proc/self/status 2>/dev/null || true)",
            "echo __OPENCODE_MOUNT__=\$(command -v mount 2>/dev/null || true)",
            "echo __OPENCODE_CHROOT__=\$(command -v chroot 2>/dev/null || true)",
            busyBoxDiscoveryScript(),
            "[ -n \"\$eta_busybox\" ] || { echo '[Chroot] KernelSU BusyBox is unavailable' >&2; exit 127; }",
            "echo __OPENCODE_UNSHARE__=busybox",
            "exec \"\$eta_busybox\" unshare -m --propagation private " +
                "\"\$eta_busybox\" sh -c ${NativeConsoleCommand.shellQuote(isolatedProbeScript(appPid))}",
        ).joinToString("\n")
        return listOf(
            "su",
            "-c",
            "/system/bin/sh -c ${NativeConsoleCommand.shellQuote(outerScript)}",
        )
    }

    fun buildServerCommand(
        rootfs: String,
        workspace: String,
        authDir: String,
        appPid: Int,
        port: Int,
        ptySocketDir: String,
        password: String,
        proxy: String,
        sharedStorageRoot: String?,
    ): WebChrootLaunch {
        require(appPid > 0) { "appPid must be a positive process id" }
        require(port in 1..65535) { "port must be between 1 and 65535" }
        require(ptySocketDir.startsWith("/") && !ptySocketDir.split('/').contains("..")) {
            "PTY socket directory must be an absolute guest path"
        }
        require(!password.contains('\n') && !password.contains('\r')) {
            "password must not contain line breaks"
        }
        require(!proxy.contains('\n') && !proxy.contains('\r')) {
            "proxy must not contain line breaks"
        }

        val d = '$'
        val innerScript = listOf(
            "set -eu",
            "ROOTFS=${NativeConsoleCommand.shellQuote(rootfs)}",
            "WORKSPACE=${NativeConsoleCommand.shellQuote(workspace)}",
            "AUTH_DIR=${NativeConsoleCommand.shellQuote(authDir)}",
            "STORAGE_ROOT=${NativeConsoleCommand.shellQuote(sharedStorageRoot.orEmpty())}",
            "APP_PID=$appPid",
            "PTY_SOCKET_DIR=${NativeConsoleCommand.shellQuote(ptySocketDir)}",
            "if [ \"${d}(id -u)\" != 0 ]; then echo '[Chroot] su did not provide UID 0' >&2; exit 126; fi",
            "[ -d \"${d}ROOTFS\" ] || { echo '[Chroot] Ubuntu rootfs is missing' >&2; exit 126; }",
            "[ -d \"${d}WORKSPACE\" ] || { echo '[Chroot] workspace is missing' >&2; exit 126; }",
            "[ -d \"${d}AUTH_DIR\" ] || { echo '[Chroot] OpenCode config is missing' >&2; exit 126; }",
            "APP_NS=${d}(readlink /proc/${d}APP_PID/ns/mnt 2>/dev/null || true)",
            "SELF_NS=${d}(readlink /proc/self/ns/mnt 2>/dev/null || true)",
            "ROOT_NS=${d}(readlink /proc/1/ns/mnt 2>/dev/null || true)",
            "SHARED_MOUNTS=${d}(awk '{ for (i=7; i<=NF; i++) if (${d}i ~ /^shared:[0-9]+$/) found=1 } END { print found ? \"yes\" : \"no\" }' /proc/self/mountinfo 2>/dev/null || echo unknown)",
            "ROOT_MOUNT_LINE=${d}(awk '${d}5==\"/\" { print; exit }' /proc/self/mountinfo 2>/dev/null || true)",
            "ROOT_PRIVATE=no",
            "if [ -n \"${d}ROOT_MOUNT_LINE\" ]; then",
            "  ROOT_PRIVATE=yes",
            "  case \" ${d}ROOT_MOUNT_LINE \" in *\" shared:\"*|*\" master:\"*|*\" propagate_from:\"*) ROOT_PRIVATE=no ;; esac",
            "fi",
            "if [ -z \"${d}APP_NS\" ] || [ -z \"${d}SELF_NS\" ] || [ -z \"${d}ROOT_NS\" ] || [ \"${d}SELF_NS\" = \"${d}APP_NS\" ] || [ \"${d}SELF_NS\" = \"${d}ROOT_NS\" ] || [ \"${d}SHARED_MOUNTS\" != no ] || [ \"${d}ROOT_PRIVATE\" != yes ]; then",
            "  echo '[Chroot] Chroot refusing: mount namespace is not private and isolated from Android' >&2",
            "  exit 125",
            "fi",
            "mkdir -p /mnt",
            "mount -t tmpfs -o mode=755,nosuid,nodev tmpfs /mnt",
            "mkdir -p /mnt/rootfs",
            "mount \"${d}ROOTFS\" /mnt/rootfs",
            "mount -o remount,bind,exec /mnt/rootfs",
            "ROOTFS_VIEW=/mnt/rootfs",
            // OpenCode PTY validates cache ownership against process.getuid(); never reuse PRoot-owned cache.
            "ROOT_CACHE_DIR=\"${d}ROOTFS_VIEW/root/.local/opencode-root-cache\"",
            "if [ -L \"${d}ROOT_CACHE_DIR\" ]; then echo '[Chroot] refusing symlinked PTY cache root' >&2; exit 126; fi",
            "mkdir -p \"${d}ROOT_CACHE_DIR\"",
            "chown 0:0 \"${d}ROOT_CACHE_DIR\"",
            "chmod 700 \"${d}ROOT_CACHE_DIR\"",
            "mkdir -p \"${d}ROOTFS_VIEW/dev/pts\" \"${d}ROOTFS_VIEW/proc\" \"${d}ROOTFS_VIEW/sys\" \"${d}ROOTFS_VIEW/workspace\" \"${d}ROOTFS_VIEW/sdcard\" \"${d}ROOTFS_VIEW/root/sdcard\" \"${d}ROOTFS_VIEW/root/.config/opencode\" \"${d}ROOTFS_VIEW/x\"",
            "mount /dev \"${d}ROOTFS_VIEW/dev\"",
            "mount /dev/pts \"${d}ROOTFS_VIEW/dev/pts\"",
            "mount -t proc -o ro,nosuid,nodev,noexec proc \"${d}ROOTFS_VIEW/proc\"",
            "mount -t sysfs -o ro,nosuid,nodev,noexec sysfs \"${d}ROOTFS_VIEW/sys\" 2>/dev/null || true",
            "mount \"${d}WORKSPACE\" \"${d}ROOTFS_VIEW/workspace\"",
            "mount \"${d}AUTH_DIR\" \"${d}ROOTFS_VIEW/root/.config/opencode\"",
            "while [ \"${d}STORAGE_ROOT\" != \"${d}{STORAGE_ROOT%/}\" ]; do STORAGE_ROOT=\"${d}{STORAGE_ROOT%/}\"; done",
            "if [ -n \"${d}STORAGE_ROOT\" ] && [ -d \"${d}STORAGE_ROOT\" ]; then",
            "  case \"${d}STORAGE_ROOT\" in",
            "    /storage/emulated/*)",
            "      STORAGE_USER_ID=\"${d}{STORAGE_ROOT##*/}\"",
            "      case \"${d}STORAGE_USER_ID\" in \"\"|*[!0-9]*) echo '[Chroot] invalid Android storage user id' >&2; exit 126 ;; esac",
            "      RAW_STORAGE_SOURCE=\"/data/media/${d}STORAGE_USER_ID\"",
            "      if [ -d \"${d}RAW_STORAGE_SOURCE\" ]; then",
            "        STORAGE_SOURCE=\"${d}RAW_STORAGE_SOURCE\"",
            "      else",
            "        APP_STORAGE_SOURCE=\"/proc/${d}APP_PID/root${d}STORAGE_ROOT\"",
            "        if [ -d \"${d}APP_STORAGE_SOURCE\" ]; then STORAGE_SOURCE=\"${d}APP_STORAGE_SOURCE\"; else echo '[Chroot] ERROR: Android storage source is unreachable' >&2; exit 126; fi",
            "      fi",
            "      ;;",
            "    *)",
            "      APP_STORAGE_SOURCE=\"/proc/${d}APP_PID/root${d}STORAGE_ROOT\"",
            "      if [ -d \"${d}APP_STORAGE_SOURCE\" ]; then STORAGE_SOURCE=\"${d}APP_STORAGE_SOURCE\"; else echo '[Chroot] ERROR: Android storage source is unreachable' >&2; exit 126; fi",
            "      ;;",
            "  esac",
            "  if ! mount \"${d}STORAGE_SOURCE\" \"${d}ROOTFS_VIEW/sdcard\"; then echo '[Chroot] ERROR: /sdcard bind failed' >&2; exit 126; fi",
            "  if ! mount \"${d}STORAGE_SOURCE\" \"${d}ROOTFS_VIEW/root/sdcard\"; then echo '[Chroot] ERROR: /root/sdcard bind failed' >&2; exit 126; fi",
            "fi",
            "[ -x \"${d}ROOTFS_VIEW/usr/bin/env\" ] || { echo '[Chroot] rootfs /usr/bin/env is not executable' >&2; exit 126; }",
            "cd \"${d}ROOTFS_VIEW\"",
            // Ownership marker for this app's rootfs. A chroot server reports /proc/<pid>/root
            // as /mnt/rootfs (shared by every app using this path), so cleanup additionally
            // checks this marker inside the chroot before killing a matching process.
            "MARKER_DIR=\"${d}ROOTFS_VIEW/root/.local/state/opencode\"",
            "mkdir -p \"${d}MARKER_DIR\"",
            "printf '%s\\n' \"${d}APP_PID\" > \"${d}MARKER_DIR/web-server.owner\"",
            "exec chroot \"${d}ROOTFS_VIEW\" /usr/bin/env -i \\",
            "  HOME=/root USER=root LOGNAME=root SHELL=/bin/bash \\",
            "  LANG=C.UTF-8 LC_ALL=C.UTF-8 \\",
            "  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \\",
            "  XDG_DATA_HOME=/root/.local/share XDG_STATE_HOME=/root/.local/state XDG_CACHE_HOME=/root/.local/opencode-root-cache TMPDIR=/root/.local/tmp \\",
            "  OPENCODE_PTY_SOCKET_DIR=\"${d}PTY_SOCKET_DIR\" \\",
            "  OPENCODE_PASSWORD=\"\$OC_PASSWORD\" HTTP_PROXY=\"\$OC_PROXY\" HTTPS_PROXY=\"\$OC_PROXY\" \\",
            "  NO_PROXY=127.0.0.1,localhost opencode serve --hostname 127.0.0.1 --port $port",
        ).joinToString("\n")

        val outerScript = listOf(
            "set -eu",
            // Secrets arrive over stdin, never as visible su arguments.
            "IFS= read -r OC_PASSWORD || { echo '[Chroot] missing startup password' >&2; exit 126; }",
            "IFS= read -r OC_PROXY || { echo '[Chroot] missing startup proxy' >&2; exit 126; }",
            "export OC_PASSWORD OC_PROXY",
            busyBoxDiscoveryScript(),
            "[ -n \"\$eta_busybox\" ] || { echo '[Chroot] KernelSU BusyBox is unavailable' >&2; exit 127; }",
            "exec \"\$eta_busybox\" unshare -m --propagation private " +
                "\"\$eta_busybox\" sh -c ${NativeConsoleCommand.shellQuote(innerScript)}",
        ).joinToString("\n")

        return WebChrootLaunch(
            command = listOf(
                "su",
                "-c",
                "/system/bin/sh -c ${NativeConsoleCommand.shellQuote(outerScript)}",
            ),
            stdinPayload = "$password\n$proxy\n",
        )
    }
    /**
     * Kill leftover root-chroot `opencode serve` processes owned by this app.
     *
     * Force-stopping the app does not kill root-owned processes started through `su`;
     * without this cleanup every cold start leaks one server and its port. A live
     * chroot server always reports /proc/<pid>/root as /mnt/rootfs (a shared name), so
     * the app is identified by its reserved port range instead: only processes whose
     * `--port` falls inside [portMin, portMax] are touched. Another app's chroot server
     * on a different port is never affected.
     */
    fun buildStaleCleanupCommand(rootfs: String, portMin: Int, portMax: Int): String {
        require(portMin in 1..65535) { "portMin must be between 1 and 65535" }
        require(portMax in portMin..65535) { "portMax must be >= portMin and <= 65535" }
        val d = '$'
        return listOf(
            "set -eu",
            "ROOTFS=${NativeConsoleCommand.shellQuote(rootfs)}",
            "PORT_MIN=$portMin",
            "PORT_MAX=$portMax",
            "for pid in ${d}(pgrep -f '^opencode serve' 2>/dev/null || true); do",
            "  [ \"${d}pid\" = \"${d}${d}\" ] && continue",
            "  PROC_ROOT=${d}(readlink /proc/${d}pid/root 2>/dev/null || true)",
            "  if [ \"${d}PROC_ROOT\" != \"${d}ROOTFS\" ] && [ \"${d}PROC_ROOT\" != /mnt/rootfs ]; then",
            "    continue",
            "  fi",
            // Require this app's ownership marker. It must be probed through /proc/<pid>/root:
            // a chroot server reports PROC_ROOT as the shared alias /mnt/rootfs, which only
            // resolves inside that server's own mount namespace. Referencing $PROC_ROOT/...
            // from this cleanup shell's namespace therefore never finds the marker, so every
            // stale server would silently survive cleanup. /proc/<pid>/root reaches the dead
            // process's root in its namespace and works even after the old rootfs was renamed.
            "  if [ ! -f \"/proc/${d}pid/root/root/.local/state/opencode/web-server.owner\" ]; then",
            "    continue",
            "  fi",
            "  PROC_ARGS=${d}(tr '\\0' ' ' < /proc/${d}pid/cmdline 2>/dev/null || true)",
            "  PORT_VALUE=${d}(echo \"${d}PROC_ARGS\" | sed -n 's/.*--port \\([0-9][0-9]*\\).*/\\1/p')",
            "  [ -n \"${d}PORT_VALUE\" ] || continue",
            "  if [ \"${d}PORT_VALUE\" -ge \"${d}PORT_MIN\" ] && [ \"${d}PORT_VALUE\" -le \"${d}PORT_MAX\" ]; then",
            "    kill -9 \"${d}pid\" 2>/dev/null || true",
            "  fi",
            "done",
            "rm -f \"${d}ROOTFS/root/.local/state/opencode/web-server.pid\" \"${d}ROOTFS/root/.local/state/opencode/web-server.owner\"",
            "exit 0",
        ).joinToString("\n")
    }
}
