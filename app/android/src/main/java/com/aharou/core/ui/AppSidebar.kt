package com.aharou.core.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.aharou.R
import com.aharou.feature.onboarding.presentation.onboardingTarget
import com.aharou.core.theme.Spacing
import com.aharou.core.theme.semanticColors
import com.aharou.feature.agent.domain.task.ProjectPlan
import compose.icons.FeatherIcons
import compose.icons.feathericons.Code
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Folder
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.MoreVertical
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Tool

private const val PROJECTS_WEIGHT = 0.44f
private const val SESSIONS_WEIGHT = 0.56f

/** Read-only UI projections. Project-linked sessions appear only inside their owning project group. */
data class SidebarSessionItem(
    val id: String,
    val title: String,
    val workspace: String,
    val isProjectSession: Boolean = false,
    val projectId: String? = null,
    val selected: Boolean = false,
    val isExecuting: Boolean = false,
    val awaitingPermission: Boolean = false,
    val pinned: Boolean = false,
    val forkOrigin: String? = null,
)

data class SidebarWorkspaceItem(val name: String, val path: String, val available: Boolean)

data class SidebarProjectItem(
    val id: String,
    val title: String,
    val workspace: String = "",
    val sessions: List<SidebarSessionItem> = emptyList(),
    val selected: Boolean = false,
)

private enum class SidebarIndex { CONTENT, SETTINGS, FEATURES }

@Composable
private fun SidebarBottomButton(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    testTag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).semantics { this.selected = selected }.testTag(testTag),
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            contentColor =
                if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        shape = RoundedCornerShape(12.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(Spacing.xs))
        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
private fun SidebarEmptyRow(stringId: Int) {
    Text(stringResource(stringId), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.semanticColors.subtleText,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm))
}

@Composable
fun AppSidebar(
    projects: List<SidebarProjectItem>,
    sessions: List<SidebarSessionItem>,
    selectedIndex: Int,
    onIndexSelected: (Int) -> Unit,
    onProjectSelected: (String, String) -> Unit,
    onSessionSelected: (String) -> Unit,
    settingsContent: @Composable (() -> Unit)? = null,
    featuresContent: @Composable (() -> Unit)? = null,
    onCreateProject: (() -> Unit)? = null,
    onCreateSession: (() -> Unit)? = null,
    onDeleteSession: ((String) -> Unit)? = null,
    onRenameSession: ((String, String) -> Unit)? = null,
    onTogglePinSession: ((String) -> Unit)? = null,
    availableWorkspaces: List<SidebarWorkspaceItem> = emptyList(),
    onMoveSession: ((String, String) -> Unit)? = null,
    onboardingSettingsTarget: Boolean = false,
    drawerOpen: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var projectsExpanded by rememberSaveable { mutableStateOf(true) }
    var sessionsExpanded by rememberSaveable { mutableStateOf(true) }
    var expandedProjectIds by rememberSaveable { mutableStateOf(emptySet<String>()) }
    var index by rememberSaveable { mutableStateOf(SidebarIndex.CONTENT) }
    LaunchedEffect(selectedIndex) {
        index = when (selectedIndex) {
            1 -> SidebarIndex.SETTINGS
            2 -> SidebarIndex.FEATURES
            else -> SidebarIndex.CONTENT
        }
    }
    val activeIndex = index

    Column((if (drawerOpen) modifier.fillMaxHeight().width(320.dp) else modifier.size(0.dp)).testTag("app_sidebar")) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(36.dp),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primary,
            ) {
                Icon(
                    FeatherIcons.Code,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.padding(8.dp)
                )
            }
            Spacer(Modifier.width(Spacing.sm))
            Column {
                Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                Text(
                    "${stringResource(
                        R.string.sidebar_projects_title
                    )} · ${stringResource(R.string.sidebar_sessions_title)}",
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider()
        AnimatedContent(activeIndex, label = "sidebar_index_content", modifier = Modifier.weight(1f)) { page ->
            when (page) {
                SidebarIndex.SETTINGS -> settingsContent?.invoke() ?: SidebarEmptyIndex(R.string.settings_title)
                SidebarIndex.FEATURES -> featuresContent?.invoke() ?: SidebarEmptyIndex(R.string.sidebar_features_title)
                SidebarIndex.CONTENT -> ProjectSessionIndex(
                    projects = projects,
                    sessions = sessions,
                    projectsExpanded = projectsExpanded,
                    sessionsExpanded = sessionsExpanded,
                    expandedProjectIds = expandedProjectIds,
                    onProjectSessionsExpanded = { id -> expandedProjectIds = if (id in
                        expandedProjectIds) expandedProjectIds - id else expandedProjectIds + id },
                    onProjectsExpanded = { projectsExpanded = it },
                    onSessionsExpanded = { sessionsExpanded = it },
                    onProjectSelected = { workspace, id ->
                        index = SidebarIndex.CONTENT
                        onIndexSelected(0)
                        onProjectSelected(workspace, id)
                    },
                    onSessionSelected = { id ->
                        index = SidebarIndex.CONTENT
                        onIndexSelected(0)
                        onSessionSelected(id)
                    },
                    onCreateProject = onCreateProject,
                    onCreateSession = onCreateSession,
                    onDeleteSession = onDeleteSession,
                    onRenameSession = onRenameSession,
                    onTogglePinSession = onTogglePinSession,
                    availableWorkspaces = availableWorkspaces,
                    onMoveSession = onMoveSession,
                )
            }
        }
        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            SidebarBottomButton(
                title = stringResource(R.string.settings_title), icon = FeatherIcons.Settings,
                selected = activeIndex == SidebarIndex.SETTINGS,
                testTag = "sidebar_bottom_settings",
                modifier = Modifier.weight(1f).then(
                    if (onboardingSettingsTarget) Modifier.onboardingTarget(com.aharou.feature.onboarding.domain
                        .OnboardingStep.ENTER_SETTINGS)
                    else Modifier
                ),
            ) {
                index = if (activeIndex == SidebarIndex.SETTINGS) SidebarIndex.CONTENT else SidebarIndex.SETTINGS
                onIndexSelected(if (activeIndex == SidebarIndex.SETTINGS) 0 else 1)
            }
            SidebarBottomButton(
                title = stringResource(R.string.sidebar_features_title), icon = FeatherIcons.Tool,
                selected = activeIndex == SidebarIndex.FEATURES,
                testTag = "sidebar_bottom_features",
                modifier = Modifier.weight(1f),
            ) {
                index = if (activeIndex == SidebarIndex.FEATURES) SidebarIndex.CONTENT else SidebarIndex.FEATURES
                onIndexSelected(if (activeIndex == SidebarIndex.FEATURES) 0 else 2)
            }
        }
    }
}

@Composable
private fun SidebarEmptyIndex(title: Int) {
    Column(Modifier.fillMaxSize().padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
        Text(stringResource(title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.sidebar_choose_item), color = MaterialTheme.semanticColors.subtleText)
    }
}

private fun projectKey(project: SidebarProjectItem) = "${project.workspace.length}:${project.workspace}${project.id}"

@Composable
private fun ProjectSessionIndex(
    projects: List<SidebarProjectItem>,
    sessions: List<SidebarSessionItem>,
    projectsExpanded: Boolean,
    sessionsExpanded: Boolean,
    expandedProjectIds: Set<String>,
    onProjectSessionsExpanded: (String) -> Unit,
    onProjectsExpanded: (Boolean) -> Unit,
    onSessionsExpanded: (Boolean) -> Unit,
    onProjectSelected: (String, String) -> Unit,
    onSessionSelected: (String) -> Unit,
    onCreateProject: (() -> Unit)?,
    onCreateSession: (() -> Unit)?,
    onDeleteSession: ((String) -> Unit)?,
    onRenameSession: ((String, String) -> Unit)?,
    onTogglePinSession: ((String) -> Unit)?,
    availableWorkspaces: List<SidebarWorkspaceItem>,
    onMoveSession: ((String, String) -> Unit)?,
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sidebar_projects_title), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f))
            onCreateProject?.let {
                IconButton(onClick = it, modifier = Modifier.size(48.dp).testTag("sidebar_project_create")) {
                    Icon(FeatherIcons.Plus, contentDescription = stringResource(R.string.sidebar_create_project))
                }
            }
            IconButton(onClick = { onProjectsExpanded(!projectsExpanded) },
                modifier = Modifier.size(48.dp)
                    .testTag(
                        if (projectsExpanded) "sidebar_section_projects" else "sidebar_section_projects_collapsed"
                    )
            ) {
                Icon(if (projectsExpanded) FeatherIcons.ChevronDown else FeatherIcons.ChevronRight,
                    contentDescription = stringResource(
                        if (projectsExpanded) R.string.sidebar_collapse_projects else R.string.sidebar_expand_projects
                    )
                )
            }
        }
        if (projectsExpanded) {
            LazyColumn(
                Modifier.weight(if (sessionsExpanded) PROJECTS_WEIGHT else 1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)
            ) {
                if (projects.isEmpty()) item { SidebarEmptyRow(R.string.sidebar_no_projects) }
                items(projects, key = { "project:${projectKey(it)}" }) { project ->
                    val key = projectKey(project)
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(onClick = { onProjectSelected(project.workspace, project.id) },
                                modifier = Modifier.weight(1f).semantics { selected = project.selected }
                                    .testTag("sidebar_project_$key"),
                                color = if (project.selected) MaterialTheme.colorScheme
                                    .primaryContainer else MaterialTheme.colorScheme.surface,
                                shape = RoundedCornerShape(12.dp)) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        FeatherIcons.Folder,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = if (project.selected) MaterialTheme.colorScheme
                                            .primary else MaterialTheme.colorScheme.onSurfaceVariant)
                                    Spacer(Modifier.width(Spacing.sm))
                                    Column(Modifier.weight(1f)) {
                                        Text(project.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight =
                                                if (project.selected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (project.selected) MaterialTheme.colorScheme
                                                .primary else MaterialTheme.colorScheme.onSurface)
                                        if (project.workspace.isNotBlank()) Text(project.workspace,
                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.semanticColors.subtleText)
                                    }
                                }
                            }
                            if (project.sessions.isNotEmpty()) {
                                val projectSessionsExpanded = key in expandedProjectIds
                                val projectSessionsStateDescription = stringResource(
                                    if (projectSessionsExpanded) R.string.sidebar_project_sessions_expanded
                                    else R.string.sidebar_project_sessions_collapsed)
                                IconButton(
                                    onClick = { onProjectSessionsExpanded(key) },
                                    modifier = Modifier.size(48.dp).semantics {
                                        stateDescription = projectSessionsStateDescription
                                    }.testTag("sidebar_project_sessions_$key"),
                                ) {
                                    Icon(if (projectSessionsExpanded) FeatherIcons.ChevronDown else FeatherIcons.ChevronRight,
                                        contentDescription = stringResource(
                                            R.string.sidebar_open_project_sessions,
                                            project.title
                                        )
                                    )
                                }
                            }
                        }
                        if (key in expandedProjectIds) project.sessions.forEach { session ->
                            SidebarSessionRow(session, onSessionSelected, onDeleteSession, onRenameSession,
                                onTogglePinSession,
                                availableWorkspaces, onMoveSession,
                                modifier = Modifier.padding(
                                    start = Spacing.lg
                                ).testTag("sidebar_session_${session.id}")
                            )
                        }
                    }
                }
            }
        } else {
            Spacer(Modifier.heightIn(min = 0.dp))
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.sidebar_sessions_title), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f))
            onCreateSession?.let {
                IconButton(
                    onClick = it,
                    modifier = Modifier.size(48.dp).testTag("sidebar_session_create")
                ) {
                Icon(FeatherIcons.Plus, contentDescription = stringResource(R.string.chat_new_session))
            } }
            IconButton(onClick = { onSessionsExpanded(!sessionsExpanded) },
                modifier = Modifier.size(48.dp)
                    .testTag(
                        if (sessionsExpanded) "sidebar_section_sessions" else "sidebar_section_sessions_collapsed"
                    )
            ) {
                Icon(if (sessionsExpanded) FeatherIcons.ChevronDown else FeatherIcons.ChevronRight,
                    contentDescription = stringResource(
                        if (sessionsExpanded) R.string.sidebar_session_collapse else R.string.sidebar_session_expand
                    )
                )
            }
        }
        if (sessionsExpanded) {
            LazyColumn(
                Modifier.weight(
                    if (projectsExpanded) SESSIONS_WEIGHT else 1f
                ).fillMaxWidth().testTag("sidebar_session_list"),
                verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                if (sessions.isEmpty()) item { SidebarEmptyRow(R.string.session_list_empty) }
                sessions.groupBy { it.workspace }.toSortedMap().forEach { (workspace, rows) ->
                    item(key = "session-workspace:$workspace") {
                        Text(workspace.ifBlank { stringResource(R.string.common_workspace) },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.semanticColors.subtleText,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.xs)
                                .testTag("sidebar_workspace_$workspace"))
                    }
                    items(rows, key = { "session:${it.id}" }) { session ->
                        SidebarSessionRow(session, onSessionSelected, onDeleteSession, onRenameSession,
                            onTogglePinSession,
                            availableWorkspaces,
                            onMoveSession,
                            modifier = Modifier.testTag("sidebar_session_${session.id}")
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SidebarSessionRow(
    session: SidebarSessionItem,
    onSessionSelected: (String) -> Unit,
    onDeleteSession: ((String) -> Unit)?,
    onRenameSession: ((String, String) -> Unit)?,
    onTogglePinSession: ((String) -> Unit)?,
    availableWorkspaces: List<SidebarWorkspaceItem>,
    onMoveSession: ((String, String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var menuExpanded by rememberSaveable(session.id) { mutableStateOf(false) }
    var confirmDelete by rememberSaveable(session.id) { mutableStateOf(false) }
    var renameDialog by rememberSaveable(session.id) { mutableStateOf(false) }
    var renameText by rememberSaveable(session.id) { mutableStateOf(session.title) }
    var moveWorkspaceOpen by rememberSaveable(session.id) { mutableStateOf(false) }
    val moveSession = onMoveSession?.takeUnless { session.isProjectSession }
    val canEdit = onRenameSession != null || onDeleteSession != null
    Surface(modifier = modifier.fillMaxWidth().padding(horizontal = Spacing.xs),
        shape = RoundedCornerShape(12.dp), color = if (session.pinned) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.semanticColors.cardSurface) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(onClick = { onSessionSelected(session.id) },
                modifier = Modifier.weight(1f).semantics { selected = session.selected },
                color = androidx.compose.ui.graphics.Color.Transparent) {
                Column(Modifier.padding(horizontal = Spacing.md, vertical = Spacing.sm)) {
                    Text(session.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (session.selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (session.selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme
                            .onSurface)
                    session.forkOrigin?.let { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.semanticColors.subtleText) }
                }
            }
            if (session.awaitingPermission || session.isExecuting) {
                Surface(
                    modifier = Modifier.padding(
                        horizontal = Spacing.xs
                    ).testTag("sidebar_session_status_${session.id}"),
                    shape = RoundedCornerShape(8.dp),
                    color = if (session.awaitingPermission) MaterialTheme.semanticColors.warningContainer
                    else MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        stringResource(if (session.awaitingPermission) R.string
                            .sidebar_session_waiting_permission_status
                            else R.string.subagent_card_status_running),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (session.awaitingPermission) MaterialTheme.semanticColors.onWarningContainer
                        else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                    )
                }
            }
            if (onTogglePinSession != null || canEdit || moveSession != null) {
                Box {
                    IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(48.dp)
                        .testTag("sidebar_session_menu_${session.id}")) {
                        Icon(
                            FeatherIcons.MoreVertical,
                            contentDescription = stringResource(R.string.sidebar_session_actions)
                        )
                    }
                    androidx.compose.material3.DropdownMenu(expanded = menuExpanded, onDismissRequest = {
                        menuExpanded = false
                    }) {
                        onTogglePinSession?.let { action -> androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(if (session.pinned) R.string.sidebar_session_unpin else R
                                .string.sidebar_session_pin)) },
                            onClick = { menuExpanded = false; action(session.id) },
                        ) }
                        onRenameSession?.let { androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(R.string.sidebar_session_rename)) },
                            onClick = { menuExpanded = false; renameText = session.title; renameDialog = true },
                        ) }
                        if (moveSession != null) {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.sidebar_session_move)) },
                                enabled = !session.isExecuting && !session.awaitingPermission,
                                onClick = { menuExpanded = false; moveWorkspaceOpen = true },
                            )
                        }
                        onDeleteSession?.let {
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(stringResource(R.string.sidebar_session_delete)) },
                                onClick = { menuExpanded = false; confirmDelete = true },
                            )
                        }
                    }
                }
            }
        }
    }
    if (moveWorkspaceOpen && moveSession != null) androidx.compose.material3.AlertDialog(
        onDismissRequest = { moveWorkspaceOpen = false },
        title = { Text(stringResource(R.string.sidebar_session_move_title)) },
        text = { Column {
            availableWorkspaces.filter { it.available && it.path != session.workspace }.forEach { workspace ->
                TextButton(onClick = {
                    moveWorkspaceOpen = false
                    moveSession(session.id, workspace.path)
                }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(workspace.name) }
            }
        } },
        confirmButton = { TextButton(onClick = { moveWorkspaceOpen =
            false }) { Text(stringResource(R.string.common_cancel)) } },
    )
    if (renameDialog && onRenameSession != null) androidx.compose.material3.AlertDialog(
        properties = DialogProperties(usePlatformDefaultWidth = false),
        onDismissRequest = { renameDialog = false },
        title = { Text(stringResource(R.string.sidebar_session_rename_title)) },
        text = {
            AppTextField(renameText, {
                renameText = it
            }, label = stringResource(R.string.sidebar_session_title_label), singleLine = true)
        },
        confirmButton = { TextButton(enabled = renameText.isNotBlank(), onClick = {
            renameDialog = false
            onRenameSession(session.id, renameText.trim())
        }) { Text(stringResource(R.string.common_save)) } },
        dismissButton = { TextButton(onClick = { renameDialog =
            false }) { Text(stringResource(R.string.common_cancel)) } },
    )
    if (confirmDelete && onDeleteSession != null) androidx.compose.material3.AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(stringResource(R.string.sidebar_session_delete_title, session.title)) },
        confirmButton = { TextButton(onClick = { confirmDelete = false; onDeleteSession(session.id) }) {
            Text(stringResource(R.string.sidebar_session_delete))
        } },
        dismissButton = { TextButton(onClick = { confirmDelete =
            false }) { Text(stringResource(R.string.common_cancel)) } },
    )
}
