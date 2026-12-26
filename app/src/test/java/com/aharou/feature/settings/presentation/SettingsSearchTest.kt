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
    private fun displayedTitle(section: SettingsSection): String =
        RuntimeEnvironment.getApplication().getString(section.titleRes)

    private val featureDestinations = listOf(
        SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Plugins,
        SettingsSection.Connectors, SettingsSection.Vault, SettingsSection.Memory, SettingsSection.Skills,
        SettingsSection.SubAgents, SettingsSection.Teams, SettingsSection.Tools,
    )

    @Test
    fun blankQueryKeepsTheRegularMenuInsteadOfReturningResults() {
        val destinations = settingsSearchDestinations()
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations("", destinations, title = ::displayedTitle))
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations(" \t", destinations, title = ::displayedTitle))
    }

    @Test
    fun titlesAndAliasesMatchIgnoringCaseAndSurroundingWhitespace() {
        val destinations = settingsSearchDestinations() + featureDestinations
        val titles = mapOf(
            SettingsSection.General to "General Settings",
            SettingsSection.Theme to "Theme",
            SettingsSection.DefaultModels to "Default Models",
            SettingsSection.Providers to "Providers",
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
            listOf(SettingsSection.DefaultModels),
            filterSettingsDestinations(" dEFAuLT mOd ", destinations, title = { titles[it].orEmpty() }),
        )
        assertEquals(
            listOf(SettingsSection.Providers),
            filterSettingsDestinations(" aPi ", destinations, title = { titles[it].orEmpty() }),
        )
        assertEquals(
            emptyList<SettingsSection>(),
            filterSettingsDestinations("no match", destinations, title = { titles[it].orEmpty() }),
        )
    }

    @Test
    fun formerMembersAndTeamsSearchAliasOpensRolesInsteadOfRoleFlows() {
        val destinations = listOf(SettingsSection.SubAgents, SettingsSection.Teams)
        assertEquals(
            listOf(SettingsSection.SubAgents),
            filterSettingsDestinations("成员与团队", destinations, title = ::displayedTitle),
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
        // AI 条目已并入侧栏「功能」页，设置页搜索不再索引它们；Terminal 仍属设置菜单，可搜到。
        assertEquals(
            listOf(SettingsSection.Terminal),
            filterSettingsDestinations("terminal", settingsSearchDestinations(), title = ::displayedTitle),
        )
        assertEquals(
            emptyList<SettingsSection>(),
            filterSettingsDestinations("providers", settingsSearchDestinations(), title = ::displayedTitle),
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
            "terminal", settingsSearchDestinations(), title = ::displayedTitle,
        ).single()
        for (target in listOf(
            SettingsSection.Providers, SettingsSection.ProviderEditor,
            SettingsSection.SkillMarketDetail, SettingsSection.ContainerDownloads,
        )) {
            openVisibleSettingsDestination(target, open)
        }
        assertEquals(listOf(SettingsSection.Menu), history)
        openVisibleSettingsDestination(staleResult, open)
        assertEquals(listOf(SettingsSection.Menu, SettingsSection.Terminal), history)
    }

    @Test
    fun explicitFeatureIndexKeepsItsDestinationsAndAliasesWithoutSettingsLeaks() {
        val index = settingsSearchIndex(featureDestinations + SettingsSection.Providers)
        assertEquals(featureDestinations, index.map { it.section })
        assertEquals(emptyList<SettingsSection>(),
            filterSettingsDestinations("terminal", featureDestinations, title = ::displayedTitle))
        assertEquals(
            listOf(SettingsSection.SubAgents, SettingsSection.Teams),
            filterSettingsDestinations(
                "角色", featureDestinations, title = ::displayedTitle,
                aliases = { section -> index.single { it.section == section }.aliases },
            ),
        )
        assertEquals(
            listOf(SettingsSection.Teams),
            filterSettingsDestinations(
                "团队", featureDestinations, title = ::displayedTitle,
                aliases = { section -> index.single { it.section == section }.aliases },
            ),
        )
        for ((query, target) in listOf(
            "api" to SettingsSection.Providers,
            "成员与团队" to SettingsSection.Teams,
            "工具与MCP" to SettingsSection.Tools,
        )) {
            assertEquals(listOf(target), filterSettingsDestinations(
                query, featureDestinations, title = ::displayedTitle,
                aliases = { section -> index.single { it.section == section }.aliases },
            ))
        }
    }

    @Test
    fun featureClicksRejectStaleSettingsResultsAndNonRootDestinations() {
        val opened = mutableListOf<SettingsSection>()
        val open: (SettingsSection) -> Unit = { opened.add(it) }
        val staleResult = filterSettingsDestinations(
            "terminal", settingsSearchDestinations(), title = ::displayedTitle,
        ).single()
        for (target in listOf(
            staleResult, SettingsSection.SpecialPermissions, SettingsSection.Menu,
            SettingsSection.ProviderEditor, SettingsSection.SkillMarketDetail,
        )) {
            openVisibleSettingsDestination(target, open, featureDestinations)
        }
        assertEquals(emptyList<SettingsSection>(), opened)
        for (target in featureDestinations) {
            openVisibleSettingsDestination(target, open, featureDestinations)
        }
        assertEquals(featureDestinations, opened)
        openVisibleSettingsDestination(SettingsSection.Providers, open, emptyList())
        assertEquals(featureDestinations, opened)
    }
}
