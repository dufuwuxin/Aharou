package com.aharou.core.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.settings.presentation.SettingsViewModel
import com.aharou.feature.settings.presentation.component.OfflineTranslationSettings
import com.aharou.feature.settings.presentation.component.SettingsQuickSearch
import com.aharou.feature.settings.presentation.component.SettingsSearchAction
import com.aharou.feature.settings.presentation.component.SettingsDivider
import com.aharou.feature.settings.presentation.component.SettingsGroup
import com.aharou.feature.settings.presentation.component.SettingsGroupHeader
import com.aharou.feature.settings.presentation.component.SettingsMenu
import com.aharou.feature.settings.presentation.component.SettingsRow
import com.aharou.feature.settings.presentation.component.SettingsSection
import compose.icons.FeatherIcons
import compose.icons.feathericons.BarChart2
import compose.icons.feathericons.Code
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Lock
import compose.icons.feathericons.Server
import compose.icons.feathericons.Save
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Sliders
import compose.icons.feathericons.Smile
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Tool
import compose.icons.feathericons.Users
import compose.icons.feathericons.Zap

@Composable
fun SidebarSettingsIndex(viewModel: SettingsViewModel, onOpen: (SettingsSection) -> Unit) {
    val terminalSettings by viewModel.terminalSettings.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            SettingsMenu(
                scrollState = rememberScrollState(),
                onOpen = onOpen,
                terminalSettings = terminalSettings,
                onOpenTerminalSettings = { onOpen(SettingsSection.Terminal) },
            )
        }
    }
}

@Composable
fun SidebarFeaturesIndex(
    onOpenTerminal: () -> Unit,
    onOpenGit: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenSandbox: () -> Unit,
    onOpenShared: () -> Unit,
    onOpenObserve: () -> Unit,
    onOpenSection: (SettingsSection) -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var translationDetailsOpen by rememberSaveable { mutableStateOf(false) }
    val featuresScrollState = rememberScrollState()
    SettingsQuickSearch(
        destinations = listOf(
            SettingsSection.Providers, SettingsSection.DefaultModels, SettingsSection.Plugins,
            SettingsSection.Connectors, SettingsSection.Vault, SettingsSection.Memory,
            SettingsSection.Skills, SettingsSection.SubAgents, SettingsSection.Teams, SettingsSection.Tools,
        ),
        query = query,
        onQueryChange = { query = it },
        openSection = onOpenSection,
        contentScrollState = featuresScrollState,
        extraActions = listOf(SettingsSearchAction(
            titleRes = R.string.translation_bilingual_title,
            aliases = listOf("离线翻译", "双向翻译", "翻译模型"),
            onClick = { query = ""; translationDetailsOpen = true },
        )),
    ) {
    Column(Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        SettingsGroupHeader(text = stringResource(R.string.sidebar_feature_ai_title))
        SettingsGroup {
            SettingsRow(icon = FeatherIcons.Server, title = stringResource(SettingsSection.Providers.titleRes),
                onClick = { onOpenSection(SettingsSection.Providers) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Zap, title = stringResource(SettingsSection.DefaultModels.titleRes),
                onClick = { onOpenSection(SettingsSection.DefaultModels) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Smile, title = stringResource(R.string.sidebar_feature_memory),
                onClick = { onOpenSection(SettingsSection.Memory) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Zap, title = stringResource(R.string.sidebar_feature_skills),
                onClick = { onOpenSection(SettingsSection.Skills) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Users, title = stringResource(R.string.sidebar_feature_agents),
                onClick = { onOpenSection(SettingsSection.SubAgents) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Users, title = stringResource(SettingsSection.Teams.titleRes),
                onClick = { onOpenSection(SettingsSection.Teams) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Tool, title = stringResource(R.string.sidebar_feature_tools),
                onClick = { onOpenSection(SettingsSection.Tools) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Globe, title = stringResource(SettingsSection.Connectors.titleRes),
                onClick = { onOpenSection(SettingsSection.Connectors) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Folder, title = stringResource(SettingsSection.Plugins.titleRes),
                onClick = { onOpenSection(SettingsSection.Plugins) })
            SettingsDivider()
            SettingsRow(icon = FeatherIcons.Lock, title = stringResource(SettingsSection.Vault.titleRes),
                onClick = { onOpenSection(SettingsSection.Vault) })
        }
        OfflineTranslationSettings(
            detailsOpen = translationDetailsOpen,
            onDetailsOpenChange = { translationDetailsOpen = it },
        )
        SettingsGroupHeader(text = stringResource(R.string.sidebar_feature_workspace_title))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Terminal,
                title = stringResource(R.string.sidebar_feature_terminal),
                onClick = onOpenTerminal
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Code,
                title = stringResource(R.string.sidebar_feature_git),
                onClick = onOpenGit
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Globe,
                title = stringResource(R.string.sidebar_feature_browser),
                onClick = onOpenBrowser
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Folder,
                title = stringResource(R.string.sidebar_feature_sandbox),
                onClick = onOpenSandbox
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Folder,
                title = stringResource(R.string.sidebar_feature_shared),
                onClick = onOpenShared
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Code,
                title = stringResource(R.string.sidebar_feature_observe),
                onClick = onOpenObserve
            )
        }
    }
    }
}
