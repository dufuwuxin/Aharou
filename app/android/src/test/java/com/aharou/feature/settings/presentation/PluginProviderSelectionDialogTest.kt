package com.aharou.feature.settings.presentation

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.aharou.feature.plugin.runtime.HostPluginRuntime
import com.aharou.feature.settings.presentation.component.PluginProviderSelectionDialog
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35], qualifiers = "w411dp-h891dp")
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
@org.robolectric.annotation.SQLiteMode(org.robolectric.annotation.SQLiteMode.Mode.LEGACY)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.LEGACY)
class PluginProviderSelectionDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longProviderListScrollsToLastChoiceAndKeepsDialogActionsReachable() {
        val providers = (1..20).map(::pluginProvider)
        val lastProvider = providers.last()
        val selected = mutableStateOf<HostPluginRuntime.PluginProvider?>(null)
        var builtinSelected = false
        var dismissed = false
        compose.setContent {
            MaterialTheme {
                PluginProviderSelectionDialog(
                    providers = providers,
                    onDismiss = { dismissed = true },
                    onSelectBuiltin = { builtinSelected = true },
                    onSelectPlugin = { selected.value = it }
                )
            }
        }

        compose.onNodeWithText(compose.activity.getString(com.aharou.R.string.provider_plugin_builtin))
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertEquals(true, builtinSelected) }

        compose.onNodeWithText(lastProvider.name, substring = true)
            .assertExists()
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertEquals(lastProvider, selected.value) }

        compose.onNodeWithText(compose.activity.getString(com.aharou.R.string.common_ok))
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertEquals(true, dismissed) }
    }

    @Test fun cancelRemainsReachableAfterScrollingLongProviderList() {
        var dismissed = false
        compose.setContent {
            MaterialTheme {
                PluginProviderSelectionDialog(
                    providers = (1..20).map(::pluginProvider),
                    onDismiss = { dismissed = true },
                    onSelectBuiltin = {},
                    onSelectPlugin = {}
                )
            }
        }

        compose.onNodeWithText("Fixture provider 20", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(com.aharou.R.string.common_cancel))
            .assertIsDisplayed()
            .performClick()
        compose.runOnIdle { assertEquals(true, dismissed) }
    }

    private fun pluginProvider(index: Int) = HostPluginRuntime.PluginProvider(
        pluginId = "fixture-plugin",
        id = "provider-$index",
        name = "Fixture provider $index",
        description = "Fixture provider for scrolling coverage",
        models = listOf("fixture-model"),
        contextTokens = 4096,
        maxOutputTokens = 2048,
        supportsTools = false,
        supportsVision = false,
        supportsReasoning = false,
        supportsCustomTemperature = false
    )
}
