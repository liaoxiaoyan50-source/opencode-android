package dev.opencode.mobile.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque
import java.util.Locale

/**
 * Read-only storage accounting for the app's private runtime and workspace.
 *
 * Symlinks are not followed (Ubuntu rootfs contains many), and hard links are counted once
 * when the filesystem exposes a stable file key. This is a logical-byte estimate, not an
 * exact measurement of filesystem blocks or Android package/APK storage.
 */
internal object StorageUsageReport {
    fun directoryBytes(root: File): Long {
        if (!root.exists()) return 0L

        val pending = ArrayDeque<File>()
        val seenFileKeys = HashSet<String>()
        pending.add(root)
        var total = 0L

        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            val attributes = runCatching {
                Files.readAttributes(
                    current.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            }.getOrNull() ?: continue

            when {
                attributes.isSymbolicLink -> Unit
                attributes.isDirectory -> current.listFiles()?.forEach(pending::addLast)
                attributes.isRegularFile -> {
                    val key = attributes.fileKey()?.toString()
                    if (key == null || seenFileKeys.add(key)) {
                        val size = attributes.size().coerceAtLeast(0L)
                        total = if (Long.MAX_VALUE - total < size) Long.MAX_VALUE else total + size
                    }
                }
            }
        }
        return total
    }

    fun createReport(
        appDataDir: File,
        filesDir: File,
        cacheDir: File,
        codeCacheDir: File,
        noBackupFilesDir: File,
        externalFilesDir: File?,
        externalCacheDir: File?,
    ): String = buildString {
        appendLine("══ OpenCode 存储占用报告（只读）══")
        appendLine("统计口径：普通文件逻辑字节；不跟随符号链接；文件系统块开销未计入。")
        appendLine("硬链接在文件系统提供 fileKey 时去重；与 Android 设置页统计可能略有差异。")
        appendLine()

        appendLine("【应用内部数据目录】")
        appendLine("dataDir 总计：${formatBytes(directoryBytes(appDataDir))}")
        appendLine("  filesDir：${formatBytes(directoryBytes(filesDir))}")
        appendChildren(filesDir, "    ")
        appendLine("  cacheDir：${formatBytes(directoryBytes(cacheDir))}")
        appendChildren(cacheDir, "    ")
        appendLine("  codeCacheDir：${formatBytes(directoryBytes(codeCacheDir))}")
        appendLine("  noBackupFilesDir：${formatBytes(directoryBytes(noBackupFilesDir))}")

        val known = setOf(
            filesDir.canonicalPath,
            cacheDir.canonicalPath,
            codeCacheDir.canonicalPath,
            noBackupFilesDir.canonicalPath,
        )
        val otherChildren = appDataDir.listFiles().orEmpty()
            .filterNot { runCatching { it.canonicalPath in known }.getOrDefault(false) }
            .sortedByDescending(::directoryBytes)
        appendLine("  其他 dataDir 项（通常包括 app_webview、databases、shared_prefs）：")
        if (otherChildren.isEmpty()) {
            appendLine("    (无)")
        } else {
            otherChildren.forEach { appendLine("    ${it.name}: ${formatBytes(directoryBytes(it))}") }
        }

        val rootfs = File(filesDir, "rootfs")
        appendLine()
        appendLine("【rootfs 内部重点目录（均已包含在 filesDir/rootfs 中，不要重复相加）】")
        appendEntry("rootfs", rootfs)
        appendEntry("OpenCode 可执行文件", File(rootfs, "usr/local/bin/opencode"))
        appendEntry("会话数据库与会话附件", File(rootfs, "root/.local/share/opencode"))
        appendEntry("OpenCode 配置", File(rootfs, "root/.config/opencode"))
        appendEntry("root 用户缓存", File(rootfs, "root/.cache"))
        appendEntry("Ubuntu 软件包缓存", File(rootfs, "var/cache"))
        appendEntry("rootfs.tmp（安装暂存）", File(filesDir, "rootfs.tmp"))
        appendEntry("rootfs.old（旧版本备份）", File(filesDir, "rootfs.old"))
        appendEntry("引擎日志", File(filesDir, "engine.log"))
        appendEntry("鉴权注入目录", File(filesDir, "oc-auth"))

        appendLine()
        appendLine("【外部私有目录】")
        appendEntry("externalFilesDir", externalFilesDir)
        if (externalFilesDir != null) {
            appendEntry("workspace（项目与工作文件）", File(externalFilesDir, "workspace"))
            appendChildren(externalFilesDir, "  ")
        }
        appendEntry("externalCacheDir", externalCacheDir)

        appendLine()
        appendLine("说明：本报告仅扫描并显示占用，不删除会话、配置、工作区、缓存或任何文件。")
        appendLine("判断异常占用时，优先检查 rootfs.old/rootfs.tmp、root/.cache、会话目录和 workspace。")
    }

    private fun StringBuilder.appendChildren(directory: File, indent: String) {
        val children = directory.listFiles().orEmpty().sortedByDescending(::directoryBytes)
        if (children.isEmpty()) {
            appendLine("${indent}(无)")
        } else {
            children.forEach { appendLine("${indent}${it.name}: ${formatBytes(directoryBytes(it))}") }
        }
    }

    private fun StringBuilder.appendEntry(label: String, file: File?) {
        if (file == null) {
            appendLine("  $label: (不可用)")
        } else {
            appendLine("  $label: ${formatBytes(directoryBytes(file))} [${file.absolutePath}]")
        }
    }

    private fun formatBytes(bytes: Long): String =
        String.format(Locale.US, "%.1f MiB (%d bytes)", bytes / (1024.0 * 1024.0), bytes)
}
