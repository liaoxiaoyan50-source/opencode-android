package dev.opencode.mobile.ui

import android.app.Activity
import android.view.WindowInsetsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImmersiveStatusBarTest {
    @Test
    fun `configures transient system bar reveal for immersive status bar mode`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        configureImmersiveStatusBar(activity.window)

        val layoutFlags = activity.window.decorView.systemUiVisibility
        assertTrue(layoutFlags and android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN != 0)
        assertFalse(layoutFlags and android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION != 0)

        val controller = activity.window.insetsController
        assertNotNull("API 30+ should expose a WindowInsetsController", controller)
        assertEquals(
            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE,
            controller!!.systemBarsBehavior,
        )
        activity.finish()
    }
}
