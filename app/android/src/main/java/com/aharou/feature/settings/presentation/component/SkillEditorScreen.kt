package com.aharou.feature.settings.presentation.component

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.ui.AppSwitch
import com.aharou.core.ui.AppTextField
import com.aharou.feature.agent.domain.skill.SkillForm
import com.aharou.feature.agent.domain.skill.SkillParser
import com.aharou.feature.agent.domain.skill.SkillRepository
import com.aharou.feature.agent.domain.skill.SkillResources
import com.aharou.feature.agent.domain.skill.SkillSaveError
import com.aharou.feature.agent.domain.skill.SkillScope
import com.aharou.feature.settings.presentation.SkillSaveRequest
import com.aharou.feature.settings.presentation.SkillSaveState
import com.aharou.feature.settings.presentation.SkillUiEntry
import compose.icons.FeatherIcons
import compose.icons.feathericons.ArrowLeft

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SkillEditorScreen(
    initial: SkillUiEntry?,
 saveState: SkillSaveRequest,
    onSave: (SkillForm, SkillScope) -> Unit,
    onSaved: (String) -> Unit,
    onNavigateBack: () -> Unit,
    defaultScope: SkillScope = SkillScope.GLOBAL,
    availableTools: List<String> = emptyList()
) {
    var name by rememberSaveable { mutableStateOf(initial?.name ?: "") }
    var description by rememberSaveable { mutableStateOf(initial?.description ?: "") }
    var instructions by rememberSaveable { mutableStateOf(initial?.instructions ?: "") }
    var tags by rememberSaveable { mutableStateOf(initial?.tags.orEmpty().joinToString("\n")) }
    var requiredTools by rememberSaveable { mutableStateOf(initial?.requiredTools.orEmpty()) }
    var choosingTools by remember { mutableStateOf(false) }
    var resourceEdits by rememberSaveable { mutableStateOf(hashMapOf<String, String>()) }
    var resourcePath by rememberSaveable { mutableStateOf("") }
    var resourceText by rememberSaveable { mutableStateOf("") }
    var resourceError by rememberSaveable { mutableStateOf(false) }
    var resourcesExpanded by rememberSaveable { mutableStateOf(false) }
    var typeIds by rememberSaveable { mutableStateOf(initial?.selectedTypeIds.orEmpty()) }
    var keywordEnabled by rememberSaveable { mutableStateOf(initial?.keywordEnabled ?: false) }
    var keywordInputs by rememberSaveable {
        mutableStateOf(initial?.keywords.orEmpty().let { it + List((2 - it.size).coerceAtLeast(0)) { "" } })
    }
    var scopeIsGlobal by rememberSaveable {
        mutableStateOf(initial?.scope?.let { it == SkillScope.GLOBAL } ?: (defaultScope == SkillScope.GLOBAL))
    }
    var submitPending by remember { mutableStateOf(false) }
    var submittedName by remember { mutableStateOf<String?>(null) }
    var submittedInstructions by remember { mutableStateOf<String?>(null) }
    val keywords = SkillParser.parseKeywordInput(keywordInputs.joinToString("\n"))
    val saving = submitPending || saveState.state is SkillSaveState.Saving
    val failure = (saveState.state as? SkillSaveState.Failed)?.error
    val nameError = when {
        name.isNotBlank() && !SkillRepository.isValidName(name.trim()) -> SkillSaveError.INVALID_NAME
        submittedName == name.trim() && failure in listOf(
            SkillSaveError.INVALID_NAME, SkillSaveError.NAME_CONFLICT, SkillSaveError.BOUND_RENAME
        ) -> failure
        else -> null
    }
    val bodyError = failure == SkillSaveError.EMPTY_INSTRUCTIONS && submittedInstructions == instructions.trim()
    val scope = if (initial?.builtin == true || scopeIsGlobal) SkillScope.GLOBAL else SkillScope.PROJECT
    val canSave = resourcePath.isBlank() && SkillRepository.isValidName(name.trim()) &&
        instructions.isNotBlank() && (!keywordEnabled || keywords.isNotEmpty())

    LaunchedEffect(saveState){
        if (saveState.state !is SkillSaveState.Saving) submitPending = false
        if (saveState.state is SkillSaveState.Saved) onSaved(name.trim())
    }
    BackHandler { onNavigateBack() }
    if (choosingTools) ToolPickerSheet(
        title = stringResource(R.string.skills_required_tools),
        hint = stringResource(R.string.skills_tool_binding_hint),
        allTools = availableTools.distinct().sorted(),
        selected = requiredTools,
        onConfirm = { requiredTools = it; choosingTools = false },
        onDismiss = { choosingTools = false }
    )

    Scaffold(
        containerColor = settingsPageBackground(),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (initial == null) R.string.skills_editor_new else R.string.skills_editor_edit
                        )
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = settingsPageBackground(),
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                ),
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(FeatherIcons.ArrowLeft, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    TextButton(
                        modifier = Modifier.testTag("skill_add_save"),
                        enabled = canSave && !saving,
                        onClick = {
        if (!submitPending && saveState.state !is SkillSaveState.Saving) {
                                submitPending = true
                                submittedName = name.trim()
                                submittedInstructions = instructions.trim()
                                onSave(
                                    SkillForm(
                                        name = name.trim(),
                                        description = description.trim(),
                                        instructions = instructions.trim(),
                                        requiredTools = requiredTools,
                                        resourceEdits = resourceEdits,
                                        keywordEnabled = keywordEnabled,
                                        keywords = keywords,
                                        tags = tags.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                                        typeId = typeIds.firstOrNull(),
                                        typeIds = typeIds
                                    ),
                                    scope
                                )
                            }
                        }
                    ) {
                        if (saving) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(stringResource(R.string.common_save))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                .imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg).padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(stringResource(R.string.skill_add_editor_intro), style = MaterialTheme.typography.bodyMedium)
            if (saving) Text(stringResource(R.string.skill_add_saving), color = MaterialTheme.colorScheme.primary)
            if (failure != null && nameError == null && !bodyError) {
                Text(stringResource(failure.messageRes()), color = MaterialTheme.colorScheme.error)
            }
            SettingsGroupHeader(text = stringResource(R.string.skills_editor_basic))
            SettingsGroup {
                Column(
                    Modifier.padding(horizontal = Spacing.lg, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(Spacing.md)
                ) {
                    AppTextField(
                        value = name, onValueChange = { name = it }, enabled = !saving,
                        modifier = Modifier.fillMaxWidth().testTag("skill_add_name"),
                        label = stringResource(R.string.common_name),
                        placeholder = stringResource(R.string.skills_name_hint),
                        isError = nameError != null,
                        supportingText = {
                            Text(stringResource(nameError?.messageRes() ?:
                                if (name.isBlank()) R.string.skill_add_name_required else R.string.skill_add_name_hint))
                        }
                    )
                    AppTextField(
                        value = description, onValueChange = { description = it }, enabled = !saving,
                        label = stringResource(R.string.skills_description),
                        placeholder = stringResource(R.string.skills_description_hint),
                        singleLine = false, minLines = 2, maxLines = 4
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
                    ) {
                        Text(stringResource(R.string.skills_editor_scope), style = MaterialTheme.typography.bodyMedium)
                        FilterChip(
                            selected = !scopeIsGlobal, enabled = initial == null && !saving,
                            onClick = { scopeIsGlobal = false }, modifier = Modifier.testTag("skill_add_scope_project"),
                            label = { Text(stringResource(R.string.skills_scope_project)) }
                        )
                        FilterChip(
                            selected = scopeIsGlobal, enabled = initial == null && !saving,
                            onClick = { scopeIsGlobal = true }, modifier = Modifier.testTag("skill_add_scope_global"),
                            label = { Text(stringResource(R.string.skills_scope_global)) }
                        )
                    }
                    Text(
                        stringResource(if (scope == SkillScope.PROJECT) R.string.skill_add_scope_project_hint else R
                            .string.skill_add_scope_global_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            SettingsGroupHeader(text = stringResource(R.string.skills_instructions))
            SettingsGroup {
                AppTextField(
                    value = instructions, onValueChange = { instructions = it }, enabled = !saving,
                    placeholder = stringResource(R.string.skills_instructions_hint), singleLine = false, minLines = 8,
                    isError = bodyError,
                    supportingText = {
                        Text(stringResource(if (bodyError) R.string.skills_editor_error_empty_instructions else R.string
                            .skill_add_instructions_required))
                    },
                    modifier = Modifier.fillMaxWidth().testTag(
                        "skill_add_instructions"
                    ).padding(horizontal = Spacing.lg, vertical = 12.dp)
                )
            }
            SettingsGroupHeader(text = stringResource(R.string.skills_type_label))
            SettingsGroup {
                Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                    AppTextField(value = tags, onValueChange = { tags = it }, enabled = !saving,
                        label = stringResource(R.string.skills_tags),
                        placeholder = stringResource(R.string.skills_tags_hint),
                        singleLine = false
                    )
                    SkillTypeSelector(scope, typeIds, { if (!saving) typeIds = it })
                }
            }
            TextButton(
                modifier = Modifier.testTag("skill_add_resources_toggle"), enabled = !saving,
                onClick = { resourcesExpanded = !resourcesExpanded }
            ) { Text(stringResource(R.string.skill_add_resources_optional)) }
            if (resourcesExpanded) {
                SettingsGroup {
                    Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                        TextButton(onClick = { choosingTools = true }, enabled = !saving,
                            modifier = Modifier.testTag("skill_pick_tools")) {
                            Text(stringResource(R.string.skills_required_tools))
                        }
                        if (requiredTools.isNotEmpty()) Text(requiredTools.joinToString("、"))
                        if (requiredTools.any { it !in availableTools }) {
                            Text(stringResource(R.string.skills_tool_missing), color = MaterialTheme.colorScheme.error)
                        }
                        Text(stringResource(R.string.skills_resources_hint), style = MaterialTheme.typography.bodySmall)
                        (initial?.resourcePaths.orEmpty() + resourceEdits.keys).distinct().forEach { path ->
                            val text = resourceEdits[path] ?: initial?.resourceTexts?.get(path)
                            TextButton(enabled = text != null && !saving,
                                onClick = { resourcePath = path; resourceText = text.orEmpty() }) { Text(path) }
                        }
                        AppTextField(value = resourcePath, onValueChange = { resourcePath = it; resourceError = false },
                            enabled = !saving,
                            modifier = Modifier.fillMaxWidth().testTag("skill_add_resource_path"),
                            label = stringResource(R.string.skills_resource_path)
                        )
                        AppTextField(value = resourceText, onValueChange = { resourceText = it }, enabled = !saving,
                            modifier = Modifier.fillMaxWidth().testTag("skill_add_resource_text"),
                            label = stringResource(R.string.skills_resource_text), singleLine = false, minLines = 4)
                        if (resourcePath.isNotBlank()) Text(stringResource(R.string.skill_add_resource_pending),
                            style = MaterialTheme.typography.bodySmall)
                        TextButton(
                            modifier = Modifier.testTag("skill_add_resource_stage"),
                            enabled = resourcePath.isNotBlank() && !saving,
                            onClick = {
                                val edits = HashMap(resourceEdits).apply { put(resourcePath, resourceText) }
                                resourceError = runCatching { SkillResources.validateEdits(edits) }.isFailure
                                if (!resourceError) { resourceEdits = edits; resourcePath = ""; resourceText = "" }
                            }
                        ) { Text(stringResource(R.string.skills_resource_stage)) }
                        if (resourceError) Text(stringResource(R.string.skills_resource_invalid),
                            color = MaterialTheme.colorScheme.error)
                        if (resourceEdits.isNotEmpty()) Text(stringResource(R.string.skills_resource_staged,
                            resourceEdits.size))
                    }
                }
            }
            SettingsGroupHeader(text = stringResource(R.string.skills_keyword_editor_title))
            SettingsGroup {
                Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Spacing.md)
                    ) {
                        Text(stringResource(R.string.skills_keyword_editor_title), modifier = Modifier.weight(1f))
                        AppSwitch(
                            checked = keywordEnabled,
                            enabled = !saving,
                            onCheckedChange = { keywordEnabled = it }
                        )
                    }
                    Text(stringResource(if (keywordEnabled) R.string.skills_keyword_editor_hint else R.string
                        .skills_normal_editor_hint), style = MaterialTheme.typography.bodySmall)
                    if (keywordEnabled) {
                        SkillKeywordFields(values = keywordInputs, onValuesChange = {
                            keywordInputs = it
                        }, enabled = !saving)
                        if (keywords.isEmpty()) Text(stringResource(R.string.skills_editor_error_empty_keywords),
                            color = MaterialTheme.colorScheme.error)
                    }
                }
            }
            com.aharou.core.translation.TranslationPreview(
                listOf(
                    description,
                    instructions
                ).filter {
                    it.isNotBlank()
                }.joinToString("\n\n")
            )
        }
    }
}

private fun SkillSaveError.messageRes(): Int = when (this) {
    SkillSaveError.INVALID_NAME -> R.string.skills_editor_error_invalid_name
    SkillSaveError.UNKNOWN_TYPE -> R.string.skills_editor_error_unknown_type
    SkillSaveError.EMPTY_INSTRUCTIONS -> R.string.skills_editor_error_empty_instructions
    SkillSaveError.NAME_CONFLICT -> R.string.skills_editor_error_name_conflict
    SkillSaveError.BOUND_RENAME -> R.string.skills_editor_error_bound_rename
    SkillSaveError.EMPTY_KEYWORDS -> R.string.skills_editor_error_empty_keywords
    SkillSaveError.BOUND_KEYWORD_POLICY -> R.string.skills_editor_error_bound_keywords
    SkillSaveError.IO_FAILED -> R.string.skills_editor_error_io
    SkillSaveError.READ_ONLY -> R.string.skills_editor_error_read_only
}
