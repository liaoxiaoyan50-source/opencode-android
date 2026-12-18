package dev.opencode.mobile.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Verified metadata for the official OpenCode Linux ARM64 glibc release asset. */
data class OpenCodeRelease(
    val version: String,
    val downloadUrl: String,
    val sha256: String,
    val size: Long,
)

/** Acode-inspired update progress surfaced to the Android settings screen. */
sealed class OpenCodeUpdateState {
    data object Idle : OpenCodeUpdateState()
    data object Checking : OpenCodeUpdateState()
    data class Available(val currentVersion: String, val latestVersion: String) : OpenCodeUpdateState()
    data class UpToDate(val currentVersion: String) : OpenCodeUpdateState()
    data class Downloading(val readBytes: Long, val totalBytes: Long) : OpenCodeUpdateState()
    data object Installing : OpenCodeUpdateState()
    data object Restarting : OpenCodeUpdateState()
    data class Completed(val version: String) : OpenCodeUpdateState()
    data class Failed(val message: String) : OpenCodeUpdateState()
}

/**
 * Resolves the highest stable semver release from GitHub's release list.
 *
 * Do not use /releases/latest: GitHub can point that endpoint at the older v1.x
 * line while newer stable v2.x releases exist. Only a digest-bearing official
 * opencode-linux-arm64.tar.gz asset is considered updateable.
 */
internal object OpenCodeReleaseCatalog {
    private val tagPattern = Regex("^v(\\d+)\\.(\\d+)\\.(\\d+)$")
    private val digestPattern = Regex("^sha256:([0-9a-fA-F]{64})$")
    private const val MAX_ARCHIVE_SIZE_BYTES = 512L * 1024L * 1024L

    fun latestStable(json: String): OpenCodeRelease {
        val releases = JSONArray(json)
        val candidates = mutableListOf<OpenCodeRelease>()
        for (index in 0 until releases.length()) {
            val release = releases.optJSONObject(index) ?: continue
            if (release.optBoolean("draft") || release.optBoolean("prerelease")) continue
            val match = tagPattern.matchEntire(release.optString("tag_name")) ?: continue
            val version = match.groupValues[1] + "." + match.groupValues[2] + "." + match.groupValues[3]
            val assets = release.optJSONArray("assets") ?: continue
            for (assetIndex in 0 until assets.length()) {
                val asset = assets.optJSONObject(assetIndex) ?: continue
                if (asset.optString("name") != "opencode-linux-arm64.tar.gz") continue
                val digest = digestPattern.matchEntire(asset.optString("digest"))?.groupValues?.get(1)
                    ?: continue
                val candidate = OpenCodeRelease(
                    version = version,
                    downloadUrl = asset.optString("browser_download_url"),
                    sha256 = digest.lowercase(),
                    size = asset.optLong("size", -1L),
                )
                if (runCatching { validate(candidate) }.isSuccess) candidates += candidate
            }
        }
        return candidates.maxWithOrNull(Comparator { left, right ->
            compareSemver(left.version, right.version)
        }) ?: throw IllegalStateException(
            "GitHub Release 列表中没有带有效 SHA-256 的官方 Linux ARM64 稳定版资产"
        )
    }

    fun validate(release: OpenCodeRelease) {
        require(release.version.matches(Regex("^\\d+\\.\\d+\\.\\d+$"))) {
            "OpenCode release version is invalid"
        }
        require(release.sha256.matches(Regex("^[0-9a-fA-F]{64}$"))) {
            "OpenCode release SHA-256 is invalid"
        }
        require(release.size in 1L..MAX_ARCHIVE_SIZE_BYTES) {
            "OpenCode release asset size is outside the accepted range"
        }
        val uri = runCatching { URI(release.downloadUrl) }
            .getOrElse { throw IllegalArgumentException("OpenCode release URL is invalid", it) }
        val expectedPath = "/anomalyco/opencode/releases/download/v${release.version}/opencode-linux-arm64.tar.gz"
        require(
            uri.scheme == "https" &&
                uri.host == "github.com" &&
                (uri.port == -1 || uri.port == 443) &&
                uri.rawUserInfo == null &&
                uri.rawQuery == null &&
                uri.rawFragment == null &&
                uri.path == expectedPath
        ) { "拒绝非官方 OpenCode Linux ARM64 Release 下载地址" }
    }
}

/** GitHub release discovery and SHA-256/size-verified ARM64 archive download. */
class OpenCodeReleaseUpdater(
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) {
    suspend fun fetchLatestStable(): OpenCodeRelease = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(RELEASES_API)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "OpenCode-Android")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw java.io.IOException("GitHub Release API HTTP ${response.code}")
            }
            val body = response.body?.string()
                ?: throw java.io.IOException("GitHub Release API returned an empty body")
            OpenCodeReleaseCatalog.latestStable(body)
        }
    }

    suspend fun download(
        release: OpenCodeRelease,
        destination: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File = withContext(Dispatchers.IO) {
        OpenCodeReleaseCatalog.validate(release)
        if (!destination.isDirectory && !destination.mkdirs()) {
            throw java.io.IOException("Cannot create OpenCode update directory: ${destination.absolutePath}")
        }
        // Reject early when the device cannot hold the download plus the existing binary.
        val free = destination.usableSpace
        if (free in 1 until release.size) {
            throw java.io.IOException(
                "Insufficient space for OpenCode update: need ${release.size} bytes, free ${free}"
            )
        }
        // Drop archives from earlier versions so repeated updates cannot accumulate.
        destination.listFiles { f -> f.name.endsWith(".tar.gz") && f.name != "opencode-${release.version}.tar.gz" }
            ?.forEach { runCatching { it.delete() } }
        val temporary = File(destination, "opencode-${release.version}.tar.gz.part")
        val target = File(destination, "opencode-${release.version}.tar.gz")
        if (temporary.exists() && !temporary.delete()) {
            throw java.io.IOException("Cannot remove incomplete OpenCode update download")
        }
        try {
            val request = Request.Builder()
                .url(release.downloadUrl)
                .header("Accept", "application/octet-stream")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw java.io.IOException("OpenCode binary download HTTP ${response.code}")
                }
                val body = response.body
                    ?: throw java.io.IOException("OpenCode binary download returned an empty body")
                var read = 0L
                var lastProgress = 0L
                FileOutputStream(temporary, false).use { output ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            read += count
                            if (read - lastProgress >= 1024L * 1024L || read == release.size) {
                                onProgress(read, release.size)
                                lastProgress = read
                            }
                        }
                    }
                }
                if (read != release.size) {
                    throw IllegalStateException(
                        "OpenCode asset size mismatch: expected ${release.size}, downloaded $read"
                    )
                }
            }
            val actual = sha256(temporary)
            if (!actual.equals(release.sha256, ignoreCase = true)) {
                throw IllegalStateException(
                    "OpenCode asset SHA-256 mismatch: expected ${release.sha256}, actual $actual"
                )
            }
            if (target.exists() && !target.delete()) {
                throw java.io.IOException("Cannot replace cached OpenCode update archive")
            }
            if (!temporary.renameTo(target)) {
                throw java.io.IOException("Cannot finalize verified OpenCode update archive")
            }
            target
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val MAX_ARCHIVE_SIZE_BYTES = 512L * 1024L * 1024L
        const val RELEASES_API =
            "https://api.github.com/repos/anomalyco/opencode/releases?per_page=100"
    }
}
