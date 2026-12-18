/**
 * LiteSnapshot.kt — lite 变体的快照下载链路(P0-3 修复)
 *
 * 背景: full 变体把 tar.gz 内嵌 assets; lite 变体不内嵌, 首启按 manifest 下载。
 * 此前 `SnapshotInstaller.fromDownload` 已定义但**无任何调用者**, lite 变体必然
 * 走 fail("无可用快照") —— 本文件补上缺失的下载/续传/校验链路。
 *
 * 口径: SHA-256 对【压缩包全文】校验, 与 CI `sha256sum <tar.gz>` 一致。
 * 续传: 支持 HTTP Range(206)。服务器不支持则从头下载。
 */
package dev.opencode.mobile.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** 快照下载源地址组装。base 可被用户设置的镜像前缀覆盖(Settings.snapshotMirror)。 */
object SnapshotSource {
    /**
     * 默认下载基址 = 本项目自己的 GitHub Release(四件套与 APK 同 Release 发布)。
     * URL = {base}/{tag}/{file}, 其中 tag 取自 manifest.releaseTag(CI 在 tag 构建时写入)。
     * 旧版 manifest 没有该字段时回退到 v{appVersionName}(历史行为, 仅兼容旧发布)。
     */
    const val DEFAULT_BASE = "https://github.com/liaoxiaoyan50-source/opencode-android/releases/download"

    fun urlFor(
        base: String,
        releaseTag: String,
        appVersionName: String,
        fileName: String,
    ): String {
        val tag = releaseTag.trim().ifBlank { "v$appVersionName" }
        require(tag.matches(Regex("""[A-Za-z0-9._-]+"""))) { "Invalid release tag: $tag" }
        require(fileName.matches(Regex("""[A-Za-z0-9._-]+"""))) { "Invalid asset file name: $fileName" }
        val normalized = normalizeBase(base)
        return "$normalized/$tag/$fileName"
    }

    /** Accept only https release/mirror bases without query, fragment or userinfo. */
    internal fun normalizeBase(base: String): String {
        val trimmed = base.trim().trimEnd('/')
        val uri = runCatching { java.net.URI(trimmed) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid snapshot mirror URL")
        require(uri.scheme.equals("https", ignoreCase = true)) {
            "Snapshot mirror must use https"
        }
        require(!uri.host.isNullOrBlank() && !uri.rawAuthority.orEmpty().contains('@')) {
            "Snapshot mirror host is invalid"
        }
        require(uri.rawQuery == null && uri.rawFragment == null) {
            "Snapshot mirror must not contain query or fragment"
        }
        return trimmed
    }
}

class LiteSnapshotDownloader(
    private val http: OkHttpClient,
) {
    /**
     * 下载快照包到 destDir 并校验 SHA-256。
     * @param url        完整下载地址
     * @param manifest   CI manifest(提供 file 名/sha256/size)
     * @param destDir    下载目录(通常 cacheDir)
     * @param onProgress (readBytes, totalBytes); totalBytes 未知为 -1
     * @return 已通过 SHA-256 校验的本地文件
     */
    suspend fun download(
        url: String,
        manifest: SnapshotManifest,
        destDir: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        destDir.mkdirs()
        val target = File(destDir, manifest.file)
        val part = File(destDir, "${manifest.file}.part")

        // 已完整下载但上轮未校验/改名成功 → 直接校验(避免 Range 越界 416)
        if (part.exists() && manifest.size > 0 && part.length() >= manifest.size) {
            return@withContext verifyAndFinalize(part, target, manifest)
        }

        val existing = if (part.exists()) part.length() else 0L
        val req = Request.Builder().url(url).apply {
            if (existing > 0) header("Range", "bytes=$existing-")
        }.build()

        val response = http.newCall(req).execute()
        response.use { r ->
            if (!r.isSuccessful) throw java.io.IOException("快照下载失败: HTTP ${r.code} (url=$url)")
            val body = r.body ?: throw java.io.IOException("快照下载失败: 空响应体")
            // Only trust a 206 whose Content-Range starts exactly at our existing offset;
            // anything else (transparent full response or mismatched range) restarts at zero.
            val contentRange = r.header("Content-Range")
            val rangeStart = contentRange?.let { parseContentRangeStart(it) }
            val append = existing > 0 && r.code == 206 && rangeStart == existing
            if (existing > 0 && r.code == 206 && rangeStart != existing) {
                part.delete()
            } else if (existing > 0 && r.code == 200) {
                // Server ignored Range: overwrite the partial file from byte 0.
                part.delete()
            }
            val total = if (manifest.size > 0) manifest.size
                        else (if (append) existing else 0L) + body.contentLength()
            var read = if (append) existing else 0L
            FileOutputStream(part, append).use { out ->
                body.byteStream().use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf); if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (manifest.size > 0 && read > manifest.size) {
                            part.delete()
                            throw java.io.IOException("快照下载超出预期大小: $read > ${manifest.size}")
                        }
                        onProgress(read, total)
                    }
                }
            }
        }
        verifyAndFinalize(part, target, manifest)
    }

    /** 校验 .part 的 SHA-256(压缩包全文), 通过则改名为最终文件; 失败删除并抛异常 */
    private fun verifyAndFinalize(part: File, target: File, manifest: SnapshotManifest): File {
        val actual = sha256OfFile(part)
        if (!actual.equals(manifest.sha256, ignoreCase = true)) {
            part.delete()
            throw IllegalStateException("下载快照 SHA-256 不匹配: 期望 ${manifest.sha256}, 实际 $actual")
        }
        if (manifest.size > 0 && part.length() != manifest.size) {
            part.delete()
            throw IllegalStateException(
                "下载快照大小不匹配: 期望 ${manifest.size}, 实际 ${part.length()}"
            )
        }
        if (target.exists() && !target.delete()) {
            throw IllegalStateException("无法覆盖已有快照文件: ${target.absolutePath}")
        }
        if (!part.renameTo(target)) {
            // rename 失败: 退化为复制; 任一步失败都必须让调用方知道, 不能留下旧文件却返回成功。
            runCatching { part.copyTo(target, overwrite = true) }
                .getOrElse { error ->
                    target.delete()
                    part.delete()
                    throw IllegalStateException("无法完成快照文件落盘: ${error.message}", error)
                }
            if (!part.delete()) {
                throw IllegalStateException("无法清理快照临时文件: ${part.absolutePath}")
            }
        }
        if (manifest.size > 0 && target.length() != manifest.size) {
            target.delete()
            throw IllegalStateException(
                "快照文件落盘后大小异常: 期望 ${manifest.size}, 实际 ${target.length()}"
            )
        }
        return target
    }

    private fun parseContentRangeStart(value: String): Long? =
        Regex("""bytes\s+(\d+)-\d+/\d+""", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.get(1)?.toLongOrNull()

    private fun sha256OfFile(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
