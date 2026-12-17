"""Source-contract regression only; this does not exercise Compose clicks or IME."""
import json
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
JAVA = ROOT / "app/android/src/main/java/com/aharou"
COMPONENT = JAVA / "feature/agent/presentation/component"


def source(name):
    path = COMPONENT / name
    return path.read_text() if path.exists() else ""


class ProjectChatComposerContract(unittest.TestCase):
    def assert_branch_binding(self, screen):
        self.assertIn("var requirementBranchId by rememberSaveable(id, workspace, currentSession)", screen)
        self.assertIn("val currentBranchId = currentSession?.let", screen)
        self.assertIn("(session in task.sessionIds || session in task.processSessionIds)", screen)
        self.assertIn("val projectSessionsByProject = remember(state, currentSession, projectId)", screen)
        self.assertIn("currentSession in projectSessionsByProject[candidate.workspace to candidate.id].orEmpty()", screen)
        availability = screen.split("fun indexReady(", 1)[1].split("val branchIndexReady =", 1)[0]
        self.assertIn("state.workspace == workspace && !state.loading && !state.busy && state.error == null", availability)
        self.assertIn("workspace in state.indexedSessionWorkspaces", availability)
        self.assertIn("workspace !in state.failedSessionWorkspaces", availability)
        self.assertIn("var branchSelectionExplicit by remember(id, workspace, currentSession)", screen)
        self.assertIn("fun ProjectTaskUiState.findBranch(branchId: String?)", screen)
        lookup = screen.split("fun ProjectTaskUiState.findBranch(", 1)[1].split("val selectedBranch =", 1)[0]
        for guard in ("tasks.singleOrNull", "task.id == branchId", "task.projectId == id",
                      "task.workspace == workspace", "task.isRequirementBranch"):
            self.assertIn(guard, lookup)
        self.assertIn("val selectedBranch = state.findBranch(requirementBranchId)", screen)
        effects = screen.split("val ready =", 1)[0]
        self.assertIn("val branchIndexReady = indexReady(state)", effects)
        self.assertEqual(1, effects.count("LaunchedEffect("))
        effect = effects.split("LaunchedEffect(", 1)[1]
        keys = effect.split(") {", 1)[0]
        for key in ("currentSession", "branchIndexReady", "requirementBranchId", "selectedBranch?.id"):
            self.assertIn(key, keys)
        for contract in ("if (project == null || workspace.isBlank()) return@LaunchedEffect",
                         "if (!branchIndexReady || currentSession != agent.currentSessionId.value) return@LaunchedEffect",
                         "val requestedBranch = if (branchSelectionExplicit) requirementBranchId else currentBranchId",
                         "if (requirementBranchId != requestedBranch)",
                         "if (requestedBranch == null || sessionId != currentSession) sessionId = null",
                         "if (requestedBranch != null && selectedBranch == null)",
                         "requirementBranchId = null",
                         "if (sessionId != null && sessionId == currentSession &&",
                         "try {",
                         "if (requestedBranch == null) projects.ensureProjectSession(id, workspace)",
                         "else projects.ensureBranchSession(requestedBranch, workspace)",
                         "currentCoroutineContext().ensureActive()",
                         "val latestState = projects.state.value",
                         "val latestProject = latestState.projects.singleOrNull",
                         "it.id == id && it.workspace == workspace",
                         "val targetLinked = if (requestedBranch == null)",
                         "target in latestProject?.flowSessionIds.orEmpty()",
                         "latestState.findBranch(requestedBranch)?.let { branch ->",
                         "target in branch.sessionIds || target in branch.processSessionIds",
                         "val stillBound = current == currentSession && indexReady(latestState) && latestProject != null &&",
                         "targetLinked",
                         "val branchReady = requestedBranch == null || latestState.findBranch(requestedBranch) != null",
                         "val selectionMatches = requirementBranchId == requestedBranch && branchReady",
                         "if (stillBound && selectionMatches)",
                         "sessionId = target; agent.selectSession(target)"):
            self.assertIn(contract, effect)
            effect = effect.split(contract, 1)[1]
        self.assertIn("requirementBranchId = requirementBranchId, onSelectRequirementBranch = chooseBranch", screen)
        self.assertIn("branchSessionId = validSessionId.takeIf { requirementBranchId != null }", screen)

    def test_sidebar_filters_sessions_to_available_indexed_workspaces(self):
        navigation = (JAVA / "AppNavigation.kt").read_text()
        browser = source("WorkspaceSessionBrowser.kt")
        self.assertIn(
            "readySessionWorkspacePaths(projectTaskState.indexedSessionWorkspaces,",
            navigation,
        )
        self.assertIn("projectTaskState.failedSessionWorkspaces)", navigation)
        self.assertIn(
            "readySessionWorkspacePaths(projectState.indexedSessionWorkspaces, usablePaths,",
            browser,
        )
        self.assertIn("val readyPaths = readySessionWorkspacePaths(", browser)
        self.assertIn("indexedPaths.intersect(usablePaths) - failedPaths", browser)
        for name in ("projectSessions", "sidebarSessions"):
            with self.subTest(name=name):
                self.assertNotIn(f"val {name} = sessionsByWorkspace.values.flatten()", navigation)
        self.assertIn("val indexedSidebarSessions = sessionsByWorkspace.values.flatten()", navigation)
        self.assertIn("val visibleGroups = sessions.filterKeys { it in readyPaths }", browser)

    def test_workspace_switch_checks_the_session_after_lookup(self):
        view_model = (JAVA / "feature/agent/presentation/AIAgentViewModel.kt").read_text()
        selection = view_model.split("fun selectSession(id: String)", 1)[1].split("fun deleteSessions(", 1)[0]
        self.assertNotIn("if (_currentSessionId.value == id) return", selection)
        self.assertEqual(1, selection.count("_sessionSwitchEvents.tryEmit(Unit)"))
        self.assertNotIn("workspaceRepository.currentPath()", selection)
        for part in ("sessionSelection = sessionSelection.begin()", "val epoch = sessionSelection.epoch",
                     "if (_currentSessionId.getAndUpdate { id } != id) _sessionSwitchEvents.tryEmit(Unit)",
                     "sessionUseCase.getSessionById(id)",
                     "if (sessionSelection.epoch != epoch || _currentSessionId.value != id) return@launch",
                     "val published = workspaceRepository.current.value?.path",
                     "val path = bound ?: published ?: return@launch",
                     "sessionSelection.expectWorkspace(epoch, path)",
                     "if (path == published) setWorkspace(path) else workspaceRepository.selectWorkspaceByPath(path)",
                     "sessionSelection = sessionSelection.finish(epoch)"):
            self.assertIn(part, selection)
            selection = selection.split(part, 1)[1]
        gate = (JAVA / "feature/agent/presentation/SessionWorkspaceGate.kt").read_text()
        self.assertIn("selection.targetWorkspace?.let { it == path }", gate)
        self.assertIn("shouldApplyWorkspaceChange(path, selectedPath, this, force)", gate)
        self.assertIn("sessionSelection.onWorkspaceChange(", view_model.split("fun setWorkspace(", 1)[1].split("val sessionWorkspaces", 1)[0])
        self.assertIn("force = true", source("WorkspaceSessionBrowser.kt"))

    def test_same_chat_consumer_and_default_compatibility(self):
        panel = source("AIChatPanel.kt")
        self.assertIn("bodyOverride:", panel)
        self.assertIn("floatingComposer: Boolean = false", panel)
        self.assertEqual(1, panel.count("ChatInputBar("))
        for consumer in ("::requestUploadImage", "::requestUploadFile", "::requestTakePhoto",
                         "setSessionProviderModel", "setSessionMode", "PermissionOverlayContent(",
                         "AskUserQuestionPanel(", "PlanApprovalPanel("):
            self.assertIn(consumer, panel)

    def test_routes_reuse_header_and_root_binding(self):
        screen = source("ProjectChatScreen.kt")
        for contract in ("ensureProjectSession(", "messages.loaded", "messages.sessionId == sessionId",
                         "currentSession == sessionId", "ProjectTaskConversation(", "flowSessionIds", "task.sessionIds"):
            self.assertIn(contract, screen)
        navigation = (JAVA / "AppNavigation.kt").read_text()
        self.assertIn("ProjectChatScreen(", navigation)
        self.assertIn("rememberProjectChatBinding(", navigation)
        self.assertIn("AIChatPanel(", navigation)
        for contract in ("bodyOverride = projectChat?.body", "floatingComposer = projectChat != null",
                         "projectConversation = projectChat?.rootConversation", "composerSessionId = projectChat?.sessionId"):
            self.assertIn(contract, navigation)
        self.assertIn("if (bodyOverride == null) ChatHeader(", source("AIChatPanel.kt"))
        self.assertIn("header = header, process = process)", source("ProjectTaskWorkbench.kt"))

    def test_project_card_route_mounts_the_workbench_and_its_bound_composer(self):
        main = (JAVA / "AppNavigation.kt").read_text()
        self.assertIn('PROJECT_CHAT_ROUTE = "projects/{projectId}?workspace={workspace}"', main)
        self.assertIn('"projects/${Uri.encode(projectId)}?workspace=${Uri.encode(workspace)}"', main)
        route = main.split('composable(PROJECT_CHAT_ROUTE,', 1)[1].split('composable("tasks/{taskId}")', 1)[0]
        self.assertIn('projectWorkspace = entry.arguments?.getString("workspace")', route)
        self.assertIn("ProjectChatScreen(", route)
        screen = source("ProjectChatScreen.kt").split("fun ProjectChatScreen(", 1)[1]
        self.assertNotIn("ProjectMindMapScreen(", screen)
        for contract in ("rememberProjectChatBinding(", "AIChatPanel(", "bodyOverride = binding.body",
                         "floatingComposer = true", "composerSessionId = binding.sessionId"):
            self.assertIn(contract, screen)

    def test_project_binding_stays_composed_during_route_loading(self):
        screen = source("ProjectChatScreen.kt")
        route = screen.split("fun ProjectChatScreen(", 1)[1]
        binding = route.index("rememberProjectChatBinding(")
        gate = route.index("if (project == null || !ready)")
        self.assertLess(binding, gate)
        self.assertIn("bodyOverride = binding.body", route)
        self.assertIn("floatingComposer = true", route)
        self.assertIn("composerSessionId = binding.sessionId", route)

    def test_unready_binding_id_cannot_reach_project_body(self):
        screen = source("ProjectChatScreen.kt")
        self.assertIn("val validSessionId = sessionId.takeIf { ready }", screen)
        root = screen.split("val rootConversation:", 1)[1].split("return ProjectChatBinding", 1)[0]
        self.assertIn("val root = if (!ready) null else", root)
        self.assertIn("validSessionId?.takeIf { requirementBranchId == null }", root)
        self.assertIn("return ProjectChatBinding(validSessionId, rootConversation)", screen)
        self.assertIn("branchSessionId = validSessionId.takeIf { requirementBranchId != null }", screen)

    def test_sidebar_selection_and_expand_state_are_accessible(self):
        sidebar = (ROOT / "app/android/src/main/java/com/aharou/core/ui/AppSidebar.kt").read_text()
        self.assertIn("semantics { selected = session.selected }", sidebar)
        self.assertIn("stateDescription = projectSessionsStateDescription", sidebar)
        resources = (ROOT / "app/android/src/main/res/values/strings.xml").read_text()
        self.assertIn('<string name="sidebar_project_sessions_expanded">', resources)
        self.assertIn('<string name="sidebar_project_sessions_collapsed">', resources)

    def test_fork_origin_only_uses_available_indexed_sessions(self):
        navigation = (JAVA / "AppNavigation.kt").read_text()
        self.assertIn("val indexedSidebarSessions = sessionsByWorkspace.values.flatten()", navigation)
        listing = navigation.split("val indexedSidebarSessions =", 1)[1].split("val projectLinkedSessionIds", 1)[0]
        self.assertIn("it.workspacePath in indexedSidebarPaths", listing)
        origin = navigation.split("forkOrigin = session.forkParentSessionId?.let", 1)[1].split("deleteConfirmOpen =", 1)[0]
        self.assertIn("indexedSidebarSessions.firstOrNull", origin)
        self.assertIn("it.workspacePath == session.workspacePath && it.id == parent", origin)
        self.assertIn("}?.title", origin)
        self.assertNotRegex(navigation, r"sessionsByWorkspace\.values\.flatten\(\)\s*\.firstOrNull")

    def test_status_questions_do_not_force_requirement_writes(self):
        screen = source("ProjectChatScreen.kt")
        entries = json.loads((ROOT / "app/android/src/main/assets/context-library/builtin.json").read_text())["entries"]
        rules = [entry for entry in entries if entry.get("requestKey") == "agent/project-task-context-rules.md"]
        self.assertEqual(1, len(rules))
        self.assertEqual("RULE", rules[0]["category"])
        self.assertEqual("SEARCH", rules[0]["loading"])
        for contract in ("只在明确新需求时用project_tasks plan", "修改已有任务时用supplement",
                         "查询进度时用outline", "PLAN只保存计划", "不表示执行或验收"):
            self.assertIn(contract, rules[0]["content"])
        provider = (JAVA / "feature/agent/domain/prompt/SystemPromptProvider.kt").read_text()
        self.assertIn('promptFileResolver.resolve("agent/project-task-context-rules.md")', provider)
        self.assertNotIn("projectChatContext", screen)
        self.assertNotIn("projectChatContext", source("AIChatPanel.kt"))
        self.assertNotIn("apply the appropriate action before reporting changes", screen)

    def test_collapsing_is_gesture_or_real_ime_dismissal(self):
        floating = source("FloatingProjectComposer.kt")
        for contract in ("WindowInsets.ime", "wasImeVisible && !imeVisible",
                         "focusRequester.requestFocus()", "keyboard?.hide()", "Offset.Zero",
                         "48.dp", "Radius.pill", "content(if (state.floating) focusRequester else null)"):
            self.assertIn(contract, floating)
        self.assertIn("rememberUpdatedState(onContentDrag)", source("ProjectTaskMap.kt"))
        self.assertIn("onDrag()", source("ProjectTaskMap.kt"))
        self.assertIn("nestedScroll(", source("ProjectTaskWorkbench.kt"))
        self.assertIn("composer.canSend", source("AIChatPanel.kt"))

    def test_session_binding_is_serial_and_checks_root_and_workspace(self):
        vm = (JAVA / "feature/agent/presentation/ProjectTaskViewModel.kt").read_text()
        for contract in ("Mutex()", "sessionMutex.withLock", "suspend fun ensureProjectSession(",
                         "sessions.getSessionById(", "parentId == null", "workspacePath == workspace",
                         "sessions.upsertSession(", "repository.linkProjectExecution("):
            self.assertIn(contract, vm)

    def test_tree_creates_empty_branch_without_inline_editing(self):
        workbench = source("ProjectTaskWorkbench.kt")
        for removed in ("ProjectTaskNodeMenu(", "ProjectTaskEditor(",
                        "ProjectTaskSupplementSheet(", "R.string.project_add_content"):
            self.assertNotIn(removed, workbench)
        self.assertIn("ProjectTaskAddSheet(", workbench)
        submit = workbench.split("onSubmit = { description ->", 1)[1].split("onDismiss =", 1)[0]
        self.assertIn("viewModel.createRequirementBranch(projectId, description, parentId = addingParentId)", submit)
        self.assertIn("onSelectRequirementBranch(branchId)", submit)
        self.assertNotIn("addTaskByDescription", submit)
        self.assertRegex(workbench, r'(?s)val header:.*?DropdownMenu\(expanded = menuOpen, onDismissRequest = \{ menuOpen = false \}\).*?DropdownMenuItem\(text = \{ Text\(stringResource\(R.string.project_add_task\)\) \}, enabled = !state.busy,\s*modifier = Modifier.testTag\("project_add_task"\),\s*onClick = \{ addingParentId = null; adding = true; menuOpen = false \}\)')
        self.assertIn("addingParentId = row.task.id", workbench)
        self.assertNotIn("ProjectTaskNodeMenu(", source("ProjectTaskMap.kt"))
        self.assertIn("readOnly = true", workbench)
        self.assertIn("if (!readOnly) TextButton(onClick = onEdit)", source("ProjectTaskProcess.kt"))

    def assert_root_diagnostics_binding(self, screen, workbench, main):
        for contract in ("rootConversation =", "ProjectRootConversation(records, agent, onToolDetail)",
                         "it.id in project?.flowSessionIds.orEmpty()", "it.parentId == null", "it.workspacePath == workspace",
                         "ProjectChatBinding(validSessionId, rootConversation)"):
            self.assertIn(contract, screen)
        self.assertIn("projectConversation = projectChat?.rootConversation", main)
        self.assertIn("if (selectedTask.isRequirementBranch && selectedTask.id != requirementBranchId) return@LaunchedEffect", workbench)
        self.assertIn("var appliedSelection by rememberSaveable(projectId)", workbench)
        for contract in ("if (id == rootId) onSelectRequirementBranch(null)", "rootConversation()",
                         'Modifier.testTag("project_session_diagnostics")', "enabled = diagnostics != null",
                         "onClick = { menuOpen = false; diagnostics?.invoke() }",
                         'if (expandedId == rootId) item(key = "project-root-conversation")',
                         '.clickable { toggle(rootId) }', "onOpenRoot = { toggle(rootId) }"):
            self.assertIn(contract, workbench)

    def test_root_node_opens_bound_conversation_with_live_streams(self):
        self.assert_root_diagnostics_binding(source("ProjectChatScreen.kt"), source("ProjectTaskWorkbench.kt"),
                                             (JAVA / "AppNavigation.kt").read_text())
        self.assertIn("projectConversation = projectConversation", source("AIChatPanel.kt"))
        self.assertIn("SessionDiagnosticTab.PLANNING -> projectConversation?.invoke()", source("SessionDiagnosticsSheet.kt"))
        self.assertIn("rootStyle, onClick = onOpenRoot)", source("ProjectTaskMap.kt"))
        conversation = source("ProjectTaskConversation.kt")
        self.assertIn("ProjectTaskConversation(selected, agentViewModel, onToolDetail)", conversation)
        self.assertIn("recordState.SaveableStateProvider(selected)", conversation)
        for live_consumer in ("processMessages(sessionId", "processText(sessionId)", "processReasoning(sessionId)", "processTools(sessionId)"):
            self.assertIn(live_consumer, conversation)
        self.assertNotIn("selectSession(", conversation)

    def test_root_diagnostics_rejects_cross_scope_or_disconnected_records(self):
        screen = source("ProjectChatScreen.kt")
        workbench = source("ProjectTaskWorkbench.kt")
        main = (JAVA / "AppNavigation.kt").read_text()
        for old, new in (("it.id in project?.flowSessionIds.orEmpty()", "true"),
                         ("it.parentId == null", "true"),
                         ("it.workspacePath == workspace", "true")):
            mutant = screen.replace(old, new)
            self.assertNotEqual(mutant, screen)
            with self.assertRaises(AssertionError):
                self.assert_root_diagnostics_binding(mutant, workbench, main)
        mutant_main = main.replace("projectConversation = projectChat?.rootConversation", "projectConversation = {}")
        self.assertNotEqual(mutant_main, main)
        with self.assertRaises(AssertionError):
            self.assert_root_diagnostics_binding(screen, workbench, mutant_main)
        for old, new in (("if (id == rootId) onSelectRequirementBranch(null)", "if (false) onSelectRequirementBranch(null)"),
                         ("onOpenRoot = { toggle(rootId) }", "onOpenRoot = {}"),
                         (".clickable { toggle(rootId) }", ".clickable {}"),
                         ("if (expandedId == rootId) item", "if (false) item"),
                         ("enabled = diagnostics != null", "enabled = true"),
                         ("diagnostics?.invoke()", "Unit"),
                         ("rootConversation()", "DisconnectedRoot()")):
            mutant = workbench.replace(old, new)
            self.assertNotEqual(mutant, workbench)
            with self.assertRaises(AssertionError):
                self.assert_root_diagnostics_binding(screen, mutant, main)

    def test_read_only_records_retain_validated_acceptance(self):
        process = source("ProjectTaskProcess.kt")
        self.assertNotIn("if (!readOnly && task.status", process)
        self.assertIn("if (task.status == com.aharou.feature.agent.domain.task.ProjectTaskStatus.REVIEW) TextButton(onClick = onAccept,", process)
        for gate in ("task.acceptance.isNotBlank()", "task.evidenceRefs.isNotEmpty()"):
            self.assertIn(gate, process)
        self.assertRegex(process, r"ProjectWorkflowPlan\s*\.delivered\(task\)")
        self.assertIn("if (!readOnly) TextButton(onClick = onEdit)", process)
        self.assertIn("onAccept = { viewModel.accept(task) }", source("ProjectTaskWorkbench.kt"))

    def test_branch_binding_rejects_scope_and_late_selection_mutants(self):
        screen = source("ProjectChatScreen.kt")
        self.assert_branch_binding(screen)
        for old, new in (("projects.ensureBranchSession(requestedBranch, workspace)", "projects.ensureProjectSession(id, workspace)"),
                         ("requirementBranchId == requestedBranch", "true"),
                         ("state.error == null", "true"),
                         ("!state.loading", "true"),
                         ("indexReady(latestState)", "true"),
                         ("current == currentSession", "true"),
                         ("requestedBranch == null || sessionId != currentSession", "false"),
                         ("latestState.findBranch(requestedBranch) != null", "true"),
                         ("latestState.findBranch(requestedBranch)", "state.findBranch(requestedBranch)"),
                         ("state.findBranch(requirementBranchId)", "state.findBranch(currentBranchId)"),
                         ("it.id == id && it.workspace == workspace", "it.id == id"),
                         ("latestProject != null", "true"),
                         ("target in latestProject?.flowSessionIds.orEmpty()", "true"),
                         ("target in branch.sessionIds || target in branch.processSessionIds", "true"),
                         ("&& selectionMatches", "&& true"),
                         ("if (requestedBranch != null && selectedBranch == null)", "if (false)"),
                         ("!state.busy", "true"),
                         ("currentCoroutineContext().ensureActive()", "Unit")):
            with self.subTest(guard=old):
                mutant = screen.replace(old, new, 1)
                self.assertNotEqual(mutant, screen)
                with self.assertRaises(AssertionError):
                    self.assert_branch_binding(mutant)
        lookup = screen.split("fun ProjectTaskUiState.findBranch(", 1)[1].split("val selectedBranch =", 1)[0]
        for guard in ("task.id == branchId", "task.projectId == id", "task.workspace == workspace",
                      "task.isRequirementBranch", "tasks.singleOrNull"):
            with self.subTest(guard=guard):
                mutant = screen.replace(lookup, lookup.replace(guard, "true", 1), 1)
                self.assertNotEqual(mutant, screen)
                with self.assertRaises(AssertionError):
                    self.assert_branch_binding(mutant)
        workbench = source("ProjectTaskWorkbench.kt")
        toggle = workbench.split("val toggle:", 1)[1].split("val process:", 1)[0]
        self.assertIn("if (id == rootId) onSelectRequirementBranch(null)", toggle)
        self.assertIn("onOpenRoot = { toggle(rootId) }", workbench)
        self.assertIn(".clickable { toggle(rootId) }", workbench)
        self.assertNotIn("[Selected requirement branch:", screen)
        self.assertIn('"PROJECT_TASK_CONTEXT" -> projectTaskContext.build(ctx.sessionId, ctx.projectRoot)',
                      (JAVA / "feature/agent/domain/prompt/SystemPromptProvider.kt").read_text())

    def test_branch_sessions_are_linked_only_to_the_same_branch(self):
        vm = (JAVA / "feature/agent/presentation/ProjectTaskViewModel.kt").read_text()
        branch = vm.split("suspend fun ensureBranchSession(", 1)[1].split("\n    fun createRequirementBranch(", 1)[0]
        for contract in ("sessionMutex.withLock", "val key = workspace to branchId", "branch.sessionIds +",
                         "pendingBranchSessions[key]", "sessions.upsertSession(it)", "repository.transact(workspace)"):
            self.assertIn(contract, branch)
        for contract in (r"it\.id == branchId && it\.workspace == workspace &&\s*it\.isRequirementBranch",
                         r"it\.parentId == null && it\.workspacePath ==\s*workspace",
                         r"it\.projectId ==\s*branch\.projectId",
                         r"latest\.copy\(sessionIds = latest\.sessionIds \+\s*session\.id\)"):
            self.assertRegex(branch, contract)
        self.assertNotIn("flowSessionIds", branch)
        self.assertNotIn("linkProjectExecution", branch)
        create = vm.split("fun createRequirementBranch(", 1)[1].split("\n    fun selectProject(", 1)[0]
        for guard in ("if (title.isBlank()) return", "repository.createRequirementBranch(projectId, title, workspace, parentId)",
                      "selectionEpoch == epoch", "mutable.value.workspace == requestedWorkspace",
                      "mutable.value.selectedProjectId == selectedProject"):
            self.assertIn(guard, create)
        graph = (JAVA / "feature/agent/domain/task/ProjectTaskGraph.kt").read_text()
        for guard in ("parent.projectId != task.projectId", "parent.workspace != task.workspace", "PARENT_NOT_FOUND"):
            self.assertIn(guard, graph)

    def test_branch_process_returns_before_task_acceptance_and_owner(self):
        process = source("ProjectTaskProcess.kt")
        branch = process.split("if (task.isRequirementBranch) {", 1)[1].split("val records = projectProcessRecords(task)", 1)[0]
        for contract in ("project_branch_discussion_hint", "it in task.sessionIds", "conversation(task, sessionId)"):
            self.assertIn(contract, branch)
        self.assertRegex(branch, r"return\s*}\s*$")
        for task_only in ("onClick = onAccept", "task.owner", "task.status", "task.acceptance", "task.evidenceRefs"):
            self.assertNotIn(task_only, branch)
        workbench = source("ProjectTaskWorkbench.kt")
        self.assertIn("if (!row.task.isRequirementBranch) Text(row.task.owner", workbench)
        vm = (JAVA / "feature/agent/presentation/ProjectTaskViewModel.kt").read_text()
        executable = (JAVA / "feature/agent/domain/task/ProjectGoalPlan.kt").read_text()
        self.assertRegex(vm, r"\.filterNot \{ it\.isRequirementBranch \}\.map \{ workspace to it\.projectId\.orEmpty\(\) \} \}\s*\.groupingBy \{ it \}\.eachCount\(\)")
        self.assertIn("val executable = tasks.filterNot { it.isRequirementBranch }", executable)
        accept = vm.split("fun accept(", 1)[1].split("\n    }", 1)[0]
        self.assertIn("if (task.isRequirementBranch || task.status !=", accept)

    def test_force_insert_preserves_raw_user_text(self):
        panel = source("AIChatPanel.kt")
        self.assertIn("forceInsertAgentRequest(request = text,", panel)
        self.assertNotIn("forceInsertAgentRequest(request = text + projectChatContext", panel)
        self.assertIn("targetSessionId = composerSessionId", panel)

    def test_model_selection_callback_keeps_original_session(self):
        panel = source("AIChatPanel.kt")
        self.assertIn("val modelSelectionSessionId = currentSessionId", panel)
        self.assertNotIn("val modelSelectionSessionId by", panel)
        self.assertIn("viewModel.setSessionProviderModel(provider, model, expectedSessionId = modelSelectionSessionId)", panel)
        vm = (JAVA / "feature/agent/presentation/AIAgentViewModel.kt").read_text()
        method = vm.split("fun setSessionProviderModel(", 1)[1].split("\n    }", 1)[0]
        for contract in ("expectedSessionId: String? = _currentSessionId.value",
                         "if (expectedSessionId != _currentSessionId.value) return",
                         "val sid = expectedSessionId ?: return",
                         "sessionUseCase.updateProviderModel(sid, providerId, model)"):
            self.assertIn(contract, method)
        self.assertLess(method.index("if (expectedSessionId"), method.index("viewModelScope.launch"))

    def test_large_file_ratchet_not_raised(self):
        for relative, maximum in (("MainActivity.kt", 1407),
                                  ("feature/agent/presentation/component/AIChatPanel.kt", 1855),
                                  ("feature/agent/presentation/component/ChatInputBar.kt", 1335)):
            self.assertLessEqual(len((JAVA / relative).read_text().splitlines()), maximum)


if __name__ == "__main__":
    unittest.main()
