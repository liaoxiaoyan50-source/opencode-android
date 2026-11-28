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
    ) {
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
        target.parentFile?.mkdirs()
        temporary.delete()

        var found = false
        try {
            openStream().use { raw ->
                TarArchiveInputStream(GZIPInputStream(raw.buffered(64 * 1024))).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        val basename = entry.name.removePrefix("./").trimEnd('/').substringAfterLast('/')
                        if (entry.isDirectory || basename != "opencode") continue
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

            if (target.exists() && !target.delete()) {
                throw IllegalStateException("Unable to replace existing OpenCode binary")
            }
            if (!temporary.renameTo(target)) {
                throw IllegalStateException("Unable to place OpenCode binary at ${target.absolutePath}")
            }
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
    }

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
