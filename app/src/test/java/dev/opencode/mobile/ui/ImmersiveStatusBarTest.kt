package dev.opencode.mobile.ui

import android.app.Activity
import android.view.WindowInsets
import android.view.WindowInsetsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImmersiveStatusBarTest {
    @Test
    fun `hides status bar but keeps navigation bar visible with swipe reveal`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        configureImmersiveStatusBar(activity.window)
        val controller = activity.window.insetsController
        assertFalse(controller.isVisible(WindowInsets.Type.statusBars()))
        assertEquals(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE, controller.systemBarsBehavior)
        assertEquals(true, controller.isVisible(WindowInsets.Type.navigationBars()))
        activity.finish()
    }
}
