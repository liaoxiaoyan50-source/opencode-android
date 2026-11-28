package dev.opencode.mobile.engine

import org.json.JSONObject

/**
 * Stable integration points for the official OpenCode V2 server.
 *
 * V2 serves its official browser UI from the server root and exposes server
 * readiness/version information through GET /api/info. The V1 /global/health
 * endpoint and V1 session API must not be used by the V2 bootstrap path.
 */
internal object OpenCodeV2 {
    const val VERSION = "2.4.2"
    const val INFO_PATH = "/api/info"
    const val PORT_RANGE_START = 49375
    const val PORT_RANGE_END = 49435

    fun infoUrl(baseUrl: String): String = baseUrl.trimEnd('/') + INFO_PATH

    fun webUrl(baseUrl: String): String = baseUrl.trimEnd('/') + "/"

    /** One-time pairing code is exchanged by the server for its browser session cookie. */
    fun pairUrl(baseUrl: String, code: String): String {
        require(code.matches(Regex("""[A-Za-z0-9_-]+"""))) { "Invalid OpenCode pairing code" }
        return baseUrl.trimEnd('/') + "/auth/connect/" + code
    }

    /** Returns null for HTML fallback pages, malformed JSON, or a missing version. */
    fun parseVersion(body: String): String? = runCatching {
        JSONObject(body).optString("version").takeIf { it.matches(Regex("""\d+\.\d+\.\d+(?:[-+][A-Za-z0-9.-]+)?""")) }
    }.getOrNull()
}
