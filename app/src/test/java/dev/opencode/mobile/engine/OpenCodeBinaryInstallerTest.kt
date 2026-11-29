package dev.opencode.mobile.engine

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OpenCodeBinaryInstallerTest {
    private lateinit var rootfs: File

    @BeforeTest
    fun setUp() {
        rootfs = Files.createTempDirectory("opencode-rootfs").toFile()
    }

    @AfterTest
    fun tearDown() {
        rootfs.deleteRecursively()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun archive(entries: Map<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bytes)).use { tar ->
            for ((name, value) in entries) {
                val entry = TarArchiveEntry(name)
                entry.size = value.size.toLong()
                tar.putArchiveEntry(entry)
                tar.write(value)
                tar.closeArchiveEntry()
            }
        }
        return bytes.toByteArray()
    }

    @Test
    fun installsOfficialBinaryIntoUsrLocalBinAndMakesItExecutable() {
        val binary = "#!/bin/sh\necho OpenCode V2\n".toByteArray()
        val packed = archive(mapOf("package/bin/opencode" to binary))

        OpenCodeBinaryInstaller.install(rootfs, { ByteArrayInputStream(packed) }, sha256(packed))

        val installed = File(rootfs, "usr/local/bin/opencode")
        assertTrue(installed.isFile)
        assertEquals(binary.toList(), installed.readBytes().toList())
        assertTrue(installed.canExecute(), "OpenCode must be executable before the rootfs is committed")
    }

    @Test
    fun keepsOldBinaryUntilUpdatedVersionIsCommittedOrRolledBack() {
        val oldBinary = "#!/bin/sh\\necho old\\n".toByteArray()
        val newBinary = "#!/bin/sh\\necho new\\n".toByteArray()
        val oldArchive = archive(mapOf("opencode" to oldBinary))
        val newArchive = archive(mapOf("package/bin/opencode" to newBinary))

        OpenCodeBinaryInstaller.install(rootfs, { ByteArrayInputStream(oldArchive) }, sha256(oldArchive))
        val backup = OpenCodeBinaryInstaller.install(
            rootfs,
            { ByteArrayInputStream(newArchive) },
            sha256(newArchive),
            retainPrevious = true,
        )

        assertTrue(backup?.isFile == true)
        assertEquals(oldBinary.toList(), backup!!.readBytes().toList())
        assertEquals(newBinary.toList(), File(rootfs, "usr/local/bin/opencode").readBytes().toList())

        OpenCodeBinaryInstaller.rollbackPrevious(rootfs, backup)
        assertEquals(oldBinary.toList(), File(rootfs, "usr/local/bin/opencode").readBytes().toList())
    }

    @Test
    fun abandonedUpdateIsRolledBackOnNextStartup() {
        val oldBinary = "known-good-before-crash".toByteArray()
        val newBinary = "new-binary-before-crash".toByteArray()
        val oldArchive = archive(mapOf("opencode" to oldBinary))
        val newArchive = archive(mapOf("opencode" to newBinary))
        OpenCodeBinaryInstaller.install(rootfs, { ByteArrayInputStream(oldArchive) }, sha256(oldArchive))

        OpenCodeBinaryInstaller.install(
            rootfs,
            { ByteArrayInputStream(newArchive) },
            sha256(newArchive),
            retainPrevious = true,
        )

        assertTrue(OpenCodeBinaryInstaller.recoverPendingUpdate(rootfs))
        assertEquals(oldBinary.toList(), File(rootfs, "usr/local/bin/opencode").readBytes().toList())
        assertTrue(!File(rootfs, "usr/local/bin/opencode.previous").exists())
    }

    @Test
    fun checksumFailureLeavesExistingBinaryUntouched() {
        val oldBinary = "existing-good-binary".toByteArray()
        val oldArchive = archive(mapOf("opencode" to oldBinary))
        val invalidArchive = archive(mapOf("opencode" to "untrusted-binary".toByteArray()))
        OpenCodeBinaryInstaller.install(rootfs, { ByteArrayInputStream(oldArchive) }, sha256(oldArchive))

        assertFailsWith<IllegalStateException> {
            OpenCodeBinaryInstaller.install(
                rootfs,
                { ByteArrayInputStream(invalidArchive) },
                "0".repeat(64),
                retainPrevious = true,
            )
        }

        assertEquals(oldBinary.toList(), File(rootfs, "usr/local/bin/opencode").readBytes().toList())
    }

    @Test
    fun rejectsArchiveShaMismatchBeforeWritingBinary() {
        val packed = archive(mapOf("opencode" to "binary".toByteArray()))

        assertFailsWith<IllegalStateException> {
            OpenCodeBinaryInstaller.install(rootfs, { ByteArrayInputStream(packed) }, "0".repeat(64))
        }

        assertTrue(!File(rootfs, "usr/local/bin/opencode").exists())
    }

    @Test
    fun rejectsArchiveWithoutAnOpenCodeBinary() {
        val packed = archive(mapOf("README.md" to "not a binary".toByteArray()))

        assertFailsWith<IllegalStateException> {
            OpenCodeBinaryInstaller.install(rootfs, { ByteArrayInputStream(packed) }, sha256(packed))
        }
    }

    @Test
    fun rejectsDuplicateOpenCodeEntries() {
        val packed = archive(
            mapOf(
                "first/opencode" to "one".toByteArray(),
                "second/opencode" to "two".toByteArray(),
            )
        )

        assertFailsWith<IllegalStateException> {
            OpenCodeBinaryInstaller.install(rootfs, { ByteArrayInputStream(packed) }, sha256(packed))
        }
    }
}
