package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.layout.imePadding
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.theme.Spacing
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.feature.agent.domain.tool.script.ScriptToolType
import com.aharou.feature.agent.domain.tool.script.ScriptToolDefinition
import com.aharou.feature.agent.domain.tool.script.ScriptToolManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

@HiltViewModel
class ScriptToolsViewModel @Inject constructor(private val manager: ScriptToolManager) : ViewModel() {
    val definitions = manager.definitions
    private val mutableError = MutableStateFlow(false)
    val error = mutableError.asStateFlow()
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()

    fun change(action: () -> Unit, onSuccess: () -> Unit = {}) {
        if (mutableBusy.value) return
        mutableBusy.value = true
        mutableError.value = false
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                onSuccess()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutableError.value = true
            } finally {
                mutableBusy.value = false
            }
        }
    }

    fun save(oldName: String?, name: String, description: String, command: String, enabled: Boolean,
        type: ScriptToolType, timeoutSeconds: Int, outputLimit: Int, templateMode: Boolean,
        onSuccess: () -> Unit) = change({
        val existing = oldName?.let { old -> manager.definitions.value.firstOrNull { it.name == old } }
        val parameters = if (templateMode) {
            ScriptToolDefinition.reconcileTemplateParameters(existing, command)
        } else emptyList()
        val definition = ScriptToolDefinition(name, description, command, enabled, type, timeoutSeconds, outputLimit,
            templateMode, parameters)
        if (oldName == null) manager.add(definition) else manager.update(oldName, definition)
    }, onSuccess)

    fun toggle(name: String, enabled: Boolean) = change({ manager.setEnabled(name, enabled) })
    fun remove(name: String) = change({ manager.remove(name) })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScriptToolsSection(
    createRequested: Boolean,
    onCreateHandled: () -> Unit,
    viewModel: ScriptToolsViewModel = hiltViewModel(),
    embedded: Boolean = false,
    onEditSettings: ((String) -> Unit)? = null,
) {
    val definitions by viewModel.definitions.collectAsStateWithLifecycle()
    val error by viewModel.error.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val busyNow by rememberUpdatedState(busy)
    var showEditor by rememberSaveable { mutableStateOf(false) }
    var oldName by rememberSaveable { mutableStateOf<String?>(null) }
    var name by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    var command by rememberSaveable { mutableStateOf("") }
    var enabled by rememberSaveable { mutableStateOf(true) }
    var liveContext by rememberSaveable { mutableStateOf(false) }
    var templateMode by rememberSaveable { mutableStateOf(false) }
    var timeout by rememberSaveable { mutableStateOf("10") }
    var outputLimit by rememberSaveable { mutableStateOf("8192") }

    fun create() {
        oldName = null
        name = ""
        description = ""
        command = ""
        enabled = true
        liveContext = false
        templateMode = false
        timeout = "10"
        outputLimit = "8192"
        showEditor = true
    }
    LaunchedEffect(createRequested, busy) {
        if (createRequested && !busy) {
            create()
            onCreateHandled()
        }
    }

    Column(
        Modifier.then(
            if (embedded) Modifier else Modifier.verticalScroll(rememberScrollState())
        ).padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        SettingsGroupHeader(stringResource(R.string.script_tools_title))
        if (error) Text(stringResource(R.string.script_tools_save_failed), color = MaterialTheme.colorScheme.error)
        if (showEditor) {
            AdaptiveModalBottomSheet(
                onDismissRequest = { if (!busy) showEditor = false },
                sheetGesturesEnabled = !busy,
                sheetState = rememberModalBottomSheetState(confirmValueChange = { !busyNow }),
            ) {
                Column(
                    Modifier.imePadding().verticalScroll(rememberScrollState()).padding(Spacing.lg),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    if (error) Text(stringResource(R.string.script_tools_save_failed),
                        color = MaterialTheme.colorScheme.error)
                    AppTextField(value = name, onValueChange = {
                        name = it
                    }, label = stringResource(R.string.script_tools_name), enabled = !busy)
                    AppTextField(value = description, onValueChange = {
                        description = it
                    }, label = stringResource(R.string.script_tools_description), enabled = !busy)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.script_tools_live_context))
                        AppSwitch(checked = liveContext, onCheckedChange = {
                            liveContext = it
                            if (it) templateMode = false
                        }, enabled = !busy)
                    }
                    if (!liveContext) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.script_tools_template_mode))
                            AppSwitch(checked = templateMode, onCheckedChange = { templateMode = it }, enabled = !busy)
                        }
                        Text(stringResource(R.string.script_tools_template_help),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Text(stringResource(if (liveContext) R.string.script_tools_live_context_help else R.string
                        .script_tools_function_help), style = MaterialTheme.typography.bodySmall)
                    if (liveContext) {
                        AppTextField(value = timeout, onValueChange = {
                            timeout = it
                        }, label = stringResource(R.string.script_tools_timeout), enabled = !busy)
                        AppTextField(
                            value = outputLimit,
                            onValueChange = {
                                outputLimit = it
                            },
                            label = stringResource(
                                R.string.script_tools_output_limit
                            ),
                            enabled = !busy
                        )
                    }
                    AppTextField(
                        value = command,
                        onValueChange = {
                            command = it
                        },
                        label = stringResource(
                            R.string.script_tools_command
                        ),
                        singleLine = false,
                        minLines = 4,
                        enabled = !busy
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(stringResource(R.string.script_tools_enabled))
                        AppSwitch(checked = enabled, onCheckedChange = { enabled = it }, enabled = !busy)
                    }
                    Row {
                        TextButton(enabled = !busy, onClick = {
                            viewModel.save(
                                oldName,
                                name,
                                description,
                                command,
                                enabled,
                                if (liveContext) ScriptToolType.LIVE_CONTEXT else ScriptToolType.TOOL,
                                timeout.toIntOrNull() ?: 0,
                                outputLimit.toIntOrNull() ?: 0,
                                templateMode
                            ) {
                                showEditor = false
                            }
                        }) { Text(stringResource(R.string.script_tools_save)) }
                        TextButton(enabled = !busy, onClick = {
                            showEditor = false
                        }) { Text(stringResource(R.string.script_tools_cancel)) }
                    }
                }
            }
        }
        if (!embedded) {
            TextButton(enabled = !busy, onClick = { create() }) { Text(stringResource(R.string.script_tools_add)) }
        }
        run {
            if (definitions.isEmpty()) Text(stringResource(R.string.script_tools_empty))
            definitions.forEach { definition ->
                SettingsGroup {
                    Column(Modifier.padding(Spacing.md)) {
                        Text(definition.name, style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(if (definition.type == ScriptToolType.LIVE_CONTEXT) R.string
                            .script_tools_live_context else R.string.script_tools_function))
                        Text(definition.description, style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.script_tools_enabled))
                            AppSwitch(checked = definition.enabled, onCheckedChange = {
                                viewModel.toggle(definition.name, it)
                            }, enabled = !busy)
                        }
                        Row {
                            TextButton(enabled = !busy, onClick = {
                                oldName = definition.name
                                name = definition.name
                                description = definition.description
                                command = definition.command
                                enabled = definition.enabled
                                liveContext = definition.type == ScriptToolType.LIVE_CONTEXT
                                templateMode = definition.templateMode
                                timeout = definition.timeoutSeconds.toString()
                                outputLimit = definition.outputLimit.toString()
                                showEditor = true
                            }) { Text(stringResource(R.string.script_tools_edit)) }
                            onEditSettings?.takeIf { definition.type == ScriptToolType.TOOL }?.let { editSettings ->
                                TextButton(
                                    enabled = definition.enabled && !busy,
                                    onClick = { editSettings(definition.toolName) }
                                ) {
                                    Text(stringResource(R.string.tools_injection_settings))
                                }
                            }
                            TextButton(enabled = !busy, onClick = {
                                viewModel.remove(definition.name)
                            }) { Text(stringResource(R.string.script_tools_delete)) }
                        }
                    }
                }
            }
        }
    }
}
