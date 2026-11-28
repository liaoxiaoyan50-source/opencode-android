package dev.opencode.mobile.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenCodeMobileLayoutTest {
    @Test
    fun compactLayoutIsLimitedToPortraitPhones() {
        assertTrue(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("@media (max-width: 767px) and (orientation: portrait)"))
        assertFalse(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("@media (max-width: 767px) {"))
    }

    @Test
    fun compactTitlebarKeepsTheAndroidStatusBarSafeArea() {
        assertTrue(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("[data-slot=\"titlebar-v2\"]"))
        assertTrue(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("env(safe-area-inset-top, 0px)"))
        assertFalse(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("display: none"))
    }

    @Test
    fun homeProjectAndSessionHeadersUseReducedTopSpacing() {
        assertTrue(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("[data-slot=\"home-panel\"]"))
        assertTrue(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("[data-slot=\"home-panel\"] > div.relative.z-40"))
        assertTrue(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("[data-slot=\"home-panel\"] section[aria-label] > div.sticky"))
        assertTrue(OPEN_CODE_MOBILE_LAYOUT_CSS.contains("padding-top: 8px !important"))
    }
}
