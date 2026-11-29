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

    @Test
    fun androidHostThemeExposesSystemLightAndDarkModeToWebViewWithoutBreakingMinSdk26() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val dayTheme = File("src/main/res/values/themes.xml").readText()
        val nightTheme = File("src/main/res/values-night/themes.xml").readText()
        val dayV29Theme = File("src/main/res/values-v29/themes.xml").readText()
        val nightV29Theme = File("src/main/res/values-night-v29/themes.xml").readText()

        assertTrue(manifest.contains("android:theme=\"@style/Theme.OpenCode\""))
        assertFalse(Regex("android:configChanges=\"[^\"]*uiMode").containsMatchIn(manifest))
        assertFalse(dayTheme.contains("android:isLightTheme"), "API 29 attribute must not be referenced in base resources")
        assertFalse(nightTheme.contains("android:isLightTheme"), "API 29 attribute must not be referenced in base resources")
        assertTrue(dayV29Theme.contains("<item name=\"android:isLightTheme\">true</item>"))
        assertTrue(nightV29Theme.contains("<item name=\"android:isLightTheme\">false</item>"))
    }
}
