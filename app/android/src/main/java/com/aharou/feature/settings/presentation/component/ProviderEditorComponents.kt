package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import com.aharou.feature.settings.domain.model.KeyRotationStrategy
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.res.stringResource
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ProviderType

@Composable
internal fun ProviderEditorTitle(name: String, type: ProviderType) {
    Column {
        Text(
            text = name.ifBlank { stringResource(R.string.provider_add) },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium
        )
        Text(
            text = providerTypeLabel(type),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun ProviderConnectionSummary(provider: AIProviderConfig, modifier: Modifier = Modifier) {
    val model = provider.effectiveModel.ifBlank { stringResource(R.string.provider_detail_no_model) }
    val limit = if (provider.maxConcurrentRequests > 0) {
        stringResource(R.string.provider_detail_limit_count, provider.maxConcurrentRequests)
    } else {
        stringResource(R.string.provider_detail_limit_unlimited)
    }
    val proxy =
        stringResource(
            if (provider.proxyEnabled) R.string.provider_detail_proxy_custom else R.string.provider_detail_proxy_global
        )
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Text(
            text = stringResource(R.string.provider_detail_current_model, model),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("provider_detail_model_summary_${provider.id}")
        )
        Text(
            text = stringResource(R.string.provider_detail_runtime_summary, limit, proxy),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("provider_detail_runtime_summary_${provider.id}")
        )
    }
}

@Composable
internal fun ProviderDetailOverview(
    config: AIProviderConfig,
    accountManaged: Boolean,
    onOpenModels: () -> Unit,
    onEnabledChange: (Boolean) -> Unit
) {
    val enabledLabel = stringResource(R.string.common_enabled)
    val source = when {
        config.pluginProviderRef != null -> stringResource(R.string.provider_detail_source_plugin)
        accountManaged -> stringResource(R.string.provider_detail_source_account)
        config.multiKeyEnabled -> stringResource(
            R.string.provider_detail_source_multi_key,
            config.apiKeys.count {
                it.value.isNotBlank()
            }
        )
        else -> stringResource(R.string.provider_detail_source_builtin, providerTypeLabel(config.type))
    }
    val model = config.effectiveModel.ifBlank { stringResource(R.string.provider_detail_no_model) }
    SettingsGroup(modifier = Modifier.testTag("provider_detail_overview")) {
        SettingsRow(
            title = enabledLabel,
            subtitle = stringResource(R.string.provider_detail_enabled_hint),
            trailing = {
                AppSwitch(
                    checked = config.isEnabled,
                    onCheckedChange = onEnabledChange,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .testTag("provider_detail_enabled").semantics { contentDescription = enabledLabel }
                )
            }
        )
        SettingsDivider()
        SettingsRow(title = stringResource(R.string.provider_detail_source), subtitle = source)
        SettingsDivider()
        SettingsRow(
            title = stringResource(R.string.provider_detail_models, config.models.size),
            subtitle = stringResource(R.string.provider_detail_current_model, model),
            onClick = onOpenModels,
            modifier = Modifier.testTag("provider_detail_models")
        )
    }
}

/** 自定义供应商图标：相册选图 / 填图片链接 / 恢复默认。 */
@Composable
internal fun ProviderIconDialog(
    currentIcon: String,
    onPickGallery: () -> Unit,
    onConfirmLink: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    var link by remember(currentIcon) {
        mutableStateOf(if (currentIcon.startsWith("http")) currentIcon else "")
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.provider_custom_icon)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    text = stringResource(R.string.provider_custom_icon_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = onPickGallery, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.provider_custom_icon_pick))
                }
                AppTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = stringResource(R.string.provider_custom_icon_url)
                )
                if (currentIcon.isNotBlank()) {
                    TextButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.provider_custom_icon_reset))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirmLink(link.trim()) }, enabled = link.isNotBlank()) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/** 分组内输入行：全宽 AppTextField，可选密文转换与尾随操作。 */
@Composable
internal fun ProviderTextFieldRow(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardType: KeyboardType = KeyboardType.Text,
    trailing: (@Composable () -> Unit)? = null
) {
    AppTextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        placeholder = if (placeholder.isNotBlank()) placeholder else null,
        singleLine = true,
        visualTransformation = visualTransformation,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        trailingIcon = trailing,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = Spacing.xs)
    )
}

/** 分组内开关行：标题 + 可选副标题 + 右侧 Switch。 */
@Composable
internal fun ProviderSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.lg, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        AppSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 提供商类型选择底部弹窗，样式与主题选择弹窗一致。 */

@Composable
internal fun keyRotationStrategyLabel(strategy: KeyRotationStrategy): String = stringResource(
    when (strategy) {
        KeyRotationStrategy.SEQUENTIAL -> R.string.provider_multi_key_strategy_sequential
        KeyRotationStrategy.ROUND_ROBIN -> R.string.provider_multi_key_strategy_round_robin
    }
)

/**
 * 多 Key 管理子页：Key 列表增删 + 取用策略 + 切换状态码 + 冷却时长。
 * 与代理页同一模式——就地渲染的内嵌页，改动写回编辑器状态，随提供商一起保存。
 */
