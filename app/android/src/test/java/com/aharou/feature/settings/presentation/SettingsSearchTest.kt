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
    private val featureDestinations = listOf(
        SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Plugins,
        SettingsSection.Connectors, SettingsSection.Vault, SettingsSection.Memory, SettingsSection.Skills,
        SettingsSection.SubAgents, SettingsSection.Teams, SettingsSection.Tools,
    )

    @Test
    fun blankQueryKeepsTheRegularMenuInsteadOfReturningResults() {
        val destinations = settingsSearchDestinations()
        val title: (SettingsSection) -> String = { RuntimeEnvironment.getApplication().getString(it.titleRes) }
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations("", destinations, title = title))
        assertEquals(emptyList<SettingsSection>(), filterSettingsDestinations(" \t", destinations, title = title))
    }

    @Test
    fun titlesAndAliasesMatchIgnoringCaseAndSurroundingWhitespace() {
        val resources = RuntimeEnvironment.getApplication().resources
        val settingsScope = listOf(SettingsSection.General, SettingsSection.Theme)
        val featureScope = listOf(SettingsSection.DefaultModels, SettingsSection.Providers)

        fun search(query: String, scope: List<SettingsSection>): List<SettingsSection> {
            val index = settingsSearchIndex(scope).associateBy { it.section }
            return filterSettingsDestinations(
                query,
                scope,
                title = { resources.getString(it.titleRes) },
                aliases = { index.getValue(it).aliases },
            )
        }

        assertEquals(
            listOf(SettingsSection.General),
            search(" PrEfErEnCeS ", settingsScope),
        )
        assertEquals(
            listOf(SettingsSection.Theme),
            search(" ${resources.getString(SettingsSection.Theme.titleRes)} ", settingsScope),
        )
        assertEquals(
            listOf(SettingsSection.DefaultModels),
            search(" ${resources.getString(SettingsSection.DefaultModels.titleRes)} ", featureScope),
        )
        assertEquals(
            listOf(SettingsSection.Providers),
            search(" aPi ", featureScope),
        )
        assertEquals(
            emptyList<SettingsSection>(),
            search("no match", settingsScope),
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
        val resources = RuntimeEnvironment.getApplication().resources
        val index = settingsSearchIndex().associateBy { it.section }
        val title: (SettingsSection) -> String = { resources.getString(it.titleRes) }
        val aliases: (SettingsSection) -> List<String> = { index.getValue(it).aliases }
        assertEquals(
            listOf(SettingsSection.Terminal),
            filterSettingsDestinations("terminal", settingsSearchDestinations(), title = title, aliases = aliases),
        )
        assertEquals(
            listOf(SettingsSection.Terminal),
            filterSettingsDestinations(
                resources.getString(SettingsSection.Terminal.titleRes),
                settingsSearchDestinations(), title = title, aliases = aliases,
            ),
        )
        assertEquals(
            emptyList<SettingsSection>(),
            filterSettingsDestinations("providers", settingsSearchDestinations(), title = title, aliases = aliases),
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
        val resources = RuntimeEnvironment.getApplication().resources
        val index = settingsSearchIndex().associateBy { it.section }
        val staleResult = filterSettingsDestinations(
            "terminal", settingsSearchDestinations(),
            title = { resources.getString(it.titleRes) },
            aliases = { index.getValue(it).aliases },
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
        val bySection = index.associateBy { it.section }
        val resources = RuntimeEnvironment.getApplication().resources
        val title: (SettingsSection) -> String = { resources.getString(it.titleRes) }
        assertEquals(featureDestinations, index.map { it.section })
        assertEquals(emptyList<SettingsSection>(),
            filterSettingsDestinations("terminal", featureDestinations, title = title,
                aliases = { bySection.getValue(it).aliases }))
        for ((query, target) in listOf(
            "api" to SettingsSection.Providers,
            "成员与团队" to SettingsSection.SubAgents,
            "角色流程" to SettingsSection.Teams,
            "团队" to SettingsSection.Teams,
            "工具与MCP" to SettingsSection.Tools,
        )) {
            assertEquals(listOf(target), filterSettingsDestinations(
                query, featureDestinations, title = title,
                aliases = { section -> bySection.getValue(section).aliases },
            ))
        }
    }

    @Test
    fun featureClicksRejectStaleSettingsResultsAndNonRootDestinations() {
        val opened = mutableListOf<SettingsSection>()
        val open: (SettingsSection) -> Unit = { opened.add(it) }
        val resources = RuntimeEnvironment.getApplication().resources
        val index = settingsSearchIndex().associateBy { it.section }
        val staleResult = filterSettingsDestinations(
            "terminal", settingsSearchDestinations(),
            title = { resources.getString(it.titleRes) },
            aliases = { index.getValue(it).aliases },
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
