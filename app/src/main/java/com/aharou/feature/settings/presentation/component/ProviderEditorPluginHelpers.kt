package com.aharou.feature.settings.presentation.component

import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.ui.SelectionAction
import com.aharou.core.theme.Spacing
import com.aharou.feature.onboarding.domain.OnboardingStep
import com.aharou.feature.onboarding.presentation.onboardingTarget
import compose.icons.FeatherIcons
import compose.icons.feathericons.DownloadCloud
import compose.icons.feathericons.Play
import compose.icons.feathericons.Trash2
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon

@Composable
internal fun pluginProviderLabel(
    reference: String?,
    providers: List<com.aharou.feature.plugin.runtime.HostPluginRuntime.PluginProvider>,
): String? = reference?.let { value ->
    providers.firstOrNull { "${it.pluginId}:${it.id}" == value }?.let { "${it.name} · ${it.pluginId}" }
        ?: stringResource(R.string.provider_plugin_unavailable)
}

@Composable
internal fun ProviderModelSelectionActions(
    pluginProviderSelected: Boolean,
    onBatchTest: () -> Unit,
    onBatchDelete: () -> Unit,
): List<SelectionAction> = buildList {
    if (!pluginProviderSelected) add(SelectionAction(
        icon = FeatherIcons.Play,
        label = stringResource(R.string.provider_models_batch_test),
        onClick = onBatchTest,
    ))
    add(SelectionAction(
        icon = FeatherIcons.Trash2,
        label = stringResource(R.string.provider_models_batch_delete),
        onClick = onBatchDelete,
        destructive = true,
    ))
}

@Composable
internal fun ProviderModelCatalogActions(
    pluginProviderSelected: Boolean,
    onFetch: () -> Unit,
    onLocalScan: (String) -> Unit,
) {
    if (pluginProviderSelected) return
    TextButton(
        onClick = onFetch,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
        modifier = Modifier.onboardingTarget(OnboardingStep.PROVIDER_FETCH_MODELS),
    ) {
        Icon(FeatherIcons.DownloadCloud, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(Spacing.xs))
        Text(stringResource(R.string.provider_fetch_models))
    }
    LocalScanAction(onPick = onLocalScan)
}
