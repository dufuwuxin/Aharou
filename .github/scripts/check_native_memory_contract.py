#!/usr/bin/env python3
"""Check native-memory source contracts, not Kotlin runtime behavior.

Uses comment/string-aware body extraction and local call traversal, not a Kotlin
compiler. Unknown source shapes fail with a diagnostic; passing is static evidence
only. Run isolated controls with .github/scripts/test_native_memory_contract.py.
"""

import argparse
import re
from bisect import bisect_left, bisect_right
from pathlib import Path

BASE = Path("app/android/src/main/java/com/aharou/feature")
DOMAIN = BASE / "agent/domain"
PROVIDER = DOMAIN / "prompt/SystemPromptProvider.kt"
RESOLVER = DOMAIN / "prompt/PromptFileResolver.kt"
REPOSITORY = DOMAIN / "context/ContextLibraryRepository.kt"
BUILTINS = DOMAIN / "context/BuiltinContextEntries.kt"
SPEC = DOMAIN / "tool/subagent/TaskToolSpec.kt"
TASK = DOMAIN / "tool/subagent/TaskTool.kt"
TEAMS = DOMAIN / "tool/subagent/TeamTasks.kt"
RUNNER = DOMAIN / "tool/subagent/TeamRunner.kt"
SESSIONS = DOMAIN / "tool/session/SessionTool.kt"
SETTINGS = BASE / "settings/presentation/component/SettingsScreen.kt"
MENU = BASE / "settings/presentation/component/SettingsMenuScreen.kt"
PROJECTS = BASE / "agent/presentation/component/ProjectListScreen.kt"
GROUPS = BASE / "settings/presentation/component/SettingsGroupScreens.kt"
SIDEBAR = Path("app/android/src/main/java/com/aharou/core/ui/SidebarIndexes.kt")
MOBILE = DOMAIN / "mobileagent/MobileOperator.kt"
CROSSCHECK = DOMAIN / "crosscheck/CrossCheckCoordinator.kt"
STEWARD = DOMAIN / "steward/StewardJudge.kt"
AUXILIARY_PROMPTS = {MOBILE: "run", CROSSCHECK: "review", STEWARD: "judge"}
REQUIRED = (PROVIDER, RESOLVER, REPOSITORY, BUILTINS, SPEC, TASK, TEAMS,
            RUNNER, SESSIONS, SETTINGS, SIDEBAR, PROJECTS, *AUXILIARY_PROMPTS)

def _tokens(text: str):
    position = 0
    while position < len(text):
        if text.startswith("//", position):
            end = text.find("\n", position + 2)
            end = len(text) if end < 0 else end
            yield "comment", position, end
            position = end
            continue
        if text.startswith("/*", position):
            end = text.find("*/", position + 2)
            end = len(text) if end < 0 else end + 2
            yield "comment", position, end
            position = end
            continue
        if text.startswith('"""', position):
            end = text.find('"""', position + 3)
            end = len(text) if end < 0 else end + 3
            yield "string", position, end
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
            yield "string", position, end
            position = end
            continue
        position += 1


def _spaces(text: str, start: int, end: int) -> str:
    return "".join("\n" if text[position] == "\n" else " " for position in range(start, end))


def masked(text: str, strings: bool = False) -> str:
    """Keep offsets/newlines stable; comments never satisfy any assertion."""
    result = list(text)
    for kind, start, end in _tokens(text):
        if strings or kind == "comment":
            for position in range(start, end):
                if text[position] != "\n":
                    result[position] = " "
    return "".join(result)


def _mask_all_tokens(text: str) -> str:
    result = list(text)
    for _, start, end in _tokens(text):
        for position in range(start, end):
            result[position] = " "
    return "".join(result)


def executable(text: str) -> str:
    """Include Kotlin string-template expressions, not inert quoted examples."""
    result = []
    cursor = 0
    for kind, start, end in _tokens(text):
        result.append(text[cursor:start])
        token = text[start:end]
        if kind == "comment":
            result.append(_spaces(text, start, end))
        else:
            expressions = []
            expression_start = 0
            while True:
                expression_start = token.find("${", expression_start)
                if expression_start < 0:
                    break
                expression_end = token.find("}", expression_start + 2)
                if expression_end < 0:
                    break
                expressions.append(token[expression_start + 2:expression_end])
                expression_start = expression_end + 1
            result.append(" " + " ".join(expressions) + " ")
        cursor = end
    result.append(text[cursor:])
    return "".join(result)


def balanced(text: str, start: int, left: str, right: str) -> int:
    depth = 0
    for pos in range(start, len(text)):
        if text[pos] == left:
            depth += 1
        elif text[pos] == right:
            depth -= 1
            if depth == 0:
                return pos + 1
    raise ValueError(f"unbalanced {left}{right} at offset {start}")


def bodies(text: str, name: str) -> list[str]:
    code = masked(text, strings=True)
    stacks = {"(": [], "{": []}
    closing = {")": "(", "}": "{"
    }
    matching_ends = {}
    for position, character in enumerate(code):
        if character in stacks:
            stacks[character].append(position)
        elif character in closing:
            stack = stacks[closing[character]]
            if stack:
                matching_ends[stack.pop()] = position + 1

    function_pattern = re.compile(
        rf"\bfun\s+(?:<[^{{}}\n]*>\s*)?{re.escape(name)}\s*\("
    )
    function_matches = list(function_pattern.finditer(code))
    tail_pattern = re.compile(r"[={]")
    tail_matches = list(tail_pattern.finditer(code))
    declaration_pattern = re.compile(
        # suppress: PY033 # Modifier tokens are whitespace-delimited from declaration keywords.
        r"(?:^|[;\n])[^\S\r\n]*(?:(?:private|internal|override|suspend|abstract|open|final|public|protected|actual|expect|inline|tailrec|operator|infix|external|synchronized|native|const|lateinit|vararg|noinline|crossinline|reified|data|sealed|enum|annotation|value|inner|companion)[^\S\r\n]+)*"
        r"(?P<keyword>fun|val|var|class|interface|object|typealias|constructor|init)\b"
    )
    declarations = list(declaration_pattern.finditer(code))
    events = sorted(
        [(match.start(), "function", index) for index, match in enumerate(function_matches)]
        + [(match.start(), "tail", index) for index, match in enumerate(tail_matches)]
        + [(match.start("keyword"), "declaration", index)
           for index, match in enumerate(declarations)]
    )
    scopes = {"function": {}, "tail": {}, "declaration": {}}
    braces = []
    scanned = 0
    for position, kind, index in events:
        while scanned < position:
            if code[scanned] == "{":
                braces.append(scanned)
            elif code[scanned] == "}" and braces:
                braces.pop()
            scanned += 1
        scopes[kind][index] = braces[-1] if braces else -1

    declaration_positions = {}
    for index, match in enumerate(declarations):
        scope = scopes["declaration"][index]
        declaration_positions.setdefault(scope, []).append(match.start("keyword"))
    tail_starts = [match.start() for match in tail_matches]
    ranges = []
    for index, match in enumerate(function_matches):
        opening = match.end() - 1
        end = matching_ends.get(opening)
        if end is None:
            raise ValueError(f"unbalanced () at offset {opening}")
        scope = scopes["function"][index]
        members = declaration_positions.get(scope, [])
        next_member_index = bisect_right(members, match.start())
        next_member = members[next_member_index] if next_member_index < len(members) else None
        tail_index = bisect_left(tail_starts, end)
        while tail_index < len(tail_starts):
            start = tail_starts[tail_index]
            if scopes["tail"][tail_index] == scope and (next_member is None or start < next_member):
                break
            tail_index += 1
        if tail_index == len(tail_starts):
            continue
        start = tail_starts[tail_index]
        if code[start] == "{":
            stop = matching_ends.get(start)
            if stop is None:
                raise ValueError(f"unbalanced {{}} at offset {start}")
        else:
            scope_end = matching_ends.get(scope, len(code))
            stop = next_member if next_member is not None else scope_end
        ranges.append((start, stop))

    ranges.sort()
    merged = []
    for start, stop in ranges:
        if merged and start < merged[-1][1]:
            merged[-1] = (merged[-1][0], max(merged[-1][1], stop))
        else:
            merged.append((start, stop))
    return [text[start:stop] for start, stop in merged]


def reachable(text: str, entry: str) -> str:
    pending, seen, parts = [entry], set(), []
    names = set(re.findall(
        r"\bfun\s+(?:<[^{}\n]*>\s*)?(\w+)\s*\(",
        masked(text, strings=True),
    ))
    while pending:
        name = pending.pop()
        if name in seen:
            continue
        seen.add(name)
        for body in bodies(text, name):
            parts.append(body)
            calls = set(re.findall(
                r"\b(\w+)\s*(?:<[^{}\n]*>\s*)?\(",
                masked(body, strings=True),
            ))
            pending.extend((calls & names) - seen)
    return "\n".join(parts)


def initializers(text: str, name: str) -> list[str]:
    """Inspect a local value without treating unrelated resource reads as prompts."""
    code = _mask_all_tokens(text)
    results = []
    for match in re.finditer(rf"\b(?:val|var)\s+{re.escape(name)}\s*(?::\s*String\??\s*)?=", code):
        start = match.end()
        while start < len(text) and text[start].isspace():
            start += 1
        depth = 0
        stop = len(code)
        for pos in range(start, len(code)):
            char = code[pos]
            if char in "([{":
                depth += 1
            elif char in ")]}":
                if depth == 0:
                    stop = pos
                    break
                depth -= 1
            elif depth == 0 and char in ";\n":
                if char == "\n" and (code[pos + 1:].lstrip().startswith((".", "?:"))
                                     or code[start:pos].rstrip().endswith(("?:", "+"))):
                    continue
                stop = pos
                break
        results.append(text[start:stop])
    return results

def violations(root: Path) -> list[str]:
    errors: list[str] = []
    texts: dict[Path, str] = {}
    for path in (*REQUIRED, MENU, GROUPS):
        try:
            texts[path] = masked((root / path).read_text(encoding="utf-8"))
        except FileNotFoundError:
            texts[path] = ""
            if path in REQUIRED:
                errors.append(f"{path}: missing required source")

    def require(path: Path, text: str, pattern: str, reason: str) -> None:
        if not re.search(pattern, text, re.DOTALL):
            errors.append(f"{path}: {reason}")

    def forbid(path: Path, text: str, pattern: str, reason: str) -> None:
        for match in re.finditer(pattern, text):
            errors.append(f"{path}: {reason}: {match[0].strip()}")

    provider = masked(texts[PROVIDER], strings=True)
    forbid(PROVIDER, provider, r"\b(?:renderStatic|renderCustomOnly|StaticRuleSource|SubAgentListSource)\s*\(|"
           r"\b(?:definition|agentDefinition)\s*\??\.\s*(?:prompt|systemPrompt)\b|"
           r"\b(?:staticRuleSource|subAgentListSource|projectRuleSource)\s*\.\s*build\s*\(",
           "old prompt/role source remains executable")
    require(PROVIDER, masked(reachable(texts[PROVIDER], "build"), strings=True),
            r"\bcontextLibrary\s*\.\s*(?:render|requestParts)\s*\(", "build must reach native library render")
    require(PROVIDER, masked(reachable(texts[PROVIDER], "resolvePrompt"), strings=True),
            r"\b(?:promptFileResolver|contextLibrary)\s*\.\s*(?:resolve|resolvePrompt)\s*\(",
            "resolvePrompt must delegate to native resolution")
    resolver = texts[RESOLVER]
    forbid(RESOLVER, resolver, r'"(?:prompts(?:\.custom)?(?:/[^"\n]*)?|\.no-builtin)"|'
           r'\b(?:PromptFragmentResolver|customFragmentsByNumber|readFileOrNull)\b|\.assets\s*\.\s*open\s*\(',
           "legacy prompt directory/assets fallback")
    for entry in ("resolve", "resolveRaw"):
        require(RESOLVER, masked(reachable(resolver, entry), strings=True),
                r"\bcontextLibrary\s*\??\.\s*resolvePrompt\s*\(", f"{entry} must reach native prompt entries")
    for path, entry in AUXILIARY_PROMPTS.items():
        source = texts[path]
        forbid(path, executable(source), r"\bSYSTEM_PROMPT\b",
               "hardcoded auxiliary SYSTEM_PROMPT remains executable")
        prompt_values = initializers(reachable(source, entry), "systemPrompt")
        if not prompt_values:
            errors.append(f"{path}: {entry} must initialize systemPrompt from native memory")
        for value in prompt_values:
            require(path, masked(value, strings=True),
                    r"^contextLibrary\s*\??\.\s*resolvePromptForContext\s*\(\s*SYSTEM_PROMPT_KEY\b",
                    f"{entry} must initialize systemPrompt from native memory")
            forbid(path, masked(value, strings=True),
                   r"\?:|\.\s*(?:ifBlank|ifEmpty|getOrElse)\s*(?:\{|\()|"
                   r"\b(?:File|readText|readFileOrNull)\s*\(|\.\s*assets\s*\.\s*open\s*\(",
                   "auxiliary system prompt must not use a fallback source")
        forbid(path, source, r'"(?:prompts(?:\.custom)?(?:/[^"\n]*)?|\.no-builtin)"|'
               r'\b(?:PromptFragmentResolver|customFragmentsByNumber)\b',
               "legacy auxiliary prompt directory/file fallback")
    repository = texts[REPOSITORY]
    seed_fields = re.findall(r"\b(?:val|var)\s+(\w+)\s*:\s*BuiltinContextEntries\b", repository)
    list_path = masked(reachable(repository, "list"), strings=True)
    if not any(re.search(rf"\b{field}\s*\??\.\s*\w+\s*\(", list_path) for field in seed_fields):
        errors.append(f"{REPOSITORY}: list must reach BuiltinContextEntries seeding, not just declare its type")
    require(BUILTINS, masked(texts[BUILTINS], strings=True), r"\b(?:memories|memoryRepository)\s*\.\s*(?:writeMemory|save|saveMemory)\s*\(",
            "builtins must persist entries through MemoryRepository")

    action = re.search(r'"action"\s+to\s+ToolParameter\s*\(', texts[SPEC])
    if action:
        start = texts[SPEC].index("(", action.start())
        stop = balanced(masked(texts[SPEC], strings=True), start, "(", ")")
        parameter = texts[SPEC][start:stop]
    else:
        parameter = ""
    enum = re.search(r"\benum\s*=\s*(?:listOf|setOf)\s*\(([^)]*)\)", parameter)
    values = re.findall(r'"([^"\\]*)"', enum[1]) if enum else []
    if set(values) != {"teams", "team_run", "team_assign"} or len(values) != 3:
        errors.append(f"{SPEC}: action enum must contain exactly teams/team_run/team_assign, found {values}")
    dispatch = "\n".join(bodies(texts[TASK], "executeWithContext"))
    require(TASK, dispatch, r'"teams"\s*->', "teams dispatch missing")
    require(TASK, dispatch, r'"team_run"\s*->', "team_run dispatch missing")
    forbid(TASK, dispatch, r'"(?:create|read|send|roles|pipeline|grant|list|team|tell|stop|del)"\s*->',
           "old task action remains reachable")
    # Main-facing list may delegate to renderList, but never to execution details.
    listing = reachable(texts[TEAMS], "list")
    if re.search(r"\bTeamRunner\s*\.\s*renderList\s*\(", executable(listing)):
        listing += reachable(texts[RUNNER], "renderList")
    forbid(TEAMS, executable(listing), r"\.\s*(?:renderDetail|stages|members|admins|referencedMembers|prompt|systemPrompt|taskCount|rejectEdges)\b",
           "team listing exposes execution details")
    for field in ("name", "description"):
        require(TEAMS, executable(listing), rf"\.\s*{field}\b", f"team listing missing {field}")

    session = texts[SESSIONS]
    require(SESSIONS, executable(reachable(session, "listSessions")),
            r"\.getAllSessionsByWorkspaceOnce\s*\(\s*workspace\s*\)",
            "list must include member sessions in the current workspace")
    search = executable(reachable(session, "searchMessages"))
    for pattern in (r"\.(?:filter|filterNot|mapNotNull)\b", r"\.getSessionById\s*\(",
                    r"\.workspacePath\s*==\s*workspace"):
        require(SESSIONS, search, pattern, "search must verify target workspace")
    for handler in ("readSession", "inspectSession"):
        target = executable(reachable(session, handler))
        require(SESSIONS, target, r"\.getSessionById\s*\(", f"{handler} must resolve target ownership")
        require(SESSIONS, target,
                r"if\s*\([^)]*\.workspacePath\s*!=\s*workspace[^)]*\)\s*(?:\{\s*)?return\s+ToolResult\.Error\s*\(",
                f"{handler} must reject cross-workspace targets")
        forbid(SESSIONS, target, r"\.parent(?:Session)?Id\s*!=\s*null",
               f"{handler} must allow saved member process access")

    settings = texts[SETTINGS]
    menu_source = settings + texts[MENU] + texts[GROUPS]
    menus = reachable(menu_source, "SettingsMenu")
    if texts[MENU] and not menus:
        menus = texts[MENU]
    if not menus:
        errors.append(f"{SETTINGS}: settings menu implementation missing")
    forbid(SETTINGS, menus, r"SettingsSection\.(?:Memory|Soul|Knowledge|Prompts|Rules)\b",
           "top-level menu must not duplicate native memory/configuration entries")
    # 记忆入口已并入侧栏「功能」页，设置页不再有独立「配置」组页；
    # 因此只校验设置页仍能直达记忆分区，且侧栏「功能」页保留唯一记忆入口。
    sidebar = texts[SIDEBAR]
    require(SETTINGS, settings, r"SettingsSection\.Memory\s*->\s*ContextLibrarySection\s*\(",
            "native memory section missing")
    require(SIDEBAR, sidebar, r"onOpenSection\(\s*SettingsSection\.Memory\s*\)",
            "features sidebar must expose memory entry")
    if len(re.findall(r"onOpenSection\(\s*SettingsSection\.Memory\s*\)", sidebar)) != 1:
        errors.append(f"{SIDEBAR}: expected exactly one memory entry in features index")

    project = texts[PROJECTS]
    code = masked(project, strings=True)
    require(PROJECTS, code, r"\.combinedClickable\s*\(", "project row requires combinedClickable")
    long_click = re.search(r"\bonLongClick\s*=\s*\{", code)
    menu_state = ""
    if long_click:
        start = code.index("{", long_click.start())
        callback = code[start:balanced(code, start, "{", "}")]
        assignment = re.search(r"\b(\w+)\s*=\s*(?:project|true)\b", callback)
        menu_state = assignment[1] if assignment else ""
    if not menu_state or not re.search(rf"DropdownMenu\s*\([^)]*expanded\s*=\s*[^,)]*\b{menu_state}\b", code):
        errors.append(f"{PROJECTS}: long-press state must control project DropdownMenu")
    require(PROJECTS, code, r"DropdownMenuItem\s*\(", "project deletion menu item missing")
    forbid(PROJECTS, code, r"(?:TextButton|IconButton)\s*\(\s*onClick\s*=\s*\{\s*deletingProject\s*=\s*project",
           "always-visible project delete button remains")
    require(PROJECTS, code, r"AlertDialog\s*\([\s\S]*?confirmButton\s*=\s*\{[\s\S]*?viewModel\.deleteProject\s*\(\s*project\s*\)",
            "existing deletion confirmation must remain")
    return errors


def _redos_controls() -> None:
    dense = "/*a\n" * 4000
    if masked(dense).strip():
        raise AssertionError("unclosed comment crossed into executable source")
    if "fun keep" not in masked(dense + "*/\nfun keep() {}"):
        raise AssertionError("closed comment hid following declaration")
    if not bodies("fun target() = 1" + "\n " * 4000, "target"):
        raise AssertionError("expression body lost at dense whitespace")


def main() -> int:
    _redos_controls()
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    args = parser.parse_args()
    try:
        errors = violations(args.root)
    except (OSError, ValueError) as exc:
        print(f"FAIL: cannot inspect sources: {exc}")
        return 1
    for error in errors:
        print(f"FAIL: {error}")
    print(f"Native memory static contract: {'FAIL' if errors else 'PASS'} ({len(errors)} violations; not runtime verification)")
    return int(bool(errors))


if __name__ == "__main__":
    raise SystemExit(main())
