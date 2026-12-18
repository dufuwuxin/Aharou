package com.aharou.feature.browser

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.webkit.WebView
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkStatic
import io.mockk.verifySequence
import java.io.ByteArrayInputStream
import org.junit.After
import org.junit.Before
import org.junit.Test

class BrowserErudaTest {
    private val context = mockk<Context>(relaxed = true)
    private val preferences = mockk<SharedPreferences>(relaxed = true)
    private val editor = mockk<SharedPreferences.Editor>(relaxed = true)

    @Before
    fun mockWebViewDebugging() {
        every { context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE) } returns preferences
        every { preferences.edit() } returns editor
        every { editor.putBoolean("browser_devtools_enabled", any()) } returns editor
        mockkStatic(WebView::class)
        every { WebView.setWebContentsDebuggingEnabled(any()) } just runs
    }

    @After
    fun restoreWebViewDebugging() {
        unmockkStatic(WebView::class)
    }

    @Test
    fun setEnabledAppliesBothDebuggingStates() {
        BrowserEruda.setEnabled(context, true, emptyList())
        BrowserEruda.setEnabled(context, false, emptyList())

        verifySequence {
            WebView.setWebContentsDebuggingEnabled(true)
            WebView.setWebContentsDebuggingEnabled(false)
        }
    }

    @Test
    fun pageFinishRestoresDebuggingStateFromPreferences() {
        every { preferences.getBoolean("browser_devtools_enabled", false) } returnsMany listOf(true, false)
        val assets = mockk<AssetManager>()
        every { context.assets } returns assets
        every { assets.open("scripts/eruda.min.js") } returns ByteArrayInputStream(byteArrayOf())
        val webView = mockk<WebView>()
        every { webView.context } returns context

        BrowserEruda.onPageFinished(webView)
        BrowserEruda.onPageFinished(webView)

        verifySequence {
            WebView.setWebContentsDebuggingEnabled(true)
            WebView.setWebContentsDebuggingEnabled(false)
        }
    }
}
