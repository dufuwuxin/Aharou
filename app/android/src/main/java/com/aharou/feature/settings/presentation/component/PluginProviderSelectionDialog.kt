package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.plugin.runtime.HostPluginRuntime

@Composable
internal fun PluginProviderSelectionDialog(
    providers: List<HostPluginRuntime.PluginProvider>,
    onDismiss: () -> Unit,
    onSelectBuiltin: () -> Unit,
    onSelectPlugin: (HostPluginRuntime.PluginProvider) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.provider_plugin_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 280.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                TextButton(onClick = onSelectBuiltin) { Text(stringResource(R.string.provider_plugin_builtin)) }
                providers.forEach { provider ->
                    TextButton(onClick = { onSelectPlugin(provider) }) {
                        Column(horizontalAlignment = Alignment.Start) {
                            Text(provider.name)
                            Text(
                                stringResource(
                                    R.string.provider_plugin_model_count,
                                    provider.pluginId,
                                    provider.models.size
                                ),
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_ok)) }
        }
    )
}
