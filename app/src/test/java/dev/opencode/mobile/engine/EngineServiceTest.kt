/**
 * EngineServiceTest.kt — EngineService 的 Robolectric 单测（G-3，JVM 上驱动 Android 组件）
 *
 * 覆盖 proot 命令构造契约（P1 §3.6 C6）——这是引擎能跑起来的最核心字符串契约，
 * 此前零测试。用 Robolectric 实例化 Service（不触发 bootSequence，仅 create()）。
 */
package dev.opencode.mobile.engine

import org.junit.Test
import java.io.File
import java.nio.file.Files
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineServiceTest {

    private fun service(): EngineService {
        // Robolectric 不填充 ApplicationInfo.nativeLibraryDir(真实设备必有值)。
        // buildProotCommand 经 getNativeDir 读取它, 故测试前注入一个伪路径。
        RuntimeEnvironment.getApplication().applicationInfo.nativeLibraryDir =
            "/data/app/dev.opencode.mobile/lib/arm64"
        return Robolectric.buildService(EngineService::class.java).create().get()
    }

    @Test
    fun `direct mode command follows C6 contract`() {
        val cmd = service().buildProotCommand(ExecMode.DIRECT, 49375)
        // 宿主侧 proot 以 lib*.so 命名（targetSdk>=29 唯一可执行区）
        assertTrue(cmd.first().endsWith("libproot.so"), "首元素须为 libproot.so: ${cmd.first()}")
        // 根文件系统 -r 指向 rootfs
        assertTrue(cmd.contains("-r"), "缺 -r rootfs")
        // guest 尾部: sh -c "read pw; exec env -i ... opencode serve --hostname 127.0.0.1 --port N"
        val guestScript = cmd.last()
        assertTrue(guestScript.contains("serve"), "缺 serve: $guestScript")
        assertTrue(guestScript.contains("--hostname"), "缺 --hostname")
        assertTrue(guestScript.contains("127.0.0.1"), "缺回环地址(安全红线)")
        assertTrue(guestScript.contains("49375"), "缺端口")
        // The Basic Auth password must arrive on stdin, not in the visible argv.
        assertTrue(guestScript.contains("IFS= read -r OC_PW"), "口令必须由 stdin 传入")
        assertTrue(guestScript.contains("OPENCODE_PASSWORD=\"\$OC_PW\""), "口令只经 shell 变量注入 guest")
        assertTrue(cmd.none { it.contains("OPENCODE_PASSWORD=") && !it.contains("OC_PW") },
            "不得把明文口令写进命令行参数: $cmd")
        // Keep the guest Unix socket under a short, pre-created rootfs path for PRoot.
        assertTrue(guestScript.contains("XDG_STATE_HOME=/root/.local/state"))
        assertTrue(guestScript.contains("TMPDIR=/root/.local/tmp"))
        assertTrue(guestScript.contains("OPENCODE_PTY_SOCKET_DIR=/x"), "PTY socket base must stay short inside the PRoot rootfs")
        assertTrue(java.io.File(RuntimeEnvironment.getApplication().filesDir, "rootfs/x").isDirectory)
        // 安全: 绝不出现 0.0.0.0
        assertTrue(cmd.none { it == "0.0.0.0" }, "不得绑 0.0.0.0")
        assertTrue(cmd.none { it.endsWith(":/sdcard") }, "未经授权不得暴露 /sdcard")
    }

    @Test
    fun `normal QEMU command does not keep syscall tracing enabled`() {
        val cmd = service().buildProotCommand(ExecMode.QEMU, 49376)
        val iq = cmd.indexOf("-q")
        assertTrue(iq >= 0)
        assertTrue(
            cmd[iq + 1].endsWith("libqemu_aarch64.so"),
            "常规 QEMU 启动不应长期启用 -strace: ${cmd[iq + 1]}",
        )
    }

    @Test
    fun `qemu mode inserts -q right after -w per contract`() {
        val cmd = service().buildProotCommand(ExecMode.QEMU, 49376, traceQemu = true)
        val iw = cmd.indexOf("-w")
        val iq = cmd.indexOf("-q")
        assertTrue(iw >= 0 && iq >= 0, "QEMU 模式须含 -w 与 -q")
        assertTrue(iq > iw, "-q 必须插在 -w 之后(P1 §3.6)")
        assertTrue(
            cmd[iq + 1].endsWith("libqemu_aarch64.so -strace"),
            "诊断 QEMU 重试须把 -strace 传给 qemu-user: ${cmd[iq + 1]}",
        )
    }

    @Test
    fun `proot startup removes legacy shared-storage symlink without deleting target files`() {
        val context = RuntimeEnvironment.getApplication()
        val rootfs = File(context.filesDir, "rootfs")
        val sharedStorage = Files.createTempDirectory("opencode-shared-startup").toFile()
        val photo = File(sharedStorage, "IMG_0001.jpg").apply { writeText("KEEP-ME") }
        val alias = File(rootfs, "root/sdcard")
        alias.parentFile?.mkdirs()
        Files.createSymbolicLink(alias.toPath(), sharedStorage.toPath())

        try {
            service().buildProotCommand(ExecMode.DIRECT, 49377)
            assertFalse(Files.isSymbolicLink(alias.toPath()), "startup must remove the legacy symlink itself")
            assertTrue(photo.isFile, "removing the alias must not remove real shared-storage files")
            assertEquals("KEEP-ME", photo.readText())
        } finally {
            Files.deleteIfExists(alias.toPath())
            rootfs.deleteRecursively()
            sharedStorage.deleteRecursively()
        }
    }

}
