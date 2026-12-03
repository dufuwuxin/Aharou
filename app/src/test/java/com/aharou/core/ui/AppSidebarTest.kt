package com.aharou.core.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
class AppSidebarTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun drawerSectionsExpandAndPersistAcrossRecreation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                AppSidebar(
                    projects = listOf(SidebarProjectItem("p1", "Project One")),
                    sessions = listOf(SidebarSessionItem("s1", "Session One", "workspace")),
                    selectedIndex = 0, onIndexSelected = {}, onProjectSelected = {}, onSessionSelected = {},
                )
            }
        }
        compose.onNodeWithTag("sidebar_project_p1").assertIsDisplayed()
        compose.onNodeWithTag("sidebar_session_list").performScrollToNode(hasTestTag("sidebar_session_s1"))
        compose.onNodeWithTag("sidebar_session_s1").assertIsDisplayed()
        compose.onNodeWithTag("sidebar_section_projects").performClick()
        compose.onNodeWithTag("sidebar_project_p1").assertDoesNotExist()
        compose.onNodeWithTag("sidebar_section_sessions").performClick()
        compose.onNodeWithTag("sidebar_session_s1").assertDoesNotExist()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("sidebar_project_p1").assertDoesNotExist()
        compose.onNodeWithTag("sidebar_session_s1").assertDoesNotExist()
        compose.onNodeWithTag("sidebar_section_projects_collapsed").performClick()
        compose.onNodeWithTag("sidebar_section_sessions_collapsed").performClick()
        compose.onNodeWithTag("sidebar_project_p1").assertIsDisplayed()
        compose.onNodeWithTag("sidebar_session_list").performScrollToNode(hasTestTag("sidebar_session_s1"))
        compose.onNodeWithTag("sidebar_session_s1").assertIsDisplayed()
    }

    @Test fun bottomIndexesDoNotReplaceAnActiveSecondaryRoute() {
        compose.setContent {
            var secondaryRoute by remember { mutableStateOf("chat") }
            MaterialTheme {
                Column {
                    Text(secondaryRoute, Modifier.testTag("active_secondary_route"))
                    AppSidebar(
                        projects = emptyList(), sessions = emptyList(), selectedIndex = 0,
                        onIndexSelected = {}, onProjectSelected = {}, onSessionSelected = {},
                        settingsContent = { Text("settings index", Modifier.testTag("settings_index")) },
                        featuresContent = { Text("features index", Modifier.testTag("features_index")) },
                    )
                }
            }
        }
        compose.onNodeWithTag("sidebar_bottom_settings").performClick()
        compose.onNodeWithTag("settings_index").assertIsDisplayed()
        compose.onNodeWithTag("active_secondary_route").assertTextEquals("chat")
        compose.onNodeWithTag("sidebar_bottom_features").performClick()
        compose.onNodeWithTag("features_index").assertIsDisplayed()
        compose.onNodeWithTag("active_secondary_route").assertTextEquals("chat")
    }

    @Test fun projectSessionSelectionOpensChatAndClosesDrawer() {
        var selected: String? = null
        compose.setContent {
            var route by remember { mutableStateOf("projects") }
            var drawerOpen by remember { mutableStateOf(true) }
            MaterialTheme {
                Column {
                    Text(route, Modifier.testTag("active_primary_route"))
                    Text(drawerOpen.toString(), Modifier.testTag("drawer_open"))
                    AppSidebar(
                        projects = listOf(SidebarProjectItem("p1", "Project One", sessions = listOf(
                            SidebarSessionItem("ps1", "Project chat", "workspace", isProjectSession = true, projectId = "p1")
                        ))),
                        sessions = emptyList(),
                        selectedIndex = 0, onIndexSelected = {}, onProjectSelected = {},
                        onSessionSelected = { id -> selected = id; route = "chat"; drawerOpen = false },
                        drawerOpen = drawerOpen,
                    )
                }
            }
        }
        compose.onNodeWithTag("sidebar_project_sessions_p1").performClick()
        compose.onNodeWithTag("sidebar_session_ps1").assertExists().performClick()
        compose.runOnIdle { assertEquals("ps1", selected) }
        compose.onNodeWithTag("active_primary_route").assertTextEquals("chat")
        compose.onNodeWithTag("drawer_open").assertTextEquals("false")
    }
}
