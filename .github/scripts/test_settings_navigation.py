"""Source contracts only: these checks do not simulate clicks or install packages.

Set AHAROU_TEST_ROOT to check another implementation tree with this same suite.
"""
import os
import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(os.environ.get("AHAROU_TEST_ROOT", Path(__file__).resolve().parents[2])).resolve()
SRC = ROOT / "app/android/src/main/java/com/aharou"
SETTINGS = SRC / "feature/settings/presentation/component"
LSP = SRC / "feature/editor/lsp"

def _tokens(text: str):
    position = 0
    while position < len(text):
        if text.startswith("//", position):
            end = text.find("\n", position + 2)
            end = len(text) if end < 0 else end
            yield position, end
            position = end
            continue
        if text.startswith("/*", position):
            end = text.find("*/", position + 2)
            end = len(text) if end < 0 else end + 2
            yield position, end
            position = end
            continue
        if text.startswith('"""', position):
            end = text.find('"""', position + 3)
            end = len(text) if end < 0 else end + 3
            yield position, end
            position = end
            continue
        if text[position] in "\"'":
            quote = text[position]
            end = position + 1
            while end < len(text):
                if text[end] == "\\":
                    end = min(end + 2, len(text))
                elif text[end] == quote:
                    end += 1
                    break
                else:
                    end += 1
            yield position, end
            position = end
            continue
        position += 1


def masked(text: str) -> str:
    """Ignore braces in Kotlin literals/comments when selecting a source block."""
    result = list(text)
    for start, end in _tokens(text):
        for position in range(start, end):
            if text[position] != "\n":
                result[position] = " "
    return "".join(result)


def source(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def block(text: str, marker: str, opening: str = "{", closing: str = "}") -> str:
    start = text.index(marker)
    mask = masked(text)
    start = mask.index(opening, start + len(marker))
    depth = 0
    for index in range(start, len(mask)):
        if mask[index] == opening:
            depth += 1
        elif mask[index] == closing:
            depth -= 1
            if depth == 0:
                return text[start + 1:index]
    raise AssertionError(f"Unclosed Kotlin source block: {marker}")


def function(text: str, name: str) -> str:
    return block(text, f"fun {name}(")


class SettingsNavigationTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.screen = source(SETTINGS / "SettingsScreen.kt")
        cls.sidebar = source(SRC / "core/ui/SidebarIndexes.kt")
        cls.groups = source(SETTINGS / "SettingsGroupScreens.kt")
        cls.tools = source(SETTINGS / "ToolManagementSection.kt")
        cls.installer = source(LSP / "LanguageServerInstaller.kt")
        cls.catalog = source(LSP / "LspServerCatalog.kt")
    def test_only_mounted_settings_pages_subscribe_to_page_state(self):
        pages = source(SETTINGS / "SettingsPages.kt")
        details = block(self.screen[self.screen.rindex("when (current)"):], "when (current)")
        for section, state in (
            ("General", "startupSessionMode"), ("DefaultModels", "visionModel"),
            ("Theme", "backgroundImagePath"), ("BackgroundRun", "keepaliveEnabled"),
            ("Proxy", "proxyConfig"), ("Log", "logViewerState"), ("TokenStats", "tokenStats"),
        ):
            with self.subTest(section=section):
                self.assertIn(f"SettingsSection.{section} -> {section}Page(viewModel)", details)
                binding = f"viewModel.{state}.collectAsStateWithLifecycle()"
                self.assertNotIn(binding, self.screen)
                self.assertIn(binding, function(pages, f"{section}Page"))

    def test_dense_unclosed_comments_do_not_cross_code(self):
        dense = "/*a\n" * 4000
        self.assertEqual("", masked(dense).strip())
        self.assertIn("fun keep", masked(dense + "*/\nfun keep() {}"))

    def test_provider_editor_exits_only_after_confirmed_write(self):
        editor = source(SETTINGS / "ProviderEditorScreen.kt")
        save = function(editor, "saveCurrent")
        self.assertLess(save.index("onSave(config)"), save.index("lastSubmittedConfig = config"))
        self.assertLess(save.index("lastSubmittedConfig = config"), save.index("onNavigateBack()"))
        self.assertIn("catch (cancelled: CancellationException)", save)
        self.assertIn("throw cancelled", save)
        self.assertIn("catch (_: Exception)", save)
        self.assertIn("saveFailed = true", save)
        self.assertNotIn("saveCurrent(); onNavigateBack()", editor)
        for path, method in (("SettingsViewModel.kt", "saveProvider"),
                             ("SettingsViewModel.kt", "setProviderEnabled")):
            self.assertIn(f"suspend fun {method}(", source(SETTINGS.parent / path))

    def test_provider_editor_model_removal_saves_current_config(self):
        editor = source(SETTINGS / "ProviderEditorScreen.kt")
        on_remove = block(editor, "onRemove = ")
        self.assertIn("models.remove(model)", on_remove)
        self.assertIn("saveCurrent()", on_remove)
        save_current = function(editor, "saveCurrent")
        self.assertIn("val config = currentConfig()", save_current)
        self.assertIn("onSave(config)", save_current)
        regression = source(ROOT / "app/android/src/test/java/com/aharou/feature/settings/presentation/ProviderEditorNavigationTest.kt")
        self.assertIn("fun removingSelectedModelFallsBackAndClearingModelsClearsSelection()", regression)

    def test_features_index_opens_ai_destinations_without_a_config_hop(self):
        sidebar = source(SRC / "core/ui/SidebarIndexes.kt")
        features = function(sidebar, "SidebarFeaturesIndex")
        self.assertNotIn("onOpenConfig", features)
        self.assertNotIn("R.string.settings_category_ai", features)
        for destination in ("Providers", "DefaultModels", "Vault", "Memory", "Skills", "SubAgents", "Teams", "Tools", "Connectors", "Plugins"):
            self.assertIn(f"onOpenSection(SettingsSection.{destination})", features)
        self.assertIn("OfflineTranslationSettings(", features)
        self.assertIn("SettingsSearchAction(", features)
        self.assertIn('aliases = listOf("离线翻译", "双向翻译", "翻译模型")', features)
        self.assertIn("contentScrollState = featuresScrollState", features)
        self.assertNotIn("verticalScroll(featuresScrollState)", features)
        search = source(SETTINGS / "SettingsSearch.kt")
        self.assertIn('SettingsSection.SubAgents -> listOf("subagents", "子代理", "成员与团队")', search)
        self.assertIn('SettingsSection.Teams -> listOf("team", "角色流程", "团队")', search)
        self.assertIn('SettingsSection.Tools -> listOf("tools", "工具与 mcp", "工具与MCP")', search)
        self.assertIn("verticalScroll(contentScrollState)", search)
        self.assertIn("SettingsRow(title = actionTitles.getValue(action), onClick = action.onClick)", search)
        self.assertIn("SettingsQuickSearch(", features)
        destinations = block(features, "destinations = listOf", "(", ")")
        self.assertEqual(
            ["Providers", "DefaultModels", "Plugins", "Connectors", "Vault", "Memory",
             "Skills", "SubAgents", "Teams", "Tools"],
            re.findall(r"SettingsSection\.(\w+)", destinations),
        )
        self.assertNotIn("SettingsSection.AiGroup", sidebar + search)
        self.assertNotIn("menuGroups", sidebar + search)
        self.assertNotIn("configHome", sidebar + search)
        self.assertEqual(1, features.count("onOpenSection(SettingsSection.Vault)"))
        self.assertEqual(1, features.count("OfflineTranslationSettings("))
        translation_action = block(features, "SettingsSearchAction", "(", ")")
        self.assertIn('query = ""', translation_action)
        self.assertIn("translationDetailsOpen = true", translation_action)
        self.assertIn("detailsOpen = translationDetailsOpen", features)
        self.assertIn("onDetailsOpenChange = { translationDetailsOpen = it }", features)
        self.assertIn("openSection = onOpenSection", features)
        navigation = source(SRC / "AppNavigation.kt")
        self.assertNotIn("onOpenConfig", navigation)
        feature_call = block(navigation, "SidebarFeaturesIndex", "(", ")")
        feature_callback = block(feature_call, "onOpenSection =")
        self.assertIn('navController.navigate("settings/${section.name}")', feature_callback)
        self.assertIn("appDrawerState.close()", feature_callback)
        self.assertNotIn('composable("config")', navigation)
        self.assertIn('composable("settings/{section}")', navigation)
        self.assertIn("standaloneSection = section", navigation)
        self.assertIn("onNavigateBack = { navController.popBackStack() }", navigation)
        index = source(SRC / "core/ui/AppSidebar.kt")
        self.assertIn("selected = activeIndex == SidebarIndex.FEATURES", index)
        self.assertIn("var index by rememberSaveable", index)

    def test_search_defaults_and_click_consumer_share_the_calling_page_scope(self):
        search = source(SETTINGS / "SettingsSearch.kt")
        self.assertIn('SettingsSection.Terminal -> listOf("shell", "terminal")', search)
        signature = block(search, "fun SettingsQuickSearch", "(", ")")
        self.assertIn("destinations: List<SettingsSection> = settingsSearchDestinations()", signature)
        self.assertIn("contentScrollState: ScrollState? = null", signature)
        body = function(search, "SettingsQuickSearch")
        self.assertIn("settingsSearchIndex(destinations)", body)
        self.assertIn("openVisibleSettingsDestination(section, openSection, destinations)", body)
        guard = function(search, "openVisibleSettingsDestination")
        self.assertIn("if (target in destinations) openSection(target)", guard)
        defaults = search[search.index("internal fun settingsSearchDestinations"):
                          search.index("private fun SettingsSection.searchAliases")]
        self.assertEqual(
            ["SpecialPermissions", "General", "Theme", "Terminal", "Accessibility",
             "BackgroundRun", "Container", "Proxy", "Log", "Experiments", "Storage",
             "TokenStats", "Backup"],
            re.findall(r"SettingsSection\.(\w+)", defaults),
        )
        for text in (search, self.sidebar):
            self.assertNotRegex(text, r"(?m)^(?:<{7}|={7}|>{7})")

    def test_feature_route_assertion_rejects_unrelated_navigation_false_positive(self):
        fixture = '''
            val unrelated = { navController.navigate("settings/${section.name}") }
            featuresContent = {
                SidebarFeaturesIndex(onOpenSection = { section -> open(section) })
            }
        '''
        feature_call = block(fixture, "SidebarFeaturesIndex", "(", ")")
        feature_callback = block(feature_call, "onOpenSection =")
        self.assertNotIn('navController.navigate("settings/${section.name}")', feature_callback)

    def test_role_management_has_its_own_feature_entry_and_returns_to_menu(self):
        config = self.sidebar
        self.assertIn("onOpenSection(SettingsSection.SubAgents)", config)
        self.assertIn("SettingsSection.SubAgents -> SettingsSection.Menu", self.screen)
        for name in ("SubAgents", "SubAgentDetail"):
            actions = self.screen[self.screen.index("actions = {"):]
            self.assertIn(f"SettingsSection.{name} ->", actions)
        self.assertIn("viewModel.deleteSubAgent(target.name, target.scope)", self.screen)
        self.assertIn("editingSubAgent = entry", self.screen)

    def test_team_create_role_card_opens_empty_editor_and_returns_to_team(self):
        team = source(SETTINGS / "SubAgentTeamsSection.kt")
        button = block(team, "OutlinedButton(onClick = onCreateRole,")
        self.assertIn("R.string.team_create_member", button)
        browser = block(team, "TeamLibraryBrowser", "(", ")")
        self.assertIn("onCreateRole = onCreateRoleCard", browser)
        self.assertNotIn("onOpenExperts", button)
        self.assertNotIn("expertCount", button)
        route = block(self.screen, "SettingsSection.Teams -> SubAgentTeamsSection", "(", ")")
        create = block(route, "onCreateRoleCard =")
        self.assertIn("editingSubAgent = null", create)
        self.assertIn("viewModel.clearSubAgentSaveState()", create)
        self.assertIn("subAgentEditorReturn = SettingsSection.Teams", create)
        self.assertIn("section = SettingsSection.SubAgentEditor", create)
        self.assertNotRegex(create, r"section\s*=\s*SettingsSection\.SubAgents\b")
        editor = block(self.screen, "current == SettingsSection.SubAgentEditor -> SubAgentEditorScreen", "(", ")")
        for callback in ("onSaved =", "onNavigateBack ="):
            self.assertIn("section = subAgentEditorReturn", block(editor, callback))

    def test_team_page_reloads_role_cards_after_returning_from_creation(self):
        team = source(SETTINGS / "SubAgentTeamsSection.kt")
        self.assertIn("viewModel.refresh()", block(team, "LaunchedEffect(Unit)"))
        model = source(SETTINGS.parent / "TeamSettingsViewModel.kt")
        self.assertIn("load()", function(model, "refresh"))
        reload = function(model, "load")
        self.assertIn("_members.value =", reload)
        self.assertIn("agentDefinitionRepository.listEnabled()", reload)
        self.assertIn("availableMembers = availableMembers", team)

    def test_role_management_does_not_show_old_subagent_terminology(self):
        resources = ET.parse(ROOT / "app/android/src/main/res/values/strings.xml").getroot()
        values = {item.attrib["name"]: "".join(item.itertext()) for item in resources.findall("string")}
        for name in ("SubAgentsSection.kt", "SubAgentEditorScreen.kt", "SubAgentDetailSection.kt"):
            references = re.findall(r"R\.string\.(\w+)", source(SETTINGS / name))
            for reference in references:
                with self.subTest(file=name, resource=reference):
                    self.assertNotIn("子代理", values[reference])
        self.assertIn("communicationEnabled", source(SETTINGS / "SubAgentsSection.kt"))
        self.assertIn("setCommunicationEnabled", source(SETTINGS / "SubAgentsSection.kt"))

    def test_bottom_roots_hide_titles_and_back_but_keep_child_navigation(self):
        self.assertIn("val isRoot = standaloneSection == null && current == SettingsSection.Menu", self.screen)
        self.assertIn("if (!isRoot) TopAppBar(", self.screen)
        self.assertIn("if (!isRoot && (parentSection != null || standaloneSection != null))", self.screen)
        self.assertNotIn("settings_category_", self.groups)
        sessions = source(SRC / "feature/agent/presentation/component/SessionListScreen.kt")
        projects = source(SRC / "feature/agent/presentation/component/ProjectListScreen.kt")
        self.assertNotIn("R.string.session_list_title", sessions)
        self.assertIn('testTag("project_home_list")', projects)
        self.assertIn('testTag("project_search_open")', projects)
        self.assertIn('testTag("create_project")', projects)
        self.assertIn("sessionsContent()", projects)
        self.assertIn("R.string.project_sessions", projects)
        self.assertNotIn("HorizontalPager", projects)
        self.assertNotIn("FilterChip", projects)
        self.assertNotIn("rememberPagerState", projects)
        self.assertIn("onNewSession", projects)

    def test_native_editor_has_editable_fields_and_persistent_category_draft(self):
        editor = source(SETTINGS / "ContextLibraryEditor.kt")
        self.assertFalse((SETTINGS / "PromptEditorScreen.kt").exists())
        self.assertIn("ContextEditorDraftSaver", editor)
        self.assertIn("draft.changeCategory(ContextCategory.entries[it])", editor)
        self.assertIn('key("description")', editor)
        self.assertIn("draft.copy(description = it)", editor)
        self.assertIn("draft.copy(name = it)", editor)
        self.assertNotIn("entry?.editable", editor)
        fields = source(SETTINGS / "PromptInjectionFields.kt")
        for condition in ("if (keywordsEnabled)", "if (membersEnabled)", "keywords.forEachIndexed", "keywords.filterIndexed"):
            self.assertIn(condition, fields)
        for callback in ("onKeywordsEnabledChange", "onMembersEnabledChange"):
            self.assertIn(f"onCheckedChange = {callback}", fields)

    def test_task_continuation_preserves_structured_parent_at_any_depth(self):
        workbench = source(SRC / "feature/agent/presentation/component/ProjectTaskWorkbench.kt")
        detail = source(SRC / "feature/agent/presentation/component/ProjectTaskDetailScreen.kt")
        self.assertNotIn("onAddChild = {}", workbench)
        self.assertIn("onAddChild = { task ->", workbench)
        self.assertIn("viewModel.createRequirementBranch(projectId, description, parentId = addingParentId)", workbench)
        self.assertIn("viewModel.createRequirementBranch(projectId, description, parentId = task.id)", detail)
        self.assertIn("onSelectRequirementBranch(branchId)", workbench)
        self.assertNotIn("viewModel.addTaskByDescription(", workbench)
        self.assertNotIn("viewModel.addTaskByDescription(", detail)
        self.assertIn('testTag("task_add_child_${row.task.id}")', workbench)

    def test_map_fit_and_zoom_are_not_limited_by_touch_target_size(self):
        layout = source(SRC / "feature/agent/domain/task/ProjectTaskMapLayout.kt")
        task_map = source(SRC / "feature/agent/presentation/component/ProjectTaskMap.kt")
        self.assertNotIn("48f / NODE_HEIGHT", layout)
        self.assertIn("fun fitZoom(", layout)
        self.assertIn("fun minimumZoom(", layout)
        self.assertIn("fun clampZoom(", layout)
        self.assertIn("target.isFinite()", layout)
        self.assertNotIn('testTag("map_fit")', task_map)
        self.assertIn("detectProjectMapGestures", task_map)
        self.assertIn("Modifier.graphicsLayer", task_map)
        self.assertIn("ProjectTaskMapLayout.fitZoom(", task_map)
        self.assertIn("ProjectTaskMapLayout.clampZoom(", task_map)
        self.assertIn("(r - RING_DP * density / 2f).coerceAtLeast(0f)", task_map)

    def test_personal_center_is_removed_without_removing_shared_identity(self):
        account = function(self.groups, "SettingsAharouRows")
        self.assertNotIn("AccountCenter", self.screen + self.groups)
        self.assertFalse((SRC / "feature/account/presentation/AccountScreen.kt").exists())
        self.assertFalse((SRC / "feature/account/presentation/UserIdentityCard.kt").exists())
        self.assertNotIn("SettingsSection.Soul", self.screen + self.groups)
        self.assertFalse((SETTINGS / "SoulSettingsSection.kt").exists())
        self.assertNotIn("onOpenSection(SettingsSection.Memory)", masked(account))
        config = self.sidebar
        self.assertIn("onOpenSection(SettingsSection.Memory)", masked(config))
        self.assertEqual(1, masked(self.sidebar).count("onOpenSection(SettingsSection.Memory)"))
        self.assertIn("onOpen(SettingsSection.SpecialPermissions)", account)
        special = source(SETTINGS / "SpecialPermissionsSection.kt")
        self.assertIn("onOpen(SettingsSection.ConfigAudit)", special)
        self.assertIn("onOpen(SettingsSection.ShadowScreen)", special)
        for name in ("Memory", "SpecialPermissions"):
            with self.subTest(section=name):
                self.assertRegex(self.screen, rf"SettingsSection\.{name}\s*->")
        self.assertIn("UserIdentityStore.observe(context)", source(SRC / "feature/agent/presentation/component/SoulChatHeader.kt"))
        self.assertIn("UserIdentityStore.setName", source(SRC / "core/config/ConfigBuiltins.kt"))
        self.assertTrue((SRC / "core/identity/UserIdentityStore.kt").is_file())

    def test_all_four_im_pages_and_entries_are_removed(self):
        for name in ("TelegramBot", "WeixinBot", "FeishuBot", "QqBot"):
            with self.subTest(section=name):
                self.assertNotRegex(self.screen + self.groups, rf"\b{name}\b")
                self.assertFalse((SETTINGS / f"{name}Section.kt").exists())
                self.assertFalse((SETTINGS.parent / f"{name}ViewModel.kt").exists())

    def test_ai_configuration_lives_in_features_not_general_or_more(self):
        config = self.sidebar
        general = function(self.groups, "SettingsGeneralRows")
        more = function(self.groups, "SettingsMoreRows")
        for name in ("Providers", "DefaultModels", "Plugins", "Connectors", "Vault"):
            with self.subTest(section=name):
                self.assertIn(f"onOpenSection(SettingsSection.{name})", config)
                self.assertNotIn(f"onOpen(SettingsSection.{name})", general)
                self.assertNotIn(f"onOpen(SettingsSection.{name})", more)

    def test_existing_feature_capabilities_remain_reachable(self):
        config = self.sidebar
        for name in ("Memory", "Skills", "Teams", "Tools"):
            with self.subTest(section=name):
                self.assertIn(f"onOpenSection(SettingsSection.{name})", config)
        for name in ("Prompts", "Rules", "Knowledge", "Soul"):
            self.assertNotIn(f"SettingsSection.{name}", self.screen + self.groups)
        self.assertIn("sectionHistory.dropLast(1).lastOrNull()", self.screen)
        self.assertIn("settingsNavigationPath(sectionHistory, value)", self.screen)
        self.assertIn("onOpenSection(SettingsSection.Memory)", config)

    def test_automation_has_one_entry_in_tools_and_keeps_existing_page(self):
        self.assertNotIn("SettingsSection.ScheduledTasks", self.groups + self.screen)
        enum = block(self.screen, "enum class SettingsSection")
        self.assertNotRegex(enum, r"\bScheduledTasks\(")
        self.assertIn("onOpenSection(SettingsSection.Tools)", self.sidebar)
        unified = source(SETTINGS / "UnifiedToolsSection.kt")
        self.assertEqual(1, len(re.findall(r"\bScheduledTasksSection\s*\(", self.tools + unified)))
        task_args = block(unified, "ScheduledTasksSection", "(", ")")
        self.assertIn("createRequested = createTask", task_args)
        self.assertIn("onCreateHandled = onTaskHandled", task_args)
        self.assertIn("embedded = true", task_args)
        self.assertIn("R.string.settings_scheduled_tasks", unified)
        task = source(SETTINGS / "ScheduledTasksSection.kt")
        request = block(task, "LaunchedEffect(createRequested)")
        self.assertIn("showEditor = true", request)
        self.assertEqual(1, request.count("onCreateHandled()"))

    def test_duplicate_mcp_page_route_is_removed_not_mcp_features(self):
        self.assertNotRegex(self.screen, r"SettingsSection\.Mcp\b")
        enum = block(self.screen, "enum class SettingsSection")
        self.assertNotRegex(enum, r"\bMcp\(")
        self.assertIn("McpSection(", self.tools)
        combined = self.screen + self.tools
        for capability in ("onReload", "onToggle", "onEdit", "onDelete", "onBrowseDirectory", "onImportJson", "onExportJson"):
            with self.subTest(capability=capability):
                self.assertIn(capability, self.tools)
        for capability in ("McpJsonImportSheet(", "McpJsonExportSheet(", "McpServerDialogHost("):
            self.assertIn(capability, combined)
        self.assertIn("UnifiedToolsSection(", self.tools)
        unified = function(source(SETTINGS / "UnifiedToolsSection.kt"), "UnifiedToolsSection")
        for capability in ("ScriptToolsSection(", "ToolsSection(", "permissionContent()"):
            self.assertIn(capability, unified)

    def connector_origin(self):
        parents = block(self.screen, "val parentSection:")
        origin = re.search(r"SettingsSection\.Connectors\s*->\s*(\w+)\s*(?:\n|$)", parents)
        self.assertIsNotNone(origin, "Connectors must return through captured origin, not a fixed page")
        return origin.group(1)

    def test_connectors_parent_returns_to_captured_origin(self):
        origin = self.connector_origin()
        self.assertRegex(self.screen, rf"var {origin}\s+by remember\s*\{{\s*mutableStateOf\(SettingsSection\.Menu\)")
        opening = block(self.screen, "val openSection:")
        self.assertRegex(opening, rf"if\s*\(target == SettingsSection\.Connectors\)\s*\{{?\s*{origin}\s*=\s*section\b")
        self.assertLess(opening.index(f"{origin} ="), opening.index("section = target"))
        tools = block(self.screen, "SettingsSection.Tools -> ToolManagementSection", "(", ")")
        browse = block(tools, "onBrowseDirectory =")
        self.assertIn("openSection(SettingsSection.Connectors)", browse)
        self.assertNotIn("section = SettingsSection.Connectors", browse)
        self.assertIn("parentSection?.let { section = it }", block(self.screen, "BackHandler(enabled = parentSection != null)"))
        self.assertIn("parentSection?.let { section = it }", block(self.screen, "BackHandler(enabled = parentSection != null)"))
        self.assertIn("else parentSection?.let { section = it } ?: onNavigateBack()", self.screen)

    def test_mcp_dialog_close_from_connectors_returns_to_captured_origin(self):
        origin = self.connector_origin()
        dialog = block(self.screen, "McpServerDialogHost", "(", ")")
        dismiss = block(dialog, "onDismiss =")
        self.assertIn("mcpDialogRequest = null", dismiss)
        self.assertRegex(dismiss, rf"if\s*\(section == SettingsSection\.Connectors\)\s*section = {origin}\b")

    def test_mcp_logs_return_to_origin_including_direct_config_entry(self):
        origin = self.connector_origin()
        dialog = block(self.screen, "McpServerDialogHost", "(", ")")
        logs = block(dialog, "onOpenLogs =")
        self.assertRegex(logs, rf"logReturnSection\s*=\s*if\s*\(section == SettingsSection\.Connectors\)\s*{origin}\s*else section")
        self.assertIn("mcpDialogRequest = null", logs)
        self.assertIn("viewModel.refreshLogs(filterServerName = name)", logs)
        self.assertIn("section = SettingsSection.Log", logs)
        self.assertIn("SettingsSection.Log -> logReturnSection", self.screen)

    def test_config_provider_uses_real_route_mount_and_visible_target(self):
        steps = source(SRC / "feature/onboarding/domain/OnboardingStep.kt")
        provider = block(steps, "\n    CONFIG_PROVIDER", "(", ")")
        route_match = re.search(r'route\s*=\s*"([^"]+)"', provider)
        self.assertIsNotNone(route_match)
        self.assertEqual("settings", route_match.group(1))
        activity = source(SRC / "MainActivity.kt")
        self.assertNotIn('composable("config")', activity)
        pager_source = source(SRC / "core/ui/PrimaryPagesPager.kt")
        self.assertIn('listOf("projects", "settings")', pager_source)
        self.assertIn("settings(active)", pager_source)
        for name in ("PROVIDER_ADD", "PROVIDER_CONFIG_INFO", "PROVIDER_FETCH_MODELS", "SIMULATE_FETCH_DIALOG"):
            self.assertIn('route = "settings"', block(steps, f"\n    {name}", "(", ")"))
        effect = block(self.screen, "LaunchedEffect(onboardingStep)")
        step = block(effect, "OnboardingStep.CONFIG_PROVIDER ->")
        self.assertRegex(step, r"section\s*=\s*SettingsSection\.Providers\b")
        providers = source(SETTINGS / "ProviderLibrarySection.kt")
        self.assertIn("OnboardingStep.CONFIG_PROVIDER", providers)
        self.assertIn("onOpenSection(SettingsSection.Providers)", self.sidebar)

    def test_settings_cards_use_theme_radius(self):
        components = source(SETTINGS / "SettingsGroupComponents.kt")
        self.assertIn("import com.aharou.core.theme.Radius", components)
        self.assertNotIn("GroupCardCorner", components)
        self.assertIn("RoundedCornerShape(Radius.lg)", function(components, "SettingsGroup"))
        lazy = function(components, "LazyGroupItem")
        for corner, boundary in (("topStart", "isFirst"), ("topEnd", "isFirst"),
                                 ("bottomStart", "isLast"), ("bottomEnd", "isLast")):
            self.assertIn(f"{corner} = if ({boundary}) Radius.lg else 0.dp", lazy)

    def test_permission_paths_match_aharou_without_changing_path_algorithm(self):
        permissions = source(SRC / "feature/agent/domain/permission/PermissionRulesRepository.kt")
        self.assertNotIn("filesDir/aicode/permissions.json", permissions)
        self.assertNotIn(".aicode/permissions.json", permissions)
        self.assertNotIn("~/workspace/.aicode", permissions)
        self.assertIn('File(File(context.filesDir, "aharou"), PERMISSIONS_FILE)', permissions)
        self.assertIn("File(projectAicodeRoot.forPath(workspacePath), PERMISSIONS_FILE)", permissions)
        self.assertIn('const val AHAROU_DIR_NAME = ".aharou"', permissions)

    def test_clangd_catalog_covers_c_cpp_and_uses_system_command(self):
        self.assertIn("val CLANGD = Entry", self.catalog)
        clangd = block(self.catalog, "val CLANGD = Entry", "(", ")")
        for field in ('extension = LanguageExtension.CLANGD', 'languageId = "cpp"',
                      'program = "clangd"'):
            self.assertIn(field, clangd)
        self.assertIn('"c", "h", "cc", "hh", "cpp", "hpp", "cxx", "hxx", "m", "mm"', clangd)
        self.assertRegex(self.catalog, r"val ALL[^\n]*\bCLANGD\b")
        self.assertIn('CLANGD(ServerSpec("clangd", "clangd", "C / C++ (clangd)", InstallKind.SYSTEM', self.installer)

    def test_rust_catalog_is_registered_with_rs_and_matching_command(self):
        self.assertIn("val RUST = Entry", self.catalog)
        rust = block(self.catalog, "val RUST = Entry", "(", ")")
        for field in ('extension = LanguageExtension.RUST', 'languageId = "rust"',
                      'fileExtensions = listOf("rs")', 'program = "${VendoredLanguageServers.ROOT}/bin/rust-analyzer"'):
            self.assertIn(field, rust)
        self.assertRegex(self.catalog, r"val ALL[^\n]*\bRUST\b")
        self.assertIn("\n    RUST(", self.installer)
        rust_spec = block(self.installer, "\n    RUST(", "(", ")")
        self.assertIn('"rust-analyzer"', rust_spec)
        self.assertIn("InstallKind.RUSTUP", rust_spec)

    def test_rust_install_uses_verified_private_artifact_without_global_toolchain(self):
        install = function(self.installer, "install")
        self.assertIn("vendored.install(extension)", install)
        self.assertNotIn("rustup component add", self.installer)
        self.assertNotIn("sh.rustup.rs", self.installer)
        bundle = source(SRC / "feature/editor/lsp/VendoredLanguageServers.kt")
        self.assertIn("EXTENSION_HASH_MISMATCH", bundle)
        self.assertIn("ExtensionRuntimeBootstrap.prepare(", bundle)
        self.assertIn("installClangd = extension == LanguageExtension.CLANGD", bundle)
        runtime = source(SRC / "feature/editor/lsp/ExtensionRuntimeBootstrap.kt")
        self.assertIn("EXTENSION_REQUIRES_UBUNTU_24_04", runtime)

    def test_language_install_does_not_modify_xbps_or_other_global_packages(self):
        install = function(self.installer, "install")
        self.assertIn("vendored.install(extension)", install)
        for command in ("xbps-install", "apk add", "apt-get install", "npm install -g", "pip3 install"):
            self.assertNotIn(command, self.installer)
        bundle = source(SRC / "feature/editor/lsp/VendoredLanguageServers.kt")
        self.assertIn("installLock.withLock", bundle)
        self.assertIn("EXTENSION_BACKEND_CHANGED", bundle)

    def test_no_unproven_kotlin_lsp_is_added(self):
        self.assertNotRegex(self.catalog, r"LanguageExtension\.KOTLIN\b")
        self.assertNotIn('program = "kotlin-language-server"', self.catalog)


class TaskEntryAuditTest(unittest.TestCase):
    component = SRC / "feature/agent/presentation/component"

    def test_unassigned_entry_is_a_compact_workbench(self):
        text = source(self.component / "ProjectTaskDetailScreen.kt")
        for contract in ('testTag("task_compact_header")', "DropdownMenu(",
                         "ProjectTaskProcess(", "rememberSaveable(taskId)"):
            self.assertIn(contract, text)
        self.assertNotIn("task.sessionIds.forEachIndexed", text)
        self.assertNotIn("R.string.project_task_execution_hint", text)

    def test_preserves_execution_history_and_explicit_actions(self):
        text = source(self.component / "ProjectTaskDetailScreen.kt")
        self.assertRegex(text, r"viewModel\.execute\(task,\s*true,\s*runExecution\)")
        for action in ("viewModel.execute(task, false, runExecution)",
                       "viewModel.cancelExecution(task.id)", "viewModel.accept(task)",
                       "onSelectSession(id)", "ProjectTaskEditor("):
            self.assertIn(action, text)
        self.assertIn("!state.loading && !state.busy", text)
        self.assertIn('testTag("task_start")', text)
        self.assertIn('testTag("task_stop")', text)

    def test_history_is_scrollable_without_weighted_content(self):
        text = source(self.component / "ProjectTaskDetailScreen.kt")
        body = text[text.index("if (task != null) Column("):text.index("if (overview && task != null)")]
        self.assertIn("verticalScroll(rememberScrollState())", body)
        self.assertIn("fillConversation = false", body)
        process = source(self.component / "ProjectTaskProcess.kt")
        self.assertIn("if (fillConversation) Modifier.weight(1f).fillMaxWidth() else Modifier.fillMaxWidth()", process)

    def test_errors_are_presented_through_shared_labels(self):
        text = source(self.component / "ProjectTaskDetailScreen.kt")
        self.assertIn("projectTaskExecutionReasonLabel(it)", text)
        labels = source(self.component / "ProjectTaskWorkbench.kt")
        self.assertIn('"FAILED", "TASK_EXECUTION_FAILED" ->', labels)

    def test_running_tasks_keep_the_edit_action_available(self):
        text = source(self.component / "ProjectTaskDetailScreen.kt")
        edit_start = text.index("R.string.project_task_edit")
        edit = text[edit_start:text.index("R.string.project_task_new_execution", edit_start)]
        self.assertIn("enabled = !state.loading && !state.busy", edit)
        self.assertNotIn("!running", edit)
        self.assertNotIn("enabled = ready", edit)

    def test_acceptance_button_exposes_busy_state_instead_of_silent_noop(self):
        detail = source(self.component / "ProjectTaskDetailScreen.kt")
        self.assertIn("acceptEnabled = !state.loading && !state.busy", detail)
        self.assertIn("onAccept = { viewModel.accept(task) }", detail)
        process = source(self.component / "ProjectTaskProcess.kt")
        self.assertIn("acceptEnabled: Boolean = true", process)
        self.assertIn("enabled = acceptEnabled &&", process)

    def test_index_template_indexes_instead_of_only_initializing(self):
        text = source(SRC / "feature/agent/domain/tool/custom/PracticalToolTemplates.kt")
        entry = text.split('name = "codegraph_index"', 1)[1].split("keywords =", 1)[0]
        self.assertIn('command = "codegraph index"', entry)


if __name__ == "__main__":
    unittest.main()
