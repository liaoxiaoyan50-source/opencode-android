package dev.opencode.mobile.engine

import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Installs the separately distributed official Linux ARM64 OpenCode binary into a
 * not-yet-committed rootfs. The archive is SHA-256 checked before extraction.
 *
 * Only the regular file whose basename is exactly "opencode" is accepted. Its archive
 * path is never used as a destination, preventing tar path traversal.
 */
internal object OpenCodeBinaryInstaller {
    fun install(
        rootfs: File,
        openStream: () -> InputStream,
        expectedSha256: String,
        retainPrevious: Boolean = false,
    ): File? {
        require(expectedSha256.matches(Regex("""[0-9a-fA-F]{64}"""))) {
            "OpenCode binary archive SHA-256 is missing or malformed"
        }

        val actualSha256 = sha256(openStream)
        if (!actualSha256.equals(expectedSha256, ignoreCase = true)) {
            throw IllegalStateException(
                "OpenCode binary archive SHA-256 mismatch: expected $expectedSha256, actual $actualSha256"
            )
        }

        val target = File(rootfs, "usr/local/bin/opencode")
        val temporary = File(target.parentFile, "opencode.installing")
        val previous = File(target.parentFile, "opencode.previous")
        target.parentFile?.mkdirs()
        require(!retainPrevious || target.isFile) {
            "Cannot update OpenCode without an existing executable to roll back to"
        }
        if (previous.exists() && !previous.delete()) {
            throw IllegalStateException("Unable to clear stale OpenCode binary backup")
        }
        temporary.delete()

        var found = false
        try {
            openStream().use { raw ->
                TarArchiveInputStream(GZIPInputStream(raw.buffered(64 * 1024))).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        val basename = entry.name.removePrefix("./").trimEnd('/').substringAfterLast('/')
                        if (!entry.isFile || basename != "opencode") continue
                        if (found) {
                            throw IllegalStateException("OpenCode binary archive contains multiple opencode files")
                        }
                        found = true
                        temporary.outputStream().buffered(64 * 1024).use { output ->
                            tar.copyTo(output, 64 * 1024)
                        }
                    }
                }
            }

            if (!found || !temporary.isFile || temporary.length() == 0L) {
                throw IllegalStateException("OpenCode binary archive does not contain a non-empty opencode file")
            }

            val executable = temporary.setExecutable(true, false) ||
                runCatching {
                    java.nio.file.Files.setPosixFilePermissions(
                        temporary.toPath(),
                        setOf(
                            java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
                            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE,
                            java.nio.file.attribute.PosixFilePermission.GROUP_READ,
                            java.nio.file.attribute.PosixFilePermission.GROUP_EXECUTE,
                            java.nio.file.attribute.PosixFilePermission.OTHERS_READ,
                            java.nio.file.attribute.PosixFilePermission.OTHERS_EXECUTE,
                        )
                    )
                    true
                }.getOrDefault(false)
            if (!executable) throw IllegalStateException("Unable to mark OpenCode binary executable")

            if (target.exists() && !target.isFile) {
                throw IllegalStateException("Existing OpenCode binary target is not a regular file")
            }
            var previousMoved = false
            var newBinaryPlaced = false
            try {
                if (target.exists()) {
                    val previousSha = sha256OfFile(target)
                    if (!target.renameTo(previous)) {
                        throw IllegalStateException("Unable to stage previous OpenCode binary for rollback")
                    }
                    previousMoved = true
                    File(target.parentFile, "opencode.previous.sha256").writeText(previousSha)
                }
                if (!temporary.renameTo(target)) {
                    throw IllegalStateException("Unable to place OpenCode binary at ${target.absolutePath}")
                }
                newBinaryPlaced = true
                if (!target.isFile || !target.canExecute()) {
                    throw IllegalStateException("Installed OpenCode binary is not executable")
                }
                if (previousMoved && !retainPrevious) {
                    runCatching { previous.delete() }
                    runCatching { File(target.parentFile, "opencode.previous.sha256").delete() }
                }
                return if (previousMoved && retainPrevious) previous else null
            } catch (error: Throwable) {
                temporary.delete()
                if (newBinaryPlaced) target.delete()
                if (previousMoved && previous.exists() && !previous.renameTo(target)) {
                    error.addSuppressed(
                        IllegalStateException("Rollback failed; previous binary remains at ${previous.absolutePath}")
                    )
                }
                throw error
            }
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
    }

    /**
     * Crash recovery: an uncommitted backup means the app died before the new CLI passed
     * startup health validation. Restore the old binary before normal boot continues.
     */
    fun recoverPendingUpdate(rootfs: File): Boolean {
        val previous = File(rootfs, "usr/local/bin/opencode.previous")
        if (!previous.exists()) {
            File(rootfs, "usr/local/bin/opencode.installing").delete()
            return false
        }
        rollbackPrevious(rootfs, previous)
        File(rootfs, "usr/local/bin/opencode.installing").delete()
        return true
    }

    /** Commit the new version only after its server passes the /api/info health check. */
    fun commitPrevious(previous: File?) {
        if (previous != null && previous.exists() && !previous.delete()) {
            throw IllegalStateException("Unable to remove committed OpenCode binary backup")
        }
        previous?.parentFile?.let { runCatching { File(it, "opencode.previous.sha256").delete() } }
    }

    /** Restore the previous binary after the newly installed CLI fails health validation. */
    fun rollbackPrevious(rootfs: File, previous: File) {
        val target = File(rootfs, "usr/local/bin/opencode")
        val expectedBackup = File(target.parentFile, "opencode.previous").canonicalFile
        require(previous.canonicalFile == expectedBackup) { "Unexpected OpenCode binary backup path" }
        require(previous.isFile) { "OpenCode rollback binary is missing" }
        val sidecar = File(target.parentFile, "opencode.previous.sha256")
        if (sidecar.isFile) {
            val expected = sidecar.readText().trim()
            if (expected.matches(Regex("^[0-9a-fA-F]{64}$"))) {
                val actual = sha256OfFile(previous)
                if (!actual.equals(expected, ignoreCase = true)) {
                    throw IllegalStateException("OpenCode rollback binary digest mismatch")
                }
            }
        }
        if (target.exists() && !target.delete()) {
            throw IllegalStateException("Unable to remove failed OpenCode binary before rollback")
        }
        if (!previous.renameTo(target)) {
            throw IllegalStateException("Unable to restore previous OpenCode binary")
        }
    }

    private fun sha256OfFile(file: File): String =
        sha256 { file.inputStream() }

    private fun sha256(openStream: () -> InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        openStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
