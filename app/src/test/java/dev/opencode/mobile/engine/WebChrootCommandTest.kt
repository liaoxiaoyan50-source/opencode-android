package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebChrootCommandTest {
    @Test
    fun webEngineLaunchesThroughSuAndPrivateMountNamespace() {
        val launch = WebChrootCommand.buildServerCommand(
            rootfs = "/data/user/0/dev.opencodemobile/files/rootfs",
            workspace = "/data/user/0/dev.opencodemobile/files/workspace",
            authDir = "/data/user/0/dev.opencodemobile/files/oc-auth",
            appPid = 4242,
            port = 49375,
            ptySocketDir = "/x",
            password = "0123456789abcdef0123456789abcdef",
            proxy = "",
            sharedStorageRoot = "/storage/emulated/0/",
        )
        val command = launch.command
        val script = command.last()

        assertEquals("su", command.first())
        assertEquals("-c", command[1])
        assertTrue(script.contains("if [ \"$(id -u)\" != 0 ]"))
        assertTrue(script.contains("APP_PID=4242"))
        assertTrue(script.contains("/proc/\$APP_PID/ns/mnt"))
        assertTrue(script.contains("/proc/self/ns/mnt"))
        assertTrue(script.contains("/proc/1/ns/mnt"))
        assertTrue(script.contains("exec \"\$eta_busybox\" unshare -m --propagation private"))
        assertTrue(script.contains("/data/adb/ksu/bin/busybox"))
        assertTrue(script.contains("SHARED_MOUNTS"))
        assertTrue(script.contains("ROOT_PRIVATE"))
        assertTrue(script.contains("mount -t tmpfs"))
        assertTrue(script.contains("mount -o remount,bind,exec /mnt/rootfs"))
        assertTrue(script.contains("mount /dev \"\$ROOTFS_VIEW/dev\""))
        assertTrue(script.contains("mount -t proc -o ro,nosuid,nodev,noexec"))
        assertTrue(script.contains("mount -t sysfs -o ro"))
        assertTrue(script.contains("mount \"\$WORKSPACE\" \"\$ROOTFS_VIEW/workspace\""))
        assertTrue(script.contains("mount \"\$AUTH_DIR\" \"\$ROOTFS_VIEW/root/.config/opencode\""))
        assertTrue(script.contains("while [ \"\$STORAGE_ROOT\" != \"\${STORAGE_ROOT%/}\" ]; do STORAGE_ROOT=\"\${STORAGE_ROOT%/}\"; done"))
        assertTrue(script.contains("/storage/emulated/0/"))
        assertTrue(script.contains("STORAGE_USER_ID=\"\${STORAGE_ROOT##*/}\""))
        assertTrue(script.contains("RAW_STORAGE_SOURCE=\"/data/media/\$STORAGE_USER_ID\""))
        assertTrue(script.contains("mount \"\$STORAGE_SOURCE\" \"\$ROOTFS_VIEW/sdcard\""))
        assertTrue(script.contains("mount \"\$STORAGE_SOURCE\" \"\$ROOTFS_VIEW/root/sdcard\""))
        assertTrue(script.contains("ROOTFS_VIEW/sdcard"))
        assertTrue(script.contains("ROOTFS_VIEW/root/sdcard"))
        assertTrue(script.contains("APP_STORAGE_SOURCE=\"/proc/\$APP_PID/root\$STORAGE_ROOT\""))
        assertFalse(script.contains("mount \"\$STORAGE_ROOT\" \"\$ROOTFS_VIEW/sdcard\""))
        assertTrue(script.contains("cd \"\$ROOTFS_VIEW\""))
        assertTrue(script.contains("exec chroot \"\$ROOTFS_VIEW\""))
        assertTrue(script.contains("MARKER_DIR=") && script.contains("web-server.owner"),
            "launcher must stamp an ownership marker for safe stale-process cleanup")
        assertTrue(script.contains("opencode serve --hostname 127.0.0.1 --port 49375"))
        assertTrue(script.contains("OPENCODE_PTY_SOCKET_DIR=\"\$PTY_SOCKET_DIR\""))
        assertTrue(script.contains("XDG_CACHE_HOME=/root/.local/opencode-root-cache"))
        assertTrue(script.contains("chown 0:0 \"\$ROOT_CACHE_DIR\""))
        assertTrue(script.contains("chmod 700 \"\$ROOT_CACHE_DIR\""))
        assertTrue(script.indexOf("Chroot refusing") < script.indexOf("mount -t tmpfs"))
        assertTrue(script.contains("unshare -m --propagation private"))
        assertFalse(script.contains("0123456789abcdef0123456789abcdef"))
        assertTrue(launch.stdinPayload.startsWith("0123456789abcdef0123456789abcdef\n"))
    }

    @Test
    fun webChrootNeverExposesStorageWithoutAndroidPermission() {
        val launch = WebChrootCommand.buildServerCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            appPid = 7,
            port = 49376,
            ptySocketDir = "/x",
            password = "password",
            proxy = "",
            sharedStorageRoot = null,
        )

        assertFalse(launch.command.last().contains("/storage/emulated/0"))
    }

    @Test
    fun webChrootProbeUsesRootBusyBoxUnshareAndVerifiesTheNewNamespace() {
        val command = WebChrootCommand.buildProbeCommand(appPid = 4242)
        val script = command.last()

        assertEquals("su", command.first())
        assertEquals("-c", command[1])
        assertTrue(script.contains("/data/adb/ksu/bin/busybox"))
        assertTrue(script.contains("unshare -m --propagation private"))
        assertTrue(script.contains("APP_PID=4242"))
        assertTrue(script.contains("/proc/\$APP_PID/ns/mnt"))
        assertTrue(script.contains("/proc/self/ns/mnt"))
        assertTrue(script.contains("/proc/1/ns/mnt"))
        assertTrue(script.contains("CapEff:"))
        assertTrue(script.contains("__OPENCODE_CAP_EFF__"))
        assertTrue(script.contains("__OPENCODE_MOUNT__"))
        assertTrue(script.contains("__OPENCODE_CHROOT__"))
        assertTrue(script.contains("mount -t tmpfs"))
        assertTrue(script.contains("__OPENCODE_MOUNT_NS__"))
    }

    @Test
    fun webChrootRejectsInvalidPortAndProcessIdentity() {
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            WebChrootCommand.buildServerCommand(
                rootfs = "/rootfs",
                workspace = "/workspace",
                authDir = "/auth",
                appPid = 0,
                port = 49375,
                ptySocketDir = "/x",
                password = "password",
                proxy = "",
                sharedStorageRoot = null,
            )
        }
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            WebChrootCommand.buildServerCommand(
                rootfs = "/rootfs",
                workspace = "/workspace",
                authDir = "/auth",
                appPid = 7,
                port = 0,
                ptySocketDir = "/x",
                password = "password",
                proxy = "",
                sharedStorageRoot = null,
            )
        }
    }
    @Test
    fun staleCleanupOnlyTargetsThisAppsReservedPortRange() {
        val script = WebChrootCommand.buildStaleCleanupCommand(
            rootfs = "/data/user/0/dev.opencodemobile/files/rootfs",
            portMin = 49375,
            portMax = 49435,
        )
        assertTrue(script.contains("PORT_MIN=49375"))
        assertTrue(script.contains("PORT_MAX=49435"))
        assertTrue(script.contains("pgrep -f '^opencode serve'"))
        assertTrue(script.contains("readlink /proc/\$pid/root"))
        assertTrue(script.contains("/mnt/rootfs"))
        assertTrue(script.contains("--port"))
        assertTrue(script.contains("kill -9"))
        assertTrue(script.contains("web-server.owner"), "cleanup must require this app's ownership marker")
        // The marker must be probed via /proc/<pid>/root, not $PROC_ROOT: a chroot server
        // reports /mnt/rootfs, which does not resolve from the cleanup shell's namespace.
        assertTrue(
            script.contains("/proc/\$pid/root/root/.local/state/opencode/web-server.owner"),
            "ownership marker must be checked through /proc/<pid>/root across mount namespaces",
        )
        assertFalse(
            script.contains("\$PROC_ROOT/root/.local/state/opencode/web-server.owner"),
            "must not gate the owner check on the shared /mnt/rootfs alias",
        )
        assertFalse(script.contains("pkill -f 'opencode'"), "must not kill unrelated opencode processes")
    }

    @Test
    fun staleCleanupRejectsInvalidPortRanges() {
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            WebChrootCommand.buildStaleCleanupCommand("/rootfs", 0, 49435)
        }
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            WebChrootCommand.buildStaleCleanupCommand("/rootfs", 49435, 49375)
        }
    }

}
