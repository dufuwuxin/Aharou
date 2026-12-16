package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.feature.onboarding.domain.OnboardingStep
import com.aharou.feature.onboarding.presentation.onboardingTarget
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.settings.presentation.RulesViewModel
import com.aharou.feature.settings.presentation.TerminalCleanupSettingsViewModel
import com.aharou.feature.terminal.data.repository.TerminalSettings
import compose.icons.FeatherIcons
import compose.icons.feathericons.BarChart2
import compose.icons.feathericons.BookOpen
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Eye
import compose.icons.feathericons.FileText
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Info
import compose.icons.feathericons.Key
import compose.icons.feathericons.Lock
import compose.icons.feathericons.Monitor
import compose.icons.feathericons.Tool
import compose.icons.feathericons.Sun
import compose.icons.feathericons.PieChart
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Save
import compose.icons.feathericons.Server
import compose.icons.feathericons.Smartphone
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Sliders
import compose.icons.feathericons.Smile
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Zap
import compose.icons.feathericons.Users

/**
 * 设置首页六个分组各自的内容页。
 *
 * 首页按配置、助手、通用、权限与后台、更多分组，
 * 点进去才是组里的各项。每一页都是「一个分组标题 + 一张卡片」的形态。
 */

@Composable
internal fun SettingsAharouRows(onOpen: (SettingsSection) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Clock,
                title = stringResource(SettingsSection.SpecialPermissions.titleRes),
                onClick = { onOpen(SettingsSection.SpecialPermissions) }
            )

        }
    }}

@Composable
internal fun SettingsGeneralRows(
    terminalSettings: TerminalSettings,
    onOpenTheme: () -> Unit,
    onOpenTerminalSettings: () -> Unit,
    onOpen: (SettingsSection) -> Unit,
    cleanupViewModel: TerminalCleanupSettingsViewModel = hiltViewModel()
) {
    val autoCloseAgentTabs by cleanupViewModel.autoCloseFinishedAgentTabs.collectAsStateWithLifecycle()
    Column(
        modifier = Modifier
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Sliders,
                title = stringResource(SettingsSection.General.titleRes),
                onClick = { onOpen(SettingsSection.General) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Sun,
                title = stringResource(R.string.settings_theme_title),
                onClick = onOpenTheme,
                trailing = {
                    val colorLabel = stringResource(R.string.skin_xiaocheng)
                    Text(
                        text = "${stringResource(R.string.theme_light)} · $colorLabel",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Terminal,
                title = stringResource(R.string.terminal_settings_title),
                onClick = onOpenTerminalSettings,
                trailing = {
                    Text(
                        text = stringResource(terminalSettings.theme.nameRes),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Clock,
                title = stringResource(R.string.settings_auto_close_agent_tabs_title),
                subtitle = stringResource(R.string.settings_auto_close_agent_tabs_subtitle),
                trailing = {
                    AppSwitch(
                        checked = autoCloseAgentTabs,
                        onCheckedChange = { cleanupViewModel.setAutoCloseFinishedAgentTabs(it) }
                    )
                }
            )

        }
    }
}

@Composable
internal fun SettingsPermissionsRows(onOpen: (SettingsSection) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Eye,
                title = stringResource(SettingsSection.Accessibility.titleRes),
                onClick = { onOpen(SettingsSection.Accessibility) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.RefreshCw,
                title = stringResource(SettingsSection.BackgroundRun.titleRes),
                onClick = { onOpen(SettingsSection.BackgroundRun) }
            )
        }
    }
}

@Composable
internal fun SettingsMoreRows(onOpen: (SettingsSection) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.HardDrive,
                title = stringResource(SettingsSection.Container.titleRes),
                onClick = { onOpen(SettingsSection.Container) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Globe,
                title = stringResource(SettingsSection.Proxy.titleRes),
                onClick = { onOpen(SettingsSection.Proxy) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.FileText,
                title = stringResource(SettingsSection.Log.titleRes),
                onClick = { onOpen(SettingsSection.Log) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Users,
                title = stringResource(SettingsSection.Experiments.titleRes),
                onClick = { onOpen(SettingsSection.Experiments) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.PieChart,
                title = stringResource(SettingsSection.Storage.titleRes),
                onClick = { onOpen(SettingsSection.Storage) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.BarChart2,
                title = stringResource(SettingsSection.TokenStats.titleRes),
                onClick = { onOpen(SettingsSection.TokenStats) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Save,
                title = stringResource(SettingsSection.Backup.titleRes),
                onClick = { onOpen(SettingsSection.Backup) }
            )
        }
    }
}
