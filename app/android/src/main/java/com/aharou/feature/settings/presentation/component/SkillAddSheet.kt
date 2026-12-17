package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.SegmentedTabs
import com.aharou.feature.agent.domain.skill.SkillScope
import compose.icons.FeatherIcons
import compose.icons.feathericons.Archive
import compose.icons.feathericons.Download
import compose.icons.feathericons.Edit3
import compose.icons.feathericons.FileText

/** The caller owns the destination scope and all existing import/navigation callbacks. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun SkillAddSheet(
    scope: SkillScope,
    onScopeChange: (SkillScope) -> Unit,
    onManual: () -> Unit,
    onPickFile: () -> Unit,
    onPickZip: () -> Unit,
    onMarket: () -> Unit,
    onDismiss: () -> Unit
) {
    val scopes = listOf(SkillScope.GLOBAL, SkillScope.PROJECT)
    var choosing by remember { mutableStateOf(false) }
    val choose: (() -> Unit) -> Unit = { action ->
        if (!choosing) {
            choosing = true
            action()
        }
    }

    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.skills_add_sheet_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.skill_add_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SettingsGroupHeader(text = stringResource(R.string.skill_add_destination))
            SegmentedTabs(
                selected = scopes.indexOf(scope).coerceAtLeast(0),
                labels = listOf(
                    stringResource(R.string.skills_scope_global),
                    stringResource(R.string.skills_scope_project)
                ),
                onSelect = { onScopeChange(scopes[it]) },
                enabled = !choosing,
                modifier = Modifier.padding(vertical = Spacing.xs)
            )
            Text(
                text = stringResource(
                    if (scope == SkillScope.PROJECT) R.string.skill_add_scope_project_hint
                    else R.string.skill_add_scope_global_hint
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            SettingsGroupHeader(text = stringResource(R.string.skill_add_find_existing))
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Download,
                    title = stringResource(R.string.skills_add_from_market),
                    subtitle = stringResource(R.string.skill_add_market_hint),
                    enabled = !choosing,
                    modifier = Modifier.testTag("skill_add_source_market"),
                    onClick = { choose(onMarket) }
                )
            }
            SettingsGroupHeader(text = stringResource(R.string.skill_add_import_existing))
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.FileText,
                    title = stringResource(R.string.skills_add_from_file),
                    subtitle = stringResource(R.string.skills_add_from_file_desc),
                    enabled = !choosing,
                    modifier = Modifier.testTag("skill_add_source_file"),
                    onClick = { choose(onPickFile) }
                )
                SettingsDivider()
                SettingsRow(
                    icon = FeatherIcons.Archive,
                    title = stringResource(R.string.skills_add_from_zip),
                    subtitle = stringResource(R.string.skills_add_from_zip_desc),
                    enabled = !choosing,
                    modifier = Modifier.testTag("skill_add_source_zip"),
                    onClick = { choose(onPickZip) }
                )
            }
            SettingsGroupHeader(text = stringResource(R.string.skill_add_write_new))
            SettingsGroup {
                SettingsRow(
                    icon = FeatherIcons.Edit3,
                    title = stringResource(R.string.skills_add_manual),
                    subtitle = stringResource(R.string.skill_add_manual_hint),
                    enabled = !choosing,
                    modifier = Modifier.testTag("skill_add_source_manual"),
                    onClick = { choose(onManual) }
                )
            }
            if (choosing) {
                Text(
                    stringResource(R.string.skill_add_opening),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}
