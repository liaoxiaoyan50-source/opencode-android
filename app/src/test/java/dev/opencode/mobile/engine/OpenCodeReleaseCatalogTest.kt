package dev.opencode.mobile.engine

import org.json.JSONArray
import org.json.JSONObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OpenCodeReleaseCatalogTest {
    private fun release(
        tag: String,
        prerelease: Boolean = false,
        draft: Boolean = false,
        digest: String = "sha256:" + "a".repeat(64),
        url: String = "https://github.com/anomalyco/opencode/releases/download/$tag/opencode-linux-arm64.tar.gz",
    ): JSONObject {
        val assets = JSONArray().put(
            JSONObject()
                .put("name", "opencode-linux-arm64.tar.gz")
                .put("size", 1234)
                .put("digest", digest)
                .put("browser_download_url", url)
        )
        return JSONObject()
            .put("tag_name", tag)
            .put("draft", draft)
            .put("prerelease", prerelease)
            .put("assets", assets)
    }

    @Test
    fun selectsHighestSemanticStableVersionRatherThanGitHubLatestFlagOrArrayOrder() {
        // GitHub's /releases/latest endpoint may still point at v1.19.6 even though
        // the newer stable major-version series has reached v2.4.2.
        val releases = JSONArray()
            .put(release("v1.19.6"))
            .put(release("process-daemon-v0.6.0"))
            .put(release("v2.5.0", prerelease = true))
            .put(release("v2.4.2"))
            .put(release("v2.3.2"))

        val latest = OpenCodeReleaseCatalog.latestStable(releases.toString())

        assertEquals("2.4.2", latest.version)
        assertEquals(1234L, latest.size)
        assertEquals("a".repeat(64), latest.sha256)
    }

    @Test
    fun ignoresDraftPreReleaseAndNonArm64Assets() {
        val noArm = release("v2.4.1")
        noArm.put("assets", JSONArray().put(
            JSONObject()
                .put("name", "opencode-linux-x64.tar.gz")
                .put("size", 1234)
                .put("digest", "sha256:" + "b".repeat(64))
                .put("browser_download_url", "https://github.com/anomalyco/opencode/releases/download/v2.4.1/opencode-linux-x64.tar.gz")
        ))
        val releases = JSONArray()
            .put(release("v2.8.0", draft = true))
            .put(release("v2.7.0", prerelease = true))
            .put(noArm)
            .put(release("v2.4.0"))

        assertEquals("2.4.0", OpenCodeReleaseCatalog.latestStable(releases.toString()).version)
    }

    @Test
    fun rejectsReleaseMetadataWithoutVerifiedSha256OrOfficialAssetUrl() {
        val invalidDigest = release("v2.4.2", digest = "sha512:" + "c".repeat(128))
        assertFailsWith<IllegalStateException> {
            OpenCodeReleaseCatalog.latestStable(JSONArray().put(invalidDigest).toString())
        }

        val maliciousUrl = release(
            "v2.4.2",
            url = "https://evil.example/opencode-linux-arm64.tar.gz",
        )
        assertFailsWith<IllegalStateException> {
            OpenCodeReleaseCatalog.latestStable(JSONArray().put(maliciousUrl).toString())
        }
    }
}
