"""Offline contract tests; never execute Gradle or contact an Android device."""

import ast
import json
import os
import re
import runpy
import shlex
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

import ci_test_groups as groups
import check_bearer_sarif as bearer_sarif_gate

ROOT = Path(__file__).resolve().parents[2]


def check_precaution_native_format():
    """Use the installed scanner and formatter; only replace its process pool."""
    from importlib.metadata import version

    from precli.core.run import PROGRESS_THRESHOLD

    workflow = (ROOT / ".github/workflows/source-security.yml").read_text(encoding="utf-8")
    commands = {}
    for name in ("Scan with Precaution", "Require Precaution report"):
        block = workflow.split(f"      - name: {name}\n", 1)[1].split("\n      - ", 1)[0]
        commands[name] = textwrap.dedent(block.split("        run: |\n", 1)[1])
    arguments = shlex.split(commands["Scan with Precaution"], comments=True)
    scan_start = arguments.index("python3")
    scan_end = arguments.index("scan_status=$?")
    assert arguments[scan_start:scan_start + 3] == ["python3", "-I", "-c"], arguments
    assert arguments[scan_end - 2:scan_end] == [">", "results.sarif"], arguments
    scanner_program = arguments[scan_start + 3]
    assert "rich.reconfigure(stderr=True)" in scanner_program
    scanner_arguments = arguments[scan_start + 4:scan_end - 2]
    assert scanner_arguments == ["--json", "-r", "."], arguments
    assert version("precli") == "0.8.6"

    def invoke(program, directory):
        # No /dev/shm is needed; discovery, parsing, progress and SARIF stay native.
        probe = (
            "from unittest.mock import patch\n"
            "with patch('precli.core.run.Pool') as pool:\n"
            "    pool.return_value.__enter__.return_value.imap.side_effect = map\n"
            f"    exec({program!r})\n"
        )
        return subprocess.run(
            [sys.executable, "-I", "-c", probe, *scanner_arguments],
            cwd=directory, capture_output=True, text=True, check=False,
        )

    with tempfile.TemporaryDirectory(prefix="precaution-native-") as temporary:
        directory = Path(temporary)
        sources = {f"check{index}.py" for index in range(PROGRESS_THRESHOLD + 1)} | {"Check.java"}
        for name in sources:
            source = (
                'import java.security.MessageDigest;\n'
                'class Check { void check() throws Exception { MessageDigest.getInstance("MD5"); } }\n'
                if name.endswith(".java") else
                'import hashlib\nhashlib.md5(b"native regression").hexdigest()\n'
            )
            (directory / name).write_text(source, encoding="utf-8")

        original = invoke("from precli.cli.main import main\nmain()", directory)
        assert original.returncode == 1, original.stderr
        assert "Analyzing..." in original.stdout, original.stdout[:160]
        try:
            json.loads(original.stdout)
        except json.JSONDecodeError:
            pass
        else:
            raise AssertionError("Native progress no longer reproduces stdout contamination")

        for findings in (True, False):
            if not findings:
                for name in sources:
                    (directory / name).write_text(
                        "class Check {}\n" if name.endswith(".java") else "value = 1\n",
                        encoding="utf-8",
                    )
            result = invoke(scanner_program, directory)
            assert result.returncode == int(findings), result.stderr
            assert "Analyzing..." in result.stderr, result.stderr
            report = json.loads(result.stdout)
            results = report["runs"][0].get("results", [])
            actual = {
                entry["locations"][0]["physicalLocation"]["artifactLocation"]["uri"]
                for entry in results
            }
            assert actual == (sources if findings else set()), actual
            assert len(results) == (len(sources) if findings else 0), len(results)
            (directory / "results.sarif").write_text(result.stdout, encoding="utf-8")
            checked = subprocess.run(
                ["/bin/bash", "-e", "-o", "pipefail", "-c", commands["Require Precaution report"]],
                cwd=directory, capture_output=True, text=True, check=False,
                env={**os.environ, "PRECAUTION_EXIT_CODE": str(result.returncode)},
            )
            assert checked.returncode == int(findings), checked.stderr
    with tempfile.TemporaryDirectory(prefix="precaution-suppression-") as temporary:
        directory = Path(temporary)
        path = directory / "suppression.py"
        pattern = r"^[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*$"
        source = (
            "import re\n"
            f'if not re.fullmatch(r"{pattern}", "a.b"):\n'
            "    raise SystemExit(1)\n"
            "compiled = re.compile(\n"
            f'    r"{pattern}"\n'
            ")\n"
        )
        path.write_text(source, encoding="utf-8")
        unreviewed = invoke("from precli.cli.main import main\nmain()", directory)
        assert unreviewed.returncode == 1, unreviewed.stderr
        report = json.loads(unreviewed.stdout)
        results = report["runs"][0].get("results", [])
        assert sum(result.get("ruleId") == "PY033" for result in results) == 2, results
        commented = source.replace(
            "if not re.fullmatch(",
            "# suppress: PY033 # Dot separators cannot be consumed by identifier characters.\n"
            "if not re.fullmatch(",
            1,
        ).replace(
            "compiled = re.compile(\n",
            "compiled = re.compile(\n"
            "    # suppress: PY033 # Dot separators cannot be consumed by identifier characters.\n",
            1,
        )
        path.write_text(commented, encoding="utf-8")
        reviewed = invoke("from precli.cli.main import main\nmain()", directory)
        assert reviewed.returncode == 1, reviewed.stderr
        report = json.loads(reviewed.stdout)
        suppressed = [
            result for result in report["runs"][0].get("results", [])
            if result.get("ruleId") == "PY033"
        ]
        assert len(suppressed) == 1 and all(
            result.get("level") == "note"
            and result.get("message", {}).get("text") == "This issue is being suppressed via an inline comment."
            for result in suppressed
        ), suppressed
        (directory / "results.sarif").write_text(reviewed.stdout, encoding="utf-8")
        checked = subprocess.run(
            ["/bin/bash", "-e", "-o", "pipefail", "-c", commands["Require Precaution report"]],
            cwd=directory, capture_output=True, text=True, check=False,
            env={**os.environ, "PRECAUTION_EXIT_CODE": str(reviewed.returncode)},
        )
        assert checked.returncode != 0, checked.stdout
        assert "unsuppressed finding: PY033" in checked.stderr, checked.stderr
    print(f"precli {version('precli')}: native report channels and suppression-note rejection verified")


class CiLayersTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.root = Path(self.temporary.name)

    def source(self, package="com.aharou.feature.editor", name="DocumentTest"):
        directory = self.root / "app/android/src/test/java"
        directory.mkdir(parents=True, exist_ok=True)
        (directory / f"{name}.kt").write_text(
            f"package {package}\nclass {name} {{ @Test fun saves() {{}} }}\n",
            encoding="utf-8",
        )
        return f"{package}.{name}"

    def report(self, directory, name, body="", classname=None):
        directory.mkdir(parents=True, exist_ok=True)
        (directory / f"TEST-{name}.xml").write_text(
            f'<testsuite><testcase classname="{classname or name}" name="works">'
            f"{body}</testcase></testsuite>", encoding="utf-8",
        )

    def test_real_classes_form_complete_unique_partition(self):
        found = groups.discover(ROOT)
        flat = [name for members in found.values() for name in members]
        self.assertTrue(all(found.values()))
        self.assertEqual(len(flat), len(set(flat)))
        self.assertIn("com.aharou.feature.agent.presentation.ProjectGoalStoreTest", flat)
        for path in (ROOT / "app/android/src/test").rglob("*.kt"):
            text = path.read_text(encoding="utf-8")
            if re.search(r"@(?:org\.junit\.)?Test\b", text):
                package = re.search(r"^package\s+([\w.]+)", text, re.MULTILINE)[1]
                self.assertTrue(any(name.startswith(package + ".") and
                    re.search(r"\bclass\s+" + re.escape(name.rsplit(".", 1)[1]) + r"\b", text) for name in flat), str(path))

    def test_multiple_top_level_test_classes_are_not_lost_to_the_file_name(self):
        self.source(name="FirstTest")
        path = self.root / "app/android/src/test/java/FirstTest.kt"
        path.write_text(path.read_text() + "class SecondTest { @Test fun second() {} }\n")
        self.assertEqual(groups.discover(self.root)["editor"], [
            "com.aharou.feature.editor.FirstTest", "com.aharou.feature.editor.SecondTest"])

    def test_cross_line_modifier_keeps_test_class_in_partition(self):
        self.source(name="FirstTest")
        path = self.root / "app/android/src/test/java/FirstTest.kt"
        path.write_text(
            path.read_text() + "public\n    class SecondTest { @Test fun second() {} }\n",
            encoding="utf-8",
        )
        self.assertEqual(groups.discover(self.root)["editor"], [
            "com.aharou.feature.editor.FirstTest", "com.aharou.feature.editor.SecondTest"])

    def test_indented_nested_test_class_is_not_top_level_partition(self):
        self.source(name="OuterTest")
        path = self.root / "app/android/src/test/java/OuterTest.kt"
        path.write_text(
            path.read_text() + "    class NestedTest { @Test fun nested() {} }\n",
            encoding="utf-8",
        )
        self.assertEqual(groups.discover(self.root)["editor"], [
            "com.aharou.feature.editor.OuterTest"])

    def test_discovery_uses_package_not_directory(self):
        expected = self.source()
        self.assertEqual(groups.discover(self.root)["editor"], [expected])

    def test_unknown_domain_is_not_silently_omitted(self):
        self.source(package="com.aharou.feature.newfeature")
        with self.assertRaisesRegex(ValueError, "visible CI step"):
            groups.discover(self.root)

    def test_no_sources_rejected(self):
        with self.assertRaisesRegex(ValueError, "No app test"):
            groups.discover(self.root)

    def test_missing_empty_and_failed_reports_rejected(self):
        directory = self.root / "reports"
        with self.assertRaisesRegex(ValueError, "No test reports"):
            groups.report_classes(directory)
        self.report(directory, "Example", "<skipped/>")
        with self.assertRaisesRegex(ValueError, "Zero executed|Skipped test"):
            groups.report_classes(directory)
        self.report(directory, "Example", "<failure/>")
        with self.assertRaisesRegex(ValueError, "Failed test"):
            groups.report_classes(directory)

    def test_suite_summary_failures_and_count_mismatches_are_rejected(self):
        directory = self.root / "reports"
        self.report(directory, "Example")
        path = directory / "TEST-Example.xml"
        original = path.read_text()
        for attributes in ('failures="1"', 'errors="1"', 'skipped="1"', 'tests="2"'):
            with self.subTest(attributes=attributes):
                path.write_text(original.replace("<testsuite>", f"<testsuite {attributes}>"))
                with self.assertRaises(ValueError):
                    groups.report_classes(directory)

    def test_empty_suite_cannot_hide_beside_a_successful_suite(self):
        self.report(self.root, "Example")
        (self.root / "TEST-Empty.xml").write_text('<testsuite tests="0"/>')
        with self.assertRaises(ValueError):
            groups.report_classes(self.root)

    def test_combined_reports_require_complete_app_and_core_results(self):
        expected = self.source()
        self.report(self.root / groups.RESULTS, expected)
        core_source = self.root / "app/core-agent/src/test/java/CoreTest.kt"
        core_source.parent.mkdir(parents=True, exist_ok=True)
        core_source.write_text("package com.aharou.core\nclass CoreTest { @Test fun works() {} }\n")
        core_name = "com.aharou.core.CoreTest"
        core = self.root / "app/core-agent/build/test-results/test"
        with self.assertRaisesRegex(ValueError, "No test reports"):
            groups.verify_combined(self.root, {"editor": [expected]})
        self.report(core, core_name, "<skipped/>")
        with self.assertRaisesRegex(ValueError, "Skipped test"):
            groups.verify_combined(self.root, {"editor": [expected]})
        self.report(core, core_name)
        groups.verify_combined(self.root, {"editor": [expected]})
        self.report(self.root / groups.RESULTS, expected, "<skipped/>")
        with self.assertRaisesRegex(ValueError, "Skipped test"):
            groups.verify_combined(self.root, {"editor": [expected]})
        self.report(self.root / groups.RESULTS, expected)
        with self.assertRaisesRegex(ValueError, "coverage mismatch"):
            groups.verify_combined(self.root, {"editor": [expected, "MissingTest"]})

    def test_repeated_testcase_is_rejected_before_class_set_deduplication(self):
        self.report(self.root, "CopyOne", classname="Example")
        self.report(self.root, "CopyTwo", classname="Example")
        with self.assertRaisesRegex(ValueError, "Duplicate test execution"):
            groups.verify_report(self.root, ["Example"])

    def test_missing_and_extra_classes_rejected(self):
        self.report(self.root, "Actual")
        with self.assertRaisesRegex(ValueError, "coverage mismatch"):
            groups.verify_report(self.root, ["Expected"])

    def test_failed_gradle_status_is_preserved(self):
        self.source()
        with patch.object(groups.subprocess, "run") as run:
            run.return_value.returncode = 7
            self.assertEqual(groups.run_group(self.root, "editor", ["Example"]), 7)
            command = run.call_args.args[0]
            self.assertEqual(command[-2:], ["--tests", "Example"])
            self.assertFalse(run.call_args.kwargs["check"])

    def test_success_without_tests_is_rejected(self):
        with patch.object(groups.subprocess, "run") as run:
            run.return_value.returncode = 0
            with self.assertRaisesRegex(ValueError, "No test reports"):
                groups.run_group(self.root, "editor", ["Example"])

    def test_combination_checks_every_group_and_overlap(self):
        self.report(self.root / groups.ARCHIVE / "editor", "Example")
        groups.verify_all(self.root, {"editor": ["Example"]})
        self.report(self.root / groups.ARCHIVE / "core", "Example")
        with self.assertRaisesRegex(ValueError, "multiple groups"):
            groups.verify_all(self.root, {"editor": ["Example"], "core": ["Example"]})

    def test_skill_checks_reject_external_symlinks(self):
        repository = self.root / "repository"
        catalog = '{"aharou": {"kind": "directory", "path": "resources/skills"}}'
        files = {
            ".github/scripts/check_skills.py": (ROOT / ".github/scripts/check_skills.py").read_text(encoding="utf-8"),
            "resources/skills/safe-skill/SKILL.md": (
                "---\nname: safe-skill\ndisplay_name: Safe skill\n"
                "description: A fixture skill with enough detail for validation.\n---\n## Check\n"
                + "Valid body line.\n" * 19
            ),
            ".github/evals/skills/safe-skill.md": "## 应该触发\n## 不该触发\n## 验收点\n",
            ".github/docs-site/docs/guide/skills.md": "Safe skill\n",
            "resources/data/skills.json": catalog,
            "app/android/src/main/assets/skills-market.json": catalog,
        }
        for name, content in files.items():
            path = repository / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")
        outside = self.root / "repository-outside"
        outside.mkdir()
        external_file = outside / "SKILL.md"
        sentinel = f"external-skill-sentinel-{self.root.name}"
        external_file.write_text(sentinel, encoding="utf-8")
        check = runpy.run_path(str(repository / ".github/scripts/check_skills.py"))["main"]
        skill = repository / "resources/skills/safe-skill/SKILL.md"
        with patch("builtins.print") as output:
            self.assertEqual(check(), 0)
            protected = [
                repository / ".github/evals/skills/safe-skill.md",
                repository / ".github/docs-site/docs/guide/skills.md",
                repository / "resources/data/skills.json",
                repository / "app/android/src/main/assets/skills-market.json",
            ]
            for target in protected:
                source = target.with_name(target.name + ".source")
                target.rename(source)
                target.symlink_to(external_file)
                with patch("builtins.open", wraps=open) as reads:
                    result = check()
                external_reads = sum(
                    os.path.realpath(call.args[0]) == str(external_file.resolve())
                    for call in reads.call_args_list
                )
                target.unlink()
                source.rename(target)
                self.assertEqual(result, 1)
                self.assertEqual(external_reads, 0, f"{target} opened external fixture")

            source = repository / "skill-source.md"
            skill.rename(source)
            skill.symlink_to(source)
            self.assertEqual(check(), 0)
            skill.unlink()
            for kind in ("file", "directory"):
                with self.subTest(kind=kind):
                    if kind == "file":
                        skill.symlink_to(external_file)
                    else:
                        skill.parent.rmdir()
                        skill.parent.symlink_to(outside, target_is_directory=True)
                    with patch("builtins.open", wraps=open) as reads:
                        try:
                            result = check()
                        except ValueError:
                            result = 1
                    external_reads = sum(
                        os.path.realpath(call.args[0]) == str(external_file.resolve())
                        for call in reads.call_args_list
                    )
                    if kind == "file":
                        skill.unlink()
                    self.assertEqual(external_reads, 0, "Skill checker opened the external fixture")
                    self.assertEqual(result, 1)
                    self.assertFalse(any(sentinel in str(call) for call in output.call_args_list))

    def test_native_asset_integrity_runs_in_ci(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        job = re.search(r"(?ms)^  asset-integrity:\n.*?(?=^  [\w-]+:\n|\Z)", text)
        self.assertIsNotNone(job)
        job = job.group()
        self.assertIn("name: Verify native ARM64 assets", job)
        self.assertIn("actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1", job)
        for command in (
            "python3 .github/scripts/check_proot_assets.py",
            "python3 .github/scripts/check_tawcroot_assets.py",
            "python3 -m unittest discover -s .github/scripts -p test_check_tawcroot_assets.py",
            "python3 .github/scripts/check_builtin_container.py",
            "python3 .github/scripts/test_builtin_ubuntu.py",
            "python3 -m unittest discover -s .github/scripts -p test_container_image_sync.py",
        ):
            self.assertIn(command, job)
        self.assertNotIn("continue-on-error", job)

    def test_combined_same_jvm_regression_runs_before_final_artifact_acceptance(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertIn("./app/gradlew -p app :app:testArmsoloDebugUnitTest :core-agent:test --console=plain", text)
        self.assertIn("steps.combined_regression.outcome == 'success'", text)
        self.assertLess(text.index("Run combined same-JVM app regression"), text.index("Upload test report"))
        step = text[text.index("      - name: Run combined same-JVM app regression\n"):
                    text.index("      - name: Export exact combination JVM dependencies\n")]
        self.assertIn("id: combined_regression", step)
        self.assertNotIn("continue-on-error:", step)
        self.assertEqual(step.count("      - name:"), 1)
        self.assertLess(step.index("./app/gradlew -p app :app:testArmsoloDebugUnitTest :core-agent:test --console=plain"),
                        step.index("python3 .github/scripts/ci_test_groups.py --verify-combined"))

    def test_combined_step_preserves_gradle_and_xml_failure_exit_codes(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text()
        step = text[text.index("      - name: Run combined same-JVM app regression\n"):
                    text.index("      - name: Export exact combination JVM dependencies\n")]
        body = step.split("        run: |\n", 1)[1]
        command = "\n".join(line[10:] for line in body.splitlines())
        binaries = self.root / "bin"
        binaries.mkdir()
        for name, script in {
            "gradlew": '#!/bin/sh\necho gradle >> "$EVENTS"\nexit "$GRADLE_STATUS"\n',
            "python3": '#!/bin/sh\necho verify >> "$EVENTS"\nexit "$VERIFY_STATUS"\n',
            "tee": '#!/bin/sh\ncat\n',
        }.items():
            executable = self.root / "app" / name if name == "gradlew" else binaries / name
            executable.parent.mkdir(parents=True, exist_ok=True)
            executable.write_text(script)
            executable.chmod(0o755)
        for gradle_status, verify_status, expected, events in (
            (0, 0, 0, "gradle\nverify\n"),
            (0, 7, 7, "gradle\nverify\n"),
            (6, 0, 6, "gradle\n"),
        ):
            with self.subTest(gradle_status=gradle_status, verify_status=verify_status):
                event_file = self.root / "events"
                event_file.write_text("")
                result = subprocess.run(
                    ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", command],
                    cwd=self.root, capture_output=True, text=True, check=False,
                    env={**os.environ, "PATH": str(binaries) + os.pathsep + os.environ["PATH"],
                         "EVENTS": str(event_file), "GRADLE_STATUS": str(gradle_status),
                         "VERIFY_STATUS": str(verify_status)},
                )
                self.assertEqual(result.returncode, expected, result.stderr)
                self.assertEqual(event_file.read_text(), events)

    def test_dependency_submission_uses_migrated_root_only_on_main_push(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        match = re.search(r"(?ms)^  dependency-submission:\n.*?(?=^  [\w-]+:\n|\Z)", text)
        self.assertIsNotNone(match, "CI needs an explicit dependency-submission job")
        job = match.group()
        self.assertEqual(re.findall(r"(?m)^    if: (.+)$", job),
                         ["github.event_name == 'push' && github.ref == 'refs/heads/main'"])
        self.assertEqual(re.findall(r"(?ms)^    permissions:\n(.*?)(?=^    \S|\Z)", job),
                         ["      contents: write\n"])
        self.assertEqual(re.findall(r"(?ms)^    env:\n(.*?)(?=^    \S|\Z)", job),
                         ['      AHAROU_CI_BUILD: "1"\n'])
        self.assertIn("    runs-on: ubuntu-latest\n", job)
        self.assertIn("    timeout-minutes: 45\n", job)
        self.assertEqual(re.findall(r"(?m)^        uses: ([^\s]+)", job), [
            "actions/checkout@3d3c42e5aac5ba805825da76410c181273ba90b1",
            "./.github/actions/setup-android-build",
            "gradle/actions/dependency-submission@e8fca55a592a1b6a1217db26eec54c8faaf5aceb",
            "actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9",
        ])
        self.assertEqual(re.findall(r"(?m)^          ([\w-]+): (.+)$", job), [
            ("fetch-depth", "0"),
            ("persist-credentials", "false"),
            ("build-root-directory", "app"),
            ("dependency-graph", "generate-submit-and-upload"),
            ("additional-arguments", "'--no-configuration-cache --console=plain'"),
            ("name", "lint-dependency-origin"),
            ("path", "reports/dependencies/"),
            ("if-no-files-found", "error"),
        ])
        self.assertEqual(len(re.findall(r"(?m)^      - name: .+$", job)), 6)
        self.assertLess(job.index("      - name: Submit resolved Gradle dependency graph\n"),
                        job.index("      - name: Trace lint dependency origin\n"))
        self.assertNotRegex(job, r"(?m)^        env:")
        self.assertEqual(re.findall(r"(?m)^        run:(.*)$", job), [" |", " |"])
        self.assertEqual(re.findall(r"(?m)^        if: (.+)$", job), ["always()"])
        self.assertNotRegex(job, r"(?m)^    (?:needs|continue-on-error):")
        self.assertNotIn("continue-on-error", job)

    def test_tool_dependency_origin_preserves_failure_and_artifact(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        step = text.split("      - name: Trace Gradle tool configuration origins\n", 1)[1]
        step = step.split("      - name:", 1)[0]
        command = textwrap.dedent(step.split("        run: |\n", 1)[1])
        self.assertIn("set -euo pipefail", command)
        self.assertIn("./app/gradlew -p app :app:toolConfigurationOrigins :buildEnvironment :app:buildEnvironment", command)
        self.assertIn("--no-configuration-cache --console=plain --continue --stacktrace 2>&1 | tee reports/dependencies/tool-configuration-origins.txt", command)
        self.assertNotIn("continue-on-error", step)
        command = command.replace("./app/gradlew -p app ", "gradlew ")
        report = self.root / "reports/dependencies/tool-configuration-origins.txt"
        for status in (0, 6):
            with self.subTest(gradle_exit=status):
                stub = (
                    "gradlew() { printf '%s\\n' \"$@\" > gradle-arguments.txt; "
                    f"printf '%s\\n' 'tool configurations'; return {status}; }}\n"
                )
                result = subprocess.run(
                    ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", stub + command],
                    cwd=self.root, capture_output=True, text=True, check=False,
                )
                self.assertEqual(result.returncode, status, result.stderr)
                self.assertEqual(report.read_text(encoding="utf-8"), "tool configurations\n")
                self.assertEqual((self.root / "gradle-arguments.txt").read_text(encoding="utf-8").splitlines(), [
                    ":app:toolConfigurationOrigins", ":buildEnvironment", ":app:buildEnvironment",
                    "--init-script", str(self.root / ".github/scripts/gradle-tool-configurations.init.gradle"),
                    "--no-configuration-cache", "--console=plain", "--continue", "--stacktrace",
                ])

    def test_tool_configuration_origin_uses_stable_real_names(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        step = text.split("      - name: Trace Gradle tool configuration origins\n", 1)[1]
        step = step.split("      - name:", 1)[0]
        self.assertIn('--init-script "$PWD/.github/scripts/gradle-tool-configurations.init.gradle"', step)
        self.assertIn(":app:toolConfigurationOrigins :buildEnvironment :app:buildEnvironment", step)
        self.assertNotIn(":app:resolvableConfigurations", step)
        script = (ROOT / ".github/scripts/gradle-tool-configurations.init.gradle").read_text(encoding="utf-8")
        self.assertIn("gradle.projectsEvaluated {", script)
        self.assertIn("gradle.rootProject.project(':app')", script)
        self.assertIn("tasks.register('toolConfigurationOrigins')", script)
        self.assertIn("while (true)", script)
        self.assertIn("def pending = configurations.names.toList().sort().findAll { !realized.containsKey(it) }", script)
        self.assertIn("if (pending.isEmpty())", script)
        sampling = re.search(r"(?ms)^                pending\.each \{ name ->\n(.*?)^                \}", script).group(1)
        self.assertIn("def configuration = configurations.getByName(name)", sampling)
        self.assertIn("realized[name] = [", sampling)
        self.assertIn("canBeResolved: configuration.canBeResolved", sampling)
        self.assertIn("extendsFrom: configuration.extendsFrom.collect { it.name }.sort()", sampling)
        self.assertEqual(re.findall(r"getByName\(([^)]*)\)", script), ["name"])
        self.assertNotRegex(script, r"configurations\s*\.\s*(?:each|all|iterator|collect|forEach)\b")
        output = script.split('            println "project=${target.path}:', 1)[1]
        self.assertIn("realized.sort().each { name, metadata ->", output)
        self.assertIn("configuration=${name}", output)
        self.assertIn("canBeResolved=${metadata.canBeResolved}", output)
        self.assertIn("extendsFrom=${metadata.extendsFrom}", output)
        self.assertNotIn("configuration.", output)
        self.assertIn("metadata only", script)
        self.assertIn(":app:dependencyInsight --configuration <name> --dependency <group:name>", script)

    def test_lint_dependency_origin_probe_preserves_failures_and_reports(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        job = re.search(r"(?ms)^  dependency-submission:\n.*?(?=^  [\w-]+:\n|\Z)", text).group()
        steps = re.split(r"(?m)(?=^      - name: )", job)[1:]
        self.assertEqual([step.splitlines()[0].strip() for step in steps], [
            "- name: Checkout",
            "- name: Set up Android build toolchain",
            "- name: Submit resolved Gradle dependency graph",
            "- name: Trace Gradle tool configuration origins",
            "- name: Trace lint dependency origin",
            "- name: Upload lint dependency origin",
        ])
        trace, upload = steps[4:6]
        configurations = ["armsoloReleaseLintChecksClasspath", "androidLintTool"]
        dependencies = [
            "org.apache.httpcomponents:httpclient",
            "com.google.guava:guava",
            "org.bouncycastle:bcprov-jdk18on",
            "org.bouncycastle:bcpkix-jdk18on",
            "org.apache.commons:commons-lang3",
        ]
        probes = [(configuration, dependency) for configuration in configurations for dependency in dependencies]
        loop = trace.split("for dependency in \\\n", 1)[1].split("; do\n", 1)[0]
        self.assertEqual(loop.replace("\\\n", "").split(), dependencies)
        self.assertIn("        shell: bash\n", trace)
        self.assertIn("          set -euo pipefail\n", trace)
        self.assertIn("          mkdir -p reports/dependencies\n", trace)
        self.assertEqual(re.findall(r"(?m)^ +output=\$\(\./app/gradlew (.+)$", trace),
                         ["-p app :app:dependencyInsight \\"])
        report = "reports/dependencies/lint-dependency-origin.txt"
        for marker in ("status=error", "status=dependency_failure", "status=empty-invalid", "status=not_present", "status=resolved", "status=unclassified"):
            self.assertIn(marker, trace)
        self.assertIn(f"--no-configuration-cache --console=plain 2> >(tee -a {report} >&2) | tee -a {report}) || {{\n", trace)
        self.assertNotRegex(trace, r"set \+|\bcontinue\b")
        self.assertNotRegex(trace, r"(?m)^        (?:if|env|continue-on-error):")
        self.assertNotIn("continue-on-error", job)
        self.assertIn("        if: always()\n", upload)
        self.assertEqual(re.findall(r"(?m)^        uses: (\S+)", upload),
                         ["actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9"])
        self.assertEqual(re.findall(r"(?m)^          ([\w-]+): (.+)$", upload), [
            ("name", "lint-dependency-origin"),
            ("path", "reports/dependencies/"),
            ("if-no-files-found", "error"),
        ])
        command = "\n".join(line[10:] for line in trace.split("        run: |\n", 1)[1].splitlines())
        command = command.replace("./app/gradlew -p app ", "gradlew ")
        stub = (
            'gradlew() {\n'
            '  printf "%s\\n" "$*" >> calls.txt\n'
            '  if [ "$*" = ":app:dependencyInsight --configuration $PROBE_CONFIGURATION '
            '--dependency $FAIL_DEPENDENCY --no-configuration-cache --console=plain" ]; then\n'
            '    printf "insight failed\\n" >&2\n'
            '    return 7\n'
            '  fi\n'
            '  requested="$5"\n'
            '  requested="${requested%% *}"\n'
            '  if [ "$3" = "$PROBE_CONFIGURATION" ] && [ -n "$NO_MATCH_DEPENDENCY" ] && [ "$requested" = "$NO_MATCH_DEPENDENCY" ]; then\n'
            '    printf "No dependencies matching given input were found\\n"\n'
            '    return 0\n'
            '  fi\n'
            '  if [ "$3" = "$PROBE_CONFIGURATION" ] && [ -n "$FAILED_DEPENDENCY" ] && [ "$requested" = "$FAILED_DEPENDENCY" ]; then\n'
            '    printf "%s:1.0 FAILED\\n" "$requested"\n'
            '    return 0\n'
            '  fi\n'
            '  if [ "$3" = "$PROBE_CONFIGURATION" ] && [ -n "$EMPTY_DEPENDENCY" ] && [ "$requested" = "$EMPTY_DEPENDENCY" ]; then return 0; fi\n'
            '  if [ "$3" = "$PROBE_CONFIGURATION" ] && [ -n "$UNKNOWN_DEPENDENCY" ] && [ "$requested" = "$UNKNOWN_DEPENDENCY" ]; then\n'
            '    printf "opaque output\\n"\n'
            '    return 0\n'
            '  fi\n'
            '  if [ "$3" = "$PROBE_CONFIGURATION" ] && [ -n "$STDERR_ONLY_DEPENDENCY" ] && [ "$requested" = "$STDERR_ONLY_DEPENDENCY" ]; then\n'
            '    printf "resolution warning for %s\\n" "$requested" >&2\n'
            '    return 0\n'
            '  fi\n'
            '  printf "resolved %s\\n" "$*"\n'
            '  return 0\n'
            '}\n'
        )
        for failed in [None, *probes]:
            with self.subTest(failed=failed), tempfile.TemporaryDirectory(dir=self.root) as directory:
                result = subprocess.run(
                    ["bash", "--noprofile", "--norc", "-c", stub + command],
                    cwd=directory, capture_output=True, text=True, check=False,
                    env={"PATH": os.defpath, "PROBE_CONFIGURATION": failed[0] if failed else "",
                         "FAIL_DEPENDENCY": failed[1] if failed else "",
                         "NO_MATCH_DEPENDENCY": "", "FAILED_DEPENDENCY": "",
                         "EMPTY_DEPENDENCY": "", "UNKNOWN_DEPENDENCY": "", "STDERR_ONLY_DEPENDENCY": ""},
                )
                self.assertEqual(result.returncode, 7 if failed else 0, result.stdout + result.stderr)
                expected = probes[:probes.index(failed) + 1] if failed else probes
                calls = [f":app:dependencyInsight --configuration {configuration} --dependency {dependency} "
                         "--no-configuration-cache --console=plain" for configuration, dependency in expected]
                self.assertEqual((Path(directory) / "calls.txt").read_text().splitlines(), calls)
                output = (Path(directory) / report).read_text()
                self.assertEqual(re.findall(r"(?m)^=== project=:app configuration=(\S+) dependency=(\S+) ===$", output), expected)
                for configuration, dependency in expected:
                    if (configuration, dependency) == failed:
                        break
                    header = f"=== project=:app configuration={configuration} dependency={dependency} ===\n"
                    call = f":app:dependencyInsight --configuration {configuration} --dependency {dependency} "
                    self.assertIn(f"{header}resolved {call}--no-configuration-cache --console=plain\nstatus=resolved\n", output)
                if failed:
                    self.assertIn("insight failed\nstatus=error exit=7\n", output)

        scenarios = {
            "NO_MATCH_DEPENDENCY": ("status=not_present", 0, True),
            "FAILED_DEPENDENCY": ("status=dependency_failure", 1, False),
            "EMPTY_DEPENDENCY": ("status=empty-invalid", 1, False),
            "UNKNOWN_DEPENDENCY": ("status=unclassified", 1, False),
            "STDERR_ONLY_DEPENDENCY": ("status=empty-invalid", 1, False),
        }
        for variable, (status, exit_code, completes_all) in scenarios.items():
            for configuration in configurations:
                dependency = dependencies[0]
                with self.subTest(variable=variable, configuration=configuration, dependency=dependency), tempfile.TemporaryDirectory(dir=self.root) as directory:
                    env = {"PATH": os.defpath, "PROBE_CONFIGURATION": configuration, "FAIL_DEPENDENCY": "",
                           "NO_MATCH_DEPENDENCY": "", "FAILED_DEPENDENCY": "",
                           "EMPTY_DEPENDENCY": "", "UNKNOWN_DEPENDENCY": "", "STDERR_ONLY_DEPENDENCY": ""}
                    env[variable] = dependency
                    result = subprocess.run(
                        ["bash", "--noprofile", "--norc", "-c", stub + command],
                        cwd=directory, capture_output=True, text=True, check=False, env=env,
                    )
                    self.assertEqual(result.returncode, exit_code, result.stdout + result.stderr)
                    expected = probes if completes_all else probes[:probes.index((configuration, dependency)) + 1]
                    calls = [f":app:dependencyInsight --configuration {probe_configuration} --dependency {probe_dependency} "
                             "--no-configuration-cache --console=plain" for probe_configuration, probe_dependency in expected]
                    self.assertEqual((Path(directory) / "calls.txt").read_text().splitlines(), calls)
                    output = (Path(directory) / report).read_text()
                    self.assertEqual(re.findall(r"(?m)^=== project=:app configuration=(\S+) dependency=(\S+) ===$", output), expected)
                    header = f"=== project=:app configuration={configuration} dependency={dependency} ===\n"
                    target_output = output.split(header, 1)[1].split("\n=== ", 1)[0]
                    self.assertIn(f"{status}\n", target_output)
                    self.assertEqual(output.count("status=resolved\n"), len(expected) - 1)
                    self.assertNotIn("status=resolved\n", target_output)
                    if variable == "STDERR_ONLY_DEPENDENCY":
                        self.assertIn(f"resolution warning for {dependency}\n", target_output)
                        self.assertNotIn("No dependencies matching given input", target_output)
        self.assertIn('--configuration "$configuration" --dependency "$dependency" \\\n', trace)
    def test_lint_dependency_origin_uses_variant_lint_checks_configuration(self):
        workflow = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        start = workflow.index("      - name: Trace lint dependency origin\n")
        end = workflow.index("      - name: Upload lint dependency origin\n", start)
        trace = workflow[start:end]
        loop = trace.split("for configuration in ", 1)[1].split("; do\n", 1)[0]
        self.assertEqual(loop.split(), ["armsoloReleaseLintChecksClasspath", "androidLintTool"])
        self.assertIn('--configuration "$configuration"', trace)
        self.assertNotIn("armsoloReleaseRuntimeClasspath", trace)

    def test_dependency_graph_reports_are_archived_before_build_and_fail_closed(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        record = text[text.index("      - name: Record Android release runtime dependencies\n"):
                      text.index("      - name: Upload Android release runtime dependencies\n")]
        upload = text[text.index("      - name: Upload Android release runtime dependencies\n"):
                      text.index("      - name: Build armsolo debug (smoke)\n")]
        reports = [
            (":app:dependencies --configuration armsoloReleaseRuntimeClasspath --console=plain",
             "release-runtime-dependencies.txt"),
            ("buildEnvironment --console=plain", "buildscript-dependencies.txt"),
            (":benchmark:dependencies --configuration benchmarkBenchmarkRuntimeClasspath --console=plain",
             "benchmark-runtime-dependencies.txt"),
        ]
        self.assertEqual(re.findall(r"(?m)^          \./app/gradlew -p app (.+) > (\S+)$", record), reports)
        self.assertEqual(re.findall(r"(?m)^            (\S+\.txt)$", upload),
                         [name for _, name in reports])
        self.assertIn("          name: release-runtime-dependencies\n", upload)
        for step in (record, upload):
            self.assertEqual(step.count("      - name:"), 1)
            self.assertNotRegex(step, r"(?m)^        (?:if|continue-on-error):")
        for _, name in reports:
            self.assertIn(f"test -s {name}", record)
        body = record.split("        run: |\n", 1)[1]
        command = "\n".join(line[10:] for line in body.splitlines())
        # Replace only the executable with a shell function, never the real Gradle wrapper.
        command = command.replace("./app/gradlew -p app ", "gradlew ")
        stub = "gradlew() {\n  case \"$*\" in\n" + "\n".join(
            f'    "{task}") report={name} ;;' for task, name in reports
        ) + (
            '\n    *) return 97 ;;\n  esac\n'
            '  if [ "$report" = "$TARGET_REPORT" ]; then\n'
            '    case "$REPORT_MODE" in\n'
            '      nonzero) return 6 ;;\n'
            '      empty) return 0 ;;\n'
            '      unresolved) printf "%s\\n" "dependency FAILED"; return 0 ;;\n'
            '    esac\n  fi\n'
            '  printf "%s\\n" resolved\n}\n'
        )
        cases = [("", "ok", 0)] + [
            (name, mode, status) for _, name in reports
            for mode, status in (("nonzero", 6), ("empty", 1), ("unresolved", 1))
        ]
        for target, mode, expected in cases:
            with self.subTest(target=target, mode=mode):
                result = subprocess.run(
                    ["bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", stub + command],
                    cwd=self.root, capture_output=True, text=True, check=False,
                    env={"PATH": os.defpath, "TARGET_REPORT": target, "REPORT_MODE": mode},
                )
                self.assertEqual(result.returncode, expected, result.stdout + result.stderr)
                if expected == 0:
                    for _, name in reports:
                        self.assertEqual((self.root / name).read_text(), "resolved\n")

    def test_detekt_cli_uses_checked_in_configuration(self):
        workflow = (ROOT / ".github/workflows/detekt.yml").read_text(encoding="utf-8")
        self.assertTrue((ROOT / "app/detekt.yml").is_file())
        self.assertIn('--config "$GITHUB_WORKSPACE/app/detekt.yml"', workflow)
        self.assertNotIn('--config "$GITHUB_WORKSPACE/detekt.yml"', workflow)

    def assert_xanitizer_uses_locked_docs_install(self, workflow):
        name = "      - name: Install documentation dependencies\n"
        start = workflow.index(name)
        end = workflow.find("\n      - ", start + len(name))
        step = workflow[start:end if end >= 0 else None]
        relevant = [
            line for line in step.splitlines()
            if line.startswith(("        working-directory:", "        run:"))
        ]
        self.assertEqual(
            relevant,
            ["        working-directory: .github/docs-site", "        run: npm ci"],
        )

    def test_mobsf_source_manifest_leaves_sdk_to_gradle(self):
        gradle = (ROOT / "app/android/build.gradle.kts").read_text(encoding="utf-8")
        for name in ("minSdk", "targetSdk"):
            self.assertRegex(gradle, rf"(?m)^\s*{name}\s*=\s*\d+\s*$")

        manifest = ET.parse(ROOT / "app/android/src/main/AndroidManifest.xml").getroot()
        self.assertIsNone(manifest.find("uses-sdk"))

    def test_xanitizer_installs_locked_docs_dependencies(self):
        workflow = (ROOT / ".github/workflows/xanitizer.yml").read_text(encoding="utf-8")

        self.assertTrue((ROOT / ".github/docs-site/package.json").is_file())
        self.assertTrue((ROOT / ".github/docs-site/package-lock.json").is_file())
        self.assert_xanitizer_uses_locked_docs_install(workflow)

    def test_xanitizer_docs_install_contract_rejects_wrong_paths(self):
        workflow = (ROOT / ".github/workflows/xanitizer.yml").read_text(encoding="utf-8")
        for old, new in (
            (
                "        working-directory: .github/docs-site\n",
                "        working-directory: .github/docs-site-missing\n",
            ),
            ("        run: npm ci\n", "        run: npm ci --prefix docs-site\n"),
        ):
            with self.subTest(new=new):
                mutant = workflow.replace(old, new, 1)
                self.assertNotEqual(mutant, workflow)
                with self.assertRaises(AssertionError):
                    self.assert_xanitizer_uses_locked_docs_install(mutant)

    def test_xanitizer_always_uploads_plugin_patrol_diagnostics(self):
        workflow = (ROOT / ".github/workflows/xanitizer.yml").read_text(encoding="utf-8")
        build = (ROOT / "app/android/build.gradle.kts").read_text(encoding="utf-8")
        runner_path = ROOT / "app/android/src/test/java/com/aharou/feature/plugin/PluginPatrolRunner.kt"
        runner = runner_path.read_text(encoding="utf-8")
        name = "      - name: Upload plugin patrol diagnostics\n"
        start = workflow.index(name)
        end = workflow.find("\n      - ", start + len(name))
        step = workflow[start:end if end >= 0 else None]

        self.assertIn('layout.buildDirectory.dir("test-results/pluginPatrolTest")', build)
        self.assertIn('StreamResult(File(directory, "TEST-${suite.name}.xml"))', runner)
        self.assertIn("if: always()", step)
        self.assertIn(
            "uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2",
            step,
        )
        self.assertIn("app/android/build/test-results/pluginPatrolTest/TEST-*.xml", step)
        self.assertIn("if-no-files-found: error", step)
        self.assertNotIn("latest.json", step)
        self.assertLess(
            workflow.index("Build Android app with project Gradle toolchain"),
            start,
        )

    def test_precaution_scan_records_suppressed_exit_and_rejects_bad_reports(self):
        workflow = (ROOT / ".github/workflows/source-security.yml").read_text(encoding="utf-8")

        def step(name):
            marker = f"      - name: {name}" + chr(10)
            start = workflow.index(marker)
            end = workflow.find(chr(10) + "      - ", start + len(marker))
            return workflow[start:end if end >= 0 else None]

        def command(name):
            block = step(name)
            run_line = next((line for line in block.splitlines() if line.startswith("        run: ")), None)
            self.assertIsNotNone(run_line, f"{name} must execute a shell command")
            value = run_line[len("        run: "):]
            if value != "|":
                return value
            lines = []
            after_run = block.split(run_line, 1)[1].splitlines()[1:]
            for line in after_run:
                if line.startswith("          "):
                    lines.append(line[10:])
                elif not line:
                    lines.append("")
                else:
                    break
            return textwrap.dedent(chr(10).join(lines))

        scan = command("Scan with Precaution")
        validate = command("Require Precaution report")
        code_scanning = step("Upload Precaution to code scanning")
        artifact = step("Upload Precaution report")
        self.assertIn("if: always()", step("Require Precaution report"))
        self.assertIn("github/codeql-action/upload-sarif@536ab0cf61cdc964bbc218ac93b5274e7c297b2c", code_scanning)
        self.assertIn("sarif_file: results.sarif", code_scanning)
        self.assertIn("if: always()", code_scanning)
        self.assertIn("if: always()", artifact)
        self.assertIn("uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9", artifact)
        self.assertLess(workflow.index("Scan with Precaution"), workflow.index("Require Precaution report"))
        self.assertLess(workflow.index("Require Precaution report"), workflow.index("Upload Precaution to code scanning"))
        self.assertLess(workflow.index("Upload Precaution to code scanning"), workflow.index("Upload Precaution report"))
        self.assertNotIn("raw_decode", validate)
        self.assertIn("python3 .github/scripts/test_ci_layers.py --precaution-native", workflow)
        self.assertLess(workflow.index("Verify Precaution native report channels"), workflow.index("Scan with Precaution"))
        self.assertNotIn("continue-on-error:", workflow.split("  precaution:", 1)[1])

        fixture = {
            "version": "2.1.0",
            "runs": [{
                "tool": {"driver": {"name": "Precaution", "rules": [{"id": "PY017"}]}},
                "results": [],
            }],
        }
        output = json.dumps(fixture, separators=(",", ":"))
        suppressed_fixture = json.loads(output)
        suppressed_fixture["runs"][0]["results"] = [{
            "ruleId": "PY033",
            "level": "note",
            "message": {"text": "This issue is being suppressed via an inline comment."},
            "locations": [{"physicalLocation": {
                "artifactLocation": {"uri": ".github/scripts/check_skills.py"},
                "region": {"startLine": 26},
            }}],
        }]
        suppressed_output = json.dumps(suppressed_fixture, separators=(",", ":"))
        binaries = self.root / "precaution-bin"
        binaries.mkdir()
        # This stub checks shell pass-through only; --precaution-native checks real SARIF.
        (binaries / "python3").write_text(
            """#!/bin/sh
if [ "$2" != "-c" ]; then
    exec "$PYTHON_EXECUTABLE" "$@"
fi
printf '%s\\n' "$@" > "$PRECLI_ARGS"
printf '%s' "$PRECLI_OUTPUT"
printf '%s\\n' 'controlled diagnostic' >&2
exit "$PRECLI_EXIT"
""",
            encoding="utf-8",
        )
        (binaries / "python3").chmod(0o755)
        args = self.root / "precli-args"
        env = {
            "PATH": str(binaries),
            "HOME": str(self.root),
            "PRECLI_ARGS": str(args),
            "PRECLI_OUTPUT": output,
            "PRECLI_EXIT": "0",
            "GITHUB_ENV": str(self.root / "github-env"),
            "PYTHONNOUSERSITE": "1",
            "PYTHON_EXECUTABLE": sys.executable,
        }
        for status in (0, 1, 2):
            with self.subTest(scanner_exit=status):
                env["PRECLI_EXIT"] = str(status)
                env["PRECLI_OUTPUT"] = suppressed_output if status == 1 else output
                Path(env["GITHUB_ENV"]).write_text("", encoding="utf-8")
                result = subprocess.run(
                    ["/bin/bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", scan],
                    cwd=self.root, capture_output=True, text=True, check=False, env=env,
                )
                self.assertEqual(result.returncode, status if status > 1 else 0, result.stderr)
                arguments = shlex.split(scan, comments=True)
                scan_start = arguments.index("python3")
                scan_end = arguments.index("scan_status=$?")
                self.assertEqual(arguments[scan_start:scan_start + 3], ["python3", "-I", "-c"])
                self.assertEqual(arguments[scan_end - 2:scan_end], [">", "results.sarif"])
                self.assertIn("rich.reconfigure(stderr=True)", arguments[scan_start + 3])
                self.assertIn("from precli.cli.main import main", arguments[scan_start + 3])
                self.assertTrue(arguments[scan_start + 3].rstrip().endswith("main()"))
                self.assertEqual(args.read_text(encoding="utf-8"), "\n".join(arguments[scan_start + 1:scan_end - 2]) + "\n")
                self.assertEqual((self.root / "results.sarif").read_text(encoding="utf-8"), env["PRECLI_OUTPUT"])
                self.assertIn("controlled diagnostic", result.stderr)
                if status > 1:
                    continue
                self.assertEqual((self.root / "github-env").read_text(encoding="utf-8"), f"PRECAUTION_EXIT_CODE={status}\n")
                env["PRECAUTION_EXIT_CODE"] = str(status)
                checked = subprocess.run(
                    ["/bin/bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", validate],
                    cwd=self.root, capture_output=True, text=True, check=False, env=env,
                )
                self.assertEqual(checked.returncode, 0, checked.stderr)

        env["PRECAUTION_EXIT_CODE"] = "0"
        empty_results = json.loads(output)
        del empty_results["runs"][0]["results"]
        (self.root / "results.sarif").write_text(json.dumps(empty_results), encoding="utf-8")
        checked = subprocess.run(
            ["/bin/bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", validate],
            cwd=self.root, capture_output=True, text=True, check=False, env=env,
        )
        self.assertEqual(checked.returncode, 0, checked.stderr)

        for report_text, scanner_status in ((output, "1"), (suppressed_output, "0")):
            env["PRECAUTION_EXIT_CODE"] = scanner_status
            (self.root / "results.sarif").write_text(report_text, encoding="utf-8")
            checked = subprocess.run(
                ["/bin/bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", validate],
                cwd=self.root, capture_output=True, text=True, check=False, env=env,
            )
            self.assertNotEqual(checked.returncode, 0, checked.stdout)

        permission_suppression_message = "This issue is being suppressed via an inline comment."
        for rule_id, uri, line in (
            ("PY033", ".github/scripts/check_skills.py", 26),
            ("PY036", ".github/scripts/ci_test_groups.py", 105),
            ("PY037", ".github/scripts/build_language_extensions.py", 242),
        ):
            permitted = json.loads(output)
            permitted["runs"][0]["results"] = [{
                "ruleId": rule_id,
                "level": "note",
                "message": {"text": permission_suppression_message},
                "locations": [{"physicalLocation": {
                    "artifactLocation": {"uri": uri},
                    "region": {"startLine": line},
                }}],
            }]
            env["PRECAUTION_EXIT_CODE"] = "1"
            (self.root / "results.sarif").write_text(json.dumps(permitted), encoding="utf-8")
            checked = subprocess.run(
                ["/bin/bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", validate],
                cwd=self.root, capture_output=True, text=True, check=False, env=env,
            )
            self.assertEqual(checked.returncode, 0, checked.stderr)

        for rule_id, uri, line, level in (
            ("PY033", ".github/scripts/check_skills.py", 27, "note"),
            ("PY033", ".github/scripts/unreviewed.py", 26, "note"),
            ("PY036", ".github/scripts/ci_test_groups.py", 106, "note"),
            ("PY036", ".github/scripts/unreviewed.py", 105, "note"),
            ("PY037", ".github/scripts/build_language_extensions.py", 239, "note"),
            ("PY037", ".github/scripts/build_language_extensions.py", 242, "warning"),
        ):
            rejected_suppression = json.loads(output)
            rejected_suppression["runs"][0]["results"] = [{
                "ruleId": rule_id,
                "level": level,
                "message": {"text": permission_suppression_message},
                "locations": [{"physicalLocation": {
                    "artifactLocation": {"uri": uri},
                    "region": {"startLine": line},
                }}],
            }]
            env["PRECAUTION_EXIT_CODE"] = "1"
            (self.root / "results.sarif").write_text(json.dumps(rejected_suppression), encoding="utf-8")
            checked = subprocess.run(
                ["/bin/bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", validate],
                cwd=self.root, capture_output=True, text=True, check=False, env=env,
            )
            self.assertNotEqual(checked.returncode, 0, checked.stdout)

        env["PRECAUTION_EXIT_CODE"] = "0"
        failed_invocation = json.loads(output)
        failed_invocation["runs"][0]["invocations"] = [{"executionSuccessful": False}]
        invalid_invocations = json.loads(output)
        invalid_invocations["runs"][0]["invocations"] = "not-an-array"
        invalid_invocation_item = json.loads(output)
        invalid_invocation_item["runs"][0]["invocations"] = [None]
        invalid_invocation_values = []
        for invalid_value in ("false", 0, None):
            invalid_invocation = json.loads(output)
            invalid_invocation["runs"][0]["invocations"] = [{"executionSuccessful": invalid_value}]
            invalid_invocation_values.append(json.dumps(invalid_invocation, separators=(",", ":")))
        invalid_location = json.loads(output)
        invalid_location["runs"][0]["results"] = [{
            "ruleId": "PY036",
            "level": "note",
            "message": {"text": "This issue is being suppressed via an inline comment."},
            "locations": [{"physicalLocation": {
                "artifactLocation": {"uri": []},
                "region": {"startLine": []},
            }}],
        }]
        rejected = (
            output + chr(10) + "Output written to file: results.sarif" + chr(10),
            "Analyzing...\n" + output,
            output[:-1], "", '{"version":"2.1.0","runs":[]}',
            '{"version":"1.0.0","runs":[]}',
            '{"version":"2.1.0","runs":[{}]}',
            json.dumps(failed_invocation, separators=(",", ":")),
            json.dumps(invalid_invocations, separators=(",", ":")),
            json.dumps(invalid_invocation_item, separators=(",", ":")),
            json.dumps(invalid_location, separators=(",", ":")),
            *invalid_invocation_values,
        )
        for invalid in rejected:
            with self.subTest(invalid=invalid[:48]):
                (self.root / "results.sarif").write_text(invalid, encoding="utf-8")
                checked = subprocess.run(
                    ["/bin/bash", "--noprofile", "--norc", "-e", "-o", "pipefail", "-c", validate],
                    cwd=self.root, capture_output=True, text=True, check=False, env=env,
                )
                self.assertNotEqual(checked.returncode, 0, checked.stdout)

    def test_release_checks_raw_reports_before_packaging(self):
        text = (ROOT / ".github/workflows/android-release.yml").read_text()
        step = text[text.index("      - name: Run unit tests\n"):
                    text.index("      - name: Verify built-in team evidence fixtures\n")]
        self.assertNotIn("continue-on-error:", step)
        self.assertEqual(step.count("      - name:"), 1)
        self.assertLess(step.index("./app/gradlew -p app :core-agent:test :app:testArmsoloDebugUnitTest"),
                        step.index("python3 .github/scripts/ci_test_groups.py --verify-combined"))
        self.assertLess(text.index("python3 .github/scripts/ci_test_groups.py --verify-combined"),
                        text.index("      - name: Build ARM64 Release APK\n"))

    def test_combination_dependencies_are_handed_off_and_verified_not_assumed_cached(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertIn("name: combination-jvm-dependencies", text)
        self.assertIn("Missing resolved JVM dependency", text)
        self.assertIn("Combination dependency digest mismatch", text)
        self.assertIn('"com.android.tools/r8/9.6.1"', text)
        self.assertLess(text.index("Verify and restore combination dependency identity"), text.index("Verify built-in team evidence fixtures"))

    def test_cipulse_is_manual_read_only_and_uploads_both_reports(self):
        main = (ROOT / ".github/workflows/main.yml").read_text()
        text = (ROOT / ".github/workflows/cipulse.yml").read_text()
        job = text[text.index("  cipulse:\n"):]
        self.assertIn("name: CI duration report\n", text)
        self.assertIn("on:\n  workflow_dispatch:\n", text)
        events = text.split("on:\n", 1)[1].split("\npermissions:\n", 1)[0]
        self.assertEqual(events, "  workflow_dispatch:\n")
        self.assertEqual(re.findall(r"(?m)^  contents: read$", text), ["  contents: read"])
        self.assertIn("concurrency:\n  group: ci-duration-${{ github.ref }}\n  cancel-in-progress: false\n", text)
        self.assertIn("concurrency:\n  group: ${{ github.workflow }}-${{ github.ref }}\n  cancel-in-progress: true\n", main)
        self.assertNotIn("cipulse_report:", main)
        self.assertNotIn("  cipulse:\n", main)
        jobs = text.split("jobs:\n", 1)[1]
        job_ids = [line.strip() for line in jobs.splitlines() if len(line) - len(line.lstrip()) == 2 and line.endswith(":")]
        self.assertEqual(job_ids, ["cipulse:"])
        self.assertIn("    timeout-minutes: 10\n", job)
        permissions = job.split("    permissions:\n", 1)[1].split("    steps:\n", 1)[0]
        self.assertEqual(permissions, "      contents: read\n      actions: read\n")
        self.assertIn("uses: techvaness/CiPulse@b0655c309043c9150f7b3c6c846d4cb1286ff4a6", job)
        self.assertIn("workflow: ci.yml\n", job)
        self.assertIn("runs: '50'\n", job)
        self.assertIn("issue: 'never'\n", job)
        self.assertIn("fail-on: 'never'\n", job)
        self.assertIn("steps.audit.outputs.report-json", job)
        self.assertIn("steps.audit.outputs.report-html", job)
        self.assertIn("      - name: Verify both reports exist\n", job)
        self.assertIn("REPORT_JSON: ${{ steps.audit.outputs.report-json }}\n", job)
        self.assertIn("REPORT_HTML: ${{ steps.audit.outputs.report-html }}\n", job)
        self.assertIn('run: test -s "$REPORT_JSON" && test -s "$REPORT_HTML"\n', job)
        self.assertLess(job.index("      - name: Verify both reports exist\n"),
                        job.index("      - name: Upload CI duration report\n"))
        self.assertIn("            ${{ steps.audit.outputs.report-json }}\n            ${{ steps.audit.outputs.report-html }}\n", job)
        self.assertIn("if-no-files-found: error\n", job)
        self.assertNotIn("issues: write", job)
        self.assertNotIn("secrets.", job)

    def test_main_readonly_review_contract(self):

        text = (ROOT / ".github/workflows/main.yml").read_text()
        review = text[text.index("  git-whatelse:\n"):text.index("  aislop:\n")]
        self.assertIn("cynkai/git-whatelse@2ceb45b5837e5c47f70a4e4609dde688e145a5cd", review)
        self.assertIn("if: github.event_name == 'pull_request'", review)
        self.assertIn("ref: ${{ github.event.pull_request.base.sha }}", review)
        self.assertIn("fetch-depth: 0", review)
        self.assertIn('run: git fetch --no-tags origin "$PR_HEAD_SHA"', review)
        self.assertIn("head: ${{ github.event.pull_request.head.sha }}", review)
        for setting in ('require-full-history: "true"', 'pr-comment: "false"', 'use-config: "false"'):
            self.assertIn(setting, review)
        self.assertIn("contents: read", review)
        self.assertIn("persist-credentials: false", review)
        self.assertIn("timeout-minutes: 10", review)
        self.assertNotIn("continue-on-error", review)
        self.assertNotIn("secrets.", review)
        self.assertNotIn("write", review)
        for ref in re.findall(r"uses: [^\s@]+@([^\s]+)", review):
            self.assertRegex(ref, r"^[0-9a-f]{40}$")

    def test_external_actions_have_one_commit_per_action(self):
        github = ROOT / ".github"
        files = [*(github / "workflows").glob("*.y*ml"), *(github / "actions").rglob("action.y*ml")]
        pins = {}
        for path in sorted(files):
            for ref in re.findall(r'''(?m)^\s*(?:-\s+)?uses:\s*['"]?([^'"\s]+)''', path.read_text()):
                if ref.startswith(("./", "docker://")):
                    continue
                action, _, commit = ref.partition("@")
                self.assertRegex(commit, r"^[0-9a-f]{40}$", f"{path.name}: {ref}")
                self.assertEqual(pins.setdefault(action, commit), commit, f"{path.name}: {action}")
        self.assertIn("actions/checkout", pins)

    def test_shared_android_toolchain_versions(self):
        jdk_gradle = (ROOT / ".github/actions/setup-jdk-gradle/action.yml").read_text(encoding="utf-8")
        android = (ROOT / ".github/actions/setup-android-build/action.yml").read_text(encoding="utf-8")
        verification = (ROOT / ".github/actions/setup-verification/action.yml").read_text(encoding="utf-8")
        wrapper = (ROOT / "app/gradle/wrapper/gradle-wrapper.properties").read_text(encoding="utf-8")
        self.assertIn("actions/setup-java@d1374f8ac74474200d16ef8ecee22c7ae7a51880", jdk_gradle)
        self.assertIn("java-version: '27.0.1+1.4'", jdk_gradle)
        self.assertIn("gradle/actions/setup-gradle@e8fca55a592a1b6a1217db26eec54c8faaf5aceb", jdk_gradle)
        self.assertIn("gradle-9.9.4-bin.zip", wrapper)
        self.assertIn("distributionSha256Sum=b2e9488498a2495d12f499d55c9a16fc48b1961ef051d384e13276e333de9f9b", wrapper)
        self.assertIn("actions/setup-python@6d4fd22b20465ccc0f7354476588e8df7c9ca0e0", android)
        self.assertIn("python-version: '3.15.3'", android)
        self.assertIn("uses: ./.github/actions/setup-android-build", verification)
        release = (ROOT / ".github/workflows/android-release.yml").read_text(encoding="utf-8")
        for workflow in (android, release):
            self.assertIn("platforms;android-36 build-tools;36.0.0", workflow)
        self.assertIn('build_tools="$sdk/build-tools/36.0.0"', release)
        for module in ("app", "benchmark", "core-storage", "terminal-emulator", "terminal-view"):
            with self.subTest(module=module):
                config = (ROOT / "app" / ("android" if module == "app" else module) / "build.gradle.kts").read_text(encoding="utf-8")
                self.assertRegex(config, r"(?m)^\s*compileSdk\s*=\s*36\s*$")
                self.assertNotIn("minorApiLevel", config)
                self.assertIn('buildToolsVersion = "36.0.0"', config)
        ci = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        plugin = ci.split("Verify host plugin SDK and real DEX compilation", 1)[1].split("\n          PY", 1)[0]
        self.assertIn("import subprocess", plugin)
        self.assertIn("platforms/android-36/android.jar", plugin)
        self.assertIn("build-tools/36.0.0/d8", plugin)
        build = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('id("com.android.application") version "9.5.3"', build)
        self.assertIn('kotlin("plugin.compose") version "2.5.0"', build)
        self.assertIn('id("com.google.dagger.hilt.android") version "2.61"', build)
        storage = (ROOT / "app/core-storage/build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('id("com.android.kotlin.multiplatform.library")', storage)
        self.assertIn('id("com.android.kotlin.multiplatform.library") version "9.5.3"', build)

    def test_codeql_actions_pin_ghsa_r4rr_x8p7_qv2x_fix(self):
        text = (ROOT / ".github/workflows/codeql.yml").read_text(encoding="utf-8")
        pins = re.findall(r"(?m)^\s*uses: github/codeql-action/(init|analyze)@(\S+)", text)
        self.assertEqual(pins, [
            ("init", "536ab0cf61cdc964bbc218ac93b5274e7c297b2c"),
            ("analyze", "536ab0cf61cdc964bbc218ac93b5274e7c297b2c"),
        ])
        for workflow in sorted((ROOT / ".github/workflows").glob("*.yml")):
            with self.subTest(workflow=workflow.name):
                for pin in re.findall(
                    r"(?m)^\s*(?:-\s*)?uses:\s+github/codeql-action/[^@\s]+@([^\s#]+)",
                    workflow.read_text(encoding="utf-8"),
                ):
                    self.assertEqual(pin, "536ab0cf61cdc964bbc218ac93b5274e7c297b2c")

    def test_codeql_builds_android_and_benchmark_with_unambiguous_tasks(self):
        text = (ROOT / ".github/workflows/codeql.yml").read_text(encoding="utf-8")
        build = text.split("    - name: Build Android and benchmark sources\n", 1)[1]
        build = build.split("    - name:", 1)[0]
        tasks = set(re.findall(r":(?:app|benchmark):\w+", build))
        self.assertEqual(tasks, {
            ":app:assembleArmsoloDebug",
            ":benchmark:assembleBenchmarkBenchmark", ":benchmark:assembleBenchmarkRelease",
        })

    def test_workflow_dependencies_and_original_gates(self):
        text = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        for dependency in ("foundation", "feature-tests", "combination"):
            self.assertIn(f"needs: {dependency}", text)
        self.assertIn("fail-fast: false", text)
        self.assertIn("steps.group_manifest.outcome == 'success'", text)
        self.assertEqual(set(re.findall(r"ci_test_groups.py --group (\w+)", text)), set(groups.GROUPS))
        for command in (
            ":core-agent:test", ":core-storage:jvmJar :core-storage:jvmTest",
            ":terminal-emulator:compileDebugJavaWithJavac",
            ":terminal-view:compileDebugJavaWithJavac", ":app:assembleArmsoloDebug",
            "check_migrations.py", "test_check_migrations.py", "check_skills.py",
            "check_proot_assets.py", "check_tawcroot_assets.py", "test_check_tawcroot_assets.py",
            "check_builtin_container.py", "test_builtin_ubuntu.py", "test_container_image_sync.py", "test_cpp_toolchain.py",
            "check_architecture.py --check-ratchet", "test_security_audit.py",
            "test_builtin_team_evidence.py", "test_release_yaml.py", "test_plugin_sdk.py",
            "test_plugin_preflight.py", "test_taixu_official_plugins.py",
            "test_translation_quality.py --bridge-test",
            "test_build_intent.py", "test_translation_app_download.py",
            "unit-test-results", "plugin-patrol-evidence",
        ):
            self.assertIn(command, text)
        release = (ROOT / ".github/workflows/android-release.yml").read_text(encoding="utf-8")
        for command in (
            "check_proot_assets.py", "check_tawcroot_assets.py", "test_check_tawcroot_assets.py",
        ):
            self.assertIn(command, release)
        for schema in (
            "app/android/schemas/com.aharou.feature.agent.data.local.database.AgentDatabase/87.json",
            "app/core-storage/schemas/com.aharou.feature.agent.data.local.database.AgentDatabase/87.json",
        ):
            self.assertIn(schema, text)
        release_gate = release.split("      - name: Verify exact-SHA CI and security checks\n", 1)[1].split(
            "      # Robolectric", 1
        )[0]
        for workflow in ("CI", "CodeQL Advanced", "Source Security", "Workflow lint"):
            self.assertIn(f'"{workflow}"', release_gate)
        self.assertIn('run.get("event") == "push"', release_gate)
        self.assertIn('run.get("head_sha") == sha', release_gate)
        self.assertIn('state != "completed/success"', release_gate)
        self.assertIn("has_exact_push_run", release_gate)
        self.assertIn("if applicable or has_exact_push_run:", release_gate)
        self.assertIn("for page in range(1, 21):", release_gate)
        self.assertIn("page={page}", release_gate)
        self.assertIn("total_count", release_gate)
        self.assertIn("more than 2000 exact-SHA runs", release_gate)
        self.assertIn("incomplete exact-SHA run pages", release_gate)
        self.assertIn('"git",\n                          "describe"', release_gate)
        self.assertIn('"--first-parent"', release_gate)
        self.assertIn('"--match",\n                          "v[0-9]*"', release_gate)
        self.assertIn("release_tag_pattern = re.compile(", release_gate)
        self.assertIn('r"^v[0-9]+\\.[0-9]+\\.[0-9]+', release_gate)
        self.assertIn("if release_tag_pattern.fullmatch(candidate):", release_gate)
        self.assertIn('previous_ref = f"{candidate}^"', release_gate)
        script = release_gate.split("python3 - <<'PY'\n", 1)[1].split("\n          PY", 1)[0]
        tree = ast.parse(textwrap.dedent(script))
        patterns = [
            node.value.args[0] for node in ast.walk(tree)
            if isinstance(node, ast.Assign)
            and any(isinstance(target, ast.Name) and target.id == "release_tag_pattern" for target in node.targets)
        ]
        self.assertEqual(len(patterns), 1)
        tag_pattern = re.compile(ast.literal_eval(patterns[0]))
        self.assertIsNotNone(tag_pattern.fullmatch("v2.64.3"))
        self.assertIsNotNone(tag_pattern.fullmatch("v2.64.3-rc.1"))
        self.assertIsNone(tag_pattern.fullmatch("v2.56.0-fork.9"))
        self.assertIn('"git", "diff", "--name-only"', release_gate)
        self.assertIn('["git", "ls-files"]', release_gate)
        self.assertIn("    permissions:\n      actions: read\n      contents: read\n", release)
        final = text[text.index("  build:\n"):]
        self.assertIn("name: Build & Test", final)
        self.assertIn("needs: combination", final)
        self.assertIn(":app:assembleArmsoloDebug", final)
        self.assertNotIn(":app:assembleArmsoloDebug", text[:text.index("  build:\n")])

    def test_release_gate_ignores_codeql_but_requires_exact_push_runs(self):
        release = (ROOT / ".github/workflows/android-release.yml").read_text(encoding="utf-8")
        release_gate = release.split("      - name: Verify exact-SHA CI and security checks\n", 1)[1].split(
            "      # Robolectric", 1
        )[0]
        script = textwrap.dedent(release_gate.split("python3 - <<'PY'\n", 1)[1].split("\n          PY", 1)[0])
        sha = "a" * 40
        changed = [".github/workflows/source-security.yml", ".github/scripts/test_ci_layers.py"]

        class Response:
            status = 200

            def __init__(self, payload):
                self.payload = json.dumps(payload).encode()

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self):
                return self.payload

        def run_gate(changed_paths, runs):
            class Opener:
                def open(self, request, timeout):
                    if timeout != 20:
                        raise AssertionError(timeout)
                    return Response({"total_count": len(runs), "workflow_runs": runs})

            def git_output(command, **kwargs):
                if command[1] == "describe":
                    return "v2.0.0"
                if command[1] == "diff":
                    return "\n".join(changed_paths)
                raise AssertionError(command)

            with patch.dict(os.environ, {
                "GITHUB_REPOSITORY": "dufuwuxin/Aharou", "GITHUB_SHA": sha, "GH_TOKEN": "fixture",
            }), patch("urllib.request.build_opener", return_value=Opener()), patch(
                "subprocess.check_output", side_effect=git_output
            ), patch("builtins.print") as printed:
                try:
                    exec(compile(script, "<release-gate>", "exec"), {})
                except SystemExit as error:
                    result = error.code
                else:
                    result = None
            return result, [call.args[0] for call in printed.call_args_list]

        def run(name, conclusion="success", run_sha=sha):
            return {
                "name": name, "event": "push", "head_sha": run_sha, "status": "completed",
                "conclusion": conclusion, "id": 1,
            }

        successful_other_gates = [run("CI"), run("Source Security"), run("Workflow lint")]
        for codeql_runs in ([run("CodeQL Advanced", "failure")], []):
            with self.subTest(codeql_runs=bool(codeql_runs)):
                result, output = run_gate(changed, successful_other_gates + codeql_runs)
                self.assertIsNone(result)
                if codeql_runs:
                    self.assertIn(
                        f"CodeQL Advanced: completed/failure run=1 sha={sha}", output
                    )
                else:
                    self.assertFalse(any(line.startswith("CodeQL Advanced:") for line in output))

        result, _ = run_gate(
            changed, [run("CI", "failure"), run("CodeQL Advanced", "failure"),
                      run("Source Security"), run("Workflow lint")]
        )
        self.assertIn("CI: completed/failure", result)

        result, _ = run_gate(
            changed, [run("CI", run_sha="b" * 40), run("CodeQL Advanced", "failure"),
                      run("Source Security"), run("Workflow lint")]
        )
        self.assertIn("CI: missing exact-SHA push run", result)

        for name in ("Source Security", "Workflow lint"):
            other = "Workflow lint" if name == "Source Security" else "Source Security"
            success = [run("CI"), run(other)]
            for state in ("missing", "failure", "wrong SHA"):
                with self.subTest(name=name, state=state):
                    runs = success
                    if state == "failure":
                        runs = success + [run(name, "failure")]
                    elif state == "wrong SHA":
                        runs = success + [run(name, run_sha="b" * 40)]
                    result, _ = run_gate(changed, runs)
                    expected = (
                        f"{name}: completed/failure"
                        if state == "failure" else f"{name}: missing exact-SHA push run"
                    )
                    self.assertIn(expected, result)

            result, _ = run_gate([], [run("CI"), run(name, "failure")])
            self.assertIn(f"{name}: completed/failure", result)

    def test_clear_reports_does_not_follow_symlink_parent(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-clear-") as folder:
            root = Path(folder)
            outside = root / "outside"
            outside.mkdir()
            outside_report = outside / "TEST-external.xml"
            outside_report.write_text("external", encoding="utf-8")
            parent_link = root / "reports-link"
            parent_link.symlink_to(outside, target_is_directory=True)
            with self.assertRaises(OSError):
                groups._clear_reports(parent_link)
            self.assertTrue(outside_report.exists())

            reports = root / "reports"
            reports.mkdir()
            child_link = reports / "TEST-linked.xml"
            child_link.symlink_to(outside_report)
            regular = reports / "TEST-local.xml"
            regular.write_text("local", encoding="utf-8")
            groups._clear_reports(reports)
            self.assertTrue(outside_report.exists())
            self.assertFalse(child_link.exists())
            self.assertFalse(regular.exists())

    def test_ensure_directory_does_not_follow_symlink_parent(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-mkdir-") as folder:
            root = Path(folder)
            outside = root / "outside"
            outside.mkdir()
            parent_link = root / "ciGroups"
            parent_link.symlink_to(outside, target_is_directory=True)
            with self.assertRaises(FileExistsError):
                groups._ensure_directory(root, Path("ciGroups/agent"))
            self.assertFalse((outside / "agent").exists())
            groups._ensure_directory(root, Path("new/agent"))
            self.assertTrue((root / "new/agent").is_dir())

    def test_ensure_directory_accepts_concurrent_directory_creation(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-mkdir-race-") as folder:
            root = Path(folder)
            original_mkdir = os.mkdir

            def create_then_raise(path, mode=0o777, *, dir_fd=None):
                if path == "raced" and dir_fd is not None:
                    original_mkdir(path, mode, dir_fd=dir_fd)
                    raise FileExistsError(path)
                return original_mkdir(path, mode, dir_fd=dir_fd)

            with patch.object(groups.os, "mkdir", side_effect=create_then_raise):
                groups._ensure_directory(root, Path("raced/child"))
            self.assertTrue((root / "raced/child").is_dir())

    def test_ensure_directory_rejects_existing_non_directory(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-mkdir-file-") as folder:
            root = Path(folder)
            (root / "reports").touch()
            with self.assertRaises(FileExistsError):
                groups._ensure_directory(root, Path("reports/child"))
            self.assertFalse((root / "reports/child").exists())

    def test_open_directory_rejects_absolute_relative_path(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-absolute-open-") as folder:
            fd = None
            try:
                with self.assertRaisesRegex(ValueError, "unsafe report directory"):
                    fd = groups._open_directory(Path(folder), Path("/etc"))
            finally:
                if fd is not None:
                    os.close(fd)

    def test_ensure_directory_rejects_absolute_relative_path(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-absolute-mkdir-") as folder:
            root = Path(folder) / "root"
            root.mkdir()
            outside = Path(folder) / "outside" / "child"
            with self.assertRaisesRegex(ValueError, "unsafe report directory"):
                groups._ensure_directory(root, outside)
            self.assertFalse(outside.exists())

    def test_report_copy_rejects_root_ancestor_swap_after_resolve(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-root-swap-") as folder:
            base = Path(folder)
            top = base / "top"
            root = top / "repo"
            (root / "archive").mkdir(parents=True)
            outside = base / "outside"
            (outside / "repo" / "archive").mkdir(parents=True)
            (outside / "repo" / "source.xml").write_text("FOREIGN", encoding="utf-8")
            source = root / "source.xml"
            source.write_text("LOCAL", encoding="utf-8")
            destination = root / "archive" / "TEST-source.xml"
            moved_top = base / "top-moved"
            original_resolve = Path.resolve
            original_open = os.open
            opened_sources = []
            swapped = False

            def resolve_then_swap(path, *args, **kwargs):
                nonlocal swapped
                resolved = original_resolve(path, *args, **kwargs)
                if path == root and not swapped:
                    top.rename(moved_top)
                    top.symlink_to(outside, target_is_directory=True)
                    swapped = True
                return resolved

            def record_open(path, *args, **kwargs):
                if path == source.name and kwargs.get("dir_fd") is not None:
                    opened_sources.append(path)
                return original_open(path, *args, **kwargs)

            with patch.object(groups.os, "open", side_effect=record_open):
                with patch.object(Path, "resolve", new=resolve_then_swap):
                    with self.assertRaises(OSError):
                        groups._copy_report(root, source, destination)
            self.assertTrue(swapped)
            self.assertEqual(opened_sources, [])
            self.assertFalse((outside / "repo" / "archive" / "TEST-source.xml").exists())
            self.assertEqual((outside / "repo" / "source.xml").read_text(encoding="utf-8"), "FOREIGN")

    def test_ensure_directory_uses_private_permissions(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-private-mkdir-") as folder:
            root = Path(folder)
            old_umask = os.umask(0)
            try:
                groups._ensure_directory(root, Path("reports"))
            finally:
                os.umask(old_umask)
            self.assertEqual(stat.S_IMODE((root / "reports").stat().st_mode), 0o700)
            (root / "reports").chmod(0o755)
            groups._ensure_directory(root, Path("reports"))
            self.assertEqual(stat.S_IMODE((root / "reports").stat().st_mode), 0o700)

    def test_report_copy_uses_private_permissions(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-private-copy-") as folder:
            root = Path(folder)
            source = root / "source.xml"
            source.write_text("<testsuite/>", encoding="utf-8")
            archive = root / "archive"
            archive.mkdir(mode=0o700)
            destination = archive / "TEST-source.xml"
            old_umask = os.umask(0)
            try:
                groups._copy_report(root, source, destination)
            finally:
                os.umask(old_umask)
            self.assertEqual(stat.S_IMODE(destination.stat().st_mode), 0o600)

    def test_report_copy_rejects_symlink_source_and_destination(self):
        with tempfile.TemporaryDirectory(prefix="ci-report-copy-") as folder:
            root = Path(folder)
            source = root / "source.xml"
            source.write_text("<testsuite/>", encoding="utf-8")
            archive = root / "archive"
            archive.mkdir()
            destination = archive / "TEST-source.xml"
            groups._copy_report(root, source, destination)
            self.assertEqual(destination.read_text(encoding="utf-8"), "<testsuite/>")

            outside = root / "outside.xml"
            outside.write_text("secret", encoding="utf-8")
            source_link = root / "source-link.xml"
            source_link.symlink_to(outside)
            with self.assertRaises(OSError):
                groups._copy_report(root, source_link, archive / "TEST-link.xml")

            hardlink_target = root / "hardlink-target.xml"
            hardlink_target.write_text("secret", encoding="utf-8")
            source_hardlink = root / "source-hardlink.xml"
            source_hardlink.hardlink_to(hardlink_target)
            try:
                with self.assertRaisesRegex(ValueError, "standalone regular file"):
                    groups._copy_report(root, source_hardlink, archive / "TEST-hardlink.xml")
            finally:
                source_hardlink.unlink(missing_ok=True)
                hardlink_target.unlink(missing_ok=True)
            destination_link = archive / "TEST-destination-link.xml"
            destination_link.symlink_to(outside)
            with self.assertRaises(OSError):
                groups._copy_report(root, source, destination_link)
            destination_hardlink_victim = root / "destination-hardlink-victim.xml"
            destination_hardlink_victim.write_text("protected", encoding="utf-8")
            destination_hardlink = archive / "TEST-destination-hardlink.xml"
            destination_hardlink.hardlink_to(destination_hardlink_victim)
            try:
                with self.assertRaises(FileExistsError):
                    groups._copy_report(root, source, destination_hardlink)
                self.assertEqual(destination_hardlink_victim.read_text(encoding="utf-8"), "protected")
            finally:
                destination_hardlink.unlink(missing_ok=True)
                destination_hardlink_victim.unlink(missing_ok=True)
            self.assertEqual(outside.read_text(encoding="utf-8"), "secret")
            fifo = archive / "TEST-fifo.xml"
            os.mkfifo(fifo)
            with self.assertRaises(OSError):
                groups._copy_report(root, source, fifo)
            source_fifo = root / "TEST-source-fifo.xml"
            os.mkfifo(source_fifo)
            fifo_destination = archive / "TEST-source-fifo.xml"
            with self.assertRaisesRegex(ValueError, "standalone regular file"):
                groups._copy_report(root, source_fifo, fifo_destination)
            self.assertFalse(fifo_destination.exists())
            with self.assertRaisesRegex(ValueError, "standalone regular file"):
                groups.report_classes(root)
            hardlink_reports = root / "hardlink-reports"
            hardlink_reports.mkdir()
            valid_external = root / "valid-external.xml"
            valid_external.write_text(
                "<testsuite tests='1'><testcase classname='External' name='fake'/></testsuite>",
                encoding="utf-8",
            )
            hardlinked_report = hardlink_reports / "TEST-external.xml"
            hardlinked_report.hardlink_to(valid_external)
            try:
                with self.assertRaisesRegex(ValueError, "standalone regular file"):
                    groups.report_classes(hardlink_reports)
            finally:
                hardlinked_report.unlink(missing_ok=True)
                valid_external.unlink(missing_ok=True)
            outside_directory = root / "outside-directory"
            outside_directory.mkdir()
            external_report = outside_directory / "TEST-external.xml"
            external_report.write_text(
                "<testsuite tests='1'><testcase classname='Fake' name='fake'/></testsuite>",
                encoding="utf-8",
            )
            source_parent_link = root / "report-parent-link"
            source_parent_link.symlink_to(outside_directory, target_is_directory=True)
            with self.assertRaises(OSError):
                groups._copy_report(root, source_parent_link / "TEST-external.xml", archive / "TEST-parent-source.xml")
            with self.assertRaises(OSError):
                groups.report_classes(source_parent_link)
            report_directory = root / "report-directory"
            report_directory.mkdir()
            (report_directory / external_report.name).symlink_to(external_report)
            with self.assertRaises(OSError):
                groups.report_classes(report_directory)
            destination_parent_link = root / "archive-parent-link"
            destination_parent_link.symlink_to(outside_directory, target_is_directory=True)
            with self.assertRaises(OSError):
                groups._copy_report(root, source, destination_parent_link / "TEST-parent-destination.xml")
            self.assertFalse((outside_directory / "TEST-parent-destination.xml").exists())
            self.assertEqual(outside.read_text(encoding="utf-8"), "secret")


class SourceSecurityGateContractTests(unittest.TestCase):
    def test_bearer_findings_require_exact_fingerprint_validation(self):
        workflow = (ROOT / ".github/workflows/source-security.yml").read_text(encoding="utf-8")
        self.assertIn("exit-code: 0", workflow)
        self.assertIn("check_bearer_sarif.py", workflow)
        self.assertIn("--self-test", workflow)
        self.assertLess(workflow.index("uses: Bearer/bearer-action@"), workflow.rindex("check_bearer_sarif.py"))
        bearer_sarif_gate.self_test()


if __name__ == "__main__":
    if sys.argv[1:] == ["--precaution-native"]:
        check_precaution_native_format()
    else:
        unittest.main()
