package com.aharou.feature.settings.presentation.component

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.AppSwitch
import com.aharou.feature.settings.domain.model.AIProviderConfig
import com.aharou.feature.settings.domain.model.ModelRouteGroup
import com.aharou.feature.settings.domain.model.ModelRouteMember
import com.aharou.feature.settings.domain.model.ModelRouteStrategy
import com.aharou.feature.settings.presentation.ModelRouteGroupViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Composable
private fun routeStrategyLabel(strategy: ModelRouteStrategy): String = stringResource(
    when (strategy) {
        ModelRouteStrategy.ROUND_ROBIN -> R.string.route_group_strategy_round_robin
        ModelRouteStrategy.WEIGHTED -> R.string.route_group_strategy_weighted
        ModelRouteStrategy.ORDERED -> R.string.route_group_strategy_ordered
        ModelRouteStrategy.ROTATE -> R.string.route_group_strategy_rotate
        ModelRouteStrategy.LEAST_USED -> R.string.route_group_strategy_least_used
        ModelRouteStrategy.CHEAPEST -> R.string.route_group_strategy_cheapest
        ModelRouteStrategy.FASTEST -> R.string.route_group_strategy_fastest
        ModelRouteStrategy.SMALL_FIRST -> R.string.route_group_strategy_small_first
        ModelRouteStrategy.DRAIN -> R.string.route_group_strategy_drain
        ModelRouteStrategy.FREE_FIRST -> R.string.route_group_strategy_free_first
    }
)

@Composable
private fun routeStrategyHint(strategy: ModelRouteStrategy): String = stringResource(
    when (strategy) {
        ModelRouteStrategy.ROUND_ROBIN -> R.string.route_group_round_robin_hint
        ModelRouteStrategy.WEIGHTED -> R.string.route_group_weighted_hint
        ModelRouteStrategy.ORDERED -> R.string.route_group_ordered_hint
        ModelRouteStrategy.ROTATE -> R.string.route_group_rotate_hint
        ModelRouteStrategy.LEAST_USED -> R.string.route_group_least_used_hint
        ModelRouteStrategy.CHEAPEST -> R.string.route_group_cheapest_hint
        ModelRouteStrategy.FASTEST -> R.string.route_group_fastest_hint
        ModelRouteStrategy.SMALL_FIRST -> R.string.route_group_small_first_hint
        ModelRouteStrategy.DRAIN -> R.string.route_group_drain_hint
        ModelRouteStrategy.FREE_FIRST -> R.string.route_group_free_first_hint
    }
)

@Composable
internal fun ModelRouteGroupsSection(providers: List<AIProviderConfig>, onBack: () -> Unit,
    viewModel: ModelRouteGroupViewModel = hiltViewModel()) {
    val groups by viewModel.groups.collectAsStateWithLifecycle()
    val readError by viewModel.readError.collectAsStateWithLifecycle()
    val selectedId by viewModel.selectedGroupId.collectAsStateWithLifecycle(initialValue = "")
    var editing by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf(false) }
    var deletingId by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    BackHandler { if (editing) editing = false else onBack() }
    if (editing) {
        key(editingId) {
            ModelRouteEditor(
                groups.firstOrNull {
                    it.id == editingId
                },
                providers,
                readError = readError,
                onBack = {
                    editing = false
                },
                onSave = { name, models, strategy, retryOtherOnFailure, raceAllModels, raceWifiOnly ->
                if (editingId == null) viewModel.create(name, models, strategy, retryOtherOnFailure, raceAllModels,
                    raceWifiOnly)
                else viewModel.update(requireNotNull(editingId), name, models, strategy, retryOtherOnFailure,
                    raceAllModels, raceWifiOnly)
                editing = false
            })
        }
        return
    }
    Column(Modifier.fillMaxSize().padding(horizontal = Spacing.lg)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.common_back)) }
            TextButton(onClick = { editingId = null; editing = true },
                enabled = !readError,
                modifier = Modifier.testTag("route_group_create")) {
                Text(stringResource(R.string.route_group_create))
            }
        }
        Text(stringResource(R.string.route_groups_title), style = MaterialTheme.typography.headlineSmall)
        Text(stringResource(R.string.route_groups_hint), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = Spacing.sm))
        if (error || readError) Text(
            stringResource(if (readError) R.string.route_group_read_failed else R.string.route_group_failed),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        LazyColumn(
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
            contentPadding = PaddingValues(bottom = Spacing.xl)
        ) {
            groups.forEach { group -> item(key = group.id) {
                SettingsGroup {
                    val memberSummary = group.models.mapIndexed { index, member ->
                        val providerName = providers.firstOrNull { it.id == member.providerId }?.name ?: member.providerId
                        stringResource(R.string.route_group_member, index + 1, providerName, member.model) +
                            if (group.strategy == ModelRouteStrategy.WEIGHTED) " ×${member.weight}" else ""
                    }.joinToString("\n")
                    val failoverSummary = stringResource(
                        if (group.retryOtherOnFailure) R.string.route_group_failover_enabled
                        else R.string.route_group_failover_disabled
                    )
                    val raceSummary = if (group.raceAllModels) stringResource(
                        if (group.raceWifiOnly) R.string.route_group_race_wifi_only
                        else R.string.route_group_race_all_networks
                    ) else stringResource(R.string.route_group_race_disabled)
                    SettingsRow(
                        title = group.name,
                        subtitle = "${routeStrategyLabel(group.strategy)} · $failoverSummary · $raceSummary\n$memberSummary",
                        onClick = if (readError) null else ({
                            editingId = group.id
                            editing = true
                        }),
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = Spacing.md),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        TextButton(onClick = { scope.launch {
                            try { viewModel.select(group.id); error = false }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = true }
                        }
                    },
                    enabled = !readError && selectedId != group.id,
                    modifier = Modifier.testTag(
                        "route_group_select_${group.id}"
                    )
                ) {
                            Text(stringResource(if (selectedId ==
                                group.id) R.string.route_group_selected else R.string.route_group_use))
                        }
                        TextButton(
                            onClick = { deletingId = group.id },
                            enabled = !readError,
                            modifier = Modifier.testTag("route_group_delete_${group.id}")
                        ) { Text(stringResource(R.string.common_delete)) }
                    }
                }
            } }
            if (groups.isEmpty() && !readError) item { Text(stringResource(R.string.route_groups_empty)) }
        }
    }
    deletingId?.let { id ->
        AlertDialog(
            onDismissRequest = { deletingId = null },
            title = { Text(stringResource(R.string.common_delete)) },
            text = {
                Text(stringResource(if (readError) R.string.route_group_read_failed else R.string.route_group_delete_hint))
            },
            confirmButton = {
                TextButton(
                    onClick = { scope.launch {
                        try { viewModel.delete(id); deletingId = null; error = false }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { error = true; deletingId = null }
                    } },
                    enabled = !readError,
                    modifier = Modifier.testTag("route_group_delete_confirm")
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deletingId = null }) { Text(stringResource(R.string.common_cancel)) }
            }
        )
    }
}

@Composable
private fun ModelRouteEditor(initial: ModelRouteGroup?, providers: List<AIProviderConfig>, readError: Boolean,
    onBack: () -> Unit,
    onSave: suspend (String, List<ModelRouteMember>, ModelRouteStrategy, Boolean, Boolean, Boolean) -> Unit) {
    fun memberKey(provider: String, model: String) = Json.encodeToString(listOf(provider, model))
    var name by rememberSaveable { mutableStateOf(initial?.name.orEmpty()) }
    var selected by rememberSaveable {
        mutableStateOf(initial?.models.orEmpty().map { memberKey(it.providerId, it.model) })
    }
    var weightsJson by rememberSaveable(initial?.id) {
        mutableStateOf(Json.encodeToString(initial?.models.orEmpty().map { it.weight }))
    }
    val weights = Json.decodeFromString<List<Int>>(weightsJson)
    fun updateWeight(index: Int, weight: Int?) {
        weightsJson = Json.encodeToString(weights.toMutableList().apply {
            if (weight == null) removeAt(index) else this[index] = weight
        })
    }
    var strategy by rememberSaveable { mutableStateOf(initial?.strategy ?: ModelRouteStrategy.ROUND_ROBIN) }
        var retryOtherOnFailure by rememberSaveable(initial?.id) {
            mutableStateOf(initial?.retryOtherOnFailure ?: false)
        }
        var raceAllModels by rememberSaveable(initial?.id) { mutableStateOf(initial?.raceAllModels ?: false) }
        var raceWifiOnly by rememberSaveable(initial?.id) { mutableStateOf(initial?.raceWifiOnly ?: true) }
        var strategyMenuOpen by remember { mutableStateOf(false) }
    var expandedProviderIds by remember { mutableStateOf(emptySet<String>()) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    BackHandler(enabled = saving) { }
    Column(Modifier.fillMaxSize().padding(horizontal = Spacing.lg)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onBack, enabled = !saving) { Text(stringResource(R.string.common_cancel)) }
            TextButton(
                enabled = !readError && !saving && name.isNotBlank() && selected.isNotEmpty(),
                modifier = Modifier.testTag(
                    "route_group_save"
                ),
                onClick = {
                saving = true
                scope.launch {
                    try {
                        onSave(name.trim(), selected.mapIndexed { index, key ->
                            Json.decodeFromString<List<String>>(key).let {
                                ModelRouteMember(
                                    it[0],
                                    it[1],
                                    weights.getOrNull(index) ?: 1
                                )
                            }
                        }, strategy, retryOtherOnFailure, raceAllModels, raceWifiOnly)
                    }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { error = true }
                    finally { saving = false }
                }
            }) { Text(stringResource(R.string.common_save)) }
        }
        AppTextField(
            name,
            {
                name = it
            },
            label = stringResource(
                R.string.common_name
            ),
            modifier = Modifier.fillMaxWidth().testTag("route_group_name")
        )
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = Spacing.sm)) {
                TextButton(
                    onClick = { strategyMenuOpen = true },
                    enabled = !saving,
                    modifier = Modifier.testTag("route_group_strategy_selector"),
                ) {
                    Text(routeStrategyLabel(strategy))
                }
                DropdownMenu(
                    expanded = strategyMenuOpen,
                    onDismissRequest = { strategyMenuOpen = false },
                ) {
                    ModelRouteStrategy.entries.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(routeStrategyLabel(option)) },
                            onClick = {
                                strategy = option
                                strategyMenuOpen = false
                            },
                            modifier = Modifier.testTag("route_group_strategy_${option.name.lowercase()}"),
                        )
                    }
                }
            }
        Text(routeStrategyHint(strategy),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SettingsGroup {
            SettingsRow(title = stringResource(R.string.route_group_retry_other),
                subtitle = stringResource(R.string.route_group_retry_other_desc),
                trailing = { AppSwitch(retryOtherOnFailure, { retryOtherOnFailure = it }, enabled = !saving) })
            SettingsRow(title = stringResource(R.string.route_group_race_all),
                subtitle = stringResource(R.string.route_group_race_all_desc),
                trailing = { AppSwitch(raceAllModels, { raceAllModels = it }, enabled = !saving) })
            if (raceAllModels) SettingsRow(title = stringResource(R.string.route_group_race_wifi),
                subtitle = stringResource(R.string.route_group_race_wifi_desc),
                trailing = { AppSwitch(raceWifiOnly, { raceWifiOnly = it }, enabled = !saving) })
        }
        if (error || readError) Text(
            stringResource(if (readError) R.string.route_group_read_failed else R.string.route_group_failed),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
        )
        LazyColumn(
            modifier = Modifier.testTag("route_group_editor_models"),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            contentPadding = PaddingValues(vertical = Spacing.md)
        ) {
            selected.forEachIndexed { index, encoded -> item(key = "selected:$index:$encoded") {
                val values = Json.decodeFromString<List<String>>(encoded)
                SettingsGroup {
                    SettingsRow(
                        title = if (index == 0) stringResource(R.string.route_group_primary_model, values[1])
                        else "${index + 1}. ${values[1]}",
                        subtitle = providers.firstOrNull { it.id == values[0] }?.name ?: values[0],
                    )
                    Column(Modifier.fillMaxWidth().padding(horizontal = Spacing.md)) {
                        if (strategy == ModelRouteStrategy.WEIGHTED) {
                            val weight = weights.getOrNull(index) ?: 1
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    enabled = !saving && weight > 1,
                                    modifier = Modifier.testTag(
                                        "route_group_weight_down_$index"
                                    ),
                                    onClick = { updateWeight(index, weight - 1) }
                                ) { Text(stringResource(R.string.route_group_weight_decrease)) }
                                Text(stringResource(R.string.route_group_weight, weight))
                                TextButton(
                                    enabled = !saving && weight < 1000,
                                    modifier = Modifier.testTag("route_group_weight_up_$index"),
                                    onClick = { updateWeight(index, weight + 1) }
                                ) { Text(stringResource(R.string.route_group_weight_increase)) }
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                enabled = !saving && index > 0,
                                modifier = Modifier.testTag("route_group_move_up_$index"),
                                onClick = {
                                    selected = selected.toMutableList().apply { add(index - 1, removeAt(index)) }
                                    weightsJson = Json.encodeToString(weights.toMutableList().apply { add(index - 1,
                                        removeAt(index)) })
                                }) {
                                Text(stringResource(R.string.route_group_move_up))
                            }
                            TextButton(
                                enabled = !saving && index < selected.lastIndex,
                                modifier = Modifier.testTag("route_group_move_down_$index"),
                                onClick = {
                                    selected = selected.toMutableList().apply { add(index + 1, removeAt(index)) }
                                    weightsJson = Json.encodeToString(weights.toMutableList().apply { add(index + 1,
                                        removeAt(index)) })
                                }) {
                                Text(stringResource(R.string.route_group_move_down))
                            }
                            TextButton(enabled = !saving, modifier = Modifier.testTag("route_group_remove_$index"),
                                onClick = {
                                    selected = selected.toMutableList().apply { removeAt(index) }
                                    updateWeight(index, null)
                                }) {
                                Text(stringResource(R.string.common_delete))
                            }
                        }
                    }
                }
            } }
            providers.filter { it.isEnabled }.forEach { provider ->
                val expanded = provider.id in expandedProviderIds
                item(key = "provider:${provider.id}") {
                    SettingsGroupHeader(text = provider.name, expanded = expanded, onToggle = {
                        expandedProviderIds = if (expanded) expandedProviderIds - provider.id else expandedProviderIds +
                            provider.id
                    })
                }
                if (expanded) {
                    provider.models.forEach { model -> item(key = "model:${memberKey(provider.id, model)}") {
                        val encoded = memberKey(provider.id, model)
                        FilterChip(selected = encoded in selected, enabled = !saving, onClick = {
                            if (encoded in selected) {
                                val index = selected.indexOf(encoded)
                                selected = selected.toMutableList().apply { removeAt(index) }
                                updateWeight(index, null)
                            } else {
                                selected = selected + encoded
                                weightsJson = Json.encodeToString(weights + 1)
                            }
                        }, label = { Text(model) }, modifier = Modifier.testTag("route_model_${provider.id}_$model"))
                    } }
                }
            }
        }
    }
}
