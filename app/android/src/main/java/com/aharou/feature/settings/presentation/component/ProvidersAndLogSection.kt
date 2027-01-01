package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.SwipeToDeleteRow
import com.aharou.feature.settings.domain.model.AIProviderConfig
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import androidx.compose.ui.res.stringResource
import com.aharou.R

/**
 * 提供商卡片：上行品牌 logo + 名称/类型/模型数量 + 启用开关 + 编辑入口，
 * 下方细分隔线接当前模型/并发/代理摘要；整卡是一个左滑删除、点击进入编辑的单元。
 * 长按左侧信息区域可调整顺序。
 */
@Composable
fun ProviderItem(
    provider: AIProviderConfig,
    isCurrent: Boolean,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    dragModifier: Modifier = Modifier
) {
    val sortDescription = stringResource(R.string.provider_sort_long_press)
    val fallbackName = stringResource(R.string.provider_add)
    val toggleTarget = provider.name.ifBlank { provider.baseUrl.ifBlank { fallbackName } }
    val toggleLabel = stringResource(R.string.provider_library_toggle, toggleTarget)

    SwipeToDeleteRow(
        onDelete = onDelete,
        onClick = onEdit
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .then(dragModifier)
                        .semantics {
                            contentDescription = sortDescription
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 左侧品牌 logo 容器
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .background(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(8.dp)
                            )
                    ) {
                        ProviderLogoIcon(
                            provider = provider,
                            size = 22.dp,
                            modifier = Modifier.size(22.dp).align(Alignment.Center)
                        )
                    }

                    Spacer(modifier = Modifier.width(Spacing.md))

                    // 中间：名称 / 类型 + 模型数量
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = provider.name,
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth()
                        )

                        if (isCurrent) {
                            Text(
                                text = stringResource(R.string.provider_library_current),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.semanticColors.onWarningContainer,
                                modifier = Modifier
                                    .background(
                                        MaterialTheme.semanticColors.warningContainer,
                                        RoundedCornerShape(4.dp)
                                    )
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(Spacing.xs))

                        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                            McpPill(
                                text = providerTypeLabel(provider.type),
                                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                backgroundColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                            )
                            McpPill(
                                text = stringResource(R.string.provider_models_count_tag, provider.models.size),
                                textColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                backgroundColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(Spacing.sm))

                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .toggleable(
                            value = provider.isEnabled,
                            role = Role.Switch,
                            onValueChange = onEnabledChange,
                        )
                        .testTag("provider_enabled_${provider.id}")
                        .semantics { contentDescription = toggleLabel },
                    contentAlignment = Alignment.Center,
                ) {
                    AppSwitch(checked = provider.isEnabled, onCheckedChange = null)
                }
                Spacer(Modifier.width(Spacing.xs))
                Icon(
                    imageVector = FeatherIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.semanticColors.subtleText,
                    modifier = Modifier.size(18.dp)
                )
            }
            SettingsDivider()
            ProviderConnectionSummary(provider)
        }
    }
}
