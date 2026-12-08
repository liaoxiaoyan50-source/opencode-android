package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebChrootCommandTest {
    @Test
    fun `web engine launches through su and a verified private mount namespace`"() {
        val launch = WebChrootCommand.buildServerCommand(
            rootfs = "/data/user/0/dev.opencodemobile/files/rootfs",
            workspace = "/data/user/0/dev.opencodemobile/files/workspace",
            authDir = "/data/user/0/dev.opencodemobile/files/oc-auth",
            appPid = 4242,
            port = 49375,
            ptySocketDir = "/x",
            password = "0123456789abcdef0123456789abcdef",
            proxy = "",
            sharedStorageRoot = "/storage/emulated/0",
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
        assertTrue(script.contains("SHARED_MOUNTS"))
        assertTrue(script.contains("ROOT_PRIVATE"))
        assertTrue(script.contains("mount -t tmpfs"))
        assertTrue(script.contains("mount -o remount,bind,exec /mnt/rootfs"))
        assertTrue(script.contains("mount -o bind /dev"))
        assertTrue(script.contains("mount -t proc"))
        assertTrue(script.contains("mount -t sysfs -o ro"))
        assertTrue(script.contains("mount \"\$WORKSPACE\" \"\$ROOTFS_VIEW/workspace\""))
        assertTrue(script.contains("mount \"\$AUTH_DIR\" \"\$ROOTFS_VIEW/root/.config/opencode\""))
        assertTrue(script.contains("mount -o bind \"\$STORAGE_ROOT\" \"\$ROOTFS_VIEW/sdcard\""))
        assertTrue(script.contains("exec chroot \"\$ROOTFS_VIEW\""))
        assertTrue(script.contains("opencode serve --hostname 127.0.0.1 --port 49375"))
        assertTrue(script.contains("OPENCODE_PTY_SOCKET_DIR=\"\$PTY_SOCKET_DIR\""))
        assertTrue(script.indexOf("Chroot refusing") < script.indexOf("mount -t tmpfs"))
        assertFalse(script.contains("unshare -m"), "当前设备通过 su 预先建立并验证私有 namespace")
        assertFalse(script.contains("0123456789abcdef0123456789abcdef"))
        assertTrue(launch.stdinPayload.startsWith("0123456789abcdef0123456789abcdef
"))
    }

    @Test
    fun `web chroot never exposes shared storage unless Android permission was granted`"() {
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
        assertFalse(launch.command.last().contains("mount -o bind \"\$STORAGE_ROOT\""))
    }

    @Test
    fun `web chroot rejects invalid port and process identity`"() {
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
}
