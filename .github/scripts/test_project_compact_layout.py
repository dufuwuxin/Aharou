"""Source contracts only: no Compose rendering, gesture or device verification."""
import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
COMPONENT = ROOT / "app/android/src/main/java/com/aharou/feature/agent/presentation/component"
WORKBENCH = (COMPONENT / "ProjectTaskWorkbench.kt").read_text()
MAP = (COMPONENT / "ProjectTaskMap.kt").read_text()
WORKBENCH_MENU = "DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false })"


def _tokens(text):
    position = 0
    while position < len(text):
        if text.startswith("//", position):
            end = text.find("\n", position + 2)
            end = len(text) if end < 0 else end
            yield text[position:end], position, end
            position = end
            continue
        if text.startswith("/*", position):
            end = text.find("*/", position + 2)
            end = len(text) if end < 0 else end + 2
            yield text[position:end], position, end
            position = end
            continue
        if text[position] == '"':
            end = position + 1
            while end < len(text):
                if text[end] == "\\":
                    end = min(end + 2, len(text))
                elif text[end] == '"':
                    end += 1
                    break
                else:
                    end += 1
            yield text[position:end], position, end
            position = end
            continue
        if text[position].isspace():
            position += 1
            continue
        end = position + 1
        if text[position].isalnum() or text[position] == "_":
            while end < len(text) and (text[end].isalnum() or text[end] == "_"):
                end += 1
        yield text[position:end], position, end
        position = end


def code_tokens(text):
    return [token for token, _, _ in _tokens(text) if not token.startswith(("//", "/*"))]


def code(text):
    """Ignore source whitespace/comments without changing string literals or tokens."""
    return " ".join(code_tokens(text))


def code_pattern(text):
    return r"\s*".join(
        rf"\b{token}\b" if token.isidentifier() else re.escape(token)
        for token in code_tokens(text)
    )


def replace_code(text, original, replacement):
    mutant, count = re.subn(code_pattern(original), lambda _: replacement, text, count=1)
    if count != 1:
        raise AssertionError("Missing mutation target: " + original)
    return mutant


def region(text, marker, opening="{"):
    """Extract a balanced Kotlin block/call, excluding quoted/comment delimiters."""
    match = re.search(code_pattern(marker), text)
    if match is None:
        raise AssertionError("Missing Kotlin region: " + marker)
    start = text.index(opening, match.end())
    closing = {"{": "}", "(": ")"}[opening]
    depth = 0
    for token, token_start, _ in _tokens(text[start:]):
        if token == opening:
            depth += 1
        elif token == closing:
            depth -= 1
            if depth == 0:
                return text[start + 1:start + token_start]
    raise AssertionError("Unclosed Kotlin region: " + marker)


def map_header(task_map):
    column = region(task_map, "Column(modifier.onSizeChanged { viewportWidth = it.width / density })")
    return region(column, "header")


class ProjectCompactLayoutContract(unittest.TestCase):
    def assert_code(self, expected, actual):
        self.assertIn(f" {code(expected)} ", f" {code(actual)} ")

    def assert_branch_submit(self, workbench):
        submit = region(workbench, "onSubmit =", opening="{")
        self.assert_code("viewModel.createRequirementBranch(projectId, description, parentId = addingParentId)", submit)
        self.assert_code("onSelectRequirementBranch(branchId)", submit)
        self.assertNotIn("addTaskByDescription", submit)

    def assert_header(self, workbench):
        header = region(workbench, "val header")
        self.assertNotIn(code('testTag("project_compact_header")'), code(header))
        self.assertNotIn(code("IconButton(onClick = onBack"), code(header))
        surface = region(header, "Surface", "(")
        self.assert_code("shape = RoundedCornerShape(Radius.mdLarge)", surface)
        self.assert_code('modifier = Modifier.fillMaxWidth().testTag("project_workbench_header")', surface)
        self.assertEqual(1, code(header).count(code('testTag("project_workbench_header")')))
        host = region(header, "Box")
        self.assert_code("IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp))", host)
        self.assert_code(WORKBENCH_MENU, host)
        menu = region(host, WORKBENCH_MENU)
        self.assert_code("mapMenu { menuOpen = false }", menu)
        self.assert_code("sessionMenu { menuOpen = false }", menu)
        self.assert_code('onClick = { expandedId = null; viewMode = if (viewMode == "map") "tree" else "map"; menuOpen = false }', menu)
        task_map = region(workbench, "ProjectTaskMap", "(")
        self.assert_code("header = header, process = process", task_map)
        self.assert_code("} else { header {} LazyColumn(", workbench)

    def assert_stop(self, workbench):
        menu = region(region(workbench, "val header"), WORKBENCH_MENU)
        stop = region(menu, "if (projectId in state.activeProjectIds) DropdownMenuItem", "(")
        self.assertNotRegex(stop, r"\benabled\s*=")
        self.assert_code('modifier = Modifier.testTag("project_flow_stop")', stop)
        self.assert_code("onClick = { menuOpen = false; viewModel.stopProject(projectId) }", stop)
        start = region(menu, "else DropdownMenuItem", "(")
        self.assert_code("val executableTasks = tasks.filterNot { it.isRequirementBranch }", workbench)
        enabled = re.search(r"enabled\s*=\s*(.*?),\s*modifier", start, re.DOTALL)
        self.assertIsNotNone(enabled)
        self.assertEqual(
            code("!state.loading && !state.busy && !planning && "
                 "(selectedBranch != null && !branchHasChildren || executableTasks.any { !ProjectWorkflowPlan.delivered(it) } || "
                 "executableTasks.isEmpty() && (!project?.requirements.isNullOrBlank() || !project?.purpose.isNullOrBlank()))"),
            code(enabled.group(1)),
        )
        self.assert_code("if (selectedBranch != null) viewModel.startRequirementBranch(projectId, selectedBranch.id)", start)
        self.assert_code("else viewModel.startProject(projectId)", start)

    def assert_search(self, task_map):
        self.assertIn("var showSearch by rememberSaveable(projectId) { mutableStateOf(false) }", task_map)
        back = region(task_map, "BackHandler(enabled = showSearch)")
        close = region(task_map[task_map.index('IconButton(onClick = { showSearch = false;'):], 'IconButton', "(")
        menu = map_header(task_map)
        toggle = region(menu, "DropdownMenuItem", "(")
        for callback in (back, region(close, "onClick ="), region(toggle, "onClick =")):
            self.assertIn('query = ""', callback)
            self.assertIn("keyboard?.hide()", callback)
        self.assertIn("showSearch = false", back)
        self.assertIn("showSearch = false", close)
        self.assertIn('showSearch = !showSearch; if (!showSearch)', toggle)
        search = region(task_map, "if (showSearch) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically)")
        self.assertIn('IconButton(onClick = { query = "" })', search)
        self.assertIn('AppTextField(query, { query = it }', search)
        self.assertLess(task_map.index("if (showSearch) Row"), task_map.index('testTag("map_viewport")'))
        self.assertIn("ProjectTaskOutline.find(tasks, query)", task_map)
        self.assertIn("LaunchedEffect(query, firstHit) { if (searching) bringIntoView(firstHit) }", task_map)
        viewport = region(task_map, "fun bringIntoView(id: String?)")
        self.assertIn("panX = viewW / 2f - (node.x + node.headerWidth / 2f) * zoom", viewport)
        self.assertIn("panY = viewH * FOCUS_ROW - node.dotY * zoom", viewport)

    def test_single_action_bar_without_duplicate_navigation(self):
        self.assert_header(WORKBENCH)
        for original, replacement in (("mapMenu { menuOpen = false }", ""),
                                      ("DropdownMenu(expanded = menuOpen,", "RemovedMenu(expanded = menuOpen,"),
                                      ("Surface(shape = RoundedCornerShape(Radius.mdLarge)", "RemovedSurface(shape = RoundedCornerShape(Radius.mdLarge)"),
                                      ("Modifier.size(48.dp)", "Modifier.size(24.dp)"),
                                      ('testTag("project_workbench_header")', 'testTag("project_compact_header")'),
                                      ('testTag("project_workbench_header")', 'testTag("project_workbench_header"); IconButton(onClick = onBack) {}')):
            mutant = replace_code(WORKBENCH, original, replacement)
            self.assertNotEqual(mutant, WORKBENCH)
            with self.assertRaises(AssertionError):
                self.assert_header(mutant)
        self.assertNotIn('testTag("project_compact_header")', WORKBENCH)
        self.assertIn("BackHandler(enabled = expandedId != null)", WORKBENCH)
        for old in ("project_action_bar", "project_view_menu", "project_more_menu", "SingleChoiceSegmentedButtonRow", "SegmentedButton("):
            self.assertNotIn(old, WORKBENCH)
        panel = (COMPONENT / "AIChatPanel.kt").read_text()
        self.assertEqual(1, panel.count("ChatHeader("))
        self.assertIn("if (bodyOverride == null) ChatHeader(", region(panel, "topBar ="))

    def test_stop_remains_enabled_while_busy(self):
        self.assert_stop(WORKBENCH)
        mutant = replace_code(WORKBENCH, "if (projectId in state.activeProjectIds) DropdownMenuItem(",
                              "if (projectId in state.activeProjectIds) DropdownMenuItem(enabled = !state.busy,")
        self.assertNotEqual(mutant, WORKBENCH)
        with self.assertRaises(AssertionError):
            self.assert_stop(mutant)

    def test_search_is_opt_in_and_close_clears_query(self):
        fixture = MAP
        self.assert_search(fixture)
        cleanup = 'query = ""; keyboard?.hide()'
        positions = [match.start() for match in re.finditer(re.escape(cleanup), fixture)]
        self.assertEqual(3, len(positions))
        for position in positions:
            mutant = fixture[:position] + fixture[position:].replace(cleanup, "keyboard?.hide()", 1)
            self.assertNotEqual(mutant, fixture)
            with self.assertRaises(AssertionError):
                self.assert_search(mutant)
        self.assert_search(MAP)

    def assert_zoom_controls(self, task_map):
        for removed in ('testTag("map_zoom_in")', 'testTag("map_zoom_out")', 'testTag("map_fit")', "fun stepZoom("):
            self.assertNotIn(removed, task_map)
        gesture = region(task_map, "detectProjectMapGestures")
        for contract in ("onDrag()", "ProjectTaskMapLayout.clampZoom(zoom * scale, minimum, MAX_ZOOM)",
                         "panX = centroid.x", "panY = centroid.y", "zoom = next"):
            self.assertIn(contract, gesture)
        self.assertIn("Modifier.graphicsLayer", task_map)

    def test_zoom_and_empty_project_start_mutants_are_rejected(self):
        self.assert_zoom_controls(MAP)
        for old, new in (("ProjectTaskMapLayout.clampZoom(zoom * scale, minimum, MAX_ZOOM)", "zoom * scale"),
                         ("panX = centroid.x", "panX = 0f"), ("panY = centroid.y", "panY = 0f"),
                         ("zoom = next", "zoom = 1f"), ("Modifier.graphicsLayer", "Modifier")):
            mutant = replace_code(MAP, old, new)
            self.assertNotEqual(mutant, MAP)
            with self.assertRaises(AssertionError):
                self.assert_zoom_controls(mutant)
        for old, new in (("!state.busy && !planning", "!planning"),
                         ("executableTasks.isEmpty() &&", ""),
                         ("!project?.purpose.isNullOrBlank()", "true")):
            mutant = replace_code(WORKBENCH, old, new)
            self.assertNotEqual(mutant, WORKBENCH)
            with self.assertRaises(AssertionError):
                self.assert_stop(mutant)

    def test_legend_is_only_on_demand(self):
        self.assert_zoom_controls(MAP)
        for old in ("R.string.project_task_dependency_legend", "R.string.project_map_legend", '"map_reset"', "ProjectMapIcon("):
            self.assertNotIn(old, WORKBENCH + MAP)
        menu = map_header(MAP)
        self.assertEqual(2, code(menu).count(code("DropdownMenuItem(")))
        self.assert_code("val allOpen = tasks.isNotEmpty() && tasks.all { it.id in expanded }", menu)
        expand = region(menu, 'modifier = Modifier.testTag("map_expand_all"), onClick =')
        self.assert_code("if (allOpen) { expanded = emptySet(); measured.clear() } else expanded = tasks.mapTo(HashSet()) { it.id }", expand)
        self.assert_code("suppressed = emptySet(); dismiss()", expand)
        gesture = region(MAP, "detectProjectMapGestures")
        for contract in ("onDrag()", "ProjectTaskMapLayout.clampZoom(zoom * scale, minimum, MAX_ZOOM)", "panX = centroid.x", "panY = centroid.y", "zoom = next"):
            self.assertIn(contract, gesture)

    def test_icon_controls_have_48dp_targets(self):
        header = region(WORKBENCH, "val header")
        self.assert_code("shape = RoundedCornerShape(Radius.mdLarge)", region(header, "Surface", "("))
        self.assertEqual(1, code(header).count(code('testTag("project_workbench_header")')))
        buttons = list(re.finditer(r"\bIconButton(?=\s*\()", header))
        self.assertEqual(1, len(buttons))
        for button in buttons:
            self.assert_code("modifier = Modifier.size(48.dp)", region(header[button.start():], "IconButton", "("))
        menu = region(header, WORKBENCH_MENU)
        self.assertEqual(6, code(menu).count(code("DropdownMenuItem(")))
        self.assertIn('modifier = Modifier.testTag("project_session_diagnostics")', menu)
        self.assertIn("Text(stringResource(R.string.session_diagnostics_title))", menu)
        self.assertIn("enabled = diagnostics != null", menu)
        self.assertIn("onClick = { menuOpen = false; diagnostics?.invoke() }", menu)
        self.assertNotIn("R.string.project_main_conversation", menu)
        self.assertNotIn("rootReader", WORKBENCH)
        for controls in (menu, map_header(MAP)):
            self.assertNotRegex(controls, r"\b(?:TextButton|IconButton|Button)\s*\(")
            self.assertNotIn(".clickable", controls)

    def test_empty_branch_root_and_process_contracts_remain(self):
        for contract in ("ProjectTaskAddSheet(", "viewModel.createRequirementBranch(",
                         "addingParentId = row.task.id", "onAddChild = { task ->",
                         "rootConversation()", "rootConversation = rootConversation",
                         "onAccept = { viewModel.accept(task) }", "readOnly = true",
                         "private const val PROCESS_HEIGHT_FRACTION = 0.9f",
                         "val processHeight = (maxHeight * PROCESS_HEIGHT_FRACTION).coerceIn(240.dp, 640.dp)"):
            self.assert_code(contract, WORKBENCH)
        self.assert_code("onAddChild(selected)", MAP)
        self.assert_code("rootConversation()", MAP)
        for tag in ("map_root_conversation", "map_process_sheet"):
            self.assert_code(f'fillMaxHeight(fraction = 0.9f).testTag("{tag}")', MAP)
        self.assert_branch_submit(WORKBENCH)
        for resource in ("project_add_task", "project_node_add_child"):
            strings = ET.parse(ROOT / "app/android/src/main/res/values/strings.xml").getroot()
            self.assertEqual("添加需求分支", strings.find(f"string[@name='{resource}']").text)

    def test_branch_exclusion_and_creation_mutants_are_rejected(self):
        for old, new in (("tasks.filterNot { it.isRequirementBranch }", "tasks"),
                         ("executableTasks.any { !ProjectWorkflowPlan.delivered(it) }", "tasks.any { !ProjectWorkflowPlan.delivered(it) }")):
            mutant = replace_code(WORKBENCH, old, new)
            self.assertNotEqual(mutant, WORKBENCH)
            with self.assertRaises(AssertionError):
                self.assert_stop(mutant)
        for old, new in (("viewModel.createRequirementBranch(", "viewModel.addTaskByDescription("),
                         ("parentId = addingParentId", "parentId = null"),
                         ("onSelectRequirementBranch(branchId)", "onSelectRequirementBranch(null)")):
            mutant = replace_code(WORKBENCH, old, new)
            self.assertNotEqual(mutant, WORKBENCH)
            with self.assertRaises(AssertionError):
                self.assert_branch_submit(mutant)
        self.assert_code("tasks.count { !it.isRequirementBranch && ProjectWorkflowPlan.delivered(it) }", MAP)
        self.assert_code("tasks.count { !it.isRequirementBranch }", MAP)

    def test_sidebar_session_selection_and_chat_back_return_to_project_root(self):
        navigation = (ROOT / "app/android/src/main/java/com/aharou/AppNavigation.kt").read_text()
        select = region(navigation, "onSessionSelected =")
        self.assert_code("agentViewModel.selectSession(id)", select)
        selected_route = region(select, 'navController.navigate("chat")')
        self.assert_code('popUpTo("projects") { inclusive = false }', selected_route)
        self.assert_code("launchSingleTop = true", selected_route)
        self.assert_code("appDrawerScope.launch { appDrawerState.close() }", select)
        chat = region(navigation, 'composable("chat")')
        back = region(chat, "BackHandler(enabled = !appDrawerState.isOpen)")
        back_route = region(back, 'navController.navigate("projects")')
        self.assert_code('popUpTo("projects") { inclusive = false }', back_route)
        self.assert_code("launchSingleTop = true", back_route)

    def test_dense_unclosed_comments_do_not_cross_code(self):
        dense = "/*a\n" * 4000
        self.assertEqual([], code_tokens(dense))
        self.assertEqual(["keep"], code_tokens(dense + "*/\nkeep"))
        with self.assertRaises(AssertionError):
            region("marker{" + dense, "marker")

    def test_menu_semantics_use_existing_chinese_resources(self):
        strings = {item.attrib["name"]: "".join(item.itertext()) for item in ET.parse(ROOT / "app/android/src/main/res/values/strings.xml").getroot() if item.tag == "string"}
        for resource in ("project_view_actions", "project_task_overview", "project_map_search_close", "project_add_task", "project_task_tree", "project_task_map"):
            self.assertIn("R.string." + resource, WORKBENCH + MAP)
            self.assertRegex(strings[resource], r"[\u4e00-\u9fff]")
        for resource in set(re.findall(r"R\.string\.(\w+)", WORKBENCH + MAP)):
            self.assertIn(resource, strings)
            self.assertTrue(strings[resource])


if __name__ == "__main__":
    unittest.main()
