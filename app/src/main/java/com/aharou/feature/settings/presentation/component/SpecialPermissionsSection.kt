package com.aharou.feature.settings.presentation.component

import android.content.ClipData
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.config.TeamEditCapability
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class SpecialPermissionsViewModel @Inject constructor(private val workspaces: WorkspaceRepository) : ViewModel() {
    val address = TeamEditCapability.address
    val fullFailure = kotlinx.coroutines.flow.MutableStateFlow(false)
    private val fullRequests = kotlinx.coroutines.channels.Channel<Boolean>(
        kotlinx.coroutines.channels.Channel.CONFLATED
    )
    init {
        viewModelScope.launch(Dispatchers.IO) {
            for (enabled in fullRequests) {
                try { com.aharou.core.config.FullAccessCapability.setEnabled(enabled); fullFailure.value = false }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (_: Exception) { fullFailure.value = true }
            }
        }
    }
    fun toggleFull(enabled: Boolean) { fullRequests.trySend(enabled) }
    fun toggleBuiltin(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        com.aharou.core.config.BuiltinSkillEditCapability.setEnabled(enabled)
    }
    fun toggle(enabled: Boolean) = viewModelScope.launch(Dispatchers.IO) {
        if (enabled) TeamEditCapability.issue(workspaces.currentPath()) else TeamEditCapability.revoke()
    }
}

@Composable
internal fun SpecialPermissionsSection(
    onOpen: (SettingsSection) -> Unit,
    viewModel: SpecialPermissionsViewModel = hiltViewModel()
) {
    val address by viewModel.address.collectAsStateWithLifecycle()
    val builtinEditing by com.aharou.core.config.BuiltinSkillEditCapability.enabled.collectAsStateWithLifecycle()
    val fullAccess by com.aharou.core.config.FullAccessCapability.enabled.collectAsStateWithLifecycle()
    val saveFailed by viewModel.fullFailure.collectAsStateWithLifecycle()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.lg)
    ) {
        SettingsGroup {
            SettingsRow(title = stringResource(R.string.vd_settings_title), onClick = {
                onOpen(SettingsSection.ShadowScreen)
            })
            SettingsDivider()
            SettingsRow(title = stringResource(R.string.config_audit_title), onClick = {
                onOpen(SettingsSection.ConfigAudit)
            })
            SettingsDivider()
            SettingsRow(title = stringResource(R.string.settings_app_permissions), onClick = {
                onOpen(SettingsSection.AppPermissions)
            })
        }
        if (saveFailed) Text(stringResource(R.string.permission_save_failed), color = MaterialTheme.colorScheme.error)
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.full_access_title),
                subtitle = stringResource(R.string.full_access_scope),
                trailing = { AppSwitch(checked = fullAccess, onCheckedChange = viewModel::toggleFull) })
        }
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.builtin_skill_edit_title),
                subtitle = stringResource(R.string.builtin_skill_edit_scope),
                trailing = { AppSwitch(checked = builtinEditing, onCheckedChange = { viewModel.toggleBuiltin(it) }) })
        }
        SettingsGroup {
            SettingsRow(
                title = stringResource(R.string.team_capability_title),
                subtitle = stringResource(R.string.team_capability_scope),
                trailing = { AppSwitch(checked = address != null, onCheckedChange = { viewModel.toggle(it) }) })
            if (address != null) {
                Column(Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(stringResource(R.string.team_capability_usage), style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = {
                        val command = "config action=get path=" + address
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("config", command)))
                        }
                    }) { Text(stringResource(R.string.team_capability_copy)) }
                    Text(address.orEmpty(), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
