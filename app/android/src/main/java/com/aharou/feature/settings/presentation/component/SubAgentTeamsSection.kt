package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import com.aharou.core.ui.AppTextField
import com.aharou.core.ui.SegmentedTabs
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.core.ui.AdaptiveModalBottomSheet
import com.aharou.core.ui.SwipeToDeleteRow
import com.aharou.feature.agent.domain.subagent.AgentDefinitionScope
import com.aharou.feature.agent.domain.subagent.AgentTeam
import com.aharou.feature.agent.domain.subagent.AgentTeamEntry
import com.aharou.feature.agent.domain.subagent.TeamStage
import com.aharou.feature.settings.presentation.TeamSettingsViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Plus
import compose.icons.feathericons.ArrowRight
import compose.icons.feathericons.Users

/**
 * 设置 → 团队：入口只有两条（创建团队 / 创建成员）+ 已创建团队列表。
 *
 * 团队公开能力与成员清单分离；普通团队由管理员内部调度，主代理只读取名称、简介和公约。
 *
 * 表单保存后写回 teams 目录下的 .md，与手写完全等价；文件路径在详情里给出，方便直接改文本。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SubAgentTeamsSection(
    onCreateRoleCard: () -> Unit,
    onOpenRoleCard: (String) -> Unit = {},
    viewModel: TeamSettingsViewModel = hiltViewModel()
) {
    LaunchedEffect(Unit) { viewModel.refresh() }
    val teams by viewModel.teams.collectAsStateWithLifecycle()
    val availableMembers by viewModel.members.collectAsStateWithLifecycle()
    val saveState by viewModel.saveState.collectAsStateWithLifecycle()
    var detail by remember { mutableStateOf<AgentTeamEntry?>(null) }
    var pendingDelete by remember { mutableStateOf<AgentTeamEntry?>(null) }
    var editorTarget by remember { mutableStateOf<EditorTarget?>(null) }

    TeamLibraryBrowser(teams, availableMembers.size,
        onCreateTeam = { viewModel.resetSaveState(); editorTarget = EditorTarget(null) },
        onCreateRole = onCreateRoleCard, onOpenTeam = { detail = it }, onDeleteTeam = { pendingDelete = it },
        workflows = { TeamWorkflowsSection(availableMembers = availableMembers) })

    detail?.let { entry ->
        TeamDetailSheet(
            entry = entry,
            onEdit = {
                viewModel.resetSaveState()
                editorTarget = EditorTarget(entry)
            },
            onDismiss = { detail = null },
            onOpenRoleCard = { name ->
                detail = null
                onOpenRoleCard(name)
            }
        )
    }

    editorTarget?.let { target ->
        TeamEditorSheet(
            initial = target.entry,
            availableMembers = availableMembers,
            saveState = saveState,
            onSave = { form, originalName -> viewModel.save(form, originalName) },
            onSaved = {
                editorTarget = null
                viewModel.resetSaveState()
            },
            onDismiss = {
                editorTarget = null
                viewModel.resetSaveState()
            }
        )
    }

    pendingDelete?.let { entry ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(stringResource(R.string.team_delete_title)) },
            text = { Text(stringResource(R.string.team_delete_message, entry.team.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.delete(entry)
                        pendingDelete = null
                    }
                ) { Text(stringResource(R.string.common_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }
}

@Composable
internal fun TeamLibraryBrowser(
    teams: List<AgentTeamEntry>, memberCount: Int,
    onCreateTeam: () -> Unit, onCreateRole: () -> Unit,
    onOpenTeam: (AgentTeamEntry) -> Unit, onDeleteTeam: (AgentTeamEntry) -> Unit,
    workflows: @Composable () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(0) }
    var query by rememberSaveable { mutableStateOf("") }
    var scope by rememberSaveable { mutableStateOf<AgentDefinitionScope?>(null) }
    val visible = remember(teams, query, scope) {
        val text = query.trim()
        teams.filter { entry -> (scope == null || entry.scope == scope) &&
            (text.isEmpty() || entry.team.name.contains(text, ignoreCase = true) ||
                entry.team.description.contains(text, ignoreCase = true)) }
    }
    val teamScroll = rememberScrollState()
    val workflowScroll = rememberScrollState()
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(stringResource(R.string.team_library_heading), style = MaterialTheme.typography.headlineSmall)
            Text(stringResource(R.string.team_library_summary, teams.size, memberCount),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SegmentedTabs(tab, listOf(stringResource(R.string.team_library_teams),
                stringResource(R.string.team_library_workflows)), { tab = it })
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(if (tab == 0) teamScroll else workflowScroll)) {
            if (tab == 1) workflows()
            else Column(Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Button(onClick = onCreateTeam, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.team_new))
                    }
                    OutlinedButton(onClick = onCreateRole, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.team_create_member))
                    }
                }
                AppTextField(query, { query = it }, label = stringResource(R.string.team_search_label),
                    modifier = Modifier.fillMaxWidth().testTag("team_library_search"))
                ContextChoiceRow(listOf(stringResource(R.string.team_scope_all)) + AgentDefinitionScope.entries.map {
                    stringResource(if (it ==
                        AgentDefinitionScope.GLOBAL) R.string.team_scope_global else R.string.team_scope_project)
                }, (scope?.ordinal ?: -1) + 1, { scope = AgentDefinitionScope.entries.getOrNull(it - 1) })
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.team_search_count, visible.size), modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (query.isNotEmpty() || scope != null) TextButton(onClick = { query = ""; scope = null }) {
                        Text(stringResource(R.string.common_clear))
                    }
                }
                if (visible.isEmpty()) Text(stringResource(if (teams.isEmpty()) R.string.team_list_empty else R.string
                    .team_search_empty),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("team_library_empty"))
                AgentDefinitionScope.entries.forEach { group ->
                    val scoped = visible.filter { it.scope == group }
                    if (scoped.isNotEmpty()) {
                        SettingsGroupHeader(stringResource(if (group == AgentDefinitionScope.GLOBAL)
                            R.string.team_scope_global else R.string.team_scope_project))
                        SettingsGroup {
                            scoped.forEachIndexed { index, entry ->
                                if (index > 0) SettingsDivider()
                                SwipeToDeleteRow(onDelete = { onDeleteTeam(entry) }, onClick = { onOpenTeam(entry) }) {
                                    TeamRow(entry)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 编辑目标：新建时 entry 为 null；编辑时带上原条目，保存后按原名改文件。 */
private data class EditorTarget(val entry: AgentTeamEntry?)

/** 单个团队行：图标 + 名称/规模摘要 + 右箭头。 */
@Composable
private fun TeamRow(entry: AgentTeamEntry) {
    val team = entry.team
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.semanticColors.cardSurface)
            .padding(start = Spacing.lg, end = Spacing.xs, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = FeatherIcons.Users,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }

        Spacer(modifier = Modifier.width(Spacing.md))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = team.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(
                    R.string.team_members_summary,
                    team.members.size,
                    team.admins.size,
                    team.stages.size
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Icon(
            imageVector = FeatherIcons.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }
}

/** 团队详情：名单按层级分组、流程按阶段列出驳回边、公约与文件路径。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TeamDetailSheet(
    entry: AgentTeamEntry,
    onEdit: () -> Unit,
    onDismiss: () -> Unit,
    onOpenRoleCard: (String) -> Unit
) {
    val team = entry.team
    AdaptiveModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            Text(
                text = team.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (team.description.isNotBlank()) {
                Text(
                    text = team.description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (team.admins.isNotEmpty()) {
                SettingsGroupHeader(text = stringResource(R.string.team_detail_admins))
                team.admins.forEach { name ->
                    TextButton(onClick = { onOpenRoleCard(name) }) { Text(name) }
                }
            }

            if (team.members.isNotEmpty()) {
                SettingsGroupHeader(text = stringResource(R.string.team_detail_members))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    team.members.forEach { member ->
                        TextButton(onClick = { onOpenRoleCard(member.name) }) { Text(member.name) }
                    }
                }
            }

            SettingsGroupHeader(text = stringResource(R.string.team_detail_process))
            team.stages.forEachIndexed { index, stage ->
                val members = stage.tasks.mapNotNull { it.agent }.joinToString("、")
                Text(
                    text = buildString {
                        append(index + 1).append(". ").append(stage.title)
                        append("（").append(stageTitleLabel(stage, index)).append("）")
                        if (members.isNotEmpty()) append("：").append(members)
                        if (stage.isReview) append(" · ").append(stringResource(R.string.team_editor_stage_review))
                        stage.rejectTo?.let {
                            append("\n   ").append(stringResource(R.string.team_reject_to, it))
                        }
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                stage.tasks.forEach { task ->
                    Text(
                        text = stringResource(R.string.team_task_summary,
                            task.agent ?: listOfNotNull(task.department, task.agentQuery).joinToString(" · "),
                            task.prompt
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            var topologyExpanded by remember(entry) { mutableStateOf(false) }
            TextButton(onClick = { topologyExpanded = !topologyExpanded }) {
                Text(stringResource(if (topologyExpanded) R.string.team_topology_hide else R.string.team_topology_show))
            }
            if (topologyExpanded) {
                SettingsGroupHeader(text = stringResource(R.string.team_detail_topology))
                val topology = team.stages.map { stage ->
                    stage to stage.tasks.mapNotNull { task ->
                        val from = task.agent?.trim().orEmpty()
                        if (from.isEmpty() || task.interfaces.isEmpty()) null
                        else from to task.interfaces
                    }
                }.filter { (_, rows) -> rows.isNotEmpty() }
                if (topology.isEmpty()) {
                    Text(
                        text = stringResource(R.string.team_detail_topology_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    topology.forEach { (stage, rows) ->
                        Text(
                            text = stage.title,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        rows.forEach { (from, edges) ->
                            edges.forEach { edge ->
                                TopologyRow(from = from, target = edge.with, about = edge.about)
                            }
                        }
                    }
                }

            }

            if (team.charter.isNotBlank()) {
                SettingsGroupHeader(text = stringResource(R.string.team_detail_charter))
                Text(
                    text = team.charter,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SettingsGroupHeader(text = stringResource(R.string.team_detail_file))
            Text(
                text = team.filePath ?: "-",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = stringResource(R.string.team_run_hint, team.name),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            TextButton(onClick = onEdit) {
                Text(stringResource(R.string.team_editor_edit))
            }
        }
    }


}

/** 一条接口边：成员 → 对齐对象，内容非空时附在后行。 */
@Composable
private fun TopologyRow(from: String, target: String, about: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = from,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Icon(
                imageVector = FeatherIcons.ArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 4.dp)
                    .size(14.dp)
            )
            Text(
                text = target,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (about.isNotBlank()) {
            Text(
                text = about,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun stageTitleLabel(stage: TeamStage, index: Int): String =
    stringResource(R.string.team_stage_index_label, index + 1)
