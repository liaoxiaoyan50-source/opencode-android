package dev.opencode.mobile.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.webkit.ValueCallback
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WebFileChooserChromeClientTest {
    private class RecordingCallback : ValueCallback<Array<Uri>> {
        var calls = 0
        var value: Array<Uri>? = null

        override fun onReceiveValue(value: Array<Uri>?) {
            calls++
            this.value = value
        }
    }

    @Test
    fun fileInputLaunchesAnOpenablePickerAndCancellationCompletesTheWebCallback() {
        val launched = mutableListOf<Intent>()
        val client = WebFileChooserChromeClient(launched::add)
        val callback = RecordingCallback()

        assertTrue(client.onShowFileChooser(null, callback, null))
        assertEquals(1, launched.size)
        assertEquals(Intent.ACTION_GET_CONTENT, launched.single().action)
        assertTrue(launched.single().categories?.contains(Intent.CATEGORY_OPENABLE) == true)
        assertEquals("*/*", launched.single().type)

        client.onActivityResult(Activity.RESULT_CANCELED, null)

        assertEquals(1, callback.calls)
        assertNull(callback.value)
    }

    @Test
    fun selectedContentUriIsReturnedToTheWebView() {
        val client = WebFileChooserChromeClient { }
        val callback = RecordingCallback()
        val selected = Uri.parse("content://com.example.documents/document/one")

        assertTrue(client.onShowFileChooser(null, callback, null))
        client.onActivityResult(Activity.RESULT_OK, Intent().setData(selected))

        assertEquals(1, callback.calls)
        assertEquals(selected, callback.value?.singleOrNull())
    }

    @Test
    fun multipleSelectedContentUrisAreReturnedInPickerOrder() {
        val client = WebFileChooserChromeClient { }
        val callback = RecordingCallback()
        val first = Uri.parse("content://com.example.documents/document/first")
        val second = Uri.parse("content://com.example.documents/document/second")
        val clip = android.content.ClipData.newUri(
            RuntimeEnvironment.getApplication().contentResolver,
            "selected",
            first,
        ).apply {
            addItem(android.content.ClipData.Item(second))
        }

        assertTrue(client.onShowFileChooser(null, callback, null))
        client.onActivityResult(Activity.RESULT_OK, Intent().apply { clipData = clip })

        assertEquals(1, callback.calls)
        assertEquals(listOf(first, second), callback.value?.toList())
    }

    @Test
    fun aNewPickerRequestCancelsThePreviousPendingWebCallback() {
        val client = WebFileChooserChromeClient { }
        val previous = RecordingCallback()
        val current = RecordingCallback()

        assertTrue(client.onShowFileChooser(null, previous, null))
        assertTrue(client.onShowFileChooser(null, current, null))

        assertEquals(1, previous.calls)
        assertNull(previous.value)

        val selected = Uri.parse("content://com.example.documents/document/two")
        client.onActivityResult(Activity.RESULT_OK, Intent().setData(selected))

        assertEquals(1, previous.calls) // The previous callback must not be delivered twice.
        assertEquals(1, current.calls)
        assertEquals(selected, current.value?.singleOrNull())
    }

    @Test
    fun missingWebCallbackDoesNotConsumeTheRequest() {
        val client = WebFileChooserChromeClient { }
        assertFalse(client.onShowFileChooser(null, null, null))
    }

    @Test
    fun disposingTheWebViewCancelsAnyPendingPickerCallback() {
        val client = WebFileChooserChromeClient { }
        val callback = RecordingCallback()

        assertTrue(client.onShowFileChooser(null, callback, null))
        client.cancelPending()

        assertEquals(1, callback.calls)
        assertNull(callback.value)
    }
}
