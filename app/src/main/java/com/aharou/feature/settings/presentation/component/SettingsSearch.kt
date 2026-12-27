package com.aharou.feature.settings.presentation.component

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.aharou.R
import com.aharou.core.theme.Spacing

internal data class SettingsSearchAction(
    @param:StringRes val titleRes: Int,
    val aliases: List<String> = emptyList(),
    val onClick: () -> Unit,
)

/** 仅包含设置首页和 AI 配置组中的稳定一级设置目的地。 */
internal data class SettingsSearchDestination(
    val section: SettingsSection,
    @param:StringRes val titleRes: Int,
    val aliases: List<String> = emptyList(),
)

/** 当前调用页的索引事实源；也供点击时复核目标仍属于当前 scope。 */
internal fun settingsSearchDestinations(menuGroups: List<SettingsSection>): List<SettingsSection> = when {
    menuGroups.isEmpty() -> listOf(
        SettingsSection.SpecialPermissions,
        SettingsSection.General,
        SettingsSection.Theme,
        SettingsSection.Terminal,
        SettingsSection.Accessibility,
        SettingsSection.BackgroundRun,
        SettingsSection.Container,
        SettingsSection.Proxy,
        SettingsSection.Log,
        SettingsSection.Experiments,
        SettingsSection.Storage,
        SettingsSection.TokenStats,
        SettingsSection.Backup,
    )
    menuGroups == listOf(SettingsSection.AiGroup) -> listOf(
        SettingsSection.Providers,
        SettingsSection.DefaultModels,
        SettingsSection.Plugins,
        SettingsSection.Connectors,
        SettingsSection.Vault,
        SettingsSection.Memory,
        SettingsSection.Skills,
        SettingsSection.SubAgents,
        SettingsSection.Teams,
        SettingsSection.Tools,
    )
    else -> emptyList()
}

private fun SettingsSection.searchAliases(): List<String> = when (this) {
    SettingsSection.Providers -> listOf("api", "模型服务")
    SettingsSection.DefaultModels -> listOf("default model", "默认模型")
    SettingsSection.Plugins -> listOf("plugin")
    SettingsSection.Connectors -> listOf("mcp", "connector")
    SettingsSection.Vault -> listOf("secrets", "密钥")
    SettingsSection.Memory -> listOf("memory", "上下文", "context")
    SettingsSection.Skills -> listOf("skill")
    SettingsSection.SubAgents -> listOf("subagents", "子代理")
    SettingsSection.Teams -> listOf("team", "成员与团队", "团队")
    SettingsSection.Tools -> listOf("tools", "工具与 mcp", "工具与MCP")
    SettingsSection.SpecialPermissions -> listOf("special permissions", "授权")
    SettingsSection.General -> listOf("preferences", "偏好", "上下文分层管理", "压缩")
    SettingsSection.Theme -> listOf("appearance", "外观")
    SettingsSection.Terminal -> listOf("shell")
    SettingsSection.Accessibility -> listOf("a11y")
    SettingsSection.BackgroundRun -> listOf("background", "后台")
    SettingsSection.Container -> listOf("linux", "proot")
    SettingsSection.Proxy -> listOf("network", "代理")
    SettingsSection.Log -> listOf("logs", "日志")
    SettingsSection.Experiments -> listOf("experimental", "实验")
    SettingsSection.Storage -> listOf("disk", "存储")
    SettingsSection.TokenStats -> listOf("tokens", "token")
    SettingsSection.Backup -> listOf("export", "备份")
    else -> emptyList()
}

internal fun settingsSearchIndex(menuGroups: List<SettingsSection>): List<SettingsSearchDestination> =
    settingsSearchDestinations(menuGroups).map { section ->
        SettingsSearchDestination(section, section.titleRes, section.searchAliases())
    }

internal fun filterSettingsDestinations(
    query: String,
    destinations: List<SettingsSection>,
    title: (SettingsSection) -> String,
    aliases: (SettingsSection) -> List<String> = SettingsSection::searchAliases,
): List<SettingsSection> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return emptyList()
    return destinations.distinct().filter { section ->
        sequenceOf(title(section), *aliases(section).toTypedArray())
            .any { it.lowercase().contains(needle) }
    }
}

internal fun openVisibleSettingsDestination(
    menuGroups: List<SettingsSection>,
    target: SettingsSection,
    openSection: (SettingsSection) -> Unit,
) {
    if (target in settingsSearchDestinations(menuGroups)) openSection(target)
}

@Composable
internal fun SettingsQuickSearch(
    menuGroups: List<SettingsSection>,
    query: String,
    onQueryChange: (String) -> Unit,
    openSection: (SettingsSection) -> Unit,
    contentScrollState: ScrollState = rememberScrollState(),
    extraActions: List<SettingsSearchAction> = emptyList(),
    content: @Composable () -> Unit,
) {
    val index = settingsSearchIndex(menuGroups)
    val titles = index.associate { destination ->
        destination.section to stringResource(destination.titleRes)
    }
    val aliases = index.associate { destination -> destination.section to destination.aliases }
    val matches = filterSettingsDestinations(query, index.map { it.section },
        title = { section -> titles.getValue(section) },
        aliases = { section -> aliases.getValue(section) },
    )
    val actionTitles = extraActions.associateWith { action -> stringResource(action.titleRes) }
    val actionMatches = extraActions.filter { action ->
        val needle = query.trim().lowercase()
        needle.isNotEmpty() && sequenceOf(actionTitles.getValue(action), *action.aliases.toTypedArray())
            .any { it.lowercase().contains(needle) }
    }
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm),
    ) {
        ModelSearchField(
            query = query,
            onQueryChange = onQueryChange,
            placeholder = stringResource(R.string.settings_search_placeholder),
        )
        if (query.isBlank()) {
            Text(
                text = stringResource(R.string.settings_search_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.lg),
            )
            Box(modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(contentScrollState)) { content() }
        } else if (matches.isEmpty() && actionMatches.isEmpty()) {
            Text(
                text = stringResource(R.string.settings_search_no_results),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = Spacing.lg),
            )
        } else {
            Box(modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                SettingsGroup {
                    var hasPrevious = false
                    matches.forEach { section ->
                        if (hasPrevious) SettingsDivider()
                        SettingsRow(
                            title = stringResource(section.titleRes),
                            onClick = { openVisibleSettingsDestination(menuGroups, section, openSection) },
                        )
                        hasPrevious = true
                    }
                    actionMatches.forEach { action ->
                        if (hasPrevious) SettingsDivider()
                        SettingsRow(title = actionTitles.getValue(action), onClick = action.onClick)
                        hasPrevious = true
                    }
                }
            }
        }
    }
}
