package com.aharou.feature.agent.presentation.component

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.domain.task.ProjectTask
import com.aharou.feature.agent.domain.task.ProjectTaskGraph
import com.aharou.feature.agent.domain.task.ProjectTaskMapLayout
import com.aharou.feature.agent.domain.task.ProjectTaskStatus
import com.aharou.feature.agent.domain.task.ProjectWorkflowPlan
import com.aharou.feature.agent.presentation.ProjectTaskViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronLeft
import compose.icons.feathericons.Layers
import compose.icons.feathericons.MoreVertical
import compose.icons.feathericons.Play
import compose.icons.feathericons.Square

private const val PROCESS_HEIGHT_FRACTION = 0.9f

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProjectTaskWorkbench(projectId: String, viewModel: ProjectTaskViewModel,
    conversation: @Composable (ProjectTask, String) -> Unit, approvals: @Composable () -> Unit = {},
    onContentDrag: () -> Unit = {}, rootConversation: @Composable () -> Unit = {},
    requirementBranchId: String? = null, onSelectRequirementBranch: (String?) -> Unit = {},
    branchSessionId: String? = null, projectRootExpansionRequest: MutableState<Boolean>? = null,
    projectViewModeState: MutableState<String>? = null) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val project = state.projects.singleOrNull { it.id == projectId && it.workspace == state.workspace }
    val tasks = state.tasks.filter { it.projectId == projectId && it.workspace == state.workspace }
    val executableTasks = tasks.filterNot { it.isRequirementBranch }
    var executionTeam by remember(projectId, project?.executionTeam) {
        mutableStateOf(project?.executionTeam.orEmpty())
    }
    var goal by remember(projectId, project?.overallGoal) { mutableStateOf(project?.overallGoal.orEmpty()) }
    var acceptance by remember(projectId, project?.goalAcceptance) { mutableStateOf(project?.goalAcceptance.orEmpty()) }
    var horizon by remember(projectId, project?.horizon) { mutableStateOf(project?.horizon ?: "short") }
    val selectedBranch = tasks.singleOrNull { it.id == requirementBranchId && it.isRequirementBranch }
    val currentBranchId by rememberUpdatedState(requirementBranchId)
    val selectCurrentBranch by rememberUpdatedState(onSelectRequirementBranch)
    val branchHasChildren = selectedBranch?.let { branch ->
        ProjectTaskGraph.subtree(branch.id, tasks).any {
            !it.isRequirementBranch
        }
    } == true
    var deletingBranchId by rememberSaveable(projectId) { mutableStateOf<String?>(null) }
    val rootId = ProjectTaskMapLayout.rootId(projectId)
    val localViewMode = rememberSaveable(projectId) { mutableStateOf("map") }
    var viewMode by (projectViewModeState ?: localViewMode)
    var workbenchTab by rememberSaveable(projectId) { mutableStateOf("tasks") }
    var menuOpen by rememberSaveable(projectId) { mutableStateOf(false) }
    var expandedId by rememberSaveable(projectId) { mutableStateOf<String?>(null) }
    LaunchedEffect(projectRootExpansionRequest?.value) {
        if (projectRootExpansionRequest?.value == true) {
            expandedId = rootId
            projectRootExpansionRequest.value = false
        }
    }
    var collapsed by remember(projectId) { mutableStateOf(emptySet<String>()) }
    var overview by remember { mutableStateOf(false) }
    var readerId by rememberSaveable(projectId) { mutableStateOf<String?>(null) }
    var readerSession by rememberSaveable(projectId) { mutableStateOf<String?>(null) }
    var selectedRecords by remember(projectId) { mutableStateOf(emptyMap<String, String?>()) }
    var adding by rememberSaveable(projectId) { mutableStateOf(false) }
    var addingParentId by rememberSaveable(projectId) { mutableStateOf<String?>(null) }
    val planning = (state.workspace to projectId) in state.planningProjectIds
    val ruleFallback = (state.workspace to projectId) in state.ruleFallbackProjectIds
    val selectedTask = tasks.firstOrNull { it.id == state.selectedId }
    var appliedSelection by rememberSaveable(projectId) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.selectedId, selectedTask?.id) {
        if (state.selectedId == null) appliedSelection = null
        if (selectedTask != null && appliedSelection != selectedTask.id) {
            if (selectedTask.isRequirementBranch && selectedTask.id != requirementBranchId) return@LaunchedEffect
            appliedSelection = selectedTask.id
            expandedId = selectedTask.id
            if (selectedTask.isRequirementBranch) onSelectRequirementBranch(selectedTask.id)
        }
    }
    BackHandler(enabled = expandedId != null) { expandedId = null }
    val toggle: (String) -> Unit = { id ->
        if (id == rootId) onSelectRequirementBranch(null)
        else if (tasks.any { it.id == id && it.isRequirementBranch }) onSelectRequirementBranch(id)
        if (expandedId == id) {
            expandedId = null
            collapsed = collapsed + id
        } else {
            expandedId = id
            collapsed = collapsed - id
            viewModel.select(id)
        }
    }
    val process: @Composable (ProjectTask) -> Unit = { task ->
        ProjectTaskProcess(task, tasks, onEdit = {}, onAccept = { viewModel.accept(task) }, conversation = conversation,
            modifier = Modifier.fillMaxSize().padding(Spacing.sm), readOnly = true, acceptEnabled = !state.busy,
            onReadFull = { session -> readerSession = session; readerId = task.id },
                initialSession = if (task.id == requirementBranchId) branchSessionId else selectedRecords[task.id],
            onRecordSelected = { session -> selectedRecords = selectedRecords + (task.id to session) })
    }
    val diagnostics = LocalProjectDiagnostics.current
    val sessionMenu = LocalProjectChatMenu.current
    val header: @Composable (@Composable (() -> Unit) -> Unit) -> Unit = { mapMenu ->
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Surface(shape = RoundedCornerShape(Radius.mdLarge), color = MaterialTheme.semanticColors.cardSurface,
            modifier = Modifier.fillMaxWidth().testTag("project_workbench_header")) {
            Row(Modifier.fillMaxWidth().padding(start = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier.weight(1f).padding(vertical = Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                Text(
                    project?.title.orEmpty(),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    stringResource(
                        R.string.project_workbench_progress,
                        executableTasks.count {
                            ProjectWorkflowPlan.delivered(it)
                        },
                        executableTasks.size
                    ),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp)) {
                    Icon(FeatherIcons.MoreVertical, stringResource(R.string.project_view_actions))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.session_diagnostics_title)) },
                        enabled = diagnostics != null,
                        modifier = Modifier.testTag("project_session_diagnostics"),
                        onClick = { menuOpen = false; diagnostics?.invoke() })
                    if (projectId in state.activeProjectIds) DropdownMenuItem(
                        text = { Text(stringResource(R.string.project_flow_stop)) },
                        leadingIcon = { Icon(FeatherIcons.Square, null) },
                        modifier = Modifier.testTag("project_flow_stop"),
                        onClick = { menuOpen = false; viewModel.stopProject(projectId) })
                    else DropdownMenuItem(text = { Text(stringResource(if (selectedBranch != null && !branchHasChildren)
                        R.string.project_branch_plan_start else R.string.project_flow_start)) },
                        leadingIcon = { Icon(FeatherIcons.Play, null) },
                        enabled = !state.loading && !state.busy && !planning &&
                            (
                                selectedBranch != null && !branchHasChildren || executableTasks.any {
                                    !ProjectWorkflowPlan.delivered(it)
                                } ||
                                executableTasks.isEmpty() && (!project?.requirements.isNullOrBlank() ||
                                    !project?.purpose.isNullOrBlank())),
                        modifier = Modifier.testTag("project_flow_start"),
                        onClick = {
                            menuOpen = false
                            if (selectedBranch != null) viewModel.startRequirementBranch(projectId, selectedBranch.id)
                            else viewModel.startProject(projectId)
                        })
                    DropdownMenuItem(text = { Text(stringResource(R.string.project_task_overview)) },
                        onClick = { menuOpen = false; overview = true })
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (viewMode == "map") R.string.project_task_tree else R.string.project_task_map
                                )
                            )
                        },
                        modifier = Modifier.testTag("project_mode_toggle"),
                        onClick = { expandedId = null; viewMode = if (viewMode == "map") "tree" else "map"; menuOpen =
                            false })
                    DropdownMenuItem(text = { Text(stringResource(R.string.project_add_task)) }, enabled = !state.busy,
                        modifier = Modifier.testTag("project_add_task"),
                        onClick = { addingParentId = null; adding = true; menuOpen = false })
                    mapMenu { menuOpen = false }
                    sessionMenu { menuOpen = false }
                }
            }
            }
        }
        tasks.firstOrNull { it.id == requirementBranchId && it.isRequirementBranch }?.let { selected ->
            Text(stringResource(R.string.project_branch_composer, selected.title),
                style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("project_branch_composer"))
        }
        if (selectedBranch != null) TextButton(enabled = !state.busy && !planning,
            modifier = Modifier.testTag("project_branch_delete"), onClick = { deletingBranchId = selectedBranch.id }) {
            Text(stringResource(R.string.project_branch_delete))
        }
        if (planning) Column(Modifier.fillMaxWidth().testTag("project_planning"),
            verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Text(
                stringResource(R.string.project_planning),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (ruleFallback) Surface(shape = RoundedCornerShape(Radius.mdLarge),
            color = MaterialTheme.semanticColors.warningContainer,
            contentColor = MaterialTheme.semanticColors.onWarningContainer,
            modifier = Modifier.fillMaxWidth().testTag("project_rule_fallback")
        ) {
            Text(
                stringResource(R.string.project_rule_fallback),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(Spacing.sm)
            )
        }
        if (tasks.isEmpty() && !planning) Text(stringResource(R.string.project_created_next_step),
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("project_empty_next_step"))
        state.error?.let { Text(stringResource(R.string.project_task_error,
            if (it == "BRANCH_EXTERNAL_DEPENDENCY") stringResource(R.string
            .project_task_delete_dependency) else projectTaskExecutionReasonLabel(it)),
            color = MaterialTheme.colorScheme.error) }
        tasks.firstOrNull { it.id == expandedId }?.let { task ->
            TextButton(enabled = !state.busy && !planning, onClick = { deletingBranchId = task.id },
                modifier = Modifier.testTag("project_task_delete_${task.id}")) {
                Text(stringResource(R.string.project_task_delete))
            }
            TextButton(onClick = { readerSession = selectedRecords[task.id]; readerId = task.id },
                modifier = Modifier.fillMaxWidth().testTag("task_open_reader")) {
                Text(stringResource(R.string.project_process_read_full))
            }
        }
        approvals()
        if (viewMode == "tree") Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            TextButton(enabled = !state.busy && !planning, onClick = { addingParentId = null; adding = true },
                modifier = Modifier.testTag("project_new_requirement_branch")) {
                Text(stringResource(R.string.project_workbench_new_branch))
            }
        }
        }
    }
    val sessionIds = remember(project?.flowSessionIds, tasks) {
        (project?.flowSessionIds.orEmpty() + tasks.flatMap { it.sessionIds + it.processSessionIds }).distinct()
    }
    val projectWorkspace = project?.workspace.orEmpty()
    val receiptsFlow = remember(viewModel, projectWorkspace, sessionIds) {
        viewModel.projectReceipts(projectWorkspace, sessionIds)
    }
    val callUsageFlow = remember(viewModel, projectWorkspace, sessionIds) {
        viewModel.projectCallUsage(projectWorkspace, sessionIds)
    }
    val receipts by receiptsFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val callUsage by callUsageFlow.collectAsStateWithLifecycle(
        initialValue = com.aharou.feature.agent.data.local.dao.ProjectCallUsage())
    val dragConnection = rememberContentDragConnection(onContentDrag)
    BoxWithConstraints(
        Modifier.fillMaxSize().statusBarsPadding().nestedScroll(
            dragConnection
        ).padding(horizontal = Spacing.sm)
    ) {
            val processHeight = (maxHeight * PROCESS_HEIGHT_FRACTION).coerceIn(240.dp, 640.dp)
            Column(Modifier.fillMaxSize()) {
                ProjectWorkbenchNavigation(selected = workbenchTab, onSelect = { workbenchTab = it })
                if (workbenchTab != "tasks") {
                    ProjectWorkbenchPanel(tab = workbenchTab, tasks = executableTasks,
                        receipts = receipts, callUsage = callUsage,
                        onOpenTask = { task -> workbenchTab = "tasks"; toggle(task.id) })
                } else if (viewMode == "map") Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                ProjectTaskMap(
                    projectId,
                    stringResource(
                        R.string.project_main_conversation
                    ),
                    tasks, processId = expandedId,
                onOpenProcess = { id -> expandedId = id; viewModel.select(id)
                    if (tasks.any { it.id == id && it.isRequirementBranch }) onSelectRequirementBranch(id) },
                        onDismissProcess = { expandedId = null },
                onSupplement = {}, onAddChild = { task -> addingParentId = task?.id; adding = true },
                    onContentDrag = onContentDrag,
                onOpenRoot = { toggle(rootId) }, rootConversation = rootConversation,
                modifier = Modifier.fillMaxSize().testTag("project_map_body"), header = header, process = process)
                }
                tasks.firstOrNull { it.id == requirementBranchId && it.isRequirementBranch }?.let { branch ->
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxWidth().height(processHeight / 2).testTag("project_branch_inline")) {
                        Column {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    branch.title,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleSmall
                                )
                                TextButton(onClick = { addingParentId = branch.id; adding = true },
                                    enabled = !state.busy,
                                    modifier = Modifier.testTag("task_add_child_${branch.id}")) {
                                    Text(stringResource(R.string.project_node_add_child))
                                }
                            }
                            Box(Modifier.weight(1f).fillMaxWidth()) { process(branch) }
                        }
                    }
                }
            } else {
                header {}
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth().testTag("project_tree_body"),
                    verticalArrangement = Arrangement.spacedBy(Spacing.xs)
                ) {
                item(key = "project-root") {
                    Surface(
                        shape = RoundedCornerShape(Radius.mdLarge),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .clickable { toggle(rootId) }
                            .testTag("task_node_root")) {
                        Column(Modifier.padding(Spacing.sm)) {
                            Text(
                                stringResource(R.string.project_main_conversation),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmall
                            )
                            Text(
                                stringResource(R.string.project_process_hint),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
                if (expandedId == rootId) item(key = "project-root-conversation") {
                    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxWidth().height(processHeight).testTag("project_root_conversation")) {
                        rootConversation()
                    }
                }
                items(ProjectTaskGraph.visibleTree(tasks, "", null, collapsed), key = { it.task.id }) { row ->
                    val expanded = expandedId == row.task.id
                    Column(Modifier.fillMaxWidth()) {
                        Row(Modifier.fillMaxWidth().padding(start = (row.depth.coerceAtMost(maximumValue = 10) *
                            12).dp)) {
                            Text("└─", modifier = Modifier.padding(top = Spacing.md))
                            Surface(shape = MaterialTheme.shapes.medium,
                                color = if (expanded) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme
                                    .colorScheme.surfaceContainer,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                    .clickable { toggle(row.task.id) }
                                    .testTag("task_node_${row.task.id}")) {
                                Row(Modifier.padding(Spacing.sm)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(row.task.title, style = MaterialTheme.typography.titleSmall)
                                        Text(if (row.task.isRequirementBranch) stringResource(R.string
                                            .project_requirement_branch)
                                            else projectTaskStatusLabel(row.task.status),
                                                style = MaterialTheme.typography.labelSmall)
                                        if (!row.task.isRequirementBranch) Text(row.task.owner
                                            .ifBlank { stringResource(R.string.project_flow_default_member) },
                                            style = MaterialTheme.typography.labelSmall)
                                    }
                                    Text(stringResource(if (expanded) R.string.project_process_collapse else R.string
                                        .project_process_expand), style = MaterialTheme.typography.labelSmall)
                                    if (tasks.any { it.parentId == row.task.id }) TextButton(onClick = {
                                        collapsed = if (row.task.id in collapsed) collapsed -
                                            row.task.id else collapsed + row.task.id
                                    }, modifier = Modifier.heightIn(min = 48.dp)) {
                                        Text(stringResource(if (row.task.id in collapsed) R.string
                                            .project_task_expand else R.string.project_task_collapse))
                                    }
                                }
                            }
                        }
                        if (expanded) {
                            TextButton(onClick = { addingParentId = row.task.id; adding = true }, enabled = !state.busy,
                                modifier = Modifier.testTag("task_add_child_${row.task.id}")) {
                                Text(stringResource(R.string.project_node_add_child))
                            }
                            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.fillMaxWidth().height(processHeight)
                                    .then(if (row.task.isRequirementBranch) Modifier
                                        .testTag("project_branch_inline") else Modifier)) { process(row.task) }
                        }
                    }
                }
            }
            }
        }
    }
    tasks.firstOrNull { it.id == readerId }?.let { task ->
        Dialog(onDismissRequest = { readerId = null }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                Modifier.fillMaxSize().testTag("task_detail_reader"),
                color = MaterialTheme.colorScheme.background
            ) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(Spacing.md)) {
                    Row(Modifier.fillMaxWidth()) {
                        Text(
                            task.title,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                            maxLines = 2
                        )
                        TextButton(onClick = { readerId = null }) { Text(stringResource(R.string.project_close)) }
                    }
                    ProjectTaskProcess(task, tasks, onEdit = {}, onAccept = { viewModel.accept(task) },
                        conversation = conversation,
                        modifier = Modifier.weight(1f).fillMaxWidth(), readOnly = true, acceptEnabled = !state.busy,
                        initialSession = readerSession,
                        onRecordSelected = { session -> selectedRecords = selectedRecords + (task.id to session) })
                }
            }
        }
    }
    tasks.singleOrNull { it.id == deletingBranchId }?.let { branch ->
        AlertDialog(onDismissRequest = { deletingBranchId = null },
            title = { Text(stringResource(R.string.project_task_delete)) },
            text = { Text(stringResource(R.string.project_branch_delete_confirm, branch.title,
                ProjectTaskGraph.subtree(branch.id, tasks).size - 1)) },
            confirmButton = {
                TextButton(
                    enabled = !state.busy && !planning,
                    modifier = Modifier.testTag("project_branch_delete_confirm"),
                onClick = {
                    val removedIds = ProjectTaskGraph.subtree(branch.id, tasks).map { it.id }.toSet()
                    val onDeleted = {
                        if (currentBranchId in removedIds) {
                            selectCurrentBranch(null)
                            if (projectRootExpansionRequest == null) expandedId = rootId
                            else projectRootExpansionRequest.value = true
                        }
                    }
                    if (branch.isRequirementBranch) viewModel.deleteRequirementBranch(projectId, branch.id, onDeleted)
                    else viewModel.deleteTask(projectId, branch.id, onDeleted)
                    deletingBranchId = null
                }) { Text(stringResource(R.string.project_task_delete)) } },
            dismissButton = {
                TextButton(onClick = {
                    deletingBranchId = null
                }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }
    if (adding) ProjectTaskAddSheet(parentTitle = tasks.firstOrNull { it.id == addingParentId }?.title,
        busy = state.busy, onSubmit = { description ->
            viewModel.createRequirementBranch(projectId, description, parentId = addingParentId) { branchId ->
                expandedId = branchId
                onSelectRequirementBranch(branchId)
                adding = false
            }
        }, onDismiss = { adding = false })
    if (overview && project != null) AlertDialog(onDismissRequest = { overview = false },
        title = { Text(project.title) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                        listOf(
                            "short" to stringResource(R.string.project_horizon_short),
                            "medium" to stringResource(R.string.project_horizon_medium),
                            "long" to stringResource(R.string.project_horizon_long)
                        ).forEach { (value, label) ->
                            FilterChip(
                                selected = horizon == value,
                                onClick = { horizon = value },
                                label = { Text(label) }
                            )
                        }
                    }
                    com.aharou.core.ui.AppTextField(executionTeam, {
                        executionTeam = it
                    }, label = stringResource(R.string.project_execution_team))
                    Text(
                        stringResource(R.string.project_execution_team_hint),
                        style = MaterialTheme.typography.bodySmall
                    )
                    com.aharou.core.ui.AppTextField(
                        goal,
                        {
                            goal = it
                        },
                        label = stringResource(
                            R.string.project_overall_goal
                        ),
                        minLines = 2,
                        singleLine = false
                    )
                    com.aharou.core.ui.AppTextField(
                        acceptance,
                        {
                            acceptance = it
                        },
                        label = stringResource(
                            R.string.project_goal_acceptance
                        ),
                        minLines = 2,
                        singleLine = false
                    )
                    if (project.goalCheckpoint.isNotBlank()) Text(
                        com.aharou.feature.agent.domain.task.ProjectGoalPlan.label(project.goalCheckpoint))
                    TextButton(enabled = !state.busy && !planning && projectId !in state.activeProjectIds,
                        onClick = {
                            viewModel.saveProjectGoal(
                                project,
                                horizon,
                                goal,
                                acceptance,
                                executionTeam.ifBlank {
                                    if (project.executionTeam == null) null else "auto"
                                }
                            )
                        }
                    ) { Text(stringResource(R.string.project_goal_save)) }
                if (project.purpose.isNotBlank()) {
                    Text(stringResource(R.string.project_purpose), style = MaterialTheme.typography.labelLarge)
                    Text(project.purpose)
                }
                if (project.requirements.isNotBlank()) {
                    Text(stringResource(R.string.project_requirements), style = MaterialTheme.typography.labelLarge)
                    Text(project.requirements)
                    com.aharou.core.translation.TranslationPreview(project.requirements)
                }
            }
        },
        confirmButton = { TextButton(onClick = { overview = false }) { Text(stringResource(R.string.project_close)) } })

}

@Composable
internal fun projectTaskStatusLabel(status: ProjectTaskStatus): String = stringResource(when (status) {
    ProjectTaskStatus.DRAFT -> R.string.project_task_state_draft
    ProjectTaskStatus.READY -> R.string.project_task_state_ready
    ProjectTaskStatus.RUNNING -> R.string.project_task_state_running
    ProjectTaskStatus.REVIEW -> R.string.project_task_state_review
    ProjectTaskStatus.DONE -> R.string.project_task_state_done
    ProjectTaskStatus.BLOCKED -> R.string.project_task_state_blocked
})

@Composable
internal fun projectTaskExecutionReasonLabel(reason: String): String = when (reason) {
    "REQUIREMENTS_CHANGED", "UPSTREAM_CHANGED" -> stringResource(R.string.project_task_requirements_changed)
    "WAITING_DEPENDENCIES" -> stringResource(R.string.project_task_wait_dependencies)
    "STOPPED" -> stringResource(R.string.project_task_stopped)
    "PROJECT_PLANNING" -> stringResource(R.string.project_delete_planning)
    "PROJECT_NOT_READY" -> stringResource(R.string.project_delete_not_ready)
    "PROJECT_BUSY" -> stringResource(R.string.project_workspace_busy)
    "FAILED", "TASK_EXECUTION_FAILED" -> stringResource(R.string.project_task_failed)
    "INTERRUPTED_PREVIOUS_PROCESS" -> stringResource(R.string.project_task_interrupted)
    "SUCCEEDED" -> stringResource(R.string.project_task_execution_finished)
    "PROJECT_PLAN_STALE" -> stringResource(R.string.pmap_preview_stale)
    else -> if (reason.startsWith("PROJECT_TEAM_BLOCKED:"))
        stringResource(R.string.pmap_team_blocked, reason.substringAfter(':').trim()) else reason
}
