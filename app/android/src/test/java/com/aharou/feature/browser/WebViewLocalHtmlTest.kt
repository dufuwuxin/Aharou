package com.aharou.feature.browser

import android.webkit.WebSettings
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test

class WebViewLocalHtmlTest {
    @Suppress("DEPRECATION")
    @Test
    fun localHtmlPreviewCannotScriptReadOtherLocalFiles() {
        val settings = mockk<WebSettings>(relaxed = true)

        settings.enableLocalHtmlPreview()

        verify(exactly = 1) { settings.allowFileAccess = true }
        verify(exactly = 1) { settings.allowFileAccessFromFileURLs = false }
        verify(exactly = 0) { settings.allowFileAccessFromFileURLs = true }
        verify(exactly = 1) { settings.allowUniversalAccessFromFileURLs = false }
        verify(exactly = 0) { settings.allowUniversalAccessFromFileURLs = true }
    }
}
