"""Run disjoint app test domains on the existing, shared Android test variant."""

import argparse
import os
import re
import shutil
import stat
import subprocess
import xml.etree.ElementTree as ET
from itertools import chain
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
GROUPS = (
    "agent", "backup", "browser", "credentials", "editor", "git", "localmodel",
    "onboarding", "pet", "plugin", "sandbox", "settings", "terminal", "vault",
    "workspace", "core",
)
RESULTS = Path("app/android/build/test-results/testArmsoloDebugUnitTest")
ARCHIVE = Path("app/android/build/test-results/ciGroups")


def _class_declarations(text: str) -> list[tuple[int, int, str]]:
    declarations: list[tuple[int, int, str]] = []
    line_start = 0
    modifiers = ("public", "internal", "open", "final")
    while line_start < len(text):
        cursor = line_start
        while True:
            modifier = next(
                (
                    keyword
                    for keyword in modifiers
                    if text.startswith(keyword, cursor)
                    and (
                        cursor + len(keyword) == len(text)
                        or not (text[cursor + len(keyword)].isalnum() or text[cursor + len(keyword)] == "_")
                    )
                ),
                None,
            )
            if modifier is None:
                break
            cursor += len(modifier)
            while cursor < len(text) and text[cursor].isspace():
                cursor += 1
        if (
            text.startswith("class", cursor)
            and cursor + len("class") < len(text)
            and text[cursor + len("class")].isspace()
        ):
            cursor += len("class")
            while cursor < len(text) and text[cursor].isspace():
                cursor += 1
            name_start = cursor
            while cursor < len(text) and (text[cursor] == "_" or text[cursor].isalnum()):
                cursor += 1
            if cursor > name_start:
                declarations.append((line_start, cursor, text[name_start:cursor]))
                next_line = text.find("\n", cursor)
                line_start = len(text) if next_line < 0 else next_line + 1
                continue
        next_line = text.find("\n", cursor if cursor > line_start else line_start)
        line_start = len(text) if next_line < 0 else next_line + 1
    return declarations


def discover(root: Path, test_root: str = "app/android/src/test") -> dict[str, list[str]]:
    groups: dict[str, list[str]] = {group: [] for group in GROUPS}
    for path in sorted((root / test_root).rglob("*")):
        if path.suffix not in {".kt", ".java"}:
            continue
        text = path.read_text(encoding="utf-8")
        if not re.search(r"@(?:org\.junit\.)?Test\b", text):
            continue
        package = re.search(r"^package\s+([\w.]+)", text, re.MULTILINE)
        if package is None:
            raise ValueError(f"Unrecognized test package: {path}")
        declarations = _class_declarations(text)
        selected = []
        for index, declaration in enumerate(declarations):
            end = declarations[index + 1][0] if index + 1 < len(declarations) else len(text)
            if re.search(r"@(?:org\.junit\.)?Test\b", text[declaration[1]:end]):
                selected.append(declaration[2])
        if not selected:
            raise ValueError(f"Unrecognized test class: {path}")
        parts = package[1].split(".")
        group = parts[3] if parts[:3] == ["com", "aharou", "feature"] else "core"
        if group not in groups:
            raise ValueError(f"New test domain needs a visible CI step: {group}")
        for declared in selected:
            name = f"{package[1]}.{declared}"
            if any(name in members for members in groups.values()):
                raise ValueError(f"Duplicate test class: {name}")
            groups[group].append(name)
    if not any(groups.values()):
        raise ValueError("No app test classes discovered")
    return groups


def _open_directory(root: Path, relative: Path) -> int:
    if relative.is_absolute() or any(part in {".", ".."} for part in relative.parts):
        raise ValueError(f"unsafe report directory: {relative}")
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    descriptor = os.open(os.path.sep, flags)  # suppress: PY036 # O_CREAT is absent; mode is ignored.
    root_parts = Path(os.path.abspath(root)).parts[1:]
    try:
        for part in chain(root_parts, relative.parts):
            if part in {".", ".."}:
                raise ValueError(f"unsafe report directory: {root}/{relative}")
            child = os.open(part, flags, dir_fd=descriptor)  # suppress: PY036 # O_CREAT is absent; mode is ignored.
            os.close(descriptor)
            descriptor = child
        return descriptor
    except Exception:
        os.close(descriptor)
        raise


def _open_directory_path(path: Path) -> int:
    absolute = Path(os.path.abspath(path))
    return _open_directory(Path("/"), absolute.relative_to(Path("/")))


def _ensure_directory(root: Path, relative: Path) -> None:
    if relative.is_absolute() or any(part in {".", ".."} for part in relative.parts):
        raise ValueError(f"unsafe report directory: {relative}")
    flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
    descriptor = _open_directory_path(root)
    try:
        for index, part in enumerate(relative.parts):
            try:
                os.mkdir(part, 0o700, dir_fd=descriptor)
            except FileExistsError:
                existing = os.stat(part, dir_fd=descriptor, follow_symlinks=False)
                if not stat.S_ISDIR(existing.st_mode):
                    raise
            child = os.open(part, flags, dir_fd=descriptor)  # suppress: PY036 # O_CREAT is absent; mode is ignored.
            os.close(descriptor)
            descriptor = child
            if index == len(relative.parts) - 1:
                os.fchmod(descriptor, 0o700)
    except Exception:
        os.close(descriptor)
        raise
    os.close(descriptor)


def _clear_reports(directory: Path) -> None:
    try:
        directory_fd = _open_directory_path(directory)
    except FileNotFoundError:
        return
    try:
        for name in os.listdir(directory_fd):
            if name.startswith("TEST-") and name.endswith(".xml"):
                os.unlink(name, dir_fd=directory_fd)
    finally:
        os.close(directory_fd)


def report_classes(directory: Path) -> set[str]:
    classes: set[str] = set()
    cases: set[tuple[str, str]] = set()
    try:
        directory_fd = _open_directory_path(directory)
    except FileNotFoundError as error:
        raise ValueError(f"No test reports: {directory}") from error
    try:
        files = sorted(
            name for name in os.listdir(directory_fd)
            if name.startswith("TEST-") and name.endswith(".xml")
        )
        if not files:
            raise ValueError(f"No test reports: {directory}")
        for name in files:
            report_fd = os.open(  # suppress: PY036 # O_CREAT is absent; mode is ignored.
                name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                dir_fd=directory_fd,
            )
            try:
                source_info = os.fstat(report_fd)
                entry_info = os.stat(name, dir_fd=directory_fd, follow_symlinks=False)
                if (
                    not stat.S_ISREG(source_info.st_mode)
                    or not stat.S_ISREG(entry_info.st_mode)
                    or (source_info.st_dev, source_info.st_ino) != (entry_info.st_dev, entry_info.st_ino)
                    or entry_info.st_nlink != 1
                ):
                    raise ValueError(f"Test report is not a standalone regular file: {name}")
                with os.fdopen(report_fd, "rb") as report:
                    report_fd = None
                    suite = ET.parse(report).getroot()
            finally:
                if report_fd is not None:
                    os.close(report_fd)
            testcases = list(suite.iter("testcase"))
            if suite.tag != "testsuite" or not testcases:
                raise ValueError(f"Empty or invalid test suite: {name}")
            for field in ("failures", "errors", "skipped"):
                if int(suite.get(field, "0")) != 0:
                    raise ValueError(f"Nonzero suite {field}: {name}")
            if "tests" in suite.attrib and int(suite.attrib["tests"]) != len(testcases):
                raise ValueError(f"Test count mismatch: {name}")
            for case in testcases:
                if case.find("failure") is not None or case.find("error") is not None:
                    raise ValueError(f"Failed test: {name}: {case.get('name')}")
                if case.find("skipped") is not None:
                    raise ValueError(f"Skipped test: {name}: {case.get('name')}")
                name_class = case.get("classname", "").split("$")[0]
                identity = (name_class, case.get("name", ""))
                if identity in cases:
                    raise ValueError(f"Duplicate test execution: {identity}")
                cases.add(identity)
                # JUnit parameterized runners may append a parameter display name.
                classes.add(name_class.split("[")[0])
        if not classes or "" in classes:
            raise ValueError(f"Zero executed tests or missing class names: {directory}")
        return classes
    finally:
        os.close(directory_fd)


def verify_report(directory: Path, expected: list[str]) -> set[str]:
    actual = report_classes(directory)
    if actual != set(expected):
        raise ValueError(
            f"Test coverage mismatch in {directory}: "
            f"missing={sorted(set(expected) - actual)}, extra={sorted(actual - set(expected))}"
        )
    return actual


def _copy_report(root: Path, source: Path, destination: Path) -> None:
    root = root.resolve(strict=True)
    source = Path(os.path.abspath(source))
    destination = Path(os.path.abspath(destination))
    source_relative = source.relative_to(root)
    destination_relative = destination.relative_to(root)
    source_dir_fd = destination_dir_fd = source_fd = destination_fd = None
    try:
        source_dir_fd = _open_directory(root, source_relative.parent)
        destination_dir_fd = _open_directory(root, destination_relative.parent)
        source_fd = os.open(  # suppress: PY036 # O_CREAT is absent; mode is ignored.
            source_relative.name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
            dir_fd=source_dir_fd,
        )
        source_info = os.fstat(source_fd)
        entry_info = os.stat(source_relative.name, dir_fd=source_dir_fd, follow_symlinks=False)
        if (
            not stat.S_ISREG(source_info.st_mode)
            or not stat.S_ISREG(entry_info.st_mode)
            or (source_info.st_dev, source_info.st_ino) != (entry_info.st_dev, entry_info.st_ino)
            or entry_info.st_nlink != 1
        ):
            raise ValueError(f"Test report is not a standalone regular file: {source}")
        destination_fd = os.open(
            destination_relative.name,
            os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW | os.O_NONBLOCK,
            0o600, dir_fd=destination_dir_fd,
        )
        if not stat.S_ISREG(os.fstat(destination_fd).st_mode):
            raise ValueError(f"Report destination is not a regular file: {destination}")
        with os.fdopen(source_fd, "rb") as src:
            source_fd = None
            with os.fdopen(destination_fd, "wb") as dst:
                destination_fd = None
                shutil.copyfileobj(src, dst)
    finally:
        for descriptor in (source_fd, destination_fd, source_dir_fd, destination_dir_fd):
            if descriptor is not None:
                os.close(descriptor)


def run_group(root: Path, group: str, members: list[str]) -> int:
    if not members:
        raise ValueError(f"Empty test domain: {group}")
    reports = root / RESULTS
    archive = root / ARCHIVE / group
    _clear_reports(archive)
    _clear_reports(reports)
    command = ["./app/gradlew", "-p", "app", ":app:testArmsoloDebugUnitTest", "--console=plain"]
    for name in members:
        command.extend(["--tests", name])
    result = subprocess.run(command, cwd=root, check=False)
    _ensure_directory(root, archive.relative_to(root))
    for path in reports.glob("TEST-*.xml"):
        _copy_report(root, path, archive / path.name)
    if result.returncode:
        return result.returncode
    verify_report(archive, members)
    print(f"{group}: {len(members)} test classes verified", flush=True)
    return 0


def verify_all(root: Path, groups: dict[str, list[str]]) -> None:
    seen: set[str] = set()
    for group, expected in groups.items():
        if not expected:
            raise ValueError(f"Empty test domain: {group}")
        actual = verify_report(root / ARCHIVE / group, expected)
        if seen & actual:
            raise ValueError(f"Tests executed in multiple groups: {sorted(seen & actual)}")
        seen.update(actual)
    combined = root / RESULTS
    _clear_reports(combined)
    _ensure_directory(root, combined.relative_to(root))
    for group in groups:
        directory = root / ARCHIVE / group
        for report in directory.glob("TEST-*.xml"):
            _copy_report(root, report, combined / report.name)
    print(f"Complete app regression: {len(seen)} classes in {len(groups)} disjoint domains")


def verify_combined(root: Path, groups: dict[str, list[str]]) -> None:
    expected_app = [name for members in groups.values() for name in members]
    verify_report(root / RESULTS, expected_app)
    core_groups = discover(root, "app/core-agent/src/test")
    expected_core = [name for members in core_groups.values() for name in members]
    verify_report(root / "app/core-agent/build/test-results/test", expected_core)
    print(f"Combined regression verified: {len(expected_app)} app and {len(expected_core)} core-agent classes")


def _redos_controls() -> None:
    dense = "public\n" * 4000
    if _class_declarations(dense):
        raise AssertionError("class declaration scanner crossed newlines")
    classes = _class_declarations("public class\nSecondTest")
    if [declaration[2] for declaration in classes] != ["SecondTest"]:
        raise AssertionError("class declaration scanner lost newline-separated names")
    classes = _class_declarations("public\n    class SecondTest")
    if [declaration[2] for declaration in classes] != ["SecondTest"]:
        raise AssertionError("class declaration scanner lost cross-line modifiers")


def main() -> int:
    _redos_controls()
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--group", choices=GROUPS)
    parser.add_argument("--verify-all", action="store_true")
    parser.add_argument("--verify-combined", action="store_true")
    args = parser.parse_args()
    groups = discover(ROOT)
    if args.verify_combined:
        verify_combined(ROOT, groups)
        return 0
    if args.verify_all:
        verify_all(ROOT, groups)
        return 0
    if args.group:
        return run_group(ROOT, args.group, groups[args.group])
    for group, members in groups.items():
        print(f"{group}: {len(members)} classes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
