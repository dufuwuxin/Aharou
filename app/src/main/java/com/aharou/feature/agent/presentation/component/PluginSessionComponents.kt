package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.plugin.presentation.PluginViewModel
import com.aharou.feature.agent.domain.model.AgentMode
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Composable
internal fun PluginSessionComponents(
    viewModel: PluginViewModel,
    sessionId: String?,
    workspacePath: String,
    slot: String,
    mode: AgentMode,
    isCurrentBinding: () -> Boolean,
) {
    val generationIds by viewModel.generations.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val contextJson = remember(sessionId, workspacePath, mode) {
        buildJsonObject {
            put("sessionId", sessionId)
            put("projectRoot", workspacePath)
            put("mode", mode.name)
        }.toString()
    }
    var components by remember(sessionId, workspacePath, slot, mode) {
        mutableStateOf(emptyList<com.aharou.feature.plugin.runtime.HostPluginRuntime.SessionComponent>())
    }

    LaunchedEffect(sessionId, workspacePath, slot, mode, generationIds) {
        components = emptyList()
        if (sessionId != null && workspacePath.isNotBlank()) {
            components = try {
                viewModel.sessionComponents(contextJson).filter { it.slot == slot }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { emptyList() }
        }
    }

    if (components.isNotEmpty()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            components.forEach { component ->
                Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.sm, vertical = Spacing.xs),
                        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        Text(component.text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        component.actions.forEach { action ->
                            OutlinedButton(onClick = {
                                val expectedGenerations = generationIds
                                scope.launch {
                                    if (!isCurrentBinding()) return@launch
                                    val updated = try {
                                        viewModel.executeSessionComponentAction(
                                            component.pluginId, component.id, action.id, contextJson
                                        )
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) { return@launch }
                                    if (isCurrentBinding() && generationIds == expectedGenerations) {
                                        components = (components.filterNot { it.pluginId == component.pluginId &&
                                            it.id == component.id } + updated)
                                            .filter { it.slot == slot }
                                    }
                                }
                            }) { Text(action.label, maxLines = 1) }
                        }
                    }
                }
            }
        }
    }
}
