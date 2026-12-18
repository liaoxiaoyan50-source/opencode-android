package dev.opencode.mobile.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView

/**
 * Bridges HTML file inputs in the official OpenCode Web UI to Android's document picker.
 *
 * WebView's default WebChromeClient does not implement onShowFileChooser, so attachment
 * inputs appear inert unless the host Activity launches a picker and returns the selected
 * content URIs through the ValueCallback.
 */
internal class WebFileChooserChromeClient(
    private val launchPicker: (Intent) -> Unit,
) : WebChromeClient() {
    private var pendingCallback: ValueCallback<Array<Uri>>? = null

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
    ): Boolean {
        val callback = filePathCallback ?: return false

        // WebView expects each request to complete exactly once. Cancel an older request
        // before replacing it (for example, when the page rapidly opens the picker twice).
        pendingCallback?.onReceiveValue(null)
        pendingCallback = callback

        // Use the intent the page asked for (accept types, multiple, capture) and never fall
        // back to an unrestricted "*/*" picker: the WebView may host a remote origin, and a
        // broad grant would let page JavaScript read arbitrary user documents.
        val pickerIntent = runCatching { fileChooserParams?.createIntent() }.getOrNull()
        if (pickerIntent == null) {
            complete(null)
            return false
        }

        return try {
            launchPicker(pickerIntent)
            true
        } catch (_: Exception) {
            complete(null)
            true
        }
    }

    /** Deliver the Android Activity Result back to the exact WebView request that opened it. */
    fun onActivityResult(resultCode: Int, data: Intent?) {
        complete(parsePickerResult(resultCode, data))
    }

    /**
     * Parse the standard ACTION_GET_CONTENT / FileChooserParams picker contract without
     * calling WebViewFactory. This also keeps the bridge testable on Robolectric, where
     * the system WebView provider is not installed.
     */
    private fun parsePickerResult(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != Activity.RESULT_OK || data == null) return null
        val clip = data.clipData
        if (clip != null) {
            return (0 until clip.itemCount)
                .mapNotNull { index -> clip.getItemAt(index).uri }
                .takeIf { it.isNotEmpty() }
                ?.toTypedArray()
        }
        return data.data?.let { arrayOf(it) }
    }

    /** Complete a pending request when the WebView leaves composition or the Activity closes. */
    fun cancelPending() {
        complete(null)
    }

    private fun complete(result: Array<Uri>?) {
        val callback = pendingCallback ?: return
        pendingCallback = null
        callback.onReceiveValue(result)
    }
}
