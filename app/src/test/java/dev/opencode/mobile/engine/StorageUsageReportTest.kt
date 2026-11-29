package dev.opencode.mobile.engine

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StorageUsageReportTest {
    @Test
    fun `directory size counts regular files once and does not follow symlinks`() {
        val root = Files.createTempDirectory("storage-size").toFile()
        val outside = Files.createTempFile("storage-outside", ".bin").toFile()
        outside.writeBytes(ByteArray(64))
        try {
            File(root, "nested").apply { mkdirs() }
            File(root, "nested/a.bin").writeBytes(ByteArray(32))
            File(root, "nested/b.bin").writeBytes(ByteArray(16))
            Files.createLink(File(root, "nested/a-hardlink.bin").toPath(), File(root, "nested/a.bin").toPath())
            Files.createSymbolicLink(File(root, "outside-link").toPath(), outside.toPath())

            assertEquals(48L, StorageUsageReport.directoryBytes(root))
        } finally {
            root.deleteRecursively()
            outside.delete()
        }
    }

    @Test
    fun `missing directory has zero size`() {
        val root = Files.createTempDirectory("storage-missing").toFile()
        try {
            assertEquals(0L, StorageUsageReport.directoryBytes(File(root, "not-created")))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `report identifies rootfs leftovers sessions workspace and cache separately`() {
        val root = Files.createTempDirectory("storage-report").toFile()
        try {
            val files = File(root, "files").apply { mkdirs() }
            File(files, "rootfs/root/.local/share/opencode").apply { mkdirs() }
            File(files, "rootfs/root/.local/share/opencode/opencode.db").writeBytes(ByteArray(128))
            File(files, "rootfs.old").mkdirs()
            File(files, "rootfs.tmp").mkdirs()
            val cache = File(root, "cache").apply { mkdirs() }
            File(cache, "proot").mkdirs()
            val workspace = File(root, "external/workspace").apply { mkdirs() }
            File(workspace, "project.bin").writeBytes(ByteArray(256))

            val report = StorageUsageReport.createReport(
                appDataDir = root,
                filesDir = files,
                cacheDir = cache,
                codeCacheDir = File(root, "code_cache"),
                noBackupFilesDir = File(root, "no_backup"),
                externalFilesDir = workspace.parentFile,
                externalCacheDir = File(root, "external-cache"),
            )

            assertTrue(report.contains("rootfs.old"))
            assertTrue(report.contains("rootfs.tmp"))
            assertTrue(report.contains("会话数据库"))
            assertTrue(report.contains("workspace"))
            assertTrue(report.contains("proot"))
        } finally {
            root.deleteRecursively()
        }
    }
}
