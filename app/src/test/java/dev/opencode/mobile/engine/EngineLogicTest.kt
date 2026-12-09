/**
 * EngineLogicTest.kt — EngineService 抽出逻辑的纯 JVM 单测（G-3 测试护栏，无需真机）
 *
 * 覆盖 EngineLogic.kt：
 *   - compareSemver：快照 minAppVersion 版本比对
 *   - SelfHeal.match：L2 自愈日志特征串匹配（含负面样例必须排除、ptrace 共现规则）
 */
package dev.opencode.mobile.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineLogicTest {

    // ── compareSemver ───────────────────────────────────────────────

    @Test
    fun `compareSemver orders by numeric segments`() {
        assertEquals(-1, compareSemver("1.0.0", "1.0.1").coerceIn(-1, 1))
        assertEquals(0, compareSemver("1.2.3", "1.2.3"))
        assertEquals(1, compareSemver("1.3.0", "1.2.9").coerceIn(-1, 1))
        assertEquals(-1, compareSemver("1.9.0", "2.0.0").coerceIn(-1, 1))
    }

    @Test
    fun `compareSemver ignores pre-release suffix and pads missing segments`() {
        assertEquals(0, compareSemver("1.0.0-local", "1.0.0"))
        assertEquals(0, compareSemver("1.0", "1.0.0"))
        // 非数字段按 0
        assertEquals(0, compareSemver("1.x.0", "1.0.0"))
    }

    @Test
    fun `compareSemver drives minAppVersion gate`() {
        // 场景: 快照要求 App >= 2.0.0, 当前 1.9.9 → 应阻断(负)
        assertEquals(true, compareSemver("1.9.9", "2.0.0") < 0)
        // 当前 2.0.0, 要求 2.0.0 → 放行(0)
        assertEquals(0, compareSemver("2.0.0", "2.0.0"))
    }

    @Test
    fun `shared storage requires all files access on Android 11 and newer`() {
        assertTrue(hasSharedStorageAccess(30, { true }, { false }, { false }))
        assertFalse(hasSharedStorageAccess(30, { false }, { true }, { true }))
        assertFalse(hasSharedStorageAccess(35, { false }, { true }, { true }))
    }

    @Test
    fun `shared storage requires legacy read and write permissions on Android 10 and older with runtime permissions`() {
        assertTrue(hasSharedStorageAccess(29, { false }, { true }, { true }))
        assertFalse(hasSharedStorageAccess(29, { false }, { true }, { false }))
        assertFalse(hasSharedStorageAccess(26, { false }, { false }, { true }))
        assertTrue(hasSharedStorageAccess(22, { false }, { false }, { false }))
    }

    @Test
    fun `permission probe exceptions fail closed without blocking engine startup`() {
        assertFalse(hasSharedStorageAccess(35, { error("framework probe unavailable") }, { true }, { true }))
        assertFalse(hasSharedStorageAccess(29, { false }, { true }, { error("permission probe unavailable") }))
    }

    // ── SelfHeal.match ──────────────────────────────────────────────

    @Test
    fun `selfheal matches positive signatures case-insensitively`() {
        assertEquals("permission denied", SelfHeal.match("some log\nPermission Denied\nmore"))
        assertEquals("exec format error", SelfHeal.match("sh: ./oc: Exec format error"))
        assertEquals("error while loading shared libraries", SelfHeal.match("error while loading shared libraries: libc.so"))
    }

    @Test
    fun `selfheal excludes negative sample to avoid false L2 trigger`() {
        // P2b §6-8: proot 正常启动即输出该警告; 命中必须被剔除返回 null
        assertNull(SelfHeal.match("proot warning: can't sanitize binding .../proc"))
    }

    @Test
    fun `selfheal negative line wins even if it also contains positive text`() {
        // 同一行同时含负面串与正面串 → 整行剔除, 不得误判
        val line = "proot warning: can't sanitize binding (mmap failed?)"
        assertNull(SelfHeal.match(line))
    }

    @Test
    fun `selfheal detects ptrace co-occurrence rule`() {
        assertEquals("ptrace ... Operation not permitted",
            SelfHeal.match("ptrace(2) error: ptrace ... Operation not permitted"))
        // 仅含其一不触发
        assertNull(SelfHeal.match("ptrace attached to process"))
        assertNull(SelfHeal.match("operation not permitted"))
    }

    @Test
    fun `selfheal returns null on benign output`() {
        assertNull(SelfHeal.match("opencode serve listening on 127.0.0.1:4096\nhealthy"))
    }

    // ── bootSequence 决策函数 ───────────────────────────────────────

    @Test
    fun `snapshot fingerprint avoids unnecessary rebuilds and detects changed assets`() {
        val sameAssets = SnapshotManifest(
            snapshotVersion = "20261129-oc2.4.2",
            ocVersion = "2.4.2",
            sha256 = "a".repeat(64),
            size = 100L,
            engineSha256 = "b".repeat(64),
            engineSize = 200L,
        )
        assertFalse(
            needsSnapshotInstall(
                installedVersion = "20261128-oc2.4.2",
                bundled = sameAssets,
                installedSha256 = "a".repeat(64),
                installedEngineSha256 = "b".repeat(64),
            ),
            "内容哈希不变时，快照日期变化不应触发 455 MiB 重装",
        )
        assertTrue(
            needsSnapshotInstall(
                installedVersion = sameAssets.snapshotVersion,
                bundled = sameAssets,
                installedSha256 = "c".repeat(64),
                installedEngineSha256 = "b".repeat(64),
            ),
            "rootfs 资产变化必须触发安装",
        )
        assertTrue(
            needsSnapshotInstall(
                installedVersion = sameAssets.snapshotVersion,
                bundled = sameAssets,
                installedSha256 = "a".repeat(64),
                installedEngineSha256 = "d".repeat(64),
            ),
            "OpenCode 二进制资产变化必须触发安装",
        )
        assertTrue(
            needsSnapshotInstall(
                installedVersion = "20261128-oc2.4.2",
                bundled = sameAssets,
            ),
            "旧版本没有哈希元数据时必须回退到版本比较，不能假定资产相同",
        )
    }

    @Test
    fun `needsSnapshotInstall logic`() {
        val m = SnapshotManifest("20261010-oc1.19.0", "1.19.0", "x", 1L)
        assertTrue(needsSnapshotInstall(null, m), "未安装 → 需安装")
        assertTrue(needsSnapshotInstall("20261009-oc1.18.34", m), "版本不同 → 需安装(P0-4)")
        assertFalse(needsSnapshotInstall("20261010-oc1.19.0", m), "同版本 → 不重装")
        assertFalse(needsSnapshotInstall("20261010-oc1.19.0", null), "已装且无 bundled → 不重装")
        assertTrue(needsSnapshotInstall(null, null), "未装无 bundled → true(后续 fail 无可用快照)")
    }

    @Test
    fun `isBlockedByMinAppVersion logic`() {
        val blocking = SnapshotManifest("v", "oc", "x", 1L, minAppVersion = "2.0.0")
        val nonBlocking = SnapshotManifest("v", "oc", "x", 1L, minAppVersion = "1.0.0")
        val empty = SnapshotManifest("v", "oc", "x", 1L, minAppVersion = "")
        assertTrue(isBlockedByMinAppVersion("1.9.9", blocking), "当前 < 要求 → 阻断")
        assertFalse(isBlockedByMinAppVersion("2.0.0", blocking), "等于要求 → 放行")
        assertFalse(isBlockedByMinAppVersion("1.5.0", nonBlocking), "已满足 → 放行")
        assertFalse(isBlockedByMinAppVersion("1.5.0", empty), "minAppVersion 空 → 不阻断")
        assertFalse(isBlockedByMinAppVersion("1.5.0", null), "无 manifest → 不阻断")
    }

    // ── prepareSharedStorageBindings ────────────────────────────────

    private fun tempDir(prefix: String): File =
        Files.createTempDirectory(prefix).toFile()

    @Test
    fun `legacy root sdcard symlink is removed even without storage permission`() {
        val rootfs = tempDir("rootfs-nogrant")
        val shared = tempDir("shared-nogrant")
        val photo = File(shared, "IMG_0001.jpg").apply { writeText("KEEP-ME") }
        val alias = File(rootfs, "root/sdcard")
        alias.parentFile!!.mkdirs()
        Files.createSymbolicLink(alias.toPath(), shared.toPath())
        try {
            val result = prepareSharedStorageBindings(rootfs, shared, granted = false)

            assertFalse(isStraySymlink(alias), "遗留符号链接必须被移除, 与是否授权无关")
            assertTrue(photo.isFile, "移除链接不得影响真实共享存储文件")
            assertEquals("KEEP-ME", photo.readText())
            assertTrue(!result.mounted, "未授权时不得产出任何 -b 参数")
            assertTrue(result.warnings.isEmpty(), "常规清理不应产生告警: ${result.warnings}")
        } finally {
            rootfs.deleteRecursively(); shared.deleteRecursively()
        }
    }

    @Test
    fun `authorized storage mounts both guest paths as directories`() {
        val rootfs = tempDir("rootfs-granted")
        val shared = tempDir("shared-granted")
        File(rootfs, "root").mkdirs()
        try {
            val result = prepareSharedStorageBindings(rootfs, shared, granted = true)

            assertTrue(result.mounted, "已授权必须产出 -b 参数")
            assertEquals(
                listOf(
                    "-b", "${shared.absolutePath}:/sdcard",
                    "-b", "${shared.absolutePath}:/root/sdcard",
                ),
                result.arguments,
                "两个 guest 路径都要绑定到同一共享存储根",
            )
            assertTrue(File(rootfs, "sdcard").isDirectory, "/sdcard 挂载点须是真实目录")
            assertTrue(File(rootfs, "root/sdcard").isDirectory, "/root/sdcard 挂载点须是真实目录")
            assertFalse(
                isStraySymlink(File(rootfs, "root/sdcard")),
                "挂载点不得是符号链接 —— 这正是旧版数据丢失的根因",
            )
            assertTrue(result.warnings.isEmpty(), "正常准备不应产生告警: ${result.warnings}")
        } finally {
            rootfs.deleteRecursively(); shared.deleteRecursively()
        }
    }

    @Test
    fun `unavailable storage root degrades to no bind instead of failing`() {
        val rootfs = tempDir("rootfs-missing")
        File(rootfs, "root").mkdirs()
        val missingStorage = File(rootfs, "definitely-not-here")
        try {
            val result = prepareSharedStorageBindings(rootfs, missingStorage, granted = true)

            assertTrue(!result.mounted, "存储根不可用时不得产出 -b 参数")
            assertTrue(
                result.warnings.any { it.contains("共享存储根目录不可用") },
                "必须留下可诊断的告警: ${result.warnings}",
            )
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `stray symlink removal is idempotent`() {
        val rootfs = tempDir("rootfs-idempotent")
        val shared = tempDir("shared-idempotent")
        val alias = File(rootfs, "root/sdcard")
        alias.parentFile!!.mkdirs()
        Files.createSymbolicLink(alias.toPath(), shared.toPath())
        try {
            val first = prepareSharedStorageBindings(rootfs, shared, granted = false)
            val second = prepareSharedStorageBindings(rootfs, shared, granted = false)

            assertFalse(isStraySymlink(alias), "第一次调用后链接已不在")
            assertTrue(first.warnings.isEmpty() && second.warnings.isEmpty(),
                "重复清理不得报错(启动会反复调用): ${first.warnings} / ${second.warnings}")
        } finally {
            rootfs.deleteRecursively(); shared.deleteRecursively()
        }
    }
}
