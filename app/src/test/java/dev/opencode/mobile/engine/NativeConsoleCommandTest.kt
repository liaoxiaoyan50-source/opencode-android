package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeConsoleCommandTest {
    @Test
    fun `root probe requires uid zero and all namespace tools`() {
        val ready = NativeConsoleCommand.parseChrootCapabilities(0, "0\n/system/bin/unshare\n/system/bin/mount\n/system/bin/chroot\nMOUNT_NS_OK\n")
        assertTrue(ready.available)
        val nonRoot = NativeConsoleCommand.parseChrootCapabilities(0, "2000\n/system/bin/unshare\n/system/bin/mount\n/system/bin/chroot\nMOUNT_NS_OK\n")
        assertFalse(nonRoot.available)
        val missingTool = NativeConsoleCommand.parseChrootCapabilities(0, "0\n/system/bin/unshare\n/system/bin/mount\nMOUNT_NS_OK\n")
        assertFalse(missingTool.available)
        val blockedNamespace = NativeConsoleCommand.parseChrootCapabilities(0, "0\n/system/bin/unshare\n/system/bin/mount\n/system/bin/chroot\n")
        assertFalse(blockedNamespace.available)
        val denied = NativeConsoleCommand.parseChrootCapabilities(1, "Permission denied")
        assertFalse(denied.available)
    }

    @Test
    fun `chroot probe tests mount namespace on a temporary directory, not Android dev`() {
        val probe = NativeConsoleCommand.buildChrootProbeCommand("/data/local/tmp/opencode-probe")
        assertTrue(probe.contains("unshare -m"))
        assertTrue(probe.contains("/data/local/tmp/opencode-probe"))
        assertFalse(probe.contains("mount -t tmpfs tmpfs /dev"))
    }

    @Test
    fun `proot console starts an interactive shell through a guest pseudo terminal`() {
        val command = NativeConsoleCommand.buildProotCommand(
            nativeDir = "/data/app/lib/arm64",
            rootfs = "/data/user/0/dev.opencode.mobile/files/rootfs",
            workspace = "/storage/emulated/0/Android/data/dev.opencode.mobile/files/workspace",
            authDir = "/data/user/0/dev.opencode.mobile/files/oc-auth",
            execMode = ExecMode.DIRECT,
        )
        assertTrue(command.first().endsWith("/libproot.so"))
        assertTrue(command.containsAll(listOf("-r", "/data/user/0/dev.opencode.mobile/files/rootfs")))
        assertTrue(command.any { it.contains(":/workspace") })
        assertTrue(command.any { it.contains(":/root/.config/opencode") })
        assertTrue(command.contains("/usr/bin/script"))
        assertTrue(command.contains("-qefc"))
        assertTrue(command.any { it.contains("exec /bin/bash -i") })
        assertTrue(command.contains("TERM=xterm-256color"))
    }

    @Test
    fun `qemu proot console places qemu loader after working directory`() {
        val command = NativeConsoleCommand.buildProotCommand("/native", "/rootfs", "/workspace", "/auth", ExecMode.QEMU)
        val workDir = command.indexOf("-w")
        val qemu = command.indexOf("-q")
        assertTrue(workDir >= 0 && qemu == workDir + 2)
        assertTrue(command[qemu + 1].endsWith("/libqemu_aarch64.so"))
    }

    @Test
    fun `chroot console is private and only remounts a private rootfs bind executable`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/data/user/0/app/files/rootfs",
            workspace = "/data/user/0/app/files/work space",
            authDir = "/data/user/0/app/files/oc-auth",
        )
        assertEquals("su", command.first())
        assertEquals("-c", command[1])
        val script = command[2]
        assertTrue(script.contains("unshare -m"))
        assertTrue(script.contains("mount --make-rprivate /"))
        assertTrue(script.contains("mount --bind \"${'$'}ROOTFS\" /mnt/rootfs"))
        assertTrue(script.contains("mount -o remount,bind,exec /mnt/rootfs"))
        assertTrue(script.contains("ROOTFS_VIEW=/mnt/rootfs"))
        assertTrue(script.contains("mount -t devpts"))
        assertTrue(script.contains("mount -t proc"))
        assertTrue(script.contains("exec chroot \"${'$'}ROOTFS_VIEW\""))
        assertTrue(script.contains("/usr/bin/script -qefc"))
        assertTrue(script.contains("work space"))
        assertFalse(script.contains("mount -o remount,bind,exec \"${'$'}ROOTFS\""))
    }

    @Test
    fun `shell quoting prevents paths from escaping command arguments`() {
        assertEquals("'a'\"'\"'b'", NativeConsoleCommand.shellQuote("a'b"))
    }
}
