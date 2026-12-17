package com.aharou.core.ui

import android.app.Application
import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class PrimaryPagesPagerTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var openCount = 0

    @Composable private fun Fixture(route: String = "projects") {
        MaterialTheme {
            PrimaryPagesPager(
                route = route,
                projects = { Box(Modifier.testTag("projects_root")) },
                onOpenSidebar = { openCount++ },
            )
        }
    }

    @Test fun swipingRootsUpdatesRouteAndRetainsSettingsState() {
        val route = mutableStateOf("projects")
        val visits = mutableStateOf(0)
        compose.setContent {
            MaterialTheme {
                PrimaryPagesPager(route = route.value,
                    onRouteChange = { route.value = it },
                    projects = { Box(Modifier.fillMaxSize().testTag("projects_root")) },
                    settings = { _ ->
                        val marker = remember { Any() }
                        androidx.compose.runtime.DisposableEffect(marker) {
                            visits.value++
                            onDispose { }
                        }
                        Box(Modifier.fillMaxSize().testTag("settings_root"))
                    })
            }
        }
        compose.onNodeWithTag("primary_pages_pager").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("settings", route.value); assertEquals(1, visits.value) }
        compose.onNodeWithTag("primary_pages_pager").performTouchInput { swipeRight() }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("projects", route.value); assertEquals(1, visits.value) }
    }

    @Test fun compactProjectsRootOpensSharedDrawer() {
        openCount = 0
        compose.setContent { Fixture() }
        compose.onNodeWithTag("projects_root").assertExists()
        compose.onNodeWithTag("primary_pages_menu").performClick()
        compose.runOnIdle { assertEquals(1, openCount) }
        compose.onNodeWithTag("projects_root").assertExists()
    }

    @Test fun secondaryRouteDoesNotMountRootPageContents() {
        compose.setContent { Fixture("chat") }
        compose.onNodeWithTag("projects_root").assertWidthIsEqualTo(0.dp)
        compose.onNodeWithTag("projects_root").assertHeightIsEqualTo(0.dp)
    }

    @Test fun expandedProjectRootLeavesPersistentSidebarToAppShell() {
        val wide = Configuration(compose.activity.resources.configuration).apply { screenWidthDp = 900 }
        compose.setContent { CompositionLocalProvider(LocalConfiguration provides wide) { Fixture() } }
        compose.onNodeWithTag("primary_pages_menu").assertDoesNotExist()
        compose.onNodeWithTag("projects_root").assertExists()
        compose.runOnIdle { assertEquals(0, openCount) }
    }
}
