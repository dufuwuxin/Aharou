package com.aharou.feature.editor.presentation.component

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.editor.presentation.MarkdownPreviewViewModel
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class MarkdownPreviewWebViewTest {
    private val viewModel = MarkdownPreviewViewModel(
        ApplicationProvider.getApplicationContext<Context>(),
        mockk<FileAccessProvider>()
    )
    private val current = "https://appassets.androidplatform.net/local/notes.md"

    @Test fun blocksWorkspaceSvgDocumentNavigation() {
        val targets = listOf(
            "https://appassets.androidplatform.net/local/icons/diagram.svg",
            "https://appassets.androidplatform.net/local/icons/diagram.SVG#section"
        )
        for (target in targets) {
            assertTrue(target, viewModel.shouldOverrideUrlLoading(Uri.parse(target), current))
        }
    }

    @Test fun keepsSvgAvailableAsAnImageResource() {
        val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><circle r=\"2\"/></svg>".toByteArray()
        val files = mockk<FileAccessProvider>()
        every { files.readBytes("~/workspace/diagram.svg") } returns svg
        val localViewModel = MarkdownPreviewViewModel(
            ApplicationProvider.getApplicationContext<Context>(), files
        )

        val response = localViewModel.assetLoader.shouldInterceptRequest(
            Uri.parse("https://appassets.androidplatform.net/local/diagram.svg")
        )

        assertEquals("image/svg+xml", response?.mimeType)
    }

    @Test fun allowsFragmentChangesForTheSameDocument() {
        assertFalse(viewModel.shouldOverrideUrlLoading(Uri.parse("$current#section"), current))
        val root = "https://appassets.androidplatform.net/local/"
        assertFalse(viewModel.shouldOverrideUrlLoading(Uri.parse("$root#section"), root))
    }

    @Test fun blocksSamePathDifferentQueryAsNavigation() {
        val currentRoot = "https://appassets.androidplatform.net/local/?revision=1"
        val target = Uri.parse("https://appassets.androidplatform.net/local/?revision=2#section")
        assertTrue(viewModel.shouldOverrideUrlLoading(target, currentRoot))
    }

    @Test fun blocksCrossOriginUrlsWithTheSamePath() {
        val targets = listOf(
            "https://audit.example/local/notes.md#section",
            "http://appassets.androidplatform.net/local/notes.md#section",
            "https://appassets.androidplatform.net:8443/local/notes.md#section",
            "https://audit@appassets.androidplatform.net/local/notes.md#section",
            "content://appassets.androidplatform.net/local/notes.md#section"
        )
        for (target in targets) {
            val url = Uri.parse(target)
            assertTrue(target, viewModel.shouldOverrideUrlLoading(url, current))
            assertNull(target, viewModel.containerPathForUrl(url))
        }
    }

    @Test fun allowsWorkspaceNavigationWithoutRelyingOnAnAnchorMatch() {
        val targets = listOf(
            current,
            "$current?revision=2#section",
            "https://appassets.androidplatform.net/local/other.md#section",
            "https://appassets.androidplatform.net:443/local/notes.md"
        )
        for (target in targets) {
            assertFalse(target, viewModel.shouldOverrideUrlLoading(Uri.parse(target), current))
            assertFalse(target, viewModel.shouldOverrideUrlLoading(Uri.parse(target), null))
        }
    }

    @Test fun blocksExternalNavigationWithoutAFragmentOrCurrentDocument() {
        val url = Uri.parse("https://audit.example/local/notes.md")
        assertTrue(viewModel.shouldOverrideUrlLoading(url, current))
        assertTrue(viewModel.shouldOverrideUrlLoading(url, null))
    }
}
