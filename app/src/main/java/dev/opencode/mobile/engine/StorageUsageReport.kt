package dev.opencode.mobile.engine

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/**
 * Read-only storage accounting for the app's private runtime and workspace.
 *
 * Each storage tree is traversed once. Symlinks are not followed (Ubuntu rootfs contains
 * many), and hard links are counted once when the filesystem exposes a stable file key.
 * Values are logical bytes, not exact filesystem blocks or Android APK/package storage.
 */
internal object StorageUsageReport {
    fun directoryBytes(root: File): Long = scanTree(root)[root.absolutePath] ?: 0L

    fun createReport(
        appDataDir: File,
        filesDir: File,
        cacheDir: File,
        codeCacheDir: File,
        noBackupFilesDir: File,
        externalFilesDir: File?,
        externalCacheDir: File?,
    ): String {
        // Scan the internal app tree once and reuse the results for all nested entries.
        val internalSizes = scanTree(appDataDir)
        val externalFilesSizes = externalFilesDir?.let(::scanTree).orEmpty()
        val externalCacheSizes = externalCacheDir?.let(::scanTree).orEmpty()

        return buildString {
            appendLine("══ OpenCode 存储占用报告（只读）══")
            appendLine("统计口径：普通文件逻辑字节；不跟随符号链接；文件系统块开销未计入。")
            appendLine("硬链接在文件系统提供 fileKey 时去重；与 Android 设置页统计可能略有差异。")
            appendLine()

            appendLine("【应用内部数据目录】")
            appendLine("dataDir 总计：${formatBytes(internalSizes[appDataDir.absolutePath] ?: 0L)}")
            appendLine("  filesDir：${formatBytes(internalSizes[filesDir.absolutePath] ?: 0L)}")
            appendChildren(filesDir, internalSizes, "    ")
            appendLine("  cacheDir：${formatBytes(internalSizes[cacheDir.absolutePath] ?: 0L)}")
            appendChildren(cacheDir, internalSizes, "    ")
            appendLine("  codeCacheDir：${formatBytes(internalSizes[codeCacheDir.absolutePath] ?: 0L)}")
            appendLine("  noBackupFilesDir：${formatBytes(internalSizes[noBackupFilesDir.absolutePath] ?: 0L)}")

            val known = setOf(
                filesDir.absolutePath,
                cacheDir.absolutePath,
                codeCacheDir.absolutePath,
                noBackupFilesDir.absolutePath,
            )
            val otherChildren = appDataDir.listFiles().orEmpty()
                .filterNot { it.absolutePath in known }
                .sortedByDescending { internalSizes[it.absolutePath] ?: 0L }
            appendLine("  其他 dataDir 项（通常包括 app_webview、databases、shared_prefs）：")
            if (otherChildren.isEmpty()) {
                appendLine("    (无)")
            } else {
                otherChildren.forEach {
                    appendLine("    ${it.name}: ${formatBytes(internalSizes[it.absolutePath] ?: 0L)}")
                }
            }

            val rootfs = File(filesDir, "rootfs")
            appendLine()
            appendLine("【rootfs 内部重点目录（均已包含在 filesDir/rootfs 中，不要重复相加）】")
            appendEntry("rootfs", rootfs, internalSizes)
            appendEntry("OpenCode 可执行文件", File(rootfs, "usr/local/bin/opencode"), internalSizes)
            appendEntry("会话数据库与会话附件", File(rootfs, "root/.local/share/opencode"), internalSizes)
            appendEntry("OpenCode 配置", File(rootfs, "root/.config/opencode"), internalSizes)
            appendEntry("root 用户缓存", File(rootfs, "root/.cache"), internalSizes)
            appendEntry("Ubuntu 软件包缓存", File(rootfs, "var/cache"), internalSizes)
            appendEntry("rootfs.tmp（安装暂存）", File(filesDir, "rootfs.tmp"), internalSizes)
            appendEntry("rootfs.old（旧版本备份）", File(filesDir, "rootfs.old"), internalSizes)
            appendEntry("引擎日志", File(filesDir, "engine.log"), internalSizes)
            appendEntry("鉴权注入目录", File(filesDir, "oc-auth"), internalSizes)

            appendLine()
            appendLine("【外部私有目录】")
            appendEntry("externalFilesDir", externalFilesDir, externalFilesSizes)
            if (externalFilesDir != null) {
                appendEntry("workspace（项目与工作文件）", File(externalFilesDir, "workspace"), externalFilesSizes)
                appendChildren(externalFilesDir, externalFilesSizes, "  ")
            }
            appendEntry("externalCacheDir", externalCacheDir, externalCacheSizes)

            appendLine()
            appendLine("说明：本报告仅扫描并显示占用，不删除会话、配置、工作区、缓存或任何文件。")
            appendLine("判断异常占用时，优先检查 rootfs.old/rootfs.tmp、root/.cache、会话目录和 workspace。")
        }
    }

    private fun scanTree(root: File): Map<String, Long> {
        if (!root.exists()) return emptyMap()
        val sizes = HashMap<String, Long>()
        val seenFileKeys = HashSet<String>()
        val rootStore = runCatching { Files.getFileStore(root.toPath()).name() }.getOrNull()

        fun walk(current: File): Long {
            val attributes = runCatching {
                Files.readAttributes(
                    current.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
            }.getOrNull() ?: return 0L

            val size = when {
                attributes.isSymbolicLink -> 0L
                attributes.isDirectory -> {
                    // A nested mount (e.g. app-specific storage under a shared tree) belongs to
                    // another filesystem; do not traverse it, or sizes cross device boundaries.
                    if (current != root && rootStore != null &&
                        runCatching { Files.getFileStore(current.toPath()).name() }.getOrNull() != rootStore
                    ) {
                        return 0L
                    }
                    var total = 0L
                    current.listFiles()?.forEach { child ->
                        val childBytes = walk(child)
                        total = safeAdd(total, childBytes)
                    }
                    total
                }
                attributes.isRegularFile -> {
                    val key = attributes.fileKey()?.toString()
                    if (key == null || seenFileKeys.add(key)) {
                        attributes.size().coerceAtLeast(0L)
                    } else 0L
                }
                else -> 0L
            }
            sizes[current.absolutePath] = size
            return size
        }

        walk(root)
        return sizes
    }

    private fun safeAdd(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private fun StringBuilder.appendChildren(
        directory: File,
        sizes: Map<String, Long>,
        indent: String,
    ) {
        val children = directory.listFiles().orEmpty()
            .sortedByDescending { sizes[it.absolutePath] ?: 0L }
        if (children.isEmpty()) {
            appendLine("${indent}(无)")
        } else {
            children.forEach {
                appendLine("${indent}${it.name}: ${formatBytes(sizes[it.absolutePath] ?: 0L)}")
            }
        }
    }

    private fun StringBuilder.appendEntry(label: String, file: File?, sizes: Map<String, Long>) {
        if (file == null) {
            appendLine("  $label: (不可用)")
        } else {
            appendLine("  $label: ${formatBytes(sizes[file.absolutePath] ?: 0L)} [${file.absolutePath}]")
        }
    }

    private fun formatBytes(bytes: Long): String =
        String.format(Locale.US, "%.1f MiB (%d bytes)", bytes / (1024.0 * 1024.0), bytes)
}
