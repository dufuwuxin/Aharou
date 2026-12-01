package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.res.stringResource
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppTextField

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
