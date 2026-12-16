package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.remember
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.agent.domain.middleware.RequestMiddleware
import com.aharou.feature.settings.domain.model.ProviderType
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.ui.AppTextField
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight

@Composable
internal fun ProviderEditorOptionsGroup(
    expanded: Boolean,
    onToggle: () -> Unit,
    title: String = stringResource(R.string.provider_section_options),
    summary: String? = null,
    sectionId: String = "options",
    content: @Composable ColumnScope.() -> Unit
) {
    val state =
        stringResource(
            if (expanded) R.string.provider_detail_state_expanded else R.string.provider_detail_state_collapsed
        )
    SettingsGroup {
        SettingsRow(
            title = title,
            subtitle = summary,
            modifier = Modifier.heightIn(min = 48.dp)
                .testTag("provider_detail_section_$sectionId")
                .semantics { stateDescription = state }
                .clickable(role = Role.Button, onClick = onToggle),
            trailing = {
                Icon(
                    imageVector = if (expanded) FeatherIcons.ChevronDown else FeatherIcons.ChevronRight,
                    contentDescription = stringResource(
                        if (expanded) R.string.provider_section_collapse else R.string.provider_section_expand
                    )
                )
            }
        )
        if (expanded) {
            SettingsDivider()
            content()
        }
    }
}

@Composable
internal fun ProviderEditorSection(
    title: String,
    summary: String,
    sectionId: String = title,
    providerId: String = "",
    content: @Composable ColumnScope.() -> Unit
) {
    var expanded by rememberSaveable(providerId, sectionId) { mutableStateOf(false) }
    ProviderEditorOptionsGroup(
        expanded = expanded,
        onToggle = { expanded = !expanded },
        title = title,
        summary = summary,
        sectionId = sectionId,
        content = content
    )
}

@Composable
internal fun ProviderMiddlewareOptionsGroup(
    raw: String,
    onChange: (String) -> Unit,
    supported: Boolean,
    providerId: String = "",
    shortcutProtocol: ProviderType? = null,
    anthropicCacheBreakpoints: Boolean = false
) {
    var expanded by rememberSaveable(providerId) { mutableStateOf(false) }
    var parallelMenuOpen by rememberSaveable(providerId) { mutableStateOf(false) }
    val root = remember(raw) { runCatching { RequestMiddleware.shortcutRoot(raw) }.getOrNull() }
    ProviderEditorOptionsGroup(
        expanded = expanded,
        onToggle = { expanded = !expanded },
        title = stringResource(R.string.provider_section_middleware),
        sectionId = "middleware",
        summary = stringResource(if (supported) R.string.provider_section_middleware_summary else R.string
            .provider_section_middleware_unavailable)
    ) {
        if (supported) {
            Column {
                if (shortcutProtocol == ProviderType.ANTHROPIC) {
                    val checked = (root?.get("anthropicCacheOneHour") as? JsonPrimitive)?.booleanOrNull ?: false
                    SettingsRow(
                        title = stringResource(R.string.provider_cache_one_hour_title),
                        subtitle = stringResource(
                            if (anthropicCacheBreakpoints) R.string.provider_cache_one_hour_description
                            else R.string.provider_cache_one_hour_inactive_description
                        ),
                        modifier = Modifier.heightIn(min = 48.dp)
                            .testTag("provider_anthropic_cache_one_hour")
                            .toggleable(value = checked, enabled = root != null, role = Role.Switch) {
                                onChange(RequestMiddleware.patchShortcut(raw, "anthropicCacheOneHour", it))
                            },
                        trailing = { AppSwitch(checked, onCheckedChange = null, enabled = root != null) }
                    )
                    SettingsDivider()
                }
                if (shortcutProtocol == ProviderType.OPENAI) {
                    val selected = (root?.get("parallelToolCalls") as? JsonPrimitive)?.booleanOrNull
                    val choices = listOf(
                        null to stringResource(R.string.provider_parallel_tool_calls_default),
                        true to stringResource(R.string.provider_parallel_tool_calls_allow),
                        false to stringResource(R.string.provider_parallel_tool_calls_deny)
                    )
                    val selectedLabel = choices.first { it.first == selected }.second
                    Box(Modifier.fillMaxWidth()) {
                        SettingsRow(
                            title = stringResource(R.string.provider_parallel_tool_calls_title),
                            subtitle = selectedLabel,
                            modifier = Modifier.heightIn(min = 48.dp)
                                .testTag("provider_parallel_tool_calls")
                                .semantics { stateDescription = selectedLabel }
                                .clickable(enabled = root != null, role = Role.Button) { parallelMenuOpen = true },
                            trailing = { Icon(FeatherIcons.ChevronDown, contentDescription = null) }
                        )
                        DropdownMenu(expanded = parallelMenuOpen && root != null, onDismissRequest = {
                            parallelMenuOpen = false
                        }) {
                            choices.forEach { (value, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        onChange(RequestMiddleware.patchShortcut(raw, "parallelToolCalls", value))
                                        parallelMenuOpen = false
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                )
                            }
                        }
                    }
                    Text(
                        stringResource(R.string.provider_parallel_tool_calls_description),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                    SettingsDivider()
                }
                if (root == null && (shortcutProtocol == ProviderType.ANTHROPIC || shortcutProtocol ==
                    ProviderType.OPENAI)) {
                    Text(
                        stringResource(R.string.provider_middleware_shortcut_invalid),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
                AppTextField(
                    value = raw,
                    onValueChange = onChange,
                    label = stringResource(R.string.provider_middleware_json),
                    placeholder = stringResource(R.string.provider_middleware_placeholder),
                    singleLine = false,
                    minLines = 5,
                    maxLines = 12,
                    modifier = Modifier.heightIn(min = 120.dp)
                )
                androidx.compose.material3.Text(
                    text = stringResource(R.string.provider_middleware_help),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }
    }
}
