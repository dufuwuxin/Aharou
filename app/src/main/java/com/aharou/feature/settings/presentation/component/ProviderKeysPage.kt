package com.aharou.feature.settings.presentation.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.settings.domain.model.KeyRotationStrategy
import com.aharou.feature.settings.domain.model.MAX_KEY_WEIGHT
import com.aharou.feature.settings.domain.model.ProviderKey
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowDown
import compose.icons.feathericons.ArrowUp
import compose.icons.feathericons.Check
import compose.icons.feathericons.Eye
import compose.icons.feathericons.EyeOff
import compose.icons.feathericons.Minus
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Trash2

@Composable
internal fun ProviderKeyPoolCard(
    enabled: Boolean,
    keys: List<ProviderKey>,
    strategy: KeyRotationStrategy,
    onEnabledChange: (Boolean) -> Unit,
    onManage: () -> Unit
) {
    SettingsGroup {
        SettingsRow(
            title = stringResource(R.string.provider_multi_key_title),
            subtitle = stringResource(R.string.provider_multi_key_subtitle),
            onClick = { onEnabledChange(!enabled) },
            trailing = {
                AppSwitch(
                    checked = enabled,
                    onCheckedChange = { onEnabledChange(it) },
                    modifier = Modifier.size(48.dp)
                )
            }
        )
        if (enabled) {
            SettingsDivider()
            if (keys.isEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.provider_multi_key_empty),
                    onClick = onManage
                )
            } else {
                keys.forEachIndexed { index, key ->
                    SettingsRow(
                        title = stringResource(R.string.provider_multi_key_item, index + 1),
                        subtitle = key.value.maskedKeyPreview().takeIf(String::isNotBlank),
                        onClick = onManage
                    )
                    if (index != keys.lastIndex) SettingsDivider()
                }
            }
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.provider_multi_key_manage),
                subtitle = stringResource(
                    R.string.provider_multi_key_summary,
                    keys.count { it.value.isNotBlank() },
                    stringResource(
                        when (strategy) {
                            KeyRotationStrategy.SEQUENTIAL -> R.string.provider_multi_key_strategy_sequential
                            KeyRotationStrategy.ROUND_ROBIN -> R.string.provider_multi_key_strategy_round_robin
                        }
                    )
                ),
                onClick = onManage
            )
        }
    }
}

@Composable
internal fun ProviderKeysSettingsSection(
    keys: MutableList<ProviderKey>,
    strategy: KeyRotationStrategy,
    cooldownMinutes: Int,
    switchStatusCodes: String,
    onSetStrategy: (KeyRotationStrategy) -> Unit,
    onSetCooldownMinutes: (Int) -> Unit,
    onSetSwitchStatusCodes: (String) -> Unit
) {
    val rowIds = remember(keys) { mutableStateListOf<Int>().apply { keys.indices.forEach(::add) } }
    var nextRowId by remember(keys) { mutableIntStateOf(keys.size) }
    var expandedIds by remember(keys) { mutableStateOf(emptySet<Int>()) }

    fun addKey() {
        val rowId = nextRowId++
        keys.add(ProviderKey(""))
        rowIds.add(rowId)
        expandedIds = expandedIds + rowId
    }

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        SettingsGroupHeader(text = stringResource(R.string.provider_multi_key_list))
        SettingsGroup {
            if (keys.isEmpty()) {
                SettingsRow(
                    title = stringResource(R.string.provider_multi_key_empty),
                    onClick = ::addKey
                )
            } else {
                keys.indices.forEach { index ->
                    val rowId = rowIds[index]
                    if (index > 0) SettingsDivider()
                    ProviderKeyEditorRow(
                        index = index,
                        key = keys[index],
                        expanded = rowId in expandedIds,
                        canMoveUp = index > 0,
                        canMoveDown = index < keys.lastIndex,
                        onToggleExpanded = {
                            expandedIds = if (rowId in expandedIds) expandedIds - rowId else expandedIds + rowId
                        },
                        onMove = { target ->
                            if (target in keys.indices && target != index) {
                                keys.add(target, keys.removeAt(index))
                                rowIds.add(target, rowIds.removeAt(index))
                            }
                        },
                        onRemove = {
                            keys.removeAt(index)
                            rowIds.removeAt(index)
                            expandedIds = expandedIds - rowId
                        },
                        onValueChange = { keys[index] = keys[index].copy(value = it) },
                        onWeightChange = { keys[index] = keys[index].copy(weight = it) }
                    )
                }
            }
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Plus,
                title = stringResource(R.string.provider_multi_key_add),
                onClick = ::addKey
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.provider_multi_key_strategy))
        SettingsGroup {
            KeyRotationStrategy.entries.forEachIndexed { index, item ->
                if (index > 0) SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = keyRotationStrategyLabel(item),
                    subtitle = stringResource(
                        when (item) {
                            KeyRotationStrategy.SEQUENTIAL -> R.string.provider_multi_key_strategy_sequential_desc
                            KeyRotationStrategy.ROUND_ROBIN -> R.string.provider_multi_key_strategy_round_robin_desc
                        }
                    ),
                    onClick = { onSetStrategy(item) },
                    trailing = {
                        if (item == strategy) {
                            Icon(
                                imageVector = FeatherIcons.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                )
            }
        }

        SettingsGroupHeader(text = stringResource(R.string.provider_multi_key_failover))
        SettingsGroup {
            ProviderTextFieldRow(
                label = stringResource(R.string.provider_multi_key_status_codes),
                value = switchStatusCodes,
                onValueChange = { input -> onSetSwitchStatusCodes(input.filter { it.isDigit() || it == ',' }) },
                placeholder = stringResource(R.string.provider_multi_key_status_codes_hint)
            )
            SettingsDivider()
            KeyCooldownRow(
                cooldownMinutes = cooldownMinutes,
                onDecrease = { onSetCooldownMinutes((cooldownMinutes - 1).coerceAtLeast(0)) },
                onIncrease = { onSetCooldownMinutes((cooldownMinutes + 1).coerceAtMost(maximumValue = 120)) }
            )
        }
    }
}

@Composable
private fun ProviderKeyEditorRow(
    index: Int,
    key: ProviderKey,
    expanded: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onToggleExpanded: () -> Unit,
    onMove: (Int) -> Unit,
    onRemove: () -> Unit,
    onValueChange: (String) -> Unit,
    onWeightChange: (Int) -> Unit
) {
    var valueVisible by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.sm, vertical = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onToggleExpanded)
                .padding(vertical = Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.provider_multi_key_item, index + 1),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = key.value.maskedKeyPreview(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(onClick = { onMove(index - 1) }, enabled = canMoveUp, modifier = Modifier.size(48.dp)) {
            Icon(FeatherIcons.ArrowUp, contentDescription = stringResource(R.string.provider_fallback_move_up))
        }
        IconButton(onClick = { onMove(index + 1) }, enabled = canMoveDown, modifier = Modifier.size(48.dp)) {
            Icon(FeatherIcons.ArrowDown, contentDescription = stringResource(R.string.provider_fallback_move_down))
        }
        IconButton(onClick = onRemove, modifier = Modifier.size(48.dp)) {
            Icon(FeatherIcons.Trash2, contentDescription = stringResource(R.string.common_delete))
        }
    }
    AnimatedVisibility(visible = expanded) {
        Column(modifier = Modifier.padding(bottom = Spacing.md)) {
            ProviderTextFieldRow(
                label = stringResource(R.string.provider_api_key),
                value = key.value,
                onValueChange = onValueChange,
                visualTransformation = if (valueVisible) VisualTransformation.None else PasswordVisualTransformation(),
                trailing = {
                    IconButton(onClick = { valueVisible = !valueVisible }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            imageVector = if (valueVisible) FeatherIcons.EyeOff else FeatherIcons.Eye,
                            contentDescription = stringResource(
                                if (valueVisible) R.string.provider_hide_api_key else R.string.provider_show_api_key
                            ),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            )
            ProviderTextFieldRow(
                label = stringResource(R.string.provider_multi_key_weight),
                value = key.weight.toString(),
                onValueChange = { input ->
                    onWeightChange(
                        input.filter { it.isDigit() }.take(n = 7).toIntOrNull()?.coerceAtMost(MAX_KEY_WEIGHT) ?: 0
                    )
                },
                keyboardType = KeyboardType.Number
            )
            Text(
                text = stringResource(R.string.provider_multi_key_weight_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = Spacing.lg, end = Spacing.lg, bottom = Spacing.md)
            )
        }
    }
}

@Composable
private fun KeyCooldownRow(
    cooldownMinutes: Int,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Spacing.lg, end = Spacing.sm, top = Spacing.md, bottom = Spacing.md),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.provider_multi_key_cooldown),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = stringResource(R.string.provider_multi_key_cooldown_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        IconButton(onClick = onDecrease, modifier = Modifier.size(48.dp)) {
            Icon(FeatherIcons.Minus, contentDescription = null, modifier = Modifier.size(16.dp))
        }
        Text(
            text = if (cooldownMinutes <= 0) {
                stringResource(R.string.provider_multi_key_cooldown_off)
            } else {
                stringResource(R.string.provider_multi_key_cooldown_value, cooldownMinutes)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.xs)
        )
        IconButton(onClick = onIncrease, modifier = Modifier.size(48.dp)) {
            Icon(FeatherIcons.Plus, contentDescription = null, modifier = Modifier.size(16.dp))
        }
    }
}

private fun String.maskedKeyPreview(): String = when {
    isBlank() -> ""
    length <= 8 -> "******"
    else -> "${take(2)}*****..."
}
