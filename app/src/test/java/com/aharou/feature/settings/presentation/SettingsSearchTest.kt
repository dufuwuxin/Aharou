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
    private val configGroups = listOf(SettingsSection.AiGroup)

    @Test fun blankQueryKeepsTheRegularMenuInsteadOfReturningResults() {
        val destinations = settingsSearchDestinations(configGroups)
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations("", destinations, title = { it.name }))
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations(" \t", destinations, title = { it.name }))
    }

    @Test fun titlesAndAliasesMatchIgnoringCaseAndSurroundingWhitespace() {
        val destinations = settingsSearchDestinations(configGroups)
        val titles = mapOf(SettingsSection.DefaultModels to "Default Models", SettingsSection.Providers to "Providers")
        assertEquals(listOf(SettingsSection.DefaultModels),
            filterSettingsDestinations(" dEFAuLT mOd ", destinations, title = { titles[it].orEmpty() }))
        assertEquals(listOf(SettingsSection.Providers),
            filterSettingsDestinations(" aPi ", destinations, title = { titles[it].orEmpty() }))
        assertEquals(emptyList<SettingsSection>(),
            filterSettingsDestinations("no match", destinations, title = { titles[it].orEmpty() }))
    }

    @Test fun matchesKeepInputOrderAndDoNotRepeatDestinations() {
        val destinations = listOf(SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Providers)
        assertEquals(listOf(SettingsSection.Providers, SettingsSection.DefaultModels),
            filterSettingsDestinations("model", destinations, title = { "Model settings" }))
    }

    @Test fun settingsAndConfigIndexExactlyTheirOwnRootDestinations() {
        assertEquals(listOf(
            SettingsSection.SpecialPermissions, SettingsSection.General, SettingsSection.Theme,
            SettingsSection.Terminal, SettingsSection.Accessibility, SettingsSection.BackgroundRun,
            SettingsSection.Container, SettingsSection.Proxy, SettingsSection.Log, SettingsSection.Experiments,
            SettingsSection.Storage, SettingsSection.TokenStats, SettingsSection.Backup,
        ), settingsSearchDestinations(emptyList()))
        assertEquals(listOf(
            SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Plugins,
            SettingsSection.Connectors, SettingsSection.Vault, SettingsSection.Memory, SettingsSection.Skills,
            SettingsSection.SubAgents, SettingsSection.Teams, SettingsSection.Tools,
        ), settingsSearchDestinations(configGroups))
        assertEquals(emptyList<SettingsSection>(), settingsSearchDestinations(listOf(SettingsSection.Menu)))
        assertEquals(emptyList<SettingsSection>(),
            filterSettingsDestinations("terminal", settingsSearchDestinations(configGroups), title = { it.name }))
    }

    @Test fun contextLayeringSearchReturnsOnlyGeneralSettings() {
        val index = settingsSearchIndex(emptyList()).associateBy { it.section }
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

    @Test fun openingRechecksCurrentScopeBeforeCallingExistingNavigation() {
        var history = listOf(SettingsSection.AiGroup)
        val open: (SettingsSection) -> Unit = { history = settingsNavigationPath(history, it) }
        val staleResult = filterSettingsDestinations(
            "terminal", settingsSearchDestinations(emptyList()), title = { it.name },
        ).single()
        for (target in listOf(staleResult, SettingsSection.SpecialPermissions, SettingsSection.Menu,
            SettingsSection.AiGroup, SettingsSection.ProviderEditor, SettingsSection.SkillMarketDetail)) {
            openVisibleSettingsDestination(configGroups, target, open)
        }
        assertEquals(listOf(SettingsSection.AiGroup), history)
        openVisibleSettingsDestination(configGroups, SettingsSection.Providers, open)
        assertEquals(listOf(SettingsSection.AiGroup, SettingsSection.Providers), history)

        history = listOf(SettingsSection.Menu)
        openVisibleSettingsDestination(emptyList(), SettingsSection.Providers, open)
        openVisibleSettingsDestination(emptyList(), SettingsSection.ContainerDownloads, open)
        assertEquals(listOf(SettingsSection.Menu), history)
        openVisibleSettingsDestination(emptyList(), SettingsSection.Terminal, open)
        assertEquals(listOf(SettingsSection.Menu, SettingsSection.Terminal), history)
    }
}
