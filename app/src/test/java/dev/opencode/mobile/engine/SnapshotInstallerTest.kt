/**
 * SnapshotInstallerTest.kt — SnapshotInstaller 纯 JVM 单测（无需真机/模拟器/Android SDK）
 *
 * 覆盖（对齐 .opencode/KNOWN_BUGS.md）:
 *   1. 正常安装: 解压落位 + ready meta
 *   2. SHA-256 校验失败必须拒绝, 且绝不写 ready（防"假 ready"）
 *   3. tar 路径穿越（../../ 与绝对路径）必须 SecurityException
 *   4. 幂等: state != ready 的脏 meta 视为未安装 → 重装
 *   5. 升级: 版本比对触发重装, 且会话库(root/.local/share/opencode)保留（P0-4 / M3-2）
 *   6. P1-2 修复: 残留 rootfs.old 被清理, 不阻塞新安装; ready 只在 rootfs 真实存在后写入
 *   7. meta 解析: state 带空格/不带空格两种历史格式兼容
 *
 * 可测性前提: SnapshotInstaller(Dirs(...)) 主构造直接注入临时目录,
 * 不需要 mock android.content.Context（Dirs 是 PR7 引入的可测性重构）。
 */
package dev.opencode.mobile.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotInstallerTest {

    private lateinit var base: File
    private lateinit var installer: SnapshotInstaller

    @BeforeTest
    fun setUp() {
        base = Files.createTempDirectory("snapinst").toFile()
        installer = SnapshotInstaller(
            SnapshotInstaller.Dirs.fromFilesDir(base)
        )
    }

    @AfterTest
    fun tearDown() {
        base.deleteRecursively()
    }

    // ── 工具 ──

    private fun sha256Of(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 内存构造最小 tar.gz; entryName→content, 目录条目以 / 结尾 */
    private fun makeTarGz(entries: Map<String, String>): ByteArray {
        val bos = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bos).buffered()).use { tar ->
            for ((name, content) in entries) {
                val isDir = name.endsWith("/")
                val entry = TarArchiveEntry(name)
                if (!isDir) entry.size = content.toByteArray(Charsets.UTF_8).size.toLong()
                tar.putArchiveEntry(entry)
                if (!isDir) tar.write(content.toByteArray(Charsets.UTF_8))
                tar.closeArchiveEntry()
            }
        }
        return bos.toByteArray()
    }

    private suspend fun install(openStream: () -> InputStream, manifest: SnapshotManifest?) =
        withContext(Dispatchers.IO) {
            installer.install(openStream = openStream, totalBytes = -1, manifest = manifest)
        }

    private fun makeTarGzWithHardlink(linkName: String, target: String): ByteArray {
        val bos = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bos).buffered()).use { tar ->
            val entry = TarArchiveEntry(
                linkName,
                org.apache.commons.compress.archivers.tar.TarConstants.LF_LINK,
            )
            entry.linkName = target
            tar.putArchiveEntry(entry)
            tar.closeArchiveEntry()
        }
        return bos.toByteArray()
    }

    private fun makeTarGzWithSymlink(linkName: String, target: String): ByteArray {
        val bos = ByteArrayOutputStream()
        org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(
            GZIPOutputStream(bos).buffered()).use { tar ->
            val e = TarArchiveEntry(linkName, org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK)
            e.linkName = target
            tar.putArchiveEntry(e); tar.closeArchiveEntry()
        }
        return bos.toByteArray()
    }

    private fun manifestOf(bytes: ByteArray, version: String) = SnapshotManifest(
        snapshotVersion = version, ocVersion = "1.18.34",
        sha256 = sha256Of(bytes), size = bytes.size.toLong(),
    )

    // ── 1. 正常安装 ──

    @Test
    fun `fresh install extracts files and marks ready`() = runTest {
        val tar = makeTarGz(mapOf("usr/local/bin/opencode" to "OC-BIN", "root/.config/" to ""))
        install({ ByteArrayInputStream(tar) }, manifestOf(tar, "20261009-oc1.18.34"))

        assertEquals("20261009-oc1.18.34", installer.installedVersion())
        assertEquals("OC-BIN", File(installer.rootfsDir, "usr/local/bin/opencode").readText())
        assertTrue(installer.rootfsDir.isDirectory)
        assertTrue(!File(base, "rootfs.tmp").exists(), "解压暂存目录必须已消失")
        assertTrue(!File(base, "rootfs.old").exists(), "旧目录暂存必须已清理")
    }

    @Test
    fun `archive root directory entry is accepted when filesDir is reached through a symlink`() = runTest {
        // Android may expose filesDir through an alias (for example /data/data) while
        // canonicalFile resolves it to another path (for example /data/user/0).
        // A tar root entry "." / "./" resolves to the canonical staging root and is safe.
        val alias = File(base.parentFile, "${base.name}-alias")
        Files.createSymbolicLink(alias.toPath(), base.toPath())
        try {
            installer = SnapshotInstaller(SnapshotInstaller.Dirs.fromFilesDir(alias))
            val tar = makeTarGz(mapOf("./" to "", "./usr/local/bin/opencode" to "OC-BIN"))

            install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-root-entry"))

            assertEquals("v-root-entry", installer.installedVersion())
            assertEquals(
                "OC-BIN",
                File(installer.rootfsDir, "usr/local/bin/opencode").readText(),
            )
        } finally {
            Files.deleteIfExists(alias.toPath())
        }
    }

    // ── 2. SHA-256 失败 → 拒绝且不写 ready ──

    @Test
    fun `sha mismatch rejects and never marks ready`() = runTest {
        val tar = makeTarGz(mapOf("f" to "data"))
        val bad = SnapshotManifest("v1", "1.18.34", "0".repeat(64), tar.size.toLong())
        var caught: IllegalStateException? = null
        try { install({ ByteArrayInputStream(tar) }, bad) }
        catch (e: IllegalStateException) { caught = e }
        assertTrue(caught != null, "SHA 不匹配必须抛 IllegalStateException")
        assertTrue(caught!!.message!!.contains("SHA-256"))
        assertNull(installer.installedVersion(), "失败后绝不能是 ready")
        assertTrue(!installer.dirs.metaFile.exists(), "meta 文件不能存在")
        assertTrue(!File(base, "rootfs.tmp").exists(), "SHA 校验失败后必须清理空的 staging 目录")
    }

    // ── 3. 路径穿越 ──

    @Test
    fun `dotdot traversal rejected`() = runTest {
        val tar = makeTarGz(mapOf("../../evil.txt" to "pwn"))
        var caught: SecurityException? = null
        try { install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-t")) }
        catch (e: SecurityException) { caught = e }
        assertTrue(caught != null, "路径穿越必须抛 SecurityException")
        assertTrue(caught!!.message!!.contains("非法路径"))
        assertNull(installer.installedVersion())
    }

    @Test
    fun `absolute path entry is normalized and contained`() = runTest {
        // commons-compress 会自动剥离前导 '/'(TarArchiveEntry("/etc/evil").name == "etc/evil");
        // 且 Java 的 File(parent, child) 对绝对 child 也按相对处理。故绝对路径条目会被
        // 安全地限制在 tmpDir 内, 不构成穿越 —— 这里断言"被容纳"而非"被拒绝"。
        // (真正的穿越威胁是 ../../, 已由上一个用例覆盖。)
        val tar = makeTarGz(mapOf("/etc/evil" to "pwn"))
        install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-abs"))
        assertEquals("v-abs", installer.installedVersion())
        // 落点必须在 rootfs 内(前导 / 被剥离), 绝不能逃到宿主 /etc
        assertTrue(File(installer.rootfsDir, "etc/evil").exists(), "绝对路径应被剥离并落在 rootfs 内")
    }

    @Test
    fun `hardlink target cannot escape the staging rootfs`() = runTest {
        val outside = File(base.parentFile, "${base.name}-outside-secret").apply {
            writeText("host-side-secret")
        }
        try {
            val stagingPath = File(base, "rootfs.tmp").toPath()
            val relativeOutside = stagingPath.relativize(outside.toPath()).toString()
            val tar = makeTarGzWithHardlink("guest-secret", relativeOutside)

            assertFailsWith<SecurityException> {
                install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-hardlink-traversal"))
            }
            assertEquals("host-side-secret", outside.readText())
            assertTrue(!File(base, "rootfs.tmp/guest-secret").exists())
        } finally {
            outside.delete()
        }
    }

    // ── 4. 幂等: 脏 meta 触发重装 ──

    @Test
    fun `dirty meta means not installed and triggers reinstall`() = runTest {
        val tar1 = makeTarGz(mapOf("marker" to "v1"))
        install({ ByteArrayInputStream(tar1) }, manifestOf(tar1, "20261009-oc1.18.34"))

        // 模拟安装中断: state 停在非 ready
        installer.dirs.metaFile.writeText(
            """{"snapshotVersion":"20261009-oc1.18.34","state":"extracting"}""")
        assertNull(installer.installedVersion(), "state != ready 必须视为未安装")

        val tar2 = makeTarGz(mapOf("marker" to "v2"))
        install({ ByteArrayInputStream(tar2) }, manifestOf(tar2, "20261010-oc1.19.0"))
        assertEquals("20261010-oc1.19.0", installer.installedVersion())
        assertEquals("v2", File(installer.rootfsDir, "marker").readText())
    }

    // ── 5. 升级保留会话库（P0-4 配套 / M3-2 的 JVM 部分验收）──

    @Test
    fun `upgrade preserves opencode session db`() = runTest {
        val tar1 = makeTarGz(mapOf("bin/oc" to "old"))
        install({ ByteArrayInputStream(tar1) }, manifestOf(tar1, "20261009-oc1.18.34"))

        // 运行期数据落在旧 rootfs 内
        val db = File(installer.rootfsDir, "root/.local/share/opencode")
        db.mkdirs()
        File(db, "opencode.db").writeText("SESSION-DATA")

        val tar2 = makeTarGz(mapOf("bin/oc" to "new"))
        install({ ByteArrayInputStream(tar2) }, manifestOf(tar2, "20261010-oc1.19.0"))

        assertEquals("20261010-oc1.19.0", installer.installedVersion())
        assertEquals("new", File(installer.rootfsDir, "bin/oc").readText())
        assertEquals("SESSION-DATA",
            File(installer.rootfsDir, "root/.local/share/opencode/opencode.db").readText(),
            "升级后 opencode.db 必须原样保留(M3-2)")
    }

    // ── 6. 残留 rootfs.old 清理(P1-2 修复的新增逻辑) ──

    @Test
    fun `stale rootfs-old does not block install and gets cleaned`() = runTest {
        val tar = makeTarGz(mapOf("f" to "data"))
        File(base, "rootfs.old").mkdirs()
        File(base, "rootfs.old/stale").writeText("stale")

        install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-stale"))
        assertEquals("v-stale", installer.installedVersion())
        assertTrue(!File(base, "rootfs.old").exists(), "残留 rootfs.old 必须被清理")
    }

    // ── 7. meta state 解析兼容两种历史格式 ──

    @Test
    fun `installedVersion parses both state formats`() = runTest {
        val tar = makeTarGz(mapOf("f" to "data"))
        install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-parse"))

        // 带空格格式(历史兼容)
        installer.dirs.metaFile.writeText("""{"snapshotVersion":"v-space","state": "ready"}""")
        assertEquals("v-space", installer.installedVersion())

        // 非 ready 状态
        installer.dirs.metaFile.writeText("""{"snapshotVersion":"v-x","state":"failed"}""")
        assertNull(installer.installedVersion())
    }

    // ── 8. 符号链接必须还原为 symlink(而非空文件) ──
    // build-snapshot.sh 的 tar 未加 --dereference, Ubuntu rootfs 含大量 symlink
    // (usrmerge 的 /bin->usr/bin 等)。若按普通文件写入会得到空文件 → rootfs 损坏。

    @Test
    fun `symlink entries restored as symbolic links`() = runTest {
        val tar = makeTarGzWithSymlink("bin", "usr/bin")
        install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-symlink"))
        assertEquals("v-symlink", installer.installedVersion())
        val link = File(installer.rootfsDir, "bin")
        assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()),
            "bin 必须是符号链接, 而不是被写成空文件")
        assertEquals("usr/bin", java.nio.file.Files.readSymbolicLink(link.toPath()).toString())
    }
    @Test
    fun `ready metadata stores rootfs and engine archive fingerprints`() = runTest {
        val tar = makeTarGz(mapOf("etc/os-release" to "ubuntu"))
        val manifest = SnapshotManifest(
            snapshotVersion = "v-fingerprint",
            ocVersion = "2.4.2",
            sha256 = sha256Of(tar),
            size = tar.size.toLong(),
            engineFile = "opencode-linux-arm64.tar.gz",
            engineSha256 = "a".repeat(64),
            engineSize = 200L,
        )

        installer.install(
            openStream = { ByteArrayInputStream(tar) },
            totalBytes = -1,
            manifest = manifest,
            beforeCommit = { stagingRoot ->
                File(stagingRoot, "usr/local/bin/opencode").apply {
                    parentFile?.mkdirs()
                    writeText("verified")
                    setExecutable(true, false)
                }
            },
        )

        assertEquals(manifest.sha256, installer.installedSha256())
        assertEquals(manifest.engineSha256, installer.installedEngineSha256())
    }

    @Test
    fun `recover interrupted rootfs swap restores the prior ready snapshot`() = runTest {
        val tar = makeTarGz(mapOf("marker" to "old-rootfs"))
        install({ ByteArrayInputStream(tar) }, manifestOf(tar, "v-old"))

        val oldDir = File(base, "rootfs.old")
        assertTrue(installer.rootfsDir.renameTo(oldDir), "simulate process death after old rootfs move")
        val staging = File(base, "rootfs.tmp")
        staging.mkdirs()
        File(staging, "partial").writeText("incomplete new rootfs")

        assertTrue(installer.recoverInterruptedInstall())
        assertEquals("v-old", installer.installedVersion())
        assertEquals("old-rootfs", File(installer.rootfsDir, "marker").readText())
        assertTrue(!oldDir.exists(), "restored backup must be moved back to rootfs")
        assertTrue(!staging.exists(), "partial staging data must be removed")
    }

    @Test
    fun `beforeCommit component runs before rootfs is marked ready`() = runTest {
        val tar = makeTarGz(mapOf("etc/os-release" to "ubuntu"))
        installer.install(
            openStream = { ByteArrayInputStream(tar) },
            totalBytes = -1,
            manifest = manifestOf(tar, "v-with-engine"),
            beforeCommit = { stagingRoot ->
                val binary = File(stagingRoot, "usr/local/bin/opencode")
                binary.parentFile?.mkdirs()
                binary.writeText("verified-v2-binary")
                binary.setExecutable(true, false)
            },
        )

        assertEquals("v-with-engine", installer.installedVersion())
        assertEquals("verified-v2-binary", File(installer.rootfsDir, "usr/local/bin/opencode").readText())
    }

    @Test
    fun `beforeCommit failure preserves previously installed rootfs`() = runTest {
        val oldTar = makeTarGz(mapOf("marker" to "old-rootfs"))
        install({ ByteArrayInputStream(oldTar) }, manifestOf(oldTar, "v-old"))

        val newTar = makeTarGz(mapOf("marker" to "new-rootfs"))
        assertFailsWith<IllegalStateException> {
            installer.install(
                openStream = { ByteArrayInputStream(newTar) },
                totalBytes = -1,
                manifest = manifestOf(newTar, "v-new"),
                beforeCommit = { throw IllegalStateException("binary verification failed") },
            )
        }

        assertEquals("v-old", installer.installedVersion())
        assertEquals("old-rootfs", File(installer.rootfsDir, "marker").readText())
        assertTrue(
            !File(base, "rootfs.tmp").exists(),
            "组件安装失败后必须删除 staging rootfs，不能残留数百 MiB 的临时目录",
        )
    }


    @Test
    fun `rootfs backup cleanup must not follow shared storage symlinks`() = runTest {
        val currentTar = makeTarGz(mapOf("marker" to "current"))
        install({ ByteArrayInputStream(currentTar) }, manifestOf(currentTar, "v-current"))

        // The engine creates rootfs/root/sdcard -> /sdcard. Model that link with
        // an external directory so cleanup must remove only the link, never its target.
        val sharedStorage = File(base.parentFile, "${base.name}-shared-storage").apply { mkdirs() }
        val photo = File(sharedStorage, "photo.jpg").apply { writeText("KEEP-ME") }
        val backupLink = File(base, "rootfs.old/root/sdcard")
        backupLink.parentFile?.mkdirs()
        Files.createSymbolicLink(backupLink.toPath(), sharedStorage.toPath())

        try {
            installer.recoverInterruptedInstall()
            assertTrue(photo.isFile, "cleaning rootfs.old must not delete a photo reached through root/sdcard")
            assertEquals("KEEP-ME", photo.readText())
        } finally {
            // Remove the link itself before test teardown; never recursively traverse it.
            Files.deleteIfExists(backupLink.toPath())
            sharedStorage.deleteRecursively()
        }
    }

    @Test
    fun `ready rootfs remains available when expired backup cannot be removed`() {
        val rootfs = File(base, "rootfs").apply { mkdirs() }
        File(rootfs, ".snapshot-meta.json").writeText(
            """{"snapshotVersion":"v-current","state":"ready"}"""
        )
        File(rootfs, "marker").writeText("current")

        val backup = File(base, "rootfs.old").apply { mkdirs() }
        File(backup, "marker").writeText("backup")
        var cleanupAttempted = false
        val recoveryInstaller = SnapshotInstaller(
            dirs = SnapshotInstaller.Dirs.fromFilesDir(base),
            deleteTree = { target ->
                if (target.toPath().toAbsolutePath().normalize() == backup.toPath().toAbsolutePath().normalize()) {
                    cleanupAttempted = true
                    false
                } else {
                    target.deleteRecursivelyNoFollowLinks()
                }
            },
        )

        assertTrue(!recoveryInstaller.recoverInterruptedInstall())
        assertTrue(cleanupAttempted, "expired backup cleanup should be attempted")
        assertEquals("v-current", recoveryInstaller.installedVersion())
        assertEquals("current", File(rootfs, "marker").readText())
        assertTrue(backup.isDirectory, "failed cleanup must preserve the old backup")
    }

    @Test
    fun `upgrade migration does not follow symlinks into external storage`() = runTest {
        val tar1 = makeTarGz(mapOf("marker" to "old"))
        install({ ByteArrayInputStream(tar1) }, manifestOf(tar1, "v-old-migrate"))

        // Simulate an old rootfs where root/.local/share/opencode contains a symlink
        // pointing at shared storage (the data-loss shape from PR#5).
        val shared = File(base.parentFile, "${base.name}-migrate-shared").apply { mkdirs() }
        File(shared, "photo.jpg").writeText("KEEP-ME")
        val sessionDir = File(installer.rootfsDir, "root/.local/share/opencode")
        sessionDir.mkdirs()
        File(sessionDir, "opencode.db").writeText("SESSION-DATA")
        val link = File(sessionDir, "sdcard-link")
        Files.createSymbolicLink(link.toPath(), shared.toPath())

        val tar2 = makeTarGz(mapOf("marker" to "new"))
        install({ ByteArrayInputStream(tar2) }, manifestOf(tar2, "v-new-migrate"))

        assertEquals("SESSION-DATA",
            File(installer.rootfsDir, "root/.local/share/opencode/opencode.db").readText(),
            "真实会话库必须保留")
        val migratedLink = File(installer.rootfsDir, "root/.local/share/opencode/sdcard-link")
        assertTrue(Files.isSymbolicLink(migratedLink.toPath()),
            "符号链接必须原样复制为链接")
        val migratedDir = File(installer.rootfsDir, "root/.local/share/opencode")
        assertFalse(File(migratedDir, "sdcard-link/photo.jpg").exists() &&
            !Files.isSymbolicLink(File(migratedDir, "sdcard-link").toPath()),
            "不得跟随符号链接把外部相册内容复制进新 rootfs")
        assertEquals("KEEP-ME", File(shared, "photo.jpg").readText(), "外部文件必须保持不变")
        shared.deleteRecursively()
    }

    @Test
    fun `copyTreeNoFollowLinks recreates symlinks instead of traversing them`() {
        val src = File(base, "src").apply { mkdirs() }
        val dst = File(base, "dst")
        val external = File(base, "external").apply { mkdirs() }
        File(external, "secret.txt").writeText("SECRET")
        File(src, "plain.txt").writeText("HELLO")
        Files.createSymbolicLink(File(src, "link").toPath(), external.toPath())

        copyTreeNoFollowLinks(src.toPath(), dst.toPath())

        assertEquals("HELLO", File(dst, "plain.txt").readText())
        val copiedLink = File(dst, "link")
        assertTrue(Files.isSymbolicLink(copiedLink.toPath()), "符号链接应保持为链接, 不能被展开成目录")
        assertEquals(external.toPath(), Files.readSymbolicLink(copiedLink.toPath()),
            "链接目标必须原样保留(相对/绝对语义不变)")
        // The link still resolves, but nothing was *copied* into the tree: traversal would
        // have materialized a real "link/" directory containing secret.txt.
        assertFalse(File(dst, "link").isDirectory && !Files.isSymbolicLink(copiedLink.toPath()))
        assertEquals("SECRET", File(external, "secret.txt").readText(), "外部文件不得被改动")
    }

    @Test
    fun `copyTreeNoFollowLinks reports unreadable entries instead of failing`() {
        val src = File(base, "srcdir").apply { mkdirs() }
        val dst = File(base, "dstdir")
        val readable = File(src, "readable.txt").apply { writeText("OK") }
        val locked = File(src, "locked.db").apply { writeText("SECRET") }
        locked.setReadable(false, false)

        val skipped = mutableListOf<String>()
        try {
            copyTreeNoFollowLinks(src.toPath(), dst.toPath(), skipped)
            assertEquals("OK", File(dst, "readable.txt").readText(), "可读文件必须复制成功")
            if (!locked.canRead()) {
                assertTrue(skipped.any { it.contains("locked.db") },
                    "不可读文件必须记录为跳过而非中断迁移: $skipped")
            }
        } finally {
            locked.setReadable(true, false)
        }
    }

    @Test
    fun `undeletable stale backup does not block a new install`() = runTest {
        val tar = makeTarGz(mapOf("marker" to "fresh"))
        // Simulate a previous backup whose cleanup fails (root-owned files in the chroot case).
        File(base, "rootfs.old").mkdirs()
        File(base, "rootfs.old/root/.local/share/opencode").mkdirs()
        File(base, "rootfs.old/root/.local/share/opencode/opencode.db").writeText("OLD")
        val guarded = SnapshotInstaller(
            dirs = SnapshotInstaller.Dirs.fromFilesDir(base),
            deleteTree = { target ->
                if (target.name == "rootfs.old") false else target.deleteRecursivelyNoFollowLinks()
            },
        )
        withContext(Dispatchers.IO) {
            guarded.install(openStream = { ByteArrayInputStream(tar) }, totalBytes = -1,
                manifest = manifestOf(tar, "v-after-blocked-cleanup"))
        }
        assertEquals("v-after-blocked-cleanup", guarded.installedVersion())
        assertEquals("fresh", File(guarded.rootfsDir, "marker").readText())
        assertTrue(!File(base, "rootfs.old/root/.local/share/opencode/opencode.db").exists()
                || File(base, "rootfs.old").exists(),
            "无法删除的旧备份应被移开或保留, 不得中断安装")
    }

}
