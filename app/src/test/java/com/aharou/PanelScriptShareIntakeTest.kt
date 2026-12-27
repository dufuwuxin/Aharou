package com.aharou

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.lifecycleScope
import com.aharou.core.util.PanelScriptImporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PanelScriptShareIntakeTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Before
    fun installMainDispatcher() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun rawScriptShareLeavesExistingScriptBytesUntouchedBeforeConfirmation() = withActivity { activity ->
        val original = "#!/bin/sh\necho existing\n".toByteArray()
        val target = existingScript(activity, "shared-before-confirm.sh", original)
        val incoming = temporaryFolder.newFile("shared-before-confirm.sh").apply {
            writeText("#!/bin/sh\necho incoming\n")
        }

        shareToActivity(activity, Uri.fromFile(incoming))

        assertArrayEquals("external share overwrote a script before user confirmation", original, target.readBytes())
        assertNotNull("external share did not request confirmation", ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
    }

    @Test
    fun validPanelPackageShareLeavesExistingScriptBytesUntouchedBeforeConfirmation() = withActivity { activity ->
        val original = "#!/bin/sh\necho existing package\n".toByteArray()
        val target = existingScript(activity, "package-before-confirm.sh", original)
        val incoming = temporaryFolder.newFile("shared.aharou-panel.json").apply {
            writeText(
                """{"type":"aharou.panel","version":1,"scriptName":"package-before-confirm.sh","script":"#!/bin/sh;echo incoming package","params":{"mode":"fast"}}"""
            )
        }

        shareToActivity(activity, Uri.fromFile(incoming))

        assertArrayEquals("external package share overwrote a script before user confirmation", original, target.readBytes())
        assertNotNull("external package did not request confirmation", ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
    }

    @Test
    fun explicitScriptImporterStillOverwritesSelectedExistingScript() = withActivity { activity ->
        val incomingBytes = "#!/bin/sh\necho selected by user\n".toByteArray()
        val target = existingScript(activity, "explicit-import.sh", "#!/bin/sh\necho existing\n".toByteArray())
        val incoming = temporaryFolder.newFile("explicit-import.sh").apply { writeBytes(incomingBytes) }

        val importedName = PanelScriptImporter.import(activity, Uri.fromFile(incoming))

        assertEquals(target.name, importedName)
        assertArrayEquals(incomingBytes, target.readBytes())
    }

    private fun withActivity(block: suspend (MainActivity) -> Unit) = runTest {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        try {
            block(activity)
        } finally {
            activity.lifecycleScope.coroutineContext[Job]?.cancel()
        }
    }

    private suspend fun shareToActivity(activity: MainActivity, uri: Uri) {
        val lifecycleJob = checkNotNull(activity.lifecycleScope.coroutineContext[Job])
        val existingJobs = lifecycleJob.children.toSet()
        val intent = Intent(Intent.ACTION_SEND)
            .setType("application/octet-stream")
            .putExtra(Intent.EXTRA_STREAM, uri)
        MainActivity::class.java.getDeclaredMethod("handleShareIntent", Intent::class.java).apply {
            isAccessible = true
            invoke(activity, intent)
        }
        val shareJobs = lifecycleJob.children.filterNot { it in existingJobs }.toList()
        assertTrue("share intake did not start its coroutine", shareJobs.isNotEmpty())
        shareJobs.joinAll()
        shareJobs.forEach { assertFalse("share intake failed or was cancelled", it.isCancelled) }
    }

    private fun existingScript(activity: MainActivity, name: String, bytes: ByteArray): File {
        val directory = PanelScriptImporter.scriptsDir(activity).apply { mkdirs() }
        return File(directory, name).apply { writeBytes(bytes) }
    }
}
