package dev.opencode.mobile.engine

/**
 * Builds the privileged launcher for the official OpenCode Web server.
 *
 * The su process must already be in a KernelSU-provided private mount namespace.
 * The launcher rechecks that invariant immediately before the first mount, then
 * bind-mounts only the app workspace, OpenCode config and explicitly authorized
 * shared storage into a temporary executable view of the existing rootfs.
 */
internal data class WebChrootLaunch(
    val command: List<String>,
    val stdinPayload: String,
)

internal object WebChrootCommand {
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
        val script = listOf(
            "set -eu",
            // Secrets and proxy values arrive over stdin, never as visible su arguments.
            "IFS= read -r OC_PASSWORD || { echo '[Chroot] missing startup password' >&2; exit 126; }",
            "IFS= read -r OC_PROXY || { echo '[Chroot] missing startup proxy' >&2; exit 126; }",
            "ROOTFS=${NativeConsoleCommand.shellQuote(rootfs)}",
            "WORKSPACE=${NativeConsoleCommand.shellQuote(workspace)}",
            "AUTH_DIR=${NativeConsoleCommand.shellQuote(authDir)}",
            "STORAGE_ROOT=${NativeConsoleCommand.shellQuote(sharedStorageRoot.orEmpty())}",
            "APP_PID=$appPid",
            "PTY_SOCKET_DIR=${NativeConsoleCommand.shellQuote(ptySocketDir)}",
            "if [ \"$(id -u)\" != 0 ]; then echo '[Chroot] su did not provide UID 0' >&2; exit 126; fi",
            "[ -d \"${d}ROOTFS\" ] || { echo '[Chroot] Ubuntu rootfs is missing' >&2; exit 126; }",
            "[ -d \"${d}WORKSPACE\" ] || { echo '[Chroot] workspace is missing' >&2; exit 126; }",
            "[ -d \"${d}AUTH_DIR\" ] || { echo '[Chroot] OpenCode config is missing' >&2; exit 126; }",
            // Never make mounts until the actual su process is proven isolated.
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
            // Mount the app-private rootfs through a private tmpfs view so exec can be
            // enabled locally without remounting the host /data filesystem.
            "mkdir -p /mnt",
            "mount -t tmpfs -o mode=755,nosuid,nodev tmpfs /mnt",
            "mkdir -p /mnt/rootfs",
            "mount \"${d}ROOTFS\" /mnt/rootfs",
            "mount -o remount,bind,exec /mnt/rootfs",
            "ROOTFS_VIEW=/mnt/rootfs",
            "mkdir -p \"${d}ROOTFS_VIEW/dev/pts\" \"${d}ROOTFS_VIEW/proc\" \"${d}ROOTFS_VIEW/sys\" \"${d}ROOTFS_VIEW/workspace\" \"${d}ROOTFS_VIEW/sdcard\" \"${d}ROOTFS_VIEW/root/.config/opencode\" \"${d}ROOTFS_VIEW/x\"",
            "mount /dev \"${d}ROOTFS_VIEW/dev\"",
            "mount /dev/pts \"${d}ROOTFS_VIEW/dev/pts\"",
            "mount -t proc -o ro,nosuid,nodev,noexec proc \"${d}ROOTFS_VIEW/proc\"",
            "mount -t sysfs -o ro,nosuid,nodev,noexec sysfs \"${d}ROOTFS_VIEW/sys\" 2>/dev/null || true",
            "mount \"${d}WORKSPACE\" \"${d}ROOTFS_VIEW/workspace\"",
            "mount \"${d}AUTH_DIR\" \"${d}ROOTFS_VIEW/root/.config/opencode\"",
            "if [ -n \"${d}STORAGE_ROOT\" ] && [ -d \"${d}STORAGE_ROOT\" ]; then",
            "  if mount \"${d}STORAGE_ROOT\" \"${d}ROOTFS_VIEW/sdcard\"; then echo '[Chroot] /sdcard mounted'; else echo '[Chroot] WARNING: /sdcard mount failed'; fi",
            "fi",
            "[ -x \"${d}ROOTFS_VIEW/usr/bin/env\" ] || { echo '[Chroot] rootfs /usr/bin/env is not executable' >&2; exit 126; }",
            "cd \"${d}ROOTFS_VIEW\"",
            "exec chroot \"${d}ROOTFS_VIEW\" /usr/bin/env -i \\",
            "  HOME=/root USER=root LOGNAME=root SHELL=/bin/bash \\",
            "  LANG=C.UTF-8 LC_ALL=C.UTF-8 \\",
            "  PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \\",
            "  XDG_DATA_HOME=/root/.local/share XDG_STATE_HOME=/root/.local/state TMPDIR=/root/.local/tmp \\",
            "  OPENCODE_PTY_SOCKET_DIR=\"${d}PTY_SOCKET_DIR\" \\",
            "  OPENCODE_PASSWORD=\"${d}OC_PASSWORD\" HTTP_PROXY=\"${d}OC_PROXY\" HTTPS_PROXY=\"${d}OC_PROXY\" \\",
            "  NO_PROXY=127.0.0.1,localhost opencode serve --hostname 127.0.0.1 --port $port",
        ).joinToString("\n")

        return WebChrootLaunch(
            command = listOf(
                "su",
                "-c",
                "/system/bin/sh -c ${NativeConsoleCommand.shellQuote(script)}",
            ),
            stdinPayload = "$password\n$proxy\n",
        )
    }
}
