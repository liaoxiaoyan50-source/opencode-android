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
    fun `shared storage mount point is created only when access is granted`() {
        val rootfs = java.nio.file.Files.createTempDirectory("opencode-rootfs").toFile()
        try {
            assertNull(prepareSharedStorageMountPoint(rootfs, null))
            assertFalse(java.io.File(rootfs, "sdcard").exists())

            assertEquals(
                "/storage/emulated/0",
                prepareSharedStorageMountPoint(rootfs, "/storage/emulated/0"),
            )
            assertTrue(java.io.File(rootfs, "sdcard").isDirectory)
            assertTrue(java.io.File(rootfs, "root/sdcard").isDirectory)
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun sharedStorageBindArgumentsCreateAndTargetTheActualGuestMountPoint() {
        val rootfs = java.nio.file.Files.createTempDirectory("opencode-rootfs-bind").toFile()
        try {
            assertEquals(emptyList(), buildSharedStorageBindArguments(rootfs, null))
            assertFalse(java.io.File(rootfs, "sdcard").exists())

            assertEquals(
                listOf(
                    "-b", "/storage/emulated/0:/sdcard",
                    "-b", "/storage/emulated/0:/root/sdcard",
                ),
                buildSharedStorageBindArguments(rootfs, "/storage/emulated/0"),
            )
            assertTrue(java.io.File(rootfs, "sdcard").isDirectory)
            assertTrue(java.io.File(rootfs, "root/sdcard").isDirectory)
        } finally {
            rootfs.deleteRecursively()
        }
    }


    @Test
    fun `legacy root sdcard symlink is replaced by a directory without touching shared files`() {
        val rootfs = java.nio.file.Files.createTempDirectory("opencode-rootfs-link").toFile()
        val shared = java.nio.file.Files.createTempDirectory("opencode-shared-link").toFile()
        val photo = java.io.File(shared, "photo.jpg").apply { writeText("KEEP-ME") }
        val alias = java.io.File(rootfs, "root/sdcard")
        alias.parentFile?.mkdirs()
        java.nio.file.Files.createSymbolicLink(alias.toPath(), shared.toPath())
        try {
            assertEquals(shared.absolutePath, prepareSharedStorageMountPoint(rootfs, shared.absolutePath))
            assertFalse(java.nio.file.Files.isSymbolicLink(alias.toPath()))
            assertTrue(alias.isDirectory)
            assertEquals("KEEP-ME", photo.readText())
        } finally {
            java.nio.file.Files.deleteIfExists(alias.toPath())
            rootfs.deleteRecursively()
            shared.deleteRecursively()
        }
    }

    @Test
    fun `legacy root sdcard symlink is removed even when shared storage is not authorized`() {
        val rootfs = java.nio.file.Files.createTempDirectory("opencode-rootfs-no-storage").toFile()
        val shared = java.nio.file.Files.createTempDirectory("opencode-shared-no-storage").toFile()
        val photo = java.io.File(shared, "photo.jpg").apply { writeText("KEEP-ME") }
        val alias = java.io.File(rootfs, "root/sdcard")
        alias.parentFile?.mkdirs()
        java.nio.file.Files.createSymbolicLink(alias.toPath(), shared.toPath())
        try {
            assertNull(prepareSharedStorageMountPoint(rootfs, null))
            assertFalse(java.nio.file.Files.isSymbolicLink(alias.toPath()))
            assertTrue(photo.isFile)
            assertEquals("KEEP-ME", photo.readText())
        } finally {
            java.nio.file.Files.deleteIfExists(alias.toPath())
            rootfs.deleteRecursively()
            shared.deleteRecursively()
        }
    }

    @Test
    fun sharedStorageBindArgumentsExposeBothGuestPathsWithoutPersistentSymlinks() {
        val rootfs = java.nio.file.Files.createTempDirectory("opencode-rootfs-bind-alias").toFile()
        try {
            assertEquals(
                listOf(
                    "-b", "/storage/emulated/0:/sdcard",
                    "-b", "/storage/emulated/0:/root/sdcard",
                ),
                buildSharedStorageBindArguments(rootfs, "/storage/emulated/0"),
            )
            assertTrue(java.io.File(rootfs, "sdcard").isDirectory)
            assertTrue(java.io.File(rootfs, "root/sdcard").isDirectory)
            assertFalse(java.nio.file.Files.isSymbolicLink(java.io.File(rootfs, "root/sdcard").toPath()))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun ptySocketBaseStaysWithinSockaddrUnixPathLength() {
        val rootfs = java.nio.file.Files.createTempDirectory("opencode-rootfs-pty").toFile()
        try {
            assertEquals("/x", preparePtySocketDirectory(rootfs))
            assertTrue(java.io.File(rootfs, "x").isDirectory)
            val productionRootfs = java.io.File("/data/user/0/dev.opencode.mobile/files/rootfs")
            assertTrue(
                ptySocketPathBytes(productionRootfs, uid = 0, guestBase = "/x") <=
                    UNIX_DOMAIN_SOCKET_PATH_MAX_BYTES,
                "Production PTY socket path including NUL must fit sockaddr_un.sun_path",
            )
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun `shared storage mount point rejects a conflicting non-directory`() {
        val rootfs = java.nio.file.Files.createTempDirectory("opencode-rootfs").toFile()
        try {
            java.io.File(rootfs, "sdcard").writeText("not a mount directory")
            val error = runCatching {
                prepareSharedStorageMountPoint(rootfs, "/storage/emulated/0")
            }.exceptionOrNull()
            assertTrue(error is IllegalStateException)
        } finally {
            rootfs.deleteRecursively()
        }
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
    @Test
    fun `normal app startup recovers an abandoned CLI update`() {
        assertTrue(shouldRecoverPendingCliUpdate(EngineBootReason.APP_STARTUP))
    }

    @Test
    fun `controlled CLI update restart preserves backup for version health check`() {
        assertFalse(shouldRecoverPendingCliUpdate(EngineBootReason.CLI_UPDATE_RESTART))
    }
}
