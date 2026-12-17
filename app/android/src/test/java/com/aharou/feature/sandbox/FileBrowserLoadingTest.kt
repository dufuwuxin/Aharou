package com.aharou.feature.sandbox

import androidx.lifecycle.viewModelScope
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class FileBrowserLoadingTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = QueuedDispatcher()
    private val models = mutableListOf<FileBrowserViewModel>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        models.forEach { it.viewModelScope.cancel() }
        dispatcher.drain()
        Dispatchers.resetMain()
    }

    @Test
    fun lateOldDirectoryCannotReplaceLatestListingOrRawItems() {
        val root = tmp.newFolder("root")
        val child = File(root, "child").apply { mkdir() }
        File(root, "old.txt").writeText("old")
        File(child, "new.txt").writeText("new")
        val vm = model(root)
        vm.navigateTo(requireNotNull(FileItem.from(child)))

        dispatcher.runAt(1)
        assertListing(vm, child, listOf("new.txt"))
        dispatcher.runAt(0)
        assertListing(vm, child, listOf("new.txt"))
        vm.setSort(ascending = false)
        assertListing(vm, child, listOf("new.txt"))
    }

    @Test
    fun samePathRefreshKeepsNewLoadInProgressWhenOldTaskIsReleased() {
        val root = tmp.newFolder("root")
        File(root, "entry.txt").writeText("entry")
        val vm = model(root)
        vm.navigateToPathComponent(0)

        dispatcher.runAt(0)
        assertEquals(root.absolutePath, vm.uiState.value.currentPath)
        assertTrue("Old task must not finish the newer same-path load", vm.uiState.value.isLoading)
        dispatcher.runAt(0)
        assertListing(vm, root, listOf("entry.txt"))
    }

    @Test
    fun returningToSamePathDoesNotMakeFirstGenerationCurrentAgain() {
        val root = tmp.newFolder("root")
        val child = File(root, "child").apply { mkdir() }
        val before = File(root, "before.txt").apply { writeText("before") }
        val vm = model(root)
        vm.navigateTo(requireNotNull(FileItem.from(child)))
        assertTrue(vm.goBack())
        dispatcher.runAt(2)
        assertListing(vm, root, listOf("child", "before.txt"))

        assertTrue(before.delete())
        File(root, "late.txt").writeText("late")
        dispatcher.runAt(0)
        assertListing(vm, root, listOf("child", "before.txt"))
        vm.setSort(ascending = false)
        assertListing(vm, root, listOf("child", "before.txt"))
    }

    @Test
    fun latestLoadPreservesHiddenPreferenceAndSort() {
        val root = tmp.newFolder("root")
        File(root, "folder").mkdir()
        File(root, "a.txt").writeText("a")
        File(root, "z.txt").writeText("z")
        File(root, ".hidden").writeText("hidden")
        val vm = model(root)
        dispatcher.runAt(0)
        assertListing(vm, root, listOf("folder", "a.txt", "z.txt"))
        vm.setSort(ascending = false)
        vm.setShowHidden(true)
        dispatcher.runAt(0)
        assertListing(vm, root, listOf("folder", "z.txt", "a.txt", ".hidden"))
    }

    private fun model(root: File) = FileBrowserViewModel(
        rootPath = root,
        loadingDispatcher = dispatcher,
    ).also { models += it }

    private fun assertListing(vm: FileBrowserViewModel, directory: File, names: List<String>) {
        val state = vm.uiState.value
        assertEquals(directory.absolutePath, state.currentPath)
        assertEquals(names, state.items.map { it.name })
        assertFalse(state.isLoading)
        assertEquals(names.isEmpty(), state.isEmpty)
        assertNull(state.errorMessage)
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = mutableListOf<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks += block
        }

        fun runAt(index: Int) {
            tasks.removeAt(index).run()
        }

        fun drain() {
            while (tasks.isNotEmpty()) runAt(0)
        }
    }
}
