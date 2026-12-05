package com.aharou.feature.settings.presentation

import android.app.Application
import com.aharou.feature.settings.presentation.component.SettingsSection
import com.aharou.feature.settings.presentation.component.filterSettingsDestinations
import com.aharou.feature.settings.presentation.component.openVisibleSettingsDestination
import com.aharou.feature.settings.presentation.component.settingsSearchDestinations
import com.aharou.feature.settings.presentation.component.settingsSearchIndex
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SettingsSearchTest {

    @Test
    fun blankQueryKeepsTheRegularMenuInsteadOfReturningResults() {
        val destinations = settingsSearchDestinations()
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations("", destinations, title = { it.name }))
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations(" \t", destinations, title = { it.name }))
    }

    @Test
    fun titlesAndAliasesMatchIgnoringCaseAndSurroundingWhitespace() {
        val destinations = settingsSearchDestinations()
        val titles = mapOf(
            SettingsSection.General to "General Settings",
            SettingsSection.Theme to "Theme",
        )
        assertEquals(
            listOf(SettingsSection.General),
            filterSettingsDestinations(" gENERal ", destinations, title = { titles[it].orEmpty() }),
        )
        assertEquals(
            listOf(SettingsSection.Theme),
            filterSettingsDestinations(" theme ", destinations, title = { titles[it].orEmpty() }),
        )
        assertEquals(
            emptyList<SettingsSection>(),
            filterSettingsDestinations("no match", destinations, title = { titles[it].orEmpty() }),
        )
    }

    @Test
    fun matchesKeepInputOrderAndDoNotRepeatDestinations() {
        val destinations = listOf(SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Providers)
        assertEquals(
            listOf(SettingsSection.Providers, SettingsSection.DefaultModels),
            filterSettingsDestinations("model", destinations, title = { "Model settings" }),
        )
    }

    @Test
    fun settingsIndexExposesOnlyTopLevelSettingsMenuDestinations() {
        assertEquals(
            listOf(
                SettingsSection.SpecialPermissions, SettingsSection.General, SettingsSection.Theme,
                SettingsSection.Terminal, SettingsSection.Accessibility, SettingsSection.BackgroundRun,
                SettingsSection.Container, SettingsSection.Proxy, SettingsSection.Log, SettingsSection.Experiments,
                SettingsSection.Storage, SettingsSection.TokenStats, SettingsSection.Backup,
            ),
            settingsSearchDestinations(),
        )
        // AI 条目已并入侧栏「功能」页，设置页搜索不再索引它们。
        assertEquals(
            emptyList<SettingsSection>(),
            filterSettingsDestinations("terminal", settingsSearchDestinations(), title = { it.name }),
        )
    }

    @Test
    fun contextLayeringSearchReturnsOnlyGeneralSettings() {
        val index = settingsSearchIndex().associateBy { it.section }
        val resources = RuntimeEnvironment.getApplication().resources

        assertEquals(
            listOf(SettingsSection.General),
            filterSettingsDestinations(
                "上下文分层管理",
                index.keys.toList(),
                title = { resources.getString(index.getValue(it).titleRes) },
                aliases = { index.getValue(it).aliases },
            ),
        )
    }

    @Test
    fun openingRechecksCurrentScopeBeforeCallingExistingNavigation() {
        var history = listOf(SettingsSection.Menu)
        val open: (SettingsSection) -> Unit = { history = settingsNavigationPath(history, it) }
        val staleResult = filterSettingsDestinations(
            "terminal", settingsSearchDestinations(), title = { it.name },
        ).single()
        listOf(staleResult, SettingsSection.SpecialPermissions, SettingsSection.Menu,
            SettingsSection.ProviderEditor, SettingsSection.SkillMarketDetail).forEach { target ->
            openVisibleSettingsDestination(target, open)
        }
        assertEquals(listOf(SettingsSection.Menu), history)
        openVisibleSettingsDestination(SettingsSection.Terminal, open)
        assertEquals(listOf(SettingsSection.Menu, SettingsSection.Terminal), history)
    }
}
