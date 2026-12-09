package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeConsoleCommandTest {
    @Test
    fun `root probe parses tagged output even when su prints a banner first`() {
        val output = listOf(
            "Superuser granted",
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000240000",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_MOUNT_NS__=existing",
            "__OPENCODE_APP_MOUNT_NS__=mnt:[4026533000]",
            "__OPENCODE_SELF_MOUNT_NS__=mnt:[4026533001]",
            "__OPENCODE_SHARED_MOUNTS__=no",
        ).joinToString("\n")
        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertTrue(capabilities.isRoot)
        assertTrue(capabilities.available)
    }

    @Test
    fun `root grant is reported separately from blocked mount namespace support`() {
        val output = listOf(
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000240000",
            "__OPENCODE_UNSHARE__=unshare",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_MOUNT_NS__=blocked",
            "__OPENCODE_MOUNT_NS_ERROR__=unshare: Operation not permitted",
        ).joinToString("\n")
        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertTrue(capabilities.isRoot)
        assertFalse(capabilities.available)
        assertTrue(capabilities.statusMessage.contains("Root 已授权"))
        assertTrue(capabilities.statusMessage.contains("mount namespace"))
        assertTrue(capabilities.statusMessage.contains("Operation not permitted"))
    }


    @Test
    fun `existing KernelSU private mount namespace enables Chroot without unshare`() {
        val output = listOf(
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000240000",
            "__OPENCODE_UNSHARE__=",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_MOUNT_NS__=existing",
            "__OPENCODE_APP_MOUNT_NS__=mnt:[4026533000]",
            "__OPENCODE_SELF_MOUNT_NS__=mnt:[4026533001]",
            "__OPENCODE_SHARED_MOUNTS__=no",
        ).joinToString("\n")

        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertTrue(capabilities.isRoot)
        assertTrue(capabilities.available)
    }

    @Test
    fun `Chroot is not enabled by an unshare probe unless KernelSU namespace exists`() {
        val output = listOf(
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000240000",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_MOUNT_NS__=ok",
        ).joinToString("\n")

        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertFalse(capabilities.usesExistingPrivateMountNamespace)
        assertFalse(capabilities.available)
    }


    @Test
    fun `Chroot probe compares the su namespace with the OpenCode app namespace`() {
        val probe = NativeConsoleCommand.buildChrootProbeCommand(
            "/data/local/tmp/opencode-probe",
            appPid = 4242,
        )

        assertTrue(probe.contains("APP_PID=4242"))
        assertTrue(probe.contains("/proc/\$APP_PID/ns/mnt"))
        assertTrue(probe.contains("SELF_NS") && probe.contains("APP_NS"))
        assertTrue(probe.contains("su shares OpenCode app mount namespace"))
        assertTrue(probe.contains("__OPENCODE_APP_MOUNT_NS__"))
        assertTrue(probe.contains("__OPENCODE_SHARED_MOUNTS__"))
    }

    @Test
    fun `Chroot probe refuses a namespace shared with the Web app process`() {
        val probe = NativeConsoleCommand.buildChrootProbeCommand(
            "/data/local/tmp/opencode-probe",
            appPid = 4242,
        )

        assertTrue(probe.contains("su shares OpenCode app mount namespace"))
        assertTrue(probe.contains("shared:[0-9]+"))
        assertTrue(probe.contains("MOUNT_NS=blocked"))
    }


    @Test
    fun `Chroot parser rejects the Web app mount namespace`() {
        val output = listOf(
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000240000",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_APP_MOUNT_NS__=mnt:[4026533000]",
            "__OPENCODE_SELF_MOUNT_NS__=mnt:[4026533000]",
            "__OPENCODE_SHARED_MOUNTS__=no",
            "__OPENCODE_MOUNT_NS__=existing",
        ).joinToString("\n")

        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertFalse(capabilities.available)
        assertTrue(capabilities.statusMessage.contains("共用 mount namespace"))
    }

    @Test
    fun `Chroot parser rejects mount propagation shared with other processes`() {
        val output = listOf(
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000240000",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_APP_MOUNT_NS__=mnt:[4026533000]",
            "__OPENCODE_SELF_MOUNT_NS__=mnt:[4026533001]",
            "__OPENCODE_SHARED_MOUNTS__=yes",
            "__OPENCODE_MOUNT_NS__=existing",
        ).joinToString("\n")

        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertFalse(capabilities.available)
        assertTrue(capabilities.statusMessage.contains("shared mount"))
    }

    @Test
    fun `root probe checks app namespace and every shared mount propagation record`() {
        val probe = NativeConsoleCommand.buildChrootProbeCommand("/data/local/tmp/opencode-probe")

        assertTrue(probe.contains("/proc/self/ns/mnt"))
        assertTrue(probe.contains("/proc/1/ns/mnt"))
        assertTrue(probe.contains("ROOT_MOUNT_LINE"))
        assertTrue(probe.contains("awk"))
        assertTrue(probe.contains("awk '$5=="))
        assertFalse(probe.contains("grep -Eq '(^|[[:space:]])(shared|master|propagate_from):' /proc/self/mountinfo"))
    }

    @Test
    fun `root probe must not use util-linux propagation syntax unsupported by Android Toybox`() {
        val probe = NativeConsoleCommand.buildChrootProbeCommand("/data/local/tmp/opencode-probe")

        assertFalse(probe.contains("mount --make-rprivate /"))
        assertFalse(probe.contains("unshare -m"))
        assertTrue(probe.contains("MOUNT_NS_ERROR"))
    }

    @Test
    fun `root probe reports missing CAP_SYS_ADMIN instead of generic namespace failure`() {
        val output = listOf(
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000040000",
            "__OPENCODE_UNSHARE__=unshare",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_MOUNT_NS__=blocked",
            "__OPENCODE_MOUNT_NS_ERROR__=unshare: Operation not permitted",
        ).joinToString("\n")

        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertTrue(capabilities.statusMessage.contains("CAP_SYS_ADMIN"))
        assertTrue(capabilities.statusMessage.contains("CapEff"))
    }

    @Test
    fun `root probe checks both capabilities required for Chroot`() {
        val output = listOf(
            "__OPENCODE_UID__=0",
            "__OPENCODE_CAP_EFF__=0000000000200000",
            "__OPENCODE_UNSHARE__=unshare",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_MOUNT_NS__=existing",
            "__OPENCODE_APP_MOUNT_NS__=mnt:[4026533000]",
            "__OPENCODE_SELF_MOUNT_NS__=mnt:[4026533001]",
            "__OPENCODE_SHARED_MOUNTS__=no",
        ).joinToString("\n")

        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)

        assertTrue(capabilities.statusMessage.contains("CAP_SYS_CHROOT"))
    }

    @Test
    fun `root probe collects effective capabilities and mount namespace diagnostics`() {
        val probe = NativeConsoleCommand.buildChrootProbeCommand("/data/local/tmp/opencode-probe")

        assertTrue(probe.contains("/proc/self/status"))
        assertTrue(probe.contains("__OPENCODE_CAP_EFF__"))
        assertTrue(probe.contains("__OPENCODE_MOUNT_NS_ERROR__"))
        assertTrue(probe.contains("/proc/self/mountinfo"))
    }

    @Test
    fun `probe uses an explicit mount operation compatible with Android Toybox`() {
        val probe = NativeConsoleCommand.buildChrootProbeCommand("/data/local/tmp/opencode-probe")

        assertTrue(probe.contains("/data/local/tmp/opencode-probe"))
        assertTrue(probe.contains("mount -t tmpfs tmpfs"))
        assertTrue(probe.contains("umount"))
        assertFalse(probe.contains("toybox --list"))
        assertFalse(probe.contains("mount --make-rprivate /"))
        assertFalse(probe.contains("unshare -m"))
    }

    @Test
    fun `existing KernelSU private mount namespace runs Chroot without nested unshare`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
        )

        assertFalse(command[2].contains("unshare -m"))
        assertTrue(command[2].contains("/system/bin/sh -c"))
        assertFalse(command[2].contains("mount --make-rprivate /"))
    }

    @Test
    fun `root probe requires uid zero and reports missing superuser access`() {
        val output = listOf(
            "__OPENCODE_UID__=2000",
            "__OPENCODE_UNSHARE__=unshare",
            "__OPENCODE_MOUNT__=/system/bin/mount",
            "__OPENCODE_CHROOT__=/system/bin/chroot",
            "__OPENCODE_MOUNT_NS__=ok",
        ).joinToString("\n")
        val capabilities = NativeConsoleCommand.parseChrootCapabilities(0, output)
        assertFalse(capabilities.isRoot)
        assertFalse(capabilities.available)
        assertTrue(capabilities.statusMessage.contains("未能通过 su 获得 UID 0"))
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
        assertTrue(command.contains("-0"), "PRoot console must retain fake-root identity mapping")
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
    fun `Chroot rechecks namespace isolation in the actual su mount process before mounting`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
            appPid = 4242,
        )
        val script = command[2]
        val firstMount = script.indexOf("mount -t tmpfs")
        val namespaceGuard = script.indexOf("Chroot refusing")

        assertTrue(script.contains("APP_PID=4242"))
        assertTrue(script.contains("/proc/") && script.contains("/ns/mnt"))
        assertTrue(script.contains("ROOT_NS=") && script.contains("readlink /proc/1/ns/mnt"))
        assertTrue(script.contains("SHARED_MOUNTS"))
        assertTrue(script.contains("ROOT_MOUNT_LINE="))
        assertTrue(script.contains("ROOT_PRIVATE"))
        assertTrue(script.contains("master:"))
        assertTrue(namespaceGuard >= 0 && namespaceGuard < firstMount)
    }

    @Test
    fun `chroot console bind mounts the whole dev directory without loop binding device nodes`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
        )
        val script = command[2]

        assertTrue(script.contains("mount /dev \"${'$'}ROOTFS_VIEW/dev\""))
        assertTrue(script.contains("ROOTFS_VIEW/dev"))
        assertFalse(script.contains("for device in null zero random urandom tty"))
        assertFalse(script.contains("losetup"))
    }

    @Test
    fun `chroot console is private and only remounts a private rootfs bind executable`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/data/user/0/app/files/rootfs",
            workspace = "/data/user/0/app/files/work space",
            authDir = "/data/user/0/app/files/oc-auth",
            useExistingPrivateMountNamespace = true,
        )
        assertEquals("su", command.first())
        assertEquals("-c", command[1])
        val script = command[2]
        assertFalse(script.contains("unshare -m"))
        assertFalse(script.contains("mount --make-rprivate /"))
        assertTrue(script.contains("mount \"${'$'}ROOTFS\" /mnt/rootfs"))
        assertTrue(script.contains("mount -o remount,bind,exec /mnt/rootfs"))
        assertTrue(script.contains("ROOTFS_VIEW=/mnt/rootfs"))
        assertTrue(script.contains("mount /dev \"${'$'}ROOTFS_VIEW/dev\""))
        assertFalse(script.contains("mount -t devpts"))
        assertTrue(script.contains("mount -t proc -o ro,nosuid,nodev,noexec"))
        val enterRootfs = script.indexOf("cd \"${'$'}ROOTFS_VIEW\"")
        val chrootExec = script.indexOf("exec chroot \"${'$'}ROOTFS_VIEW\"")
        assertTrue(enterRootfs >= 0 && chrootExec > enterRootfs)
        assertTrue(script.contains("/usr/bin/script -qefc"))
        assertTrue(script.contains("work space"))
        assertFalse(script.contains("mount -o remount,bind,exec \"${'$'}ROOTFS\""))
    }
    @Test
    fun `proot console maps shared storage only when an authorized root is provided`() {
        val withoutStorage = NativeConsoleCommand.buildProotCommand(
            nativeDir = "/native",
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            execMode = ExecMode.DIRECT,
        )
        val withStorage = NativeConsoleCommand.buildProotCommand(
            nativeDir = "/native",
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            execMode = ExecMode.DIRECT,
            sharedStorageRoot = "/storage/emulated/0",
        )

        assertFalse(withoutStorage.contains("/storage/emulated/0:/sdcard"))
        assertTrue(withStorage.containsAll(listOf("-b", "/storage/emulated/0:/sdcard", "-b", "/storage/emulated/0:/root/sdcard")))
    }

    @Test
    fun `chroot console mounts the authorized shared-storage directory`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
            sharedStorageRoot = "/storage/emulated/0",
        )

        assertTrue(command[2].contains("STORAGE_ROOT="))
        assertTrue(command[2].contains("/storage/emulated/0"))
        assertTrue(command[2].contains("/sdcard"))
        assertTrue(command[2].contains("/root/sdcard"))
    }

    @Test
    fun `chroot console does not expose shared storage without an authorized root`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
        )

        assertTrue(command[2].contains("STORAGE_ROOT="))
        assertFalse(command[2].contains("/storage/emulated/0"))
    }

    @Test
    fun `shell quoting prevents paths from escaping command arguments`() {
        assertEquals("'a'\"'\"'b'", NativeConsoleCommand.shellQuote("a'b"))
    }
}
}ROOTFS_VIEW\"")
        val chrootExec = script.indexOf("exec chroot \"${'
        assertTrue(script.contains("/usr/bin/script -qefc"))
        assertTrue(script.contains("work space"))
        assertFalse(script.contains("mount -o remount,bind,exec \"${'$'}ROOTFS\""))
    }

    @Test
    fun `proot console maps shared storage only when an authorized root is provided`() {
        val withoutStorage = NativeConsoleCommand.buildProotCommand(
            nativeDir = "/native",
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            execMode = ExecMode.DIRECT,
        )
        val withStorage = NativeConsoleCommand.buildProotCommand(
            nativeDir = "/native",
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            execMode = ExecMode.DIRECT,
            sharedStorageRoot = "/storage/emulated/0",
        )

        assertFalse(withoutStorage.contains("/storage/emulated/0:/sdcard"))
        assertTrue(withStorage.containsAll(listOf("-b", "/storage/emulated/0:/sdcard", "-b", "/storage/emulated/0:/root/sdcard")))
    }

    @Test
    fun `chroot console mounts the authorized shared-storage directory`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
            sharedStorageRoot = "/storage/emulated/0",
        )

        assertTrue(command[2].contains("STORAGE_ROOT="))
        assertTrue(command[2].contains("/storage/emulated/0"))
        assertTrue(command[2].contains("/sdcard"))
        assertTrue(command[2].contains("/root/sdcard"))
    }

    @Test
    fun `chroot console does not expose shared storage without an authorized root`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
        )

        assertTrue(command[2].contains("STORAGE_ROOT="))
        assertFalse(command[2].contains("/storage/emulated/0"))
    }

    @Test
    fun `shell quoting prevents paths from escaping command arguments`() {
        assertEquals("'a'\"'\"'b'", NativeConsoleCommand.shellQuote("a'b"))
    }
}
}ROOTFS_VIEW\"")
        assertTrue(enterRootfs >= 0 && enterRootfs < chrootExec)
        assertTrue(script.contains("/usr/bin/script -qefc"))
        assertTrue(script.contains("work space"))
        assertFalse(script.contains("mount -o remount,bind,exec \"${'$'}ROOTFS\""))
    }

    @Test
    fun `proot console maps shared storage only when an authorized root is provided`() {
        val withoutStorage = NativeConsoleCommand.buildProotCommand(
            nativeDir = "/native",
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            execMode = ExecMode.DIRECT,
        )
        val withStorage = NativeConsoleCommand.buildProotCommand(
            nativeDir = "/native",
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            execMode = ExecMode.DIRECT,
            sharedStorageRoot = "/storage/emulated/0",
        )

        assertFalse(withoutStorage.contains("/storage/emulated/0:/sdcard"))
        assertTrue(withStorage.containsAll(listOf("-b", "/storage/emulated/0:/sdcard", "-b", "/storage/emulated/0:/root/sdcard")))
    }

    @Test
    fun `chroot console mounts the authorized shared-storage directory`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
            sharedStorageRoot = "/storage/emulated/0",
        )

        assertTrue(command[2].contains("STORAGE_ROOT="))
        assertTrue(command[2].contains("/storage/emulated/0"))
        assertTrue(command[2].contains("/sdcard"))
        assertTrue(command[2].contains("/root/sdcard"))
    }

    @Test
    fun `chroot console does not expose shared storage without an authorized root`() {
        val command = NativeConsoleCommand.buildChrootCommand(
            rootfs = "/rootfs",
            workspace = "/workspace",
            authDir = "/auth",
            useExistingPrivateMountNamespace = true,
        )

        assertTrue(command[2].contains("STORAGE_ROOT="))
        assertFalse(command[2].contains("/storage/emulated/0"))
    }

    @Test
    fun `shell quoting prevents paths from escaping command arguments`() {
        assertEquals("'a'\"'\"'b'", NativeConsoleCommand.shellQuote("a'b"))
    }
}
