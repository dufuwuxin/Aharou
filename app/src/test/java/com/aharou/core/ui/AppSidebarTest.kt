package com.aharou.core.ui

import android.app.Application
import com.aharou.R
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
class AppSidebarTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun projectTag(id: String, workspace: String = "") = "sidebar_project_${workspace.length}:$workspace$id"
    private fun projectSessionsTag(id: String, workspace: String = "") =
        "sidebar_project_sessions_${workspace.length}:$workspace$id"

    @Test fun sameProjectIdInDifferentWorkspacesKeepsRowsSeparate() {
        val selected = mutableListOf<Pair<String, String>>()
        compose.setContent { MaterialTheme {
            AppSidebar(
                projects = listOf(
                    SidebarProjectItem("same", "Project A", workspace = "/A"),
                    SidebarProjectItem("same", "Project B", workspace = "/B"),
                ),
                sessions = emptyList(), selectedIndex = 0, onIndexSelected = {},
                onProjectSelected = { workspace, id -> selected += workspace to id }, onSessionSelected = {},
                settingsContent = { Text("settings index") },
            )
        } }
        compose.onNodeWithTag(projectTag("same", "/A")).assertIsDisplayed().performClick()
        compose.onNodeWithTag(projectTag("same", "/B")).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("/A" to "same", "/B" to "same"), selected) }
    }

    @Test fun drawerSectionsExpandAndPersistAcrossRecreation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                AppSidebar(
                    projects = listOf(SidebarProjectItem("p1", "Project One")),
                    sessions = listOf(SidebarSessionItem("s1", "Session One", "workspace")),
                    selectedIndex = 0, onIndexSelected = {}, onProjectSelected = { _, _ -> }, onSessionSelected = {},
                )
            }
        }
        compose.onNodeWithTag(projectTag("p1")).assertIsDisplayed()
        compose.onNodeWithTag("sidebar_session_list").performScrollToNode(hasTestTag("sidebar_session_s1"))
        compose.onNodeWithTag("sidebar_session_s1").assertIsDisplayed()
        compose.onNodeWithTag("sidebar_section_projects").performClick()
        compose.onNodeWithTag(projectTag("p1")).assertDoesNotExist()
        compose.onNodeWithTag("sidebar_section_sessions").performClick()
        compose.onNodeWithTag("sidebar_session_s1").assertDoesNotExist()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag(projectTag("p1")).assertDoesNotExist()
        compose.onNodeWithTag("sidebar_session_s1").assertDoesNotExist()
        compose.onNodeWithTag("sidebar_section_projects_collapsed").performClick()
        compose.onNodeWithTag("sidebar_section_sessions_collapsed").performClick()
        compose.onNodeWithTag(projectTag("p1")).assertIsDisplayed()
        compose.onNodeWithTag("sidebar_session_list").performScrollToNode(hasTestTag("sidebar_session_s1"))
        compose.onNodeWithTag("sidebar_session_s1").assertIsDisplayed()
    }

    @Test fun renameOnlySessionCanOpenTheEditor() {
        compose.setContent {
            MaterialTheme {
                AppSidebar(
                    projects = emptyList(), sessions = listOf(SidebarSessionItem("s", "Notes", "workspace")),
                    selectedIndex = 0, onIndexSelected = {}, onProjectSelected = { _, _ -> }, onSessionSelected = {},
                    onRenameSession = { _, _ -> },
                )
            }
        }
        compose.onNodeWithTag("sidebar_session_menu_s").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.sidebar_session_rename)).performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.sidebar_session_rename_title)).assertIsDisplayed()
    }

    @Test fun activeProjectAndSessionStatesAreExposedAsSemanticsAndText() {
        compose.setContent {
            MaterialTheme {
                AppSidebar(
                    projects = listOf(SidebarProjectItem("p1", "Project One", sessions = listOf(
                        SidebarSessionItem("ps1", "Project Branch", "workspace", isProjectSession = true,
                            projectId = "p1", selected = true)
                    ), selected = true)),
                    sessions = listOf(
                        SidebarSessionItem("waiting", "Approval", "workspace", awaitingPermission = true,
                            selected = true),
                        SidebarSessionItem("running", "Task", "workspace", isExecuting = true),
                    ),
                    selectedIndex = 0, onIndexSelected = {}, onProjectSelected = { _, _ -> }, onSessionSelected = {},
                )
            }
        }
        compose.onNodeWithTag(projectTag("p1")).assertIsSelected()
        compose.onNodeWithText("Approval").assertIsSelected()
        val projectSessionsToggle = compose.onNodeWithTag(projectSessionsTag("p1"))
        projectSessionsToggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            compose.activity.getString(R.string.sidebar_project_sessions_collapsed)))
        projectSessionsToggle.performClick()
        projectSessionsToggle.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription,
            compose.activity.getString(R.string.sidebar_project_sessions_expanded)))
        compose.onNodeWithText("Project Branch").assertIsSelected()
        compose.onNodeWithTag("sidebar_session_list").performScrollToNode(hasTestTag("sidebar_session_status_waiting"))
        compose.onNodeWithText(
            compose.activity.getString(R.string.sidebar_session_waiting_permission_status)
        ).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.subagent_card_status_running)).assertIsDisplayed()
    }

    @Test fun bottomIndexesDoNotReplaceAnActiveSecondaryRoute() {
        compose.setContent {
            var secondaryRoute by remember { mutableStateOf("chat") }
            MaterialTheme {
                Column {
                    Text(secondaryRoute, Modifier.testTag("active_secondary_route"))
                    AppSidebar(
                        projects = emptyList(), sessions = emptyList(), selectedIndex = 0,
                        onIndexSelected = {}, onProjectSelected = { _, _ -> }, onSessionSelected = {},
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
        val moves = mutableListOf<Pair<String, String>>()
        compose.setContent {
            var route by remember { mutableStateOf("projects") }
            var drawerOpen by remember { mutableStateOf(true) }
            MaterialTheme {
                Column {
                    Text(route, Modifier.testTag("active_primary_route"))
                    Text(drawerOpen.toString(), Modifier.testTag("drawer_open"))
                    AppSidebar(
                        projects = listOf(SidebarProjectItem("p1", "Project One", sessions = listOf(
                            SidebarSessionItem(
                                "ps1",
                                "Project chat",
                                "workspace",
                                isProjectSession = true,
                                projectId = "p1"
                            )
                        ))),
                        sessions = listOf(SidebarSessionItem("s1", "Ordinary chat", "workspace")),
                        selectedIndex = 0, onIndexSelected = {}, onProjectSelected = { _, _ -> },
                        availableWorkspaces = listOf(SidebarWorkspaceItem("Destination", "/other", true)),
                        onMoveSession = { id, path -> moves.add(id to path) },
                        onSessionSelected = { id -> selected = id; route = "chat"; drawerOpen = false },
                        drawerOpen = drawerOpen,
                    )
                }
            }
        }
        compose.onNodeWithTag("sidebar_session_menu_s1").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.sidebar_session_move)).performClick()
        compose.onNodeWithText("Destination").performClick()
        compose.onNodeWithTag(projectSessionsTag("p1")).performClick()
        compose.onNodeWithTag("sidebar_session_ps1").assertIsDisplayed()
        compose.onNodeWithTag("sidebar_session_menu_ps1").assertDoesNotExist()
        compose.onNodeWithTag("sidebar_session_ps1").performClick()
        compose.runOnIdle {
            assertEquals(listOf("s1" to "/other"), moves)
            assertEquals("ps1", selected)
        }
        compose.onNodeWithTag("active_primary_route").assertTextEquals("chat")
        compose.onNodeWithTag("drawer_open").assertTextEquals("false")
    }
}
