/**
 * ExecCompatTest.kt — ExecCompat 探测逻辑单测（G-3，纯 File 逻辑，无需 Robolectric）
 *
 * detect() 的「快照异常」分支(env 缺失 → QEMU)与缓存读写是纯文件逻辑,
 * 不触碰 Android API, 可在普通 JVM 单测下验证。
 */
package dev.opencode.mobile.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExecCompatTest {

    @Test
    fun `permission denied uses PRoot external loader before falling back to QEMU`() {
        assertEquals(
            ExecMode.DIRECT,
            execModeAfterPermissionDenied(hasExternalLoader = true),
            "Android host exec denial must not force QEMU when PRoot's external loader is executable",
        )
        assertEquals(
            ExecMode.QEMU,
            execModeAfterPermissionDenied(hasExternalLoader = false),
            "QEMU remains the fallback only when the external loader is unavailable",
        )
    }

    @Test
    fun `detect invalidates legacy QEMU cache and writes new cache version`() {
        val base = Files.createTempDirectory("execcompat-legacy-cache").toFile()
        try {
            File(base, ".exec-mode").writeText("QEMU")

            val mode = ExecCompat.detect(File(base, "no-such-rootfs"), "unused-native", base)

            assertEquals(ExecMode.QEMU, mode)
            assertTrue(!File(base, ".exec-mode").exists(), "legacy cache must be removed")
            assertEquals("QEMU", File(base, ".exec-mode-v2").readText(), "new cache must be written")
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `detect returns QEMU when rootfs env missing`() {
        val base = Files.createTempDirectory("execcompat").toFile()
        try {
            val mode = ExecCompat.detect(File(base, "no-such-rootfs"), "unused-native", base)
            assertEquals(ExecMode.QEMU, mode, "rootfs env 不存在时须回落 QEMU(快照异常兜底)")
            assertTrue(File(base, ".exec-mode-v2").exists(), "探测结论须落盘新版本缓存")
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `detect uses cached mode when present`() {
        val base = Files.createTempDirectory("execcompat-cache").toFile()
        try {
            // 预写缓存 DIRECT; 即便 rootfs 不存在也应直接返回缓存值(零探测开销)
            File(base, ".exec-mode-v2").writeText("DIRECT")
            val mode = ExecCompat.detect(File(base, "no-such-rootfs"), "unused", base)
            assertEquals(ExecMode.DIRECT, mode, "缓存命中须直接返回, 不重探测")
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `detect re-probes when cache content invalid`() {
        val base = Files.createTempDirectory("execcompat-badcache").toFile()
        try {
            File(base, ".exec-mode-v2").writeText("NOT_A_MODE")   // 非法内容
            val mode = ExecCompat.detect(File(base, "no-such-rootfs"), "unused", base)
            assertEquals(ExecMode.QEMU, mode, "非法缓存须视为无缓存重探")
            assertEquals("QEMU", File(base, ".exec-mode-v2").readText(), "重探结论须回写缓存")
        } finally {
            base.deleteRecursively()
        }
    }
}
