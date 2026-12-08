package com.aharou.feature.browser

import android.webkit.WebSettings

/** Load local HTML and passive resources without granting cross-file script access. */
@Suppress("DEPRECATION")
internal fun WebSettings.enableLocalHtmlPreview() {
    allowFileAccess = true
    allowFileAccessFromFileURLs = false
    allowUniversalAccessFromFileURLs = false
}
