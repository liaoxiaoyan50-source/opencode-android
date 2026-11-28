package dev.opencode.mobile.ui

import android.webkit.WebView
import org.json.JSONObject

/**
 * A small portrait-phone spacing override for the upstream OpenCode V2 web client.
 *
 * OpenCode's own mobile Home page stacks titlebar safe-area clearance, the project
 * picker inset, and the Home sessions heading padding. On a phone this pushes the
 * actual session content too far down. Keep the status-bar safe area intact while
 * reducing only those three content gaps. Desktop, tablet, and landscape layouts
 * are left to the upstream web client unchanged.
 */
internal const val OPEN_CODE_MOBILE_LAYOUT_CSS = """
@media (max-width: 767px) and (orientation: portrait) {
  [data-slot="titlebar-v2"] {
    height: calc(28px + 4px + env(safe-area-inset-top, 0px)) !important;
    padding-top: calc(4px + env(safe-area-inset-top, 0px)) !important;
  }

  [data-slot="home-panel"] {
    margin-top: 4px !important;
  }

  [data-slot="home-panel"] > div.relative.z-40 {
    padding-top: 4px !important;
  }

  [data-slot="home-panel"] section[aria-label] > div.sticky {
    padding-top: 8px !important;
    padding-bottom: 4px !important;
  }
}
"""

private const val MOBILE_LAYOUT_STYLE_ID = "opencode-android-compact-home"

internal fun WebView.applyOpenCodeMobileLayout() {
    val cssLiteral = JSONObject.quote(OPEN_CODE_MOBILE_LAYOUT_CSS)
    val script = """
        (function() {
          var styleId = "$MOBILE_LAYOUT_STYLE_ID";
          var style = document.getElementById(styleId);
          if (!style) {
            style = document.createElement("style");
            style.id = styleId;
            (document.head || document.documentElement).appendChild(style);
          }
          style.textContent = $cssLiteral;
        })();
    """.trimIndent()
    evaluateJavascript(script, null)
}
