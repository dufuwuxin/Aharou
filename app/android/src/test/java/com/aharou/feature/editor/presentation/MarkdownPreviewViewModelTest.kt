package com.aharou.feature.editor.presentation

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.aharou.feature.workspace.domain.FileAccessProvider
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class MarkdownPreviewViewModelTest {
    @Test fun onlyThePreviewOriginMapsToWorkspaceFiles() {
        val viewModel = MarkdownPreviewViewModel(
            ApplicationProvider.getApplicationContext<Context>(),
            mockk<FileAccessProvider>()
        )
        val authorities = listOf(
            MarkdownPreviewViewModel.ASSET_HOST,
            "${MarkdownPreviewViewModel.ASSET_HOST}:443"
        )
        for (authority in authorities) {
            assertEquals(
                "~/workspace/docs/notes.md",
                viewModel.containerPathForUrl(Uri.parse("https://$authority/local/docs/notes.md"))
            )
        }
        val targets = listOf(
            "http://${MarkdownPreviewViewModel.ASSET_HOST}/local/docs/notes.md",
            "https://${MarkdownPreviewViewModel.ASSET_HOST}:8443/local/docs/notes.md",
            "https://audit@${MarkdownPreviewViewModel.ASSET_HOST}/local/docs/notes.md",
            "https://audit.example/local/docs/notes.md",
            "https://${MarkdownPreviewViewModel.ASSET_HOST}/assets/notes.md"
        )
        for (target in targets) {
            assertNull(target, viewModel.containerPathForUrl(Uri.parse(target)))
        }
    }
}
