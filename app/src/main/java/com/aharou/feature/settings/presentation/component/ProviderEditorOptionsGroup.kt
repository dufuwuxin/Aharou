package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.clickable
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
    val state = stringResource(if (expanded) R.string.provider_detail_state_expanded else R.string.provider_detail_state_collapsed)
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
                    contentDescription = stringResource(if (expanded) R.string.provider_section_collapse else R.string.provider_section_expand)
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
    providerId: String = ""
) {
    var expanded by rememberSaveable(providerId) { mutableStateOf(false) }
    ProviderEditorOptionsGroup(
        expanded = expanded,
        onToggle = { expanded = !expanded },
        title = stringResource(R.string.provider_section_middleware),
        sectionId = "middleware",
        summary = stringResource(if (supported) R.string.provider_section_middleware_summary else R.string.provider_section_middleware_unavailable)
    ) {
        if (supported) {
            Column {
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
