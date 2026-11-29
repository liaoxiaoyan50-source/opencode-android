package dev.opencode.mobile.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialWebViewportTest {
    @Test
    fun defaultScaleMatchesAcodePlugin() {
        assertEquals(0.75f, OfficialWebViewport.DEFAULT_SCALE)
    }

    @Test
    fun scaleIsClampedToTheAcodeRangeAndInvalidValuesResetToDefault() {
        assertEquals(0.70f, OfficialWebViewport.clamp(0f))
        assertEquals(1.50f, OfficialWebViewport.clamp(2f))
        assertEquals(0.75f, OfficialWebViewport.clamp(Float.NaN))
        assertEquals(0.75f, OfficialWebViewport.clamp(Float.POSITIVE_INFINITY))
    }

    @Test
    fun viewportRequestsLayoutResizeWhenTheSoftKeyboardOpens() {
        val html = OfficialWebViewport.html(
            "http://127.0.0.1:49375/auth/connect/one-time-code",
            0.75f,
        )

        assertTrue(
            html.contains("interactive-widget=resizes-content"),
            "The outer WebView viewport must resize its layout when the IME opens",
        )
    }

    @Test
    fun iframeUsesCssTransformAndCompensatesItsViewport() {
        val html = OfficialWebViewport.html(
            "http://127.0.0.1:49375/auth/connect/one-time-code",
            0.75f,
        )

        assertTrue(html.contains("transform: scale(0.75);"))
        assertTrue(html.contains("transform-origin: 0 0;"))
        assertTrue(html.contains("width: 133.3333%;"))
        assertTrue(html.contains("height: 133.3333%;"))
        assertTrue(html.contains("id=\"opencode-frame\""))
    }

    @Test
    fun generatedViewportEscapesUntrustedFrameUrlAndClampsScale() {
        val html = OfficialWebViewport.html(
            "http://127.0.0.1:49375/\" onload=\"alert(1)",
            9f,
        )

        assertTrue(html.contains("transform: scale(1.5);"))
        assertTrue(html.contains("&quot; onload=&quot;alert(1)"))
        assertFalse(html.contains("src=\"http://127.0.0.1:49375/\" onload="))
    }

    @Test
    fun scaleUpdateScriptChangesIframeWithoutReloadingOneTimePairingUrl() {
        val script = OfficialWebViewport.scaleScript(0.8f)

        assertTrue(script.contains("document.getElementById('opencode-frame')"))
        assertTrue(script.contains("transform='scale(0.8)'"))
        assertTrue(script.contains("width='125%'"))
        assertTrue(script.contains("height='125%'"))
        assertFalse(script.contains("location.reload"))
    }
}
