package dev.opencode.mobile.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

class OpenCodeV2Test {
    @Test
    fun infoUrlTargetsV2ApiAndNormalizesBaseUrl() {
        assertEquals("http://127.0.0.1:49375/api/info", OpenCodeV2.infoUrl("http://127.0.0.1:49375/"))
        assertEquals("https://example.test/opencode/api/info", OpenCodeV2.infoUrl("https://example.test/opencode"))
    }

    @Test
    fun webUrlOpensServerHostedOfficialFrontend() {
        assertEquals("http://127.0.0.1:49375/", OpenCodeV2.webUrl("http://127.0.0.1:49375"))
    }

    @Test
    fun pairingUrlUsesTheOfficialCookieExchangeRoute() {
        assertEquals("http://127.0.0.1:49375/auth/connect/abc123", OpenCodeV2.pairUrl("http://127.0.0.1:49375/", "abc123"))
    }

    @Test
    fun pairingUrlRejectsPathInjection() {
        assertFailsWith<IllegalArgumentException> {
            OpenCodeV2.pairUrl("http://127.0.0.1:49375", "../admin")
        }
    }

    @Test
    fun localServerPortAvoidsExistingOpenCodeDefault() {
        assertEquals(49375, OpenCodeV2.PORT_RANGE_START)
        assertEquals(49435, OpenCodeV2.PORT_RANGE_END)
    }

    @Test
    fun readsVersionFromV2InfoResponse() {
        assertEquals("2.4.2", OpenCodeV2.parseVersion("""{"version":"2.4.2","latest":"2.4.2"}"""))
    }

    @Test
    fun rejectsLegacyHealthPayloadAndHtmlFallback() {
        assertNull(OpenCodeV2.parseVersion("""{"healthy":true,"version":""}"""))
        assertNull(OpenCodeV2.parseVersion("<!doctype html><html></html>"))
    }
}
