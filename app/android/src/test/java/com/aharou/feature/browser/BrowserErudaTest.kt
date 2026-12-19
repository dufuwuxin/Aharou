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
import java.io.ByteArrayInputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class BrowserErudaTest {
    private val context = mockk<Context>(relaxed = true)
    private val preferences = mockk<SharedPreferences>(relaxed = true)
    private val editor = mockk<SharedPreferences.Editor>(relaxed = true)
    private val debuggingStates = mutableListOf<Boolean>()

    @Before
    @After
    fun clearScriptCache() {
        BrowserEruda::class.java.getDeclaredField("scriptCache").apply {
            isAccessible = true
            set(null, null)
        }
    }

    @Before
    fun mockWebViewDebugging() {
        every { context.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE) } returns preferences
        every { preferences.edit() } returns editor
        every { editor.putBoolean("browser_devtools_enabled", any()) } returns editor
        mockkStatic(WebView::class)
        every { WebView.setWebContentsDebuggingEnabled(capture(debuggingStates)) } just runs
    }

    @After
    fun restoreWebViewDebugging() {
        unmockkStatic(WebView::class)
    }

    @Test
    fun setEnabledAppliesBothDebuggingStates() {
        BrowserEruda.setEnabled(context, true, emptyList())
        BrowserEruda.setEnabled(context, false, emptyList())

        assertEquals(listOf(true, false), debuggingStates)
    }

    @Test
    fun bothEntryPointsKeepTheLineBreakAfterTheAssetComment() {
        val assets = mockk<AssetManager>()
        val asset = "window.eruda={init:function(){}};\n//# sourceMappingURL=eruda.js.map"
        every { context.assets } returns assets
        every { assets.open("scripts/eruda.min.js") } answers {
            ByteArrayInputStream(asset.toByteArray())
        }
        every { preferences.getBoolean("browser_devtools_enabled", false) } returns true
        val scripts = mutableListOf<String>()
        val webView = mockk<WebView>(relaxed = true)
        every { webView.context } returns context
        every { webView.post(any()) } answers {
            firstArg<Runnable>().run()
            true
        }
        every { webView.evaluateJavascript(capture(scripts), any()) } just runs

        BrowserEruda.setEnabled(context, true, listOf(webView))
        BrowserEruda.onPageFinished(webView)

        assertEquals(2, scripts.size)
        val initFollowsCommentOnNewLine = scripts.map { script ->
            val comment = script.indexOf("//# sourceMappingURL=")
            val newline = script.indexOf('\n', comment)
            val init = script.indexOf("window.eruda.init()", comment)
            comment >= 0 && newline > comment && init > newline
        }
        assertEquals(listOf(true, true), initFollowsCommentOnNewLine)
        assertTrue(scripts[0].contains("window.eruda.show()"))
        assertTrue(!scripts[1].contains("window.eruda.show()"))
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

        assertEquals(listOf(true, false), debuggingStates)
    }
}
