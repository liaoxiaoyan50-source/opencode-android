/**
 * SnapshotInstaller.kt — 引擎快照的校验、解压与幂等落盘
 *
 * 设计思路:
 *   1. 快照来源二选一: full 变体从 assets 读; lite 变体从下载产物读。
 *      本类只接收一个 InputStream 工厂, 两种来源统一处理。
 *      ⚠ lite 变体的下载/缓存链路尚未实现(KNOWN_BUGS P0-3), 现仅 full(assets) 可用。
 *   2. 两遍式: 第一遍对【压缩包字节流】计算 SHA-256(口径与 CI `sha256sum <tar.gz>` 一致);
 *      第二遍解压到 .tmp 目录(GZIP + TarArchiveInputStream, 纯 Java 零原生依赖)。
 *      ⚠ SHA 口径必须与 CI 一致 —— 曾因对解压后内容算哈希导致生产校验必然失败(P0-1f)。
 *   3. 幂等: {rootfs}/.snapshot-meta.json 记录 {snapshotVersion, state}。
 *      任何一步中断(进程被杀/断电)后, state 永远到不了 "ready",
 *      下次 install() 检测到即整目录删除重装 — 保证"装一半"永不残留。
 *   4. 原子性: 全部解压到 rootfs.tmp, 成功后 rename 为 rootfs (同分区 rename 原子);
 *      rename 返回值必须检查, 失败即抛异常, 绝不写"假 ready"(P1-2)。
 *   5. 升级保留数据: 用户工作区在**外部私有目录**(getExternalFilesDir/workspace,
 *      非本类管理), 不需要迁移; 会话库(~/.local/share/opencode)在旧 rootfs 内,
 *      换代前由 migrateUserDirs 搬移到新 rootfs。二者不在快照包内(构建脚本已剔除)。
 *
 * 依赖: org.apache.commons:commons-compress:1.26+
 * 可测性: 主构造接收 Dirs(目录锚点), 测试可注入临时目录, 无需 mock Android Context。
 */
package dev.opencode.mobile.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.utils.IOUtils
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Delete an app-owned directory tree without following symlinks or crossing nested mounts.
 *
 * The legacy engine stores root/sdcard -> /sdcard inside rootfs. Kotlin File.deleteRecursively()
 * follows directory symlinks, which can recursively erase real Android shared-storage files.
 *
 * A nested mount inside the tree is never deleted through: the topmost mount point is skipped.
 * Mount detection degrades instead of failing — an unreadable /proc/self/mountinfo must not turn
 * routine rootfs cleanup into an engine start failure, because walkFileTree already refuses to
 * follow symlinks and app-private roots rarely contain real mounts.
 */
internal fun File.deleteRecursivelyNoFollowLinks(): Boolean {
    val root = toPath().toAbsolutePath().normalize()
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true

    return try {
        // A symlink is never traversed by walkFileTree, so deleting it is always safe.
        if (Files.isSymbolicLink(root)) return Files.deleteIfExists(root)

        val protectedPaths = mountPointsInside(root)
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (file in protectedPaths) return FileVisitResult.CONTINUE
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, error: IOException): FileVisitResult {
                throw error
            }

            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (dir != root && dir in protectedPaths) return FileVisitResult.SKIP_SUBTREE
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                // Never rmdir a mount point: the mount stays attached to the live tree.
                if (dir != root && dir in protectedPaths) return FileVisitResult.CONTINUE
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
        true
    } catch (_: IOException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

/**
 * Mount points that live inside [root], normalized. Returns an empty set when detection is
 * unavailable: cleanup then proceeds but still never crosses a symlink or a directory boundary
 * reported by walkFileTree.
 */
private fun mountPointsInside(root: Path): Set<Path> {
    val candidates = linkedSetOf(root)
    runCatching { candidates.add(root.toFile().canonicalFile.toPath().toAbsolutePath().normalize()) }
    return readMountPoints().filterTo(linkedSetOf()) { mount ->
        candidates.any { mount != it && mount.startsWith(it) }
    }
}

/**
 * Mount points from /proc/self/mountinfo, or an empty set when that file cannot be read.
 *
 * Degrading to an empty set is deliberate. Turning an unreadable mountinfo into a failed cleanup
 * makes recoverInterruptedInstall() throw, which surfaces to the user as "engine failed to start"
 * with no actionable message. walkFileTree still never follows a symlink, so the residual risk is
 * limited to a real mount living directly inside the app's private files directory, which the
 * platform does not create.
 */
private fun readMountPoints(): Set<Path> {
    return runCatching { parseMountInfo(Files.readAllLines(Paths.get("/proc/self/mountinfo"))) }
        .getOrDefault(emptySet())
}

private fun parseMountInfo(lines: List<String>): Set<Path> {
    val mountEscape = Regex("""\\([0-7]{3})""")
    val result = linkedSetOf<Path>()
    for (line in lines) {
        val fields = line.split(' ')
        val rawMountPoint = fields.getOrNull(4) ?: continue
        val decodedMountPoint = mountEscape.replace(rawMountPoint) {
            it.groupValues[1].toInt(8).toChar().toString()
        }
        runCatching { result.add(Paths.get(decodedMountPoint).toAbsolutePath().normalize()) }
    }
    return result
}

/** 快照元数据, 与 CI 产出的 manifest.json 字段一致 */
data class SnapshotManifest(
    val snapshotVersion: String,
    val ocVersion: String,
    val sha256: String,
    val size: Long,
    /** 快照文件名(C1 manifest 的 `file` 字段); lite 下载与落盘用。默认与 CI 产出一致 */
    val file: String = "oc-ubuntu-arm64.tar.gz",
    /** 快照要求的最低 App 版本(C1 `minAppVersion`); 空串=不校验。lite 下载/安装前须比对 */
    val minAppVersion: String = "",
    /** Separate official OpenCode binary archive metadata (kept outside the rootfs size budget). */
    val engineFile: String? = null,
    val engineSha256: String? = null,
    val engineSize: Long = 0L,
    /**
     * Release tag that publishes these assets (for example "v1.0.3"). Stamped by CI on tag
     * builds; lite uses it to build the download URL instead of guessing from versionName.
     */
    val releaseTag: String = "",
)

/** 安装进度: phase 用于 UI 分段展示(校验/解压/收尾) */
sealed class InstallProgress {
    data class Verifying(val readBytes: Long, val totalBytes: Long) : InstallProgress()
    data class Extracting(val fileCount: Int) : InstallProgress()
    data object Finishing : InstallProgress()
    data class Done(val version: String) : InstallProgress()
}

class SnapshotInstaller(
    /** 目录锚点集合; 生产经 Context 次构造派生, 测试直接注入临时目录(无需 mock Android)。
     *  [public] 供测试读取锚点路径(如 metaFile); 生产代码不应使用。 */
    internal val dirs: Dirs,
    private val deleteTree: (File) -> Boolean = File::deleteRecursivelyNoFollowLinks,
    private val maxExtractedBytes: Long = MAX_EXTRACTED_BYTES,
    private val maxEntryCount: Long = MAX_ENTRY_COUNT,
) {
    /**
     * [可测性重构 PR7] 目录锚点集中一处。
     * 生产路径: 所有目录派生自 context.filesDir, 行为零变化。
     * 测试路径: 直接构造 Dirs 注入临时目录 —— Context.filesDir 在 JVM 不可用, 此为可测前提。
     */
    data class Dirs(
        val base: File,        // 所有目录的父目录(= filesDir)
        val rootfs: File,      // 快照最终落位: {base}/rootfs
        val tmp: File,         // 解压暂存: {base}/rootfs.tmp
        val old: File,         // 升级时旧快照暂存: {base}/rootfs.old
    ) {
        companion object {
            fun fromFilesDir(filesDir: File) = Dirs(
                base = filesDir,
                rootfs = File(filesDir, "rootfs"),
                tmp = File(filesDir, "rootfs.tmp"),
                old = File(filesDir, "rootfs.old"),
            )
        }
        val metaFile: File get() = File(rootfs, ".snapshot-meta.json")
    }

    constructor(context: Context) : this(Dirs.fromFilesDir(context.filesDir))

    val rootfsDir: File get() = dirs.rootfs
    private val tmpDir: File get() = dirs.tmp
    private val metaFile: File get() = dirs.metaFile

    /** 当前已装快照版本; 无快照或 state!=ready 返回 null(触发重装) */
    fun installedVersion(): String? = readyMetaField(dirs.rootfs, "snapshotVersion")

    /** 已安装 rootfs 资产的压缩包 SHA-256；旧版元数据没有该字段时返回 null。 */
    fun installedSha256(): String? = readyMetaField(dirs.rootfs, "sha256")

    /** 已安装 OpenCode 二进制资产的压缩包 SHA-256；旧版元数据没有该字段时返回 null。 */
    fun installedEngineSha256(): String? = readyMetaField(dirs.rootfs, "engineSha256")

    private fun readyMetaField(directory: File, key: String): String? = runCatching {
        val file = File(directory, ".snapshot-meta.json")
        if (!file.isFile) return@runCatching null
        val meta = file.readText()
        if (!Regex("\"state\"\\s*:\\s*\"ready\"").containsMatchIn(meta)) {
            return@runCatching null
        }
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*\"([^\"]+)\"")
            .find(meta)?.groupValues?.getOrNull(1)
    }.getOrNull()

    /**
     * Recover a process interruption during the rootfs directory swap.
     * A ready rootfs wins; otherwise a ready rootfs.old is restored before a new install
     * can discard it. Incomplete staging data is never treated as installed.
     *
     * Call only while the engine is stopped (service boot / installer entry).
     */
    fun recoverInterruptedInstall(): Boolean {
        val currentReady = installedVersion() != null
        val backupReady = readyMetaField(dirs.old, "snapshotVersion") != null
        var restored = false

        if (!currentReady && backupReady) {
            if (rootfsDir.exists() && !rootfsDir.deleteRecursivelyNoFollowLinks()) {
                throw IllegalStateException("无法移除中断安装留下的无效 rootfs")
            }
            if (!dirs.old.renameTo(rootfsDir)) {
                throw IllegalStateException("无法从 rootfs.old 恢复上一个可用快照")
            }
            restored = true
        } else if (currentReady && dirs.old.exists()) {
            // rootfs is already marked ready, so an obsolete backup is not required for
            // recovery. Cleanup may be refused because the tree contains a nested mount,
            // a protected entry, or a transient filesystem error. Never block engine boot
            // or endanger the ready rootfs just because this best-effort cleanup failed.
            val oldBackupRemoved = try {
                deleteTree(dirs.old)
            } catch (error: Exception) {
                android.util.Log.w(
                    "SnapshotInstaller",
                    "清理过期 rootfs.old 时遇到异常；保留备份并在后续启动重试",
                    error,
                )
                false
            }
            if (!oldBackupRemoved) {
                android.util.Log.w(
                    "SnapshotInstaller",
                    "无法安全清理过期 rootfs.old；已保留旧备份，不影响当前快照启动",
                )
            }
        }

        if (tmpDir.exists() && !tmpDir.deleteRecursivelyNoFollowLinks()) {
            throw IllegalStateException("无法清理未完成的 rootfs.tmp 暂存目录")
        }
        return restored
    }

    /**
     * 安装/重装快照。
     * @param openStream      快照包输入流工厂(assets 或下载文件), 每次调用返回新流
     * @param totalBytes      包大小(UI 进度条分母), 未知传 -1
     * @param manifest        CI manifest, 校验 SHA-256 用; null 则跳过哈希校验(不推荐)
     * @param onProgress      进度回调(主线程外回调, UI 层自行切线程)
     */
    suspend fun install(
        openStream: () -> InputStream,
        totalBytes: Long,
        manifest: SnapshotManifest?,
        beforeCommit: (File) -> Unit = {},
        onProgress: (InstallProgress) -> Unit = {},
    ): Unit = withContext(Dispatchers.IO) {
        // Recover a prior interrupted directory swap before deciding whether user data can migrate.
        recoverInterruptedInstall()
        if (rootfsDir.exists() && installedVersion() == null && !rootfsDir.deleteRecursivelyNoFollowLinks()) {
            throw IllegalStateException("无法清理未完成的 rootfs")
        }

        // [1a] 对压缩包全文计算 SHA-256，口径与 CI sha256sum 一致。
        // 校验通过前不创建 rootfs.tmp，防止下载损坏时留下大体积展开目录。
        val digest = MessageDigest.getInstance("SHA-256")
        openStream().use { raw ->
            val buf = ByteArray(64 * 1024)
            var read = 0L
            while (true) {
                val n = raw.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
                read += n
                if (totalBytes > 0) onProgress(InstallProgress.Verifying(read, totalBytes))
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (manifest != null && !actual.equals(manifest.sha256, ignoreCase = true)) {
            throw IllegalStateException("SHA-256 不匹配: 期望 ${manifest.sha256}, 实际 $actual")
        }

        // [1b] 只有校验成功后才创建 staging rootfs。
        if (!tmpDir.mkdirs() && !tmpDir.isDirectory) {
            throw IllegalStateException("无法创建快照暂存目录: ${tmpDir.absolutePath}")
        }

        var committed = false
        try {
            // [1c] 解压。canonical root 与 64 KiB 缓冲区整包复用，减少文件级重复开销。
            var files = 0L
            var extractedBytes = 0L
            val canonicalRoot = tmpDir.canonicalFile
            val extractionBuffer = ByteArray(64 * 1024)

            fun ensureInsideRoot(path: File, label: String) {
                val canonical = path.canonicalFile
                val inside = canonical == canonicalRoot ||
                    canonical.path.startsWith(canonicalRoot.path + File.separator)
                if (!inside) throw SecurityException("快照包含非法$label: ${path.path}")
            }

            fun ensureParentInsideRoot(target: File) {
                target.parentFile?.let { parent ->
                    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                        throw IllegalStateException("无法创建快照目录: ${parent.absolutePath}")
                    }
                    ensureInsideRoot(parent, "父目录")
                }
            }

            fun deleteIfSymlink(path: File) {
                if (Files.isSymbolicLink(path.toPath())) {
                    Files.deleteIfExists(path.toPath())
                }
            }

            openStream().use { raw ->
                val gz = GZIPInputStream(raw.buffered(1 shl 16))
                TarArchiveInputStream(gz).use { tar ->
                    while (true) {
                        val entry = tar.nextTarEntry ?: break
                        files += 1
                        if (files > maxEntryCount) {
                            throw IllegalStateException("快照条目数超过上限 $maxEntryCount")
                        }
                        val target = File(canonicalRoot, entry.name).canonicalFile
                        ensureInsideRoot(target, "路径: ${entry.name}")
                        if (entry.isDirectory) {
                            // A root entry ("." or "./") resolves to the staging root itself;
                            // its parent is outside the root by design, so only child
                            // directories need the parent containment check.
                            if (target != canonicalRoot) ensureParentInsideRoot(target)
                            deleteIfSymlink(target)
                            target.mkdirs()
                            continue
                        }
                        // Restore Ubuntu symlinks/hardlinks instead of creating empty files.
                        when {
                            entry.isSymbolicLink -> {
                                ensureParentInsideRoot(target)
                                deleteIfSymlink(target)
                                if (target.exists()) target.delete()
                                Files.createSymbolicLink(
                                    target.toPath(), Paths.get(entry.linkName))
                                continue
                            }
                            entry.isLink -> {
                                // A hard-link source is an independent archive path and must be
                                // checked just like the destination. Without this guard, a crafted
                                // linkName such as ../../host-file could link host-visible files
                                // into the app-owned guest rootfs.
                                val src = File(canonicalRoot, entry.linkName).canonicalFile
                                ensureInsideRoot(src, "硬链接源路径: ${entry.linkName}")
                                if (!src.isFile) {
                                    throw IllegalStateException("快照硬链接源文件不存在或不是普通文件: ${entry.linkName}")
                                }
                                ensureParentInsideRoot(target)
                                deleteIfSymlink(target)
                                if (target.exists() && !target.delete()) {
                                    throw IllegalStateException("无法覆盖快照硬链接目标: ${target.absolutePath}")
                                }
                                runCatching { Files.createLink(target.toPath(), src.toPath()) }
                                    .onFailure { src.copyTo(target, overwrite = true) }
                                continue
                            }
                            entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO -> continue
                        }

                        val entrySize = entry.size.coerceAtLeast(0L)
                        if (extractedBytes + entrySize > maxExtractedBytes) {
                            throw IllegalStateException("快照解压后体积超过上限 $maxExtractedBytes 字节")
                        }
                        val usable = canonicalRoot.usableSpace
                        if (usable > 0 && entrySize > usable) {
                            throw IllegalStateException(
                                "存储空间不足：需要 $entrySize 字节，剩余 $usable 字节"
                            )
                        }
                        ensureParentInsideRoot(target)
                        deleteIfSymlink(target)
                        java.io.FileOutputStream(target).use { out ->
                            while (true) {
                                val n = tar.read(extractionBuffer)
                                if (n < 0) break
                                extractedBytes += n
                                if (extractedBytes > maxExtractedBytes) {
                                    throw IllegalStateException("快照解压后体积超过上限 $maxExtractedBytes 字节")
                                }
                                out.write(extractionBuffer, 0, n)
                            }
                        }
                        chmod(target, entry.mode)
                        if (files % 512L == 0L) onProgress(InstallProgress.Extracting(files.toInt()))
                    }
                }
            }
            onProgress(InstallProgress.Finishing)

            // [2] Upgrade migration: preserve sessions and config from the existing rootfs.
            if (rootfsDir.exists()) migrateUserDirs(rootfsDir, tmpDir)

            // [3] Install separately verified runtime components before committing anything.
            beforeCommit(tmpDir)

            // [4] Ready metadata is written inside staging so the directory rename commits
            // the tree and its metadata atomically. It also records content fingerprints:
            // changing build date alone no longer forces a full rootfs+engine reinstall.
            writeReadyMetadata(tmpDir, manifest)

            // [5] Atomic directory replacement. Keep rootfs.old until the new rootfs has
            // been moved into place and its ready marker has been verified.
            val oldDir = dirs.old
            if (oldDir.exists() && !oldDir.deleteRecursivelyNoFollowLinks()) {
                // A previous backup can contain root-owned files the app UID cannot unlink
                // (written by the chroot server). Move it out of the way under a unique name
                // and continue: blocking the whole install would make upgrades impossible.
                // A later root-capable cleanup can reclaim it.
                val parked = File(oldDir.parentFile, "rootfs.old.${System.currentTimeMillis()}")
                if (!oldDir.renameTo(parked)) {
                    throw IllegalStateException(
                        "无法清理或移开上次快照备份: ${oldDir.absolutePath}。请通过诊断报告清理后重试。"
                    )
                }
            }
            if (rootfsDir.exists() && !rootfsDir.renameTo(oldDir)) {
                throw IllegalStateException(
                    "旧 rootfs 重命名失败: ${rootfsDir.absolutePath} -> ${oldDir.absolutePath}。已中止安装以避免丢失会话库。"
                )
            }
            if (!tmpDir.renameTo(rootfsDir)) {
                val restored = oldDir.exists() && oldDir.renameTo(rootfsDir)
                throw IllegalStateException(
                    "快照原子落位失败: ${tmpDir.absolutePath} -> ${rootfsDir.absolutePath}。" +
                        if (restored) "已回滚到旧快照。" else "旧快照保留在 rootfs.old，下一次启动将自动恢复。"
                )
            }
            check(rootfsDir.isDirectory && installedVersion() != null) {
                "新 rootfs 落位后 ready metadata 校验失败，旧快照仍保留在 rootfs.old"
            }
            committed = true

            // A failure to remove the old copy is retried by recoverInterruptedInstall on next boot.
            runCatching { oldDir.deleteRecursivelyNoFollowLinks() }
            onProgress(InstallProgress.Done(manifest?.snapshotVersion ?: "unknown"))
        } finally {
            // Also runs for coroutine cancellation, extraction failures and beforeCommit failures.
            // If the final rename already succeeded tmpDir no longer exists.
            if (!committed && tmpDir.exists()) {
                runCatching { tmpDir.deleteRecursivelyNoFollowLinks() }
            }
        }
    }

    /** Write metadata inside staging; only checksummed values from the manifest are persisted. */
    private fun writeReadyMetadata(directory: File, manifest: SnapshotManifest?) {
        fun jsonString(value: String): String = buildString {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch >= ' ') append(ch)
                }
            }
            append('"')
        }
        val fields = mutableListOf(
            "\"snapshotVersion\":${jsonString(manifest?.snapshotVersion ?: "unknown")}",
            "\"ocVersion\":${jsonString(manifest?.ocVersion ?: "unknown")}",
            "\"state\":\"ready\"",
        )
        manifest?.sha256?.takeIf { it.matches(Regex("^[0-9a-fA-F]{64}$")) }?.let {
            fields += "\"sha256\":\"${it.lowercase()}\""
        }
        manifest?.engineSha256?.takeIf { it.matches(Regex("^[0-9a-fA-F]{64}$")) }?.let {
            fields += "\"engineSha256\":\"${it.lowercase()}\""
        }
        File(directory, ".snapshot-meta.json").writeText(fields.joinToString(",", "{", "}"))
    }

    /** 运行期数据搬移: 会话库(SQLite)与配置不在快照包内, 升级时从旧 rootfs 平移 */
    private fun migrateUserDirs(oldRootfs: File, newRootfs: File) {
        val keep = listOf(
            "root/.local/share/opencode",   // opencode.db 会话库, 重启/升级不丢会话
            "root/.config/opencode",        // auth.json(API Key 注入点) — 每次由 App 重写, 保留亦可
        )
        keep.forEach { rel ->
            val src = File(oldRootfs, rel)
            val dst = File(newRootfs, rel)
            // Kotlin's copyRecursively follows directory symlinks: an old rootfs entry that
            // points at /sdcard would be walked and its real contents copied into the new
            // rootfs. Copy without following links; symlinks are recreated as links.
            if (Files.exists(src.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                dst.parentFile?.mkdirs()
                val skipped = mutableListOf<String>()
                copyTreeNoFollowLinks(src.toPath(), dst.toPath(), skipped)
                // Migration is best-effort: unreadable (root-owned) session files stay in the
                // old rootfs backup; surface the skip list in the engine log for diagnosis.
                skipped.forEach { println("[snapshot] migration skipped $it") }
            }
        }
    }

    /** 纯 Java chmod: targetSdk>=29 下不可 exec /system/bin/chmod 时同样可用 */
    private fun chmod(file: File, mode: Int) {
        if (file.isDirectory) return
        // 骨架编译错误修复: 原稿 "val p = java.nio.file.attribute.PosixFilePermissions" 把类当表达式(非法),
        // 且 OwnerRead 等 9 个常量属于 PosixFilePermission 枚举(= 底部 typealias pn), 并非 PosixFilePermissions 成员
        val perms = mutableSetOf<pn>()
        // [P0-1e 修复] PosixFilePermission 枚举常量名为大写下划线(OWNER_READ), 原代码
        // pn.OwnerRead 等 9 处全部 unresolved = 编译错误(此前被误判为"缺桩误报")。
        // 八进制位→枚举的映射: 0b100_000_000=OwnerRead(0400), 以此类推。
        if (mode and 0b100_000_000 != 0) perms.add(pn.OWNER_READ)
        if (mode and 0b010_000_000 != 0) perms.add(pn.OWNER_WRITE)
        if (mode and 0b001_000_000 != 0) perms.add(pn.OWNER_EXECUTE)
        if (mode and 0b000_100_000 != 0) perms.add(pn.GROUP_READ)
        if (mode and 0b000_010_000 != 0) perms.add(pn.GROUP_WRITE)
        if (mode and 0b000_001_000 != 0) perms.add(pn.GROUP_EXECUTE)
        if (mode and 0b000_000_100 != 0) perms.add(pn.OTHERS_READ)
        if (mode and 0b000_000_010 != 0) perms.add(pn.OTHERS_WRITE)
        if (mode and 0b000_000_001 != 0) perms.add(pn.OTHERS_EXECUTE)
        try {
            java.nio.file.Files.setPosixFilePermissions(file.toPath(), perms)
        } catch (_: Exception) { /* 某些 FS 不支持权限位, proot 场景可容忍 */ }
    }

    companion object {
        /** Hard budget for extracted snapshot data. A normal Ubuntu rootfs is ~500 MB. */
        private const val MAX_EXTRACTED_BYTES = 2L * 1024L * 1024L * 1024L
        private const val MAX_ENTRY_COUNT = 250_000L

        /** full 变体: 从 assets 打开快照流 */
        fun fromAssets(context: Context, assetPath: String): () -> InputStream =
            { context.assets.open(assetPath) }

        /** lite 变体: 从下载缓存打开快照流 */
        fun fromDownload(file: File): () -> InputStream = { file.inputStream() }
    }
}

/**
 * Copy [source] to [target] without ever traversing a symbolic link.
 *
 * Symlinks are recreated as links (pointing at the same raw target) rather than followed;
 * devices, sockets and FIFOs are skipped. This keeps rootfs migrations from copying arbitrary
 * external content (such as shared-storage photos) into the new app-private rootfs.
 */
internal fun copyTreeNoFollowLinks(
    source: Path,
    target: Path,
    skipped: MutableList<String>? = null,
) {
    fun skip(path: Path, reason: String) {
        skipped?.add("$path ($reason)")
    }
    if (Files.isSymbolicLink(source)) {
        target.parent?.let { Files.createDirectories(it) }
        Files.deleteIfExists(target)
        Files.createSymbolicLink(target, Files.readSymbolicLink(source))
        return
    }
    if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) return
        target.parent?.let { Files.createDirectories(it) }
        runCatching { Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
            .onFailure { skip(source, it.javaClass.simpleName) }
        return
    }
    Files.walkFileTree(source, object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
            val relative = source.relativize(dir)
            val out = if (relative.toString().isEmpty()) target else target.resolve(relative)
            runCatching { Files.createDirectories(out) }
                .onFailure { skip(dir, it.javaClass.simpleName) }
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
            val out = target.resolve(source.relativize(file))
            runCatching { out.parent?.let { Files.createDirectories(it) } }
            runCatching { Files.deleteIfExists(out) }
            runCatching {
                if (attrs.isSymbolicLink) {
                    Files.createSymbolicLink(out, Files.readSymbolicLink(file))
                } else if (attrs.isRegularFile) {
                    Files.copy(file, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
            }.onFailure { skip(file, it.javaClass.simpleName) }
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
            // Root-owned session files in the old rootfs may be unreadable by the app UID.
            // Migration is best-effort: skip and keep the new snapshot installable.
            skip(file, exc.javaClass.simpleName)
            return FileVisitResult.CONTINUE
        }
    })
}

// 上面 chmod 里用到的简写别名, 避免 import 冲突
private typealias pn = java.nio.file.attribute.PosixFilePermission
