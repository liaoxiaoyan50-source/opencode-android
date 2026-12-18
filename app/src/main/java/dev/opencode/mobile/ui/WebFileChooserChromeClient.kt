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

        // Use the intent the page asked for (accept types, multiple, capture). If the page
        // provides no params, fall back to a *narrowed* media/document picker instead of the
        // previous unrestricted "*/*" grant: the WebView may host a remote origin, so page
        // JavaScript must not be able to enumerate arbitrary documents.
        val pickerIntent = runCatching { fileChooserParams?.createIntent() }.getOrNull()
            ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                // ACTION_GET_CONTENT needs a concrete type; */* plus EXTRA_MIME_TYPES keeps
                // the picker usable while restricting it to expected OpenCode attachments.
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, FALLBACK_MIME_TYPES)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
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

    private companion object {
        /**
         * Narrow fallback when the page supplies no FileChooserParams. ACTION_GET_CONTENT
         * still advertises a wildcard type (required), but the picker filters to these types.
         */
        val FALLBACK_MIME_TYPES = arrayOf(
            "image/*", "text/*", "application/pdf", "application/json", "application/zip",
        )
    }

}
