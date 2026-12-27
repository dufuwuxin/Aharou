package com.aharou.core.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.aharou.R
import com.aharou.feature.settings.presentation.TranslationSettingsTestApplication
import com.aharou.feature.settings.presentation.component.SettingsQuickSearch
import com.aharou.feature.settings.presentation.component.SettingsSection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(application = TranslationSettingsTestApplication::class, sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SidebarFeaturesNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun featureClicksGoStraightToSettingsAndBackKeepsFeaturesSelected() {
        compose.setContent {
            MaterialTheme {
                val nav = rememberNavController()
                var drawerOpen by remember { mutableStateOf(true) }
                Box(Modifier.fillMaxSize()) {
                    NavHost(navController = nav, startDestination = "projects") {
                        composable("projects") { Text("projects", Modifier.testTag("projects")) }
                        composable("settings/{section}") { entry ->
                            Text(entry.arguments?.getString("section").orEmpty(), Modifier.testTag("destination"))
                        }
                    }
                    if (!drawerOpen) Button(onClick = { drawerOpen = true }, modifier = Modifier.testTag("open_drawer")) {
                        Text("open")
                    }
                    AppSidebar(
                        projects = emptyList(), sessions = emptyList(), selectedIndex = 0,
                        onIndexSelected = {}, onProjectSelected = {}, onSessionSelected = {},
                        drawerOpen = drawerOpen,
                        featuresContent = {
                            SidebarFeaturesIndex(
                                onOpenTerminal = {}, onOpenGit = {}, onOpenBrowser = {},
                                onOpenSandbox = {}, onOpenShared = {}, onOpenObserve = {},
                                onOpenSection = { section ->
                                    nav.navigate("settings/${section.name}")
                                    drawerOpen = false
                                },
                            )
                        },
                    )
                }
            }
        }
        compose.onNodeWithTag("sidebar_bottom_features").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.settings_category_ai)).assertDoesNotExist()
        for (section in listOf(SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Vault)) {
            compose.onNode(hasText(compose.activity.getString(section.titleRes)) and !hasSetTextAction())
                .performScrollTo().performClick()
            compose.onNodeWithTag("destination").assertTextEquals(section.name)
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.onNodeWithTag("projects").assertExists()
            compose.onNodeWithTag("open_drawer").performClick()
            compose.onNodeWithText(compose.activity.getString(R.string.sidebar_feature_memory)).assertIsDisplayed()
        }
        compose.onNodeWithTag("translation_settings_entry").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.sidebar_feature_terminal)).performScrollTo().assertIsDisplayed()
    }

    @Test fun emptySearchKeepsContentOwnedScrolling() {
        compose.setContent {
            MaterialTheme {
                SettingsQuickSearch(
                    menuGroups = listOf(SettingsSection.AiGroup),
                    query = "",
                    onQueryChange = {},
                    openSection = {},
                ) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        repeat(100) { Text("row $it") }
                        Text("last row", Modifier.testTag("settings_scroll_bottom"))
                    }
                }
            }
        }
        compose.onNodeWithTag("settings_scroll_bottom").performScrollTo().assertIsDisplayed()
    }

    @Test fun searchRetainsEveryAiDestinationAndRestoresItsQuery() {
        val restoration = StateRestorationTester(compose)
        var opened: SettingsSection? = null
        restoration.setContent {
            MaterialTheme {
                SidebarFeaturesIndex(
                    onOpenTerminal = {}, onOpenGit = {}, onOpenBrowser = {},
                    onOpenSandbox = {}, onOpenShared = {}, onOpenObserve = {},
                    onOpenSection = { opened = it },
                )
            }
        }
        for (section in listOf(
            SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Vault,
            SettingsSection.Plugins, SettingsSection.Connectors, SettingsSection.Memory,
            SettingsSection.Skills, SettingsSection.SubAgents, SettingsSection.Teams, SettingsSection.Tools,
        )) {
            val title = compose.activity.getString(section.titleRes)
            compose.onNode(hasSetTextAction()).performTextReplacement(title)
            compose.onNode(hasText(title, substring = false) and !hasSetTextAction()).performClick()
            compose.runOnIdle { org.junit.Assert.assertEquals(section, opened) }
        }
        val title = compose.activity.getString(SettingsSection.DefaultModels.titleRes)
        compose.onNode(hasSetTextAction()).performTextReplacement(title)
        restoration.emulateSavedInstanceStateRestore()
        compose.onNode(hasSetTextAction()).assertTextContains(title)
        compose.onNode(hasText(title, substring = false) and !hasSetTextAction()).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("双向翻译")
        compose.onNode(hasText(compose.activity.getString(R.string.translation_bilingual_title)) and !hasSetTextAction())
            .performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.translation_description)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.common_close)).performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        val terminal = compose.activity.getString(R.string.sidebar_feature_terminal)
        compose.onNodeWithText(terminal).performScrollTo()
        compose.onNode(hasSetTextAction()).performTextReplacement("Vault")
        compose.onNode(hasSetTextAction()).performTextReplacement("")
        compose.onNodeWithText(terminal).assertIsDisplayed()
    }
}
