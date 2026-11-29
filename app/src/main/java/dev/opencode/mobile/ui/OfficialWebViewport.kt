package dev.opencode.mobile.ui

import java.util.Locale

/**
 * Acode-compatible iframe viewport scaling for the upstream OpenCode Web UI.
 * The iframe viewport is enlarged by 1/scale, then the iframe element is transformed
 * back to the device viewport. Live updates do not replay the one-time V2 pairing URL.
 */
internal object OfficialWebViewport {
    const val DEFAULT_SCALE = 0.75f
    const val MIN_SCALE = 0.70f
    const val MAX_SCALE = 1.50f

    fun clamp(scale: Float): Float =
        if (scale.isFinite()) scale.coerceIn(MIN_SCALE, MAX_SCALE) else DEFAULT_SCALE

    fun html(frameUrl: String, scale: Float): String {
        val safeScale = clamp(scale)
        val scaleText = number(safeScale)
        val inversePercent = number(100f / safeScale)
        val escapedUrl = escapeHtmlAttribute(frameUrl)
        return """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no, interactive-widget=resizes-content">
              <style>
                html, body, #viewport {
                  width: 100%; height: 100%; margin: 0; padding: 0; overflow: hidden;
                }
                body { background: #09090b; }
                #viewport { position: fixed; inset: 0; }
                #opencode-frame {
                  position: absolute; left: 0; top: 0; display: block;
                  width: ${inversePercent}%; height: ${inversePercent}%;
                  border: 0; margin: 0; padding: 0;
                  transform: scale(${scaleText});
                  transform-origin: 0 0;
                }
              </style>
            </head>
            <body>
              <main id="viewport">
                <iframe id="opencode-frame" title="OpenCode" src="${escapedUrl}"
                  allow="clipboard-read; clipboard-write"></iframe>
              </main>
            </body>
            </html>
        """.trimIndent()
    }

    /** Adjust the iframe in place; never re-request the one-time pairing code. */
    fun scaleScript(scale: Float): String {
        val safeScale = clamp(scale)
        val scaleText = number(safeScale)
        val inversePercent = number(100f / safeScale)
        return "(()=>{const f=document.getElementById('opencode-frame');if(f){" +
            "f.style.width='${inversePercent}%';" +
            "f.style.height='${inversePercent}%';" +
            "f.style.transform='scale(${scaleText})';" +
            "f.style.transformOrigin='0 0';}})();"
    }

    private fun number(value: Float): String =
        String.format(Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')

    private fun escapeHtmlAttribute(value: String): String =
        value.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
}
