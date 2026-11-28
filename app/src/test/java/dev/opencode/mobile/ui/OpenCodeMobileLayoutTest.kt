package dev.opencode.mobile.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenCodeMobileLayoutTest {
    @Test
    fun mainOfficialWebScreenDoesNotRenderNativeHeaderOrToolbar() {
        val source = File("src/main/java/dev/opencode/mobile/ui/OfficialWebScreen.kt").readText()
        assertFalse(source.contains("SimpleTopBar("), "Main screen should not add a native top bar above official Web UI")
        assertFalse(source.contains("TextButton(onClick = onOpenSettings)"), "Native toolbar settings button should not be part of main screen")
    }

    @Test
    fun officialWebViewUsesFullAvailableScreen() {
        val source = File("src/main/java/dev/opencode/mobile/ui/OfficialWebScreen.kt").readText()
        assertTrue(source.contains("AndroidView("))
        assertTrue(source.contains("modifier = Modifier.fillMaxSize()"))
    }
}
