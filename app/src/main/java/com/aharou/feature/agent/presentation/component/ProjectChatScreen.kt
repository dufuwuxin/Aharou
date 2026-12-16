package com.aharou.feature.agent.presentation.component

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aharou.R
import com.aharou.feature.agent.presentation.AIAgentViewModel
import com.aharou.feature.agent.presentation.AgentUIMessage
import com.aharou.feature.agent.presentation.ProjectTaskUiState
import com.aharou.feature.agent.presentation.ProjectTaskViewModel
import com.aharou.feature.settings.presentation.SettingsViewModel
import com.aharou.feature.workspace.presentation.WorkspaceViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.ChevronLeft
import compose.icons.feathericons.Menu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

internal data class ProjectChatBinding(
    val sessionId: String?,
    val rootConversation: @Composable () -> Unit,
    val body: @Composable (() -> Unit) -> Unit
)

/** Ordinary unbound chats retain their original list; membership never creates a project. */
@Composable
internal fun rememberProjectChatBinding(agent: AIAgentViewModel, projects: ProjectTaskViewModel,
    onToolDetail: (AgentUIMessage) -> Unit, projectId: String? = null,
    projectWorkspace: String? = null): ProjectChatBinding? {
    val state by projects.state.collectAsStateWithLifecycle()
    val currentSession = agent.currentSessionId.collectAsStateWithLifecycle().value
    val messages by agent.messagesState.collectAsStateWithLifecycle()
    val rootSessions by agent.sessions.collectAsStateWithLifecycle()
    val selectedSession by agent.currentSessionState.collectAsStateWithLifecycle()
    val selectedWorkspace by agent.currentSessionWorkspace.collectAsStateWithLifecycle()
    val indexedSessions = remember(rootSessions, state.indexedSessionWorkspaces) {
        rootSessions.filter { it.parentId == null && it.workspacePath in state.indexedSessionWorkspaces }
    }
    val projectSessionsByProject = remember(state, currentSession, projectId) {
        if (projectId == null) projects.projectSessionIdsByProject() else emptyMap()
    }
    // Deleting a branch drops its session link before the workbench can return to the root.
    var branchOwnerId by remember(projectId, currentSession, state.workspace) { mutableStateOf<String?>(null) }
    val project = state.projects.firstOrNull { candidate ->
        if (projectId != null) candidate.id == projectId && candidate.workspace == state.workspace &&
            (projectWorkspace == null || candidate.workspace == projectWorkspace) else
            indexedSessions.any { it.id == currentSession } &&
            selectedWorkspace == candidate.workspace && candidate.workspace == state.workspace &&
            (currentSession in candidate.flowSessionIds ||
            currentSession in projectSessionsByProject[candidate.workspace to candidate.id].orEmpty() ||
            state.tasks.any { task -> task.projectId == candidate.id && task.workspace == candidate.workspace &&
                (currentSession in task.sessionIds || currentSession in task.processSessionIds) })
    } ?: state.projects.firstOrNull { it.id == branchOwnerId && it.workspace == state.workspace }
    val id = projectId ?: project?.id ?: return null
    val workspace = project?.workspace.orEmpty()
    val currentBranchId = currentSession?.let { session ->
        state.tasks.firstOrNull { task ->
            task.projectId == id && task.workspace == workspace && task.isRequirementBranch &&
                (session in task.sessionIds || session in task.processSessionIds)
        }?.id
    }
    if (projectId == null && currentBranchId != null && workspace == state.workspace) {
        SideEffect { branchOwnerId = id }
    }
    var sessionId by remember(id, workspace) { mutableStateOf<String?>(null) }
    var failed by remember(id, workspace) { mutableStateOf(false) }
    var branchSelectionExplicit by remember(id, workspace, currentSession) { mutableStateOf(false) }
    var requirementBranchId by rememberSaveable(id, workspace, currentSession) { mutableStateOf(currentBranchId) }
    fun indexReady(state: ProjectTaskUiState) =
        state.workspace == workspace && !state.loading && !state.busy && state.error == null &&
            workspace in state.indexedSessionWorkspaces && workspace !in state.failedSessionWorkspaces
    val branchIndexReady = indexReady(state)
    fun ProjectTaskUiState.findBranch(branchId: String?) = if (branchId == null) null else tasks.singleOrNull { task ->
        task.id == branchId && task.projectId == id && task.workspace == workspace && task.isRequirementBranch
    }
    val selectedBranch = state.findBranch(requirementBranchId)
    val rootExpansionRequest = remember(id, workspace) { mutableStateOf(false) }
    val viewMode = if (project != null) key(workspace, id) {
        rememberSaveable { mutableStateOf("map") }
    } else null
    val chooseBranch: (String?) -> Unit = { target ->
        branchSelectionExplicit = true
        if (target != null) rootExpansionRequest.value = false
        if (requirementBranchId != target) { requirementBranchId = target; sessionId = null; failed = false }
    }
    LaunchedEffect(id, workspace, project != null, branchIndexReady, currentSession, currentBranchId,
        branchSelectionExplicit, requirementBranchId, selectedBranch?.id) {
        if (project == null || workspace.isBlank()) return@LaunchedEffect
        if (!branchIndexReady || currentSession != agent.currentSessionId.value) return@LaunchedEffect
        val requestedBranch = if (branchSelectionExplicit) requirementBranchId else currentBranchId
        if (requirementBranchId != requestedBranch) {
            requirementBranchId = requestedBranch
            if (requestedBranch == null || sessionId != currentSession) sessionId = null
            failed = false
            return@LaunchedEffect
        }
        if (requestedBranch != null && selectedBranch == null) {
            requirementBranchId = null
            sessionId = null
            failed = false
            return@LaunchedEffect
        }
        if (sessionId != null && sessionId == currentSession &&
            (requestedBranch == null && currentSession in project.flowSessionIds ||
                requestedBranch != null && selectedBranch?.let { branch ->
                    currentSession in branch.sessionIds || currentSession in branch.processSessionIds
                } == true)) return@LaunchedEffect
        sessionId = null
        failed = false
        try {
            val target = if (requestedBranch == null) projects.ensureProjectSession(id, workspace)
                else projects.ensureBranchSession(requestedBranch, workspace)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val current = agent.currentSessionId.value
            val latestState = projects.state.value
            val latestProject = latestState.projects.singleOrNull {
                it.id == id && it.workspace == workspace
            }
            val targetLinked = if (requestedBranch == null) {
                target in latestProject?.flowSessionIds.orEmpty()
            } else {
                latestState.findBranch(requestedBranch)?.let { branch ->
                    target in branch.sessionIds || target in branch.processSessionIds
                } == true
            }
            val stillBound = current == currentSession && indexReady(latestState) && latestProject != null &&
                targetLinked
            val branchReady = requestedBranch == null || latestState.findBranch(requestedBranch) != null
            val selectionMatches = requirementBranchId == requestedBranch && branchReady
            if (stillBound && selectionMatches) {
                sessionId = target; agent.selectSession(target)
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (agent.currentSessionId.value == currentSession && requirementBranchId == requestedBranch) failed = true
        }
    }
    val bindingFailed = failed || state.error != null || workspace in state.failedSessionWorkspaces
    val rootSessionBound = requirementBranchId == null && currentSession in project?.flowSessionIds.orEmpty()
    val branchSessionBound = requirementBranchId != null && selectedBranch?.let { branch ->
        currentSession in branch.sessionIds || currentSession in branch.processSessionIds
    } == true
    val sessionBound = rootSessionBound || branchSessionBound
    val ready = sessionId != null && currentSession == sessionId && messages.loaded &&
        sessionBound &&
        messages.sessionId == sessionId && selectedSession?.id == sessionId && selectedSession?.parentId == null &&
        selectedWorkspace == workspace && branchIndexReady &&
        (requirementBranchId == null || selectedBranch != null)
    val validSessionId = sessionId.takeIf { ready }
    val rootConversation: @Composable () -> Unit = {
        val records = indexedSessions.filter {
            it.id in project?.flowSessionIds.orEmpty() && it.parentId == null && it.workspacePath == workspace
        }
            .sortedByDescending { it.updatedAt }.map { it.id }
        key(id, workspace) {
            val root = if (!ready) null else
                validSessionId?.takeIf { requirementBranchId == null } ?: records.firstOrNull()
            if (root == null) {
                if (ready) Text("发送项目需求后显示实时过程")
            } else Box(Modifier.testTag("project_root_record_$root")) { ProjectProgressConversation(root,
                agent) { ProjectRootConversation(records, agent, onToolDetail) } }
        }
    }
    return ProjectChatBinding(validSessionId, rootConversation) { collapse ->
        if (project != null && branchIndexReady) ProjectTaskWorkbench(id, projects, onContentDrag = collapse,
            requirementBranchId = requirementBranchId, onSelectRequirementBranch = chooseBranch,
            branchSessionId = validSessionId.takeIf { requirementBranchId != null },
            projectRootExpansionRequest = rootExpansionRequest, projectViewModeState = viewMode,
            rootConversation = rootConversation, conversation = { _, record -> key(record) {
                ProjectProgressConversation(record, agent) { ProjectTaskConversation(record, agent, onToolDetail) }
            } })
        else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (bindingFailed) Text(
                stringResource(R.string.project_chat_binding_failed), color = MaterialTheme.colorScheme.error)
            else CircularProgressIndicator()
        }
    }
}

@Composable
fun ProjectChatScreen(projectId: String, agentViewModel: AIAgentViewModel, projectViewModel: ProjectTaskViewModel,
    settingsViewModel: SettingsViewModel, workspaceViewModel: WorkspaceViewModel,
    onBack: () -> Unit, onToolDetail: (AgentUIMessage) -> Unit,
    onNavigateToTerminal: () -> Unit, onNavigateToGit: () -> Unit, onNavigateToBrowser: () -> Unit,
    onNavigateToSandbox: () -> Unit, onNavigateToShared: () -> Unit, onNavigateToObserve: () -> Unit,
    onOpenSidebar: (() -> Unit)? = null, projectWorkspace: String? = null) {
    val state by projectViewModel.state.collectAsStateWithLifecycle()
    val project = state.projects.singleOrNull { it.id == projectId &&
        (projectWorkspace == null || it.workspace == projectWorkspace) }
    LaunchedEffect(projectId, projectWorkspace, project?.workspace) {
        val workspace = projectWorkspace ?: project?.workspace
        if (workspace != null && state.workspace != workspace) projectViewModel.openProject(projectId, workspace) {}
    }
    val ready = project != null && state.workspace == project.workspace && !state.loading
    val binding = checkNotNull(rememberProjectChatBinding(agentViewModel, projectViewModel, onToolDetail,
        projectId, projectWorkspace))
    var adding by rememberSaveable(projectId, project?.workspace) { mutableStateOf(false) }
    var requirement by rememberSaveable(projectId, project?.workspace) { mutableStateOf("") }
    var submitted by rememberSaveable(projectId, project?.workspace) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.appendSucceededRequest) {
        if (submitted != null && submitted == state.appendSucceededRequest) {
            adding = false
            requirement = ""
            submitted = null
        }
    }
    Column(
        Modifier.fillMaxSize().windowInsetsPadding(
            WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
        )
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp).testTag("project_route_back")) {
                Icon(FeatherIcons.ChevronLeft, stringResource(R.string.project_back))
            }
            onOpenSidebar?.let { open ->
                IconButton(onClick = open, modifier = Modifier.size(48.dp).testTag("project_chat_open_sidebar")) {
                    Icon(FeatherIcons.Menu, stringResource(R.string.primary_navigation_open))
                }
            }
            Text(project?.title ?: stringResource(R.string.pmap_title), modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (ready) TextButton(enabled = !state.busy && projectId !in state.activeProjectIds &&
                (state.workspace to projectId) !in state.planningProjectIds,
                modifier = Modifier.testTag("project_route_add_requirement"), onClick = { adding = true }) {
                Text(stringResource(R.string.pmap_add_requirements))
            }
        }
        if (project == null || !ready) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    when {
                        state.error != null -> {
                            Text(stringResource(R.string.pmap_project_error, state.error.orEmpty()))
                            if (project != null) OutlinedButton(onClick = {
                                projectViewModel.openProject(projectId, projectWorkspace ?: project.workspace) {}
                            }) {
                                Text(stringResource(R.string.pmap_reload))
                            }
                        }
                        state.loading || project != null -> CircularProgressIndicator()
                        else -> Text(stringResource(R.string.pmap_unavailable))
                    }
                }
            }
        } else key(project.workspace, projectId) {
            AIChatPanel(viewModel = agentViewModel, settingsViewModel = settingsViewModel,
                workspaceViewModel = workspaceViewModel,
                bodyOverride = binding.body, floatingComposer = true, composerSessionId = binding.sessionId,
                projectConversation = binding.rootConversation, onNavigateToTerminal = onNavigateToTerminal,
                onNavigateToGit = onNavigateToGit, onNavigateToBrowser = onNavigateToBrowser,
                onNavigateToSandbox = onNavigateToSandbox, onNavigateToShared = onNavigateToShared,
                onNavigateToObserve = onNavigateToObserve, modifier = Modifier.weight(1f))
            if (adding) Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false,
                dismissOnBackPress = false, dismissOnClickOutside = false)) {
                Surface(Modifier.fillMaxSize()) {
                    ProjectRequirementEditor(projectId, state, projectViewModel, requirement,
                        onText = { requirement = it }, onSubmit = { submitted = it },
                        onDismiss = { projectViewModel.dismissRequirementPreview(); adding = false })
                }
            }
        }
    }
}
