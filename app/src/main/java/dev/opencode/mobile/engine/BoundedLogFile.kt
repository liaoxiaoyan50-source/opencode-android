package dev.opencode.mobile.engine

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Append-only diagnostic log with a bounded on-disk footprint.
 *
 * Each append is serialized, persisted, and followed by a tail-preserving trim when the
 * configured limit is exceeded. The writer deliberately does not keep a file descriptor
 * open so process/service restarts and concurrent diagnostic notes cannot strand buffers.
 */
internal class BoundedLogFile(
    private val file: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val retainedBytes: Long = maxBytes / 2,
) {
    init {
        require(maxBytes >= 2L) { "maxBytes must be at least 2" }
        require(retainedBytes in 1L..maxBytes) { "retainedBytes must be within the log size limit" }
        require(retainedBytes <= Int.MAX_VALUE.toLong()) { "retainedBytes is too large for in-memory trimming" }
    }

    @Synchronized
    fun append(bytes: ByteArray, length: Int = bytes.size) {
        require(length in 0..bytes.size) { "length must be within the provided byte array" }
        if (length == 0) return
        file.parentFile?.let { parent ->
            if (!parent.isDirectory && !parent.mkdirs()) {
                throw IllegalStateException("Cannot create log directory: ${parent.absolutePath}")
            }
        }
        FileOutputStream(file, true).use { output -> output.write(bytes, 0, length) }
        trimIfNeededLocked()
    }

    @Synchronized
    fun appendLine(line: String) {
        append((line + "\n").toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun trimIfNeeded() {
        trimIfNeededLocked()
    }

    private fun trimIfNeededLocked() {
        if (!file.isFile) return
        val length = file.length()
        if (length <= maxBytes) return

        val keep = minOf(length, retainedBytes).toInt()
        val tail = ByteArray(keep)
        RandomAccessFile(file, "r").use { log ->
            log.seek(length - keep)
            log.readFully(tail)
        }
        // Rewrite into a sibling file and rename atomically: in-place truncation lets a
        // concurrent reader observe a torn or temporarily empty log.
        val tmp = File(file.parentFile, file.name + ".trim")
        FileOutputStream(tmp, false).use { out ->
            out.write(tail)
            out.flush()
            runCatching { out.fd.sync() }
        }
        val replaced = runCatching {
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
            true
        }.getOrDefault(false)
        if (!replaced) {
            // Fallback for filesystems that cannot do an atomic replace.
            runCatching { tmp.renameTo(file) }
            if (tmp.exists()) {
                FileOutputStream(file, false).use { out ->
                    out.write(tail)
                    runCatching { out.fd.sync() }
                }
                tmp.delete()
            }
        }
    }

    private companion object {
        const val DEFAULT_MAX_BYTES = 5L * 1024L * 1024L
    }
}
