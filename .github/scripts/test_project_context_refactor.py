#!/usr/bin/env python3
"""Precise source contracts, not JVM/device tests. Controls never edit the checkout."""
from __future__ import annotations

import argparse
import re
from dataclasses import dataclass
from pathlib import Path

BASE = "app/android/src/main/java/com/aharou/"
AGENT = BASE + "feature/agent/"
DOMAIN = AGENT + "domain/"
UI = AGENT + "presentation/component/"
SETTINGS = BASE + "feature/settings/presentation/"


@dataclass(frozen=True)
class Rule:
    name: str
    path: str
    pattern: str
    good: str
    bad: str
    forbidden: bool = False
    scope: str = ""

    def accepts(self, text: str) -> bool:
        text = without_comments(text)
        if self.scope:
            text = function_body(text, self.scope)
            if not text:
                return False
        found = re.search(self.pattern, text, re.DOTALL) is not None
        return not found if self.forbidden else found


def _tokens(text: str):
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
        if text.startswith('"""', position):
            end = text.find('"""', position + 3)
            end = len(text) if end < 0 else end + 3
            yield text[position:end], position, end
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
            yield text[position:end], position, end
            position = end
            continue
        position += 1


def _masked_tokens(text: str, strings: bool = False) -> str:
    masked = list(text)
    for token, start, end in _tokens(text):
        if strings or token.startswith(("//", "/*")):
            for position in range(start, end):
                if text[position] != "\n":
                    masked[position] = " "
    return "".join(masked)


def without_comments(text: str) -> str:
    return _masked_tokens(text)


def function_body(text: str, name: str) -> str:
    """Find a declaration body; quoted braces cannot change its lexical boundary."""
    match = re.search(r"\bfun\s+(?:<[^>\n]*>\s*)?" + re.escape(name) + r"\s*\(", text)
    if match is None:
        return ""
    masked = _masked_tokens(text, strings=True)
    # Skip parameter defaults/lambdas before selecting the implementation.
    depth = 1
    pos = match.end()
    while pos < len(masked) and depth:
        depth += (masked[pos] == "(") - (masked[pos] == ")")
        pos += 1
    start = masked.find("{", pos)
    if start < 0:
        return ""
    depth = 1
    pos = start + 1
    while pos < len(masked) and depth:
        depth += (masked[pos] == "{") - (masked[pos] == "}")
        pos += 1
    return text[start + 1:pos - 1] if depth == 0 else ""


def required(name: str, path: str, pattern: str, good: str, bad: str,
             scope: str = "") -> Rule:
    return Rule(name, path, pattern, good, bad, scope=scope)


def forbidden(name: str, path: str, pattern: str, good: str, bad: str,
              scope: str = "") -> Rule:
    return Rule(name, path, pattern, good, bad, forbidden=True, scope=scope)


def rules() -> tuple[Rule, ...]:
    repository = DOMAIN + "context/ContextLibraryRepository.kt"
    provider = DOMAIN + "prompt/SystemPromptProvider.kt"
    planner = DOMAIN + "context/ContextLibraryPlanner.kt"
    editor = SETTINGS + "component/ContextLibraryEditor.kt"
    result = [
        forbidden("task-tool-hard-cast", DOMAIN + "task/ProjectWorkflowRunner.kt",
                  r'\bas\s+(?:[\w.]+\.)?TaskTool\b',
                  'val tool = registry.getTool("task") as? TaskTool',
                  'val tool = registry.getTool("task") as TaskTool'),
        required("project-create-real-repository", AGENT + "presentation/ProjectTaskViewModel.kt",
                 r'\brepository\.createOwnedProject\s*\(',
                 'fun createOwnedProject() { repository.createOwnedProject(name, requirements) }',
                 'fun createOwnedProject() { registry.getTool("task") }', "createOwnedProject"),
        required("thinking-selector-visible", UI + "ChatInputBar.kt",
                 r'\bReasoningEffortSelector\s*\([^)]*\beffort\s*=\s*reasoningEffort\b[^)]*\bonChange\s*=\s*onReasoningEffortChange\b',
                 'ReasoningEffortSelector(effort = reasoningEffort, onChange = onReasoningEffortChange)',
                 'HiddenSelector(effort = reasoningEffort, onChange = onReasoningEffortChange)'),
        required("thinking-state-consumer", UI + "AIChatPanel.kt",
                 r'\breasoningEffort\s*=\s*reasoningEffort\s*,\s*onReasoningEffortChange\s*=\s*\{\s*viewModel\.setSessionReasoningEffort\(it\)',
                 'reasoningEffort = reasoningEffort, onReasoningEffortChange = { viewModel.setSessionReasoningEffort(it) }',
                 'reasoningEffort = reasoningEffort, onReasoningEffortChange = {}'),
        forbidden("project-no-stage-model-controls", UI + "ProjectChatMenu.kt",
                  r'\b(?:DualModelSheet|DualModelViewModel|DualModelEntryButton)\b|\bR\.string\.dual_model_\w+|\bdualModelOpen\b',
                  'StewardSheet(sessionId)', 'DualModelSheet(sessionId)'),
        required("sessions-share-project-screen", UI + "WorkspaceSessionBrowser.kt",
                 r'ProjectListScreen\s*\(.*?sessionsContent\s*=\s*\{.*?SessionListScreen\s*\(',
                 'ProjectListScreen(viewModel, sessionsContent = { SessionListScreen(sessions) })',
                 'ProjectListScreen(viewModel); SessionListScreen(sessions)'),
        required("two-injection-categories", DOMAIN + "context/ContextEntry.kt",
                 r'\b(?:ROLE_INJECTED|INJECTED_ROLE)\b.*\b(?:MAIN_INJECTED|INJECTED_MAIN)\b|\b(?:MAIN_INJECTED|INJECTED_MAIN)\b.*\b(?:ROLE_INJECTED|INJECTED_ROLE)\b',
                 'enum class ContextCategory { ROLE_INJECTED, MAIN_INJECTED }',
                 'enum class ContextCategory { INJECTED }'),
        required("snapshot-role-input", repository,
                 r'\broleSession\b',
                 'fun withPromptSnapshot(ctx: AgentContext, roleSession: Boolean) { Snapshot(roleSession) }',
                 'fun withPromptSnapshot(ctx: AgentContext) { Snapshot(false) }', "withPromptSnapshot"),
        required("plan-consumes-injection-category", repository,
                 r'ContextLibraryPlanner\.plan\([^;]*\binjectionCategory\b|ContextLibraryPlanner\.plan\([^;]*active\?\.injectionCategory',
                 'fun plan() { ContextLibraryPlanner.plan(entries, injectionCategory = active?.injectionCategory) }',
                 'fun plan() { entries.map { entry -> entry.copy(enabled = memoryAllowed) } }', "plan"),
        required("member-role-snapshot", provider,
                 r'contextLibrary\.withPromptSnapshot\(agentContext,\s*roleSession\s*=\s*member\)',
                 'fun buildRequestParts() { contextLibrary.withPromptSnapshot(agentContext, roleSession = member) { } }',
                 'fun buildRequestParts() { contextLibrary.withPromptSnapshot(agentContext) { } }', "buildRequestParts"),
        required("member-source-built", provider,
                 r'contextLibrary\.requestParts\(agentContext\.projectRoot,\s*agentContext\.sessionId',
                 'fun buildRequestParts() { contextLibrary.requestParts(agentContext.projectRoot, agentContext.sessionId) }',
                 'fun buildRequestParts() { contextLibrary.render(agentContext.projectRoot) }', "buildRequestParts"),
        required("member-source-appended", provider,
                 r'memberName\s*=\s*if\s*\(member\)',
                 'fun buildRequestParts() { memberName = if (member) agentContext.agentDefinition?.name else null }',
                 'fun buildRequestParts() { memberName = null }', "buildRequestParts"),
        forbidden("member-context-not-dropped", provider,
                  r'if\s*\(\s*member\s*\)\s*null',
                  'fun buildRequestParts() { contextLibrary.requestParts(agentContext.projectRoot, agentContext.sessionId) }',
                  'fun buildRequestParts() { if (member) null else contextLibrary.requestParts(agentContext.projectRoot, agentContext.sessionId) }',
                  "buildRequestParts"),
        required("snapshot-finally-restores", repository,
                 r'finally\s*\{\s*if\s*\(previous\s*==\s*null\)\s*snapshot\.remove\(\)\s*else\s*snapshot\.set\(previous\)',
                 'fun withPromptSnapshot() { try { block() } finally { if (previous == null) snapshot.remove() else snapshot.set(previous) } }',
                 'fun withPromptSnapshot() { block(); snapshot.remove() }', "withPromptSnapshot"),
        required("snapshot-workspace-session-boundary", repository,
                 r'it\.root\s*==\s*(?:root|normalizedRoot)\s*&&\s*it\.sessionId\s*==\s*sessionId',
                 'fun plan() { snapshot.get()?.takeIf { it.root == root && it.sessionId == sessionId } }',
                 'fun plan() { snapshot.get()?.takeIf { it.root == root } }', "plan"),
        required("expiry-retained", repository, r'm\.expiresAt\?\.let\s*\{\s*it\s*>\s*System\.currentTimeMillis\(\)',
                 'enabled = m.expiresAt?.let { it > System.currentTimeMillis() } ?: true', 'enabled = true'),
        required("save-version-retained", repository, r'expectedVersion\s*=\s*entry\.version',
                 'fun save() { memories.writeMemory(expectedVersion = entry.version) }',
                 'fun save() { memories.writeMemory(expectedVersion = null) }', "save"),
        required("save-workspace-retained", repository, r'entry\.workspaceRoot\s*!=\s*projectRoot',
                 'fun save() { if (entry.workspaceRoot != projectRoot) return false }',
                 'fun save() { return true }', "save"),
        required("planner-off-retained", planner, r'!entry\.enabled\s*\|\|\s*entry\.loading\s*==\s*ContextLoad\.OFF',
                 'if (!entry.enabled || entry.loading == ContextLoad.OFF) continue', 'if (!entry.enabled) continue'),
        required("planner-temporary-session-retained", planner,
                 r'ContextCategory\.TEMPORARY\s*&&\s*\(sessionId\.isNullOrBlank\(\)\s*\|\|\s*entry\.sessionId\s*!=\s*sessionId\)',
                 'entry.category == ContextCategory.TEMPORARY && (sessionId.isNullOrBlank() || entry.sessionId != sessionId)',
                 'entry.category == ContextCategory.TEMPORARY && sessionId.isNullOrBlank()'),
        required("editor-three-fields-persist", editor,
                 r'onSave\(draft\.name,\s*draft\.description,\s*draft\.content,',
                 'onSave(draft.name, draft.description, draft.content, scope)',
                 'onSave(draft.name, "", draft.content, scope)'),
        required("editor-draft-saver-retained", editor,
                 r'rememberSaveable\([^\n]*stateSaver\s*=\s*ContextEditorDraftSaver',
                 'rememberSaveable(editorKey, stateSaver = ContextEditorDraftSaver)', 'remember(editorKey)'),
        required("search-all-three-fields", DOMAIN + "context/ContextSearch.kt",
                 r'entry\.title\.lowercase[\s\S]*entry\.description\.lowercase[\s\S]*entry\.content\.lowercase',
                 'fun search() { val title = entry.title.lowercase(); val description = entry.description.lowercase(); val content = entry.content.lowercase() }',
                 'fun search() { val title = entry.title.lowercase(); val description = entry.description.lowercase() }', "search"),
        required("search-branches-before-folder-filter", SETTINGS + "ContextLibraryNavigation.kt",
                 r'if\s*\(query\.isNotBlank\(\)\)\s*(?:\{\s*)?filterContextEntries\(\s*entries',
                 'if (query.isNotBlank()) filterContextEntries(entries, query) else contextFolderEntries(entries)',
                 'filterContextEntries(contextFolderEntries(state.entries), query)'),
    ]
    result.extend((
        required("legacy-injected-maps-main", DOMAIN + "context/ContextEntry.kt",
                 r'"INJECTED"\s*->\s*(?:ContextCategory\.)?MAIN_INJECTED',
                 'when (value) { "INJECTED" -> MAIN_INJECTED }',
                 'when (value) { "INJECTED" -> ROLE_INJECTED }'),
        required("planner-injection-before-budget", planner,
                 r'\bif\s*\(\s*entry\.category\.isInjection\s*&&\s*entry\.category\s*!=\s*injectionCategory\s*\)\s*'
                 r'\{[^{}]*\bcontinue\b[^{}]*\}.*?fullChars\s*\+\s*block\.length',
                 'fun plan() { if (entry.category.isInjection && entry.category != injectionCategory) { continue }; '
                 'if (fullChars + block.length < budget) emit() }',
                 'fun plan() { if (entry.category.isInjection && entry.category == injectionCategory) { continue }; '
                 'if (fullChars + block.length < budget) emit(); '
                 'if (entry.category.isInjection && entry.category != injectionCategory) { continue } }', "plan"),
        forbidden("planner-skips-matching-injection", planner,
                  r'\bif\s*\(\s*entry\.category\.isInjection\s*&&\s*entry\.category\s*==\s*injectionCategory\s*\)\s*'
                  r'(?:\{[^{}]*)?\bcontinue\b',
                  'fun plan() { if (entry.category.isInjection && entry.category != injectionCategory) { continue } }',
                  'fun plan() { if (entry.category.isInjection && entry.category == injectionCategory) { continue }; '
                  'if (entry.category.isInjection && entry.category != injectionCategory) { continue } }', "plan"),
        required("planner-ordinary-memory-separate-gate", planner,
                 r'if\s*\(\s*(?:!\s*entry\.category\.isInjection\s*&&\s*!memoryAllowed|'
                 r'!memoryAllowed\s*&&\s*!\s*entry\.category\.isInjection)\s*\)\s*'
                 r'\{[^{}]*\bcontinue\b[^{}]*\}',
                 'fun plan(memoryAllowed: Boolean) { for (entry in entries) { '
                 'if (!entry.category.isInjection && !memoryAllowed) { omitted += entry; continue } } }',
                 'fun plan(memoryAllowed: Boolean) { for (entry in entries) { if (false) { continue }; '
                 'if (entry.category.isInjection) { continue } } }', "plan"),
        required("source-passes-ordinary-gate", repository,
                 r'\bContextLibraryPlanner\.plan\([^,]*,[^,]*,\s*ContextOrigin\.MEMORY,\s*audience,\s*'
                 r'active\?\.memoryAllowed\s*!=\s*false\s*&&\s*memoryStore\?\.isMemoryEnabled\(\)\s*!=\s*false\s*,',
                 'fun requestParts() { ContextLibraryPlanner.plan(expanded, sessionId, ContextOrigin.MEMORY, audience, '
                 'active?.memoryAllowed != false && memoryStore?.isMemoryEnabled() != false, text) }',
                 'fun requestParts() { ContextLibraryPlanner.plan(expanded, sessionId, ContextOrigin.MEMORY, audience, true, text) }\n'
                 'fun other() { memoryStore?.isMemoryEnabled() }', "requestParts"),
        required("memory-store-gate-retained", repository,
                 r'\bSnapshot\([^,]*,\s*ctx\.sessionId,\s*\(\s*ctx\.agentDefinition\?\.let\s*\{\s*'
                 r'InjectPart\.MEMORY\s+in\s+it\.inject\s*\}\s*\?:\s*true\s*\)\s*&&\s*'
                 r'memoryStore\?\.isMemoryEnabled\(\)\s*!=\s*false\s*,',
                 'fun withPromptSnapshot() { Snapshot(root, ctx.sessionId, '
                 '(ctx.agentDefinition?.let { InjectPart.MEMORY in it.inject } ?: true) && '
                 'memoryStore?.isMemoryEnabled() != false, category) }',
                 'fun withPromptSnapshot() { Snapshot(root, ctx.sessionId, true, category) }\n'
                 'fun other() { memoryStore?.isMemoryEnabled() }', "withPromptSnapshot"),
        required("snapshot-records-category", repository,
                 r'if\s*\(roleSession\)\s*ContextCategory\.ROLE_INJECTED\s*else\s*ContextCategory\.MAIN_INJECTED',
                 'fun withPromptSnapshot() { Snapshot(if (roleSession) ContextCategory.ROLE_INJECTED else ContextCategory.MAIN_INJECTED) }',
                 'fun withPromptSnapshot() { Snapshot(ContextCategory.MAIN_INJECTED) }', "withPromptSnapshot"),
    ))
    result.append(required("default-child-identity-consumer", provider,
                           r'withPromptSnapshot\(agentContext,\s*roleSession\s*=\s*member\)',
                           'fun build() = contextLibrary.withPromptSnapshot(agentContext, roleSession = member) { render() }',
                           'fun build() = contextLibrary.withPromptSnapshot(agentContext) { render() }'))
    for constant, value in (("FULL_ENTRY_CHARS", 900), ("FULL_TOTAL_CHARS", 3000), ("INDEX_TOTAL_CHARS", 6000)):
        result.append(required("budget-" + constant.lower(), planner,
                               rf'const\s+val\s+{constant}\s*=\s*{value}\b',
                               f'const val {constant} = {value}', f'const val {constant} = {value + 1}'))
    for field in ("name", "description", "content"):
        result.append(required("editor-field-" + field, editor,
                               rf'AppTextField\(\s*value\s*=\s*draft\.{field}\b',
                               f'AppTextField(value = draft.{field}, onValueChange = {{}})',
                               f'Text(draft.{field})'))
    return tuple(result)


def _redos_controls() -> None:
    dense = "/*a\n" * 4000
    if without_comments(dense).strip() or "fun keep" in without_comments(dense):
        raise AssertionError("unclosed comment crossed into executable source")
    closed = without_comments(dense + "*/\nfun keep() {}")
    if "fun keep" not in closed:
        raise AssertionError("closed comment hid following declaration")
    if function_body("fun target() {\n" + ('"\\' * 4000), "target"):
        raise AssertionError("unclosed string changed function boundary")


def controls(contracts: tuple[Rule, ...]) -> int:
    for rule in contracts:
        if not rule.accepts(rule.good):
            raise AssertionError(f"positive fixture rejected: {rule.name}")
        if rule.accepts(rule.bad):
            raise AssertionError(f"negative fixture accepted: {rule.name}")
        if not rule.forbidden and rule.accepts("/* " + rule.good + " */"):
            raise AssertionError(f"comment satisfied contract: {rule.name}")
    _redos_controls()
    return len(contracts)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--controls-only", action="store_true")
    args = parser.parse_args()
    contracts = rules()
    count = controls(contracts)
    print(f"CONTROLS: {count}/{count} positive + negative fixture pairs passed (in memory)")
    if args.controls_only:
        return 0
    texts: dict[str, str] = {}
    failures = []
    for rule in contracts:
        if rule.path not in texts:
            try:
                texts[rule.path] = (args.root / rule.path).read_text(encoding="utf-8")
            except FileNotFoundError:
                texts[rule.path] = ""
        if not texts[rule.path] or not rule.accepts(texts[rule.path]):
            failures.append(f"FAIL {rule.name}: {rule.path}")
    for failure in failures:
        print(failure)
    print(f"SOURCE: {len(contracts) - len(failures)}/{len(contracts)} contracts passed")
    return 1 if failures else 0


if __name__ == "__main__":
    raise SystemExit(main())
