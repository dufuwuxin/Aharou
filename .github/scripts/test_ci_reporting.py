"""Offline reporting contracts; no Gradle, network, or YAML dependency."""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DORNY = "dorny/test-reporter@cfe4f467e06cc05e761e95598cef167f4cdde525"

def steps(text):
    # shortcut: inspect block-style workflow steps only; use a YAML parser if syntax changes.
    return re.findall(r"(?ms)^      - (?:name|uses):.*?(?=^      - |^  \S|\Z)", text)

def summary(test, text):
    test.assertIn(DORNY, text)
    test.assertRegex(text, r"(?m)^\s*use-actions-summary:\s*['\"]?true['\"]?\s*$")

def read_only(test, text):
    permissions = re.findall(r"(?m)^( *)permissions:\n((?:\1  [\w-]+:[^\n]*\n)+)", text)
    test.assertTrue(permissions, "Explicit read-only permissions required")
    test.assertNotRegex(text, r"(?m)^ *permissions: +\S")
    for _, block in permissions:
        test.assertEqual(dict(re.findall(r"([\w-]+):\s*([\w-]+)", block)), {"contents": "read"})

class CiReportingTest(unittest.TestCase):
    def workflow(self, name):
        text = (ROOT / ".github/workflows" / name).read_text(encoding="utf-8")
        return re.sub(r"(?m)^\s*#.*\n", "", text)

    def test_ci_reporting_is_summary_only_and_reports_do_not_overlap(self):
        text = self.workflow("ci.yml")
        producers = re.findall(r"(?ms)^  dependency-submission:\n.*?(?=^  [\w-]+:\n|\Z)", text)
        self.assertEqual(len(producers), 1)
        producer = producers[0]
        self.assertIn("    if: github.event_name == 'push' && github.ref == 'refs/heads/main'\n", producer)
        self.assertEqual(
            re.findall(r"(?ms)^    permissions:\n(.*?)(?=^    \S|\Z)", producer),
            ["      contents: write\n"],
        )
        read_only(self, text.replace(producer, "", 1))
        reports = [step for step in steps(text) if "dorny/test-reporter@" in step]
        self.assertTrue(reports, "JUnit reporting missing")
        for step in reports:
            summary(self, step)
            self.assertIn("reporter: java-junit", step)
            if "matrix.report" in step:
                self.assertIn("matrix.report != ''", step)
            if "app/android/build/test-results" in step:
                paths = re.search(r"(?m)^\s*path: (.+)$", step)[1].split(",")
                self.assertEqual(set(paths), {"app/android/build/test-results/ciGroups/*/TEST-*.xml", "app/core-agent/build/test-results/test/TEST-*.xml"})
        self.assertTrue(any("matrix.report" in step for step in reports))
        self.assertTrue(any("app/android/build/test-results" in step for step in reports))

    def test_junit_reports_keep_leaf_failures_and_bound_summaries(self):
        pattern = r"(?ms)python3 - <<'PYEOF'\n(.*?)^          PYEOF$"
        ci = self.workflow("ci.yml")
        foundation, app = re.findall(pattern, ci)
        downstream = self.workflow("ci-failure-report.yml")
        self.assertEqual(downstream.count("if: github.event.repository.has_issues"), 2)
        report, = re.findall(pattern, downstream)
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            env = dict(REPORT_DIR="app/core-agent/build/test-results/test", GITHUB_OUTPUT="outputs",
                       GITHUB_STEP_SUMMARY="summary", RUN_ID="1", GITHUB_RUN_ID="2",
                       COMMIT_SHA="a" * 40, BRANCH="main", REPO="fixture/repo", RUN_URL="fixture")
            leaf = '<testcase classname="App" name="leaf"><failure/></testcase>'
            error = '<testcase classname="App" name="combined"><error>trace</error></testcase>'
            core = '<testcase classname="Core" name="core"><failure message="broken"/></testcase>'
            large = ''.join(f'<testcase classname="App" name="case{i}"><failure>{"x" * 2000}</failure></testcase>'
                            for i in range(300))
            for directory, cases in (
                (env["REPORT_DIR"], core),
                ("app/android/build/test-results/ciGroups/editor", leaf + large),
                ("app/android/build/test-results/testArmsoloDebugUnitTest", leaf + error),
                ("ci-artifacts/feature-group-results/editor", leaf + large),
                ("ci-artifacts/foundation-core-agent", core),
                ("ci-artifacts/failed-combined-results/app/android/build/test-results/testArmsoloDebugUnitTest", leaf),
                ("ci-artifacts/failed-combined-results/app/core-agent/build/test-results/test", core + leaf),
                ("ci-artifacts/unit-test-results/android/build/test-results/testArmsoloDebugUnitTest", leaf),
                ("ci-artifacts/unit-test-results/core-agent/build/test-results/test", core + leaf),
            ):
                path = root / directory / "TEST-fixture.xml"
                path.parent.mkdir(parents=True)
                path.write_text(f"<testsuite>{cases}</testsuite>", encoding="utf-8")
            for script in (foundation, app, report):
                with self.subTest(script=script.splitlines()[0]):
                    (root / "summary").write_text("")
                    subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(script)], cwd=root,
                                   env=env, check=True, stdout=subprocess.DEVNULL, timeout=10)
                    summary_text = (root / "summary").read_text()
                    self.assertLess(len(summary_text.encode()), 1024 * 1024)
                    if script == foundation:
                        self.assertIn("Core.core", summary_text)
                        continue
                    doc = json.loads((root / "failure-report.json").read_text())
                    expected = ["leaf", "core"] + [f"case{i}" for i in range(300)]
                    expected.append("combined" if script == app else "leaf")
                    self.assertEqual(doc["total_failures"], len(expected))
                    self.assertCountEqual([f["test"] for f in doc["failures"]], expected)
                    self.assertIn(str(len(expected)), summary_text)
                    if script == report:
                        self.assertLessEqual((root / "issue-body.md").stat().st_size, 65536)

            upload, = [s for s in steps(ci) if "name: failed-combined-results" in s]
            self.assertIn("if: failure() && steps.combined_regression.outcome == 'failure'", upload)
            self.assertIn("pattern: '*result*'", downstream)
            with tempfile.TemporaryDirectory() as combined_folder:
                top = Path(combined_folder)
                for directory in ("app/android/build/test-results/testArmsoloDebugUnitTest", env["REPORT_DIR"]):
                    self.assertIn(f"{directory}/TEST-*.xml", upload)
                    dest = top / "ci-artifacts/failed-combined-results" / directory
                    dest.mkdir(parents=True)
                    cases = error if directory.startswith("app/android/") else '<testcase name="ok"/>'
                    (dest / "TEST-combined.xml").write_text(f"<testsuite>{cases}</testsuite>")
                subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(report)], cwd=top,
                               env=env, check=True, stdout=subprocess.DEVNULL, timeout=10)
                result = json.loads((top / "failure-report.json").read_text())
                self.assertEqual([f["test"] for f in result["failures"]], ["combined"])

    def test_app_report_distinguishes_missing_junit_from_real_zero_failures(self):
        pattern = r"(?ms)python3 - <<'PYEOF'\n(.*?)^          PYEOF$"
        _, app = re.findall(pattern, self.workflow("ci.yml"))
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            env = dict(os.environ, GITHUB_STEP_SUMMARY="summary", COMBINED_REGRESSION_OUTCOME="failure")
            subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(app)], cwd=root,
                           env=env, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            report = json.loads((root / "failure-report.json").read_text())
            self.assertEqual(report["status"], "no_junit_evidence")
            self.assertEqual(report["total_failures"], 0)
            self.assertEqual(report["failures"], [])
            self.assertEqual(report["test_step_outcome"], "failure")
            self.assertIn("No JUnit test evidence", (root / "summary").read_text())
            self.assertNotIn("0 test failures", (root / "summary").read_text())

            core = root / "app/core-agent/build/test-results/test/TEST-core.xml"
            core.parent.mkdir(parents=True)
            core.write_text('<testsuite tests="1"><testcase classname="Core" name="ok"/></testsuite>', encoding="utf-8")
            (root / "summary").write_text("")
            subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(app)], cwd=root,
                           env=env, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            report = json.loads((root / "failure-report.json").read_text())
            self.assertEqual(report["status"], "no_junit_evidence")
            self.assertEqual(report["app_testcases"], 0)
            self.assertEqual(report["testcases"], 1)
            self.assertNotIn("0 test failures", (root / "summary").read_text())

            xml = root / "app/android/build/test-results/testArmsoloDebugUnitTest/TEST-fixture.xml"
            xml.parent.mkdir(parents=True)
            xml.write_text('<testsuite tests="1" skipped="1"><testcase classname="App" name="skip"><skipped/></testcase></testsuite>', encoding="utf-8")
            (root / "summary").write_text("")
            subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(app)], cwd=root,
                           env=env, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            report = json.loads((root / "failure-report.json").read_text())
            self.assertEqual(report["status"], "no_junit_evidence")
            self.assertEqual(report["app_testcases"], 1)
            self.assertEqual(report["app_executed_testcases"], 0)
            self.assertEqual(report["app_skipped_testcases"], 1)
            self.assertNotIn("0 test failures", (root / "summary").read_text())

            xml.write_text('<testsuite tests="1"><testcase classname="Core" name="ok"/></testsuite>', encoding="utf-8")
            env["COMBINED_REGRESSION_OUTCOME"] = "success"
            (root / "summary").write_text("")
            subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(app)], cwd=root,
                           env=env, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            report = json.loads((root / "failure-report.json").read_text())
            self.assertEqual(report["status"], "real_test_results")
            self.assertEqual(report["total_failures"], 0)
            self.assertEqual(report["failures"], [])
            self.assertEqual(report["test_step_outcome"], "success")
            self.assertIn("0 test failures", (root / "summary").read_text())

            xml.write_text('<testsuite tests="1"><testcase classname="Core" name="broken"><failure message="broken"/></testcase></testsuite>', encoding="utf-8")
            env["COMBINED_REGRESSION_OUTCOME"] = "failure"
            (root / "summary").write_text("")
            subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(app)], cwd=root,
                           env=env, check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            report = json.loads((root / "failure-report.json").read_text())
            self.assertEqual(report["status"], "real_test_results")
            self.assertEqual(report["total_failures"], 1)
            self.assertEqual([item["test"] for item in report["failures"]], ["broken"])

            xml.write_text("<testsuite>", encoding="utf-8")
            malformed = subprocess.run([sys.executable, "-IB", "-c", textwrap.dedent(app)], cwd=root,
                                       env=env, check=False, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
            self.assertNotEqual(malformed.returncode, 0)
            self.assertIn("Invalid JUnit XML", malformed.stderr.decode())

    def test_docs_is_independent_read_only_and_retains_failures(self):
        text = self.workflow("docs-quality.yml")
        read_only(self, text)
        self.assertNotIn("continue-on-error:", text)
        self.assertNotIn("pull_request_target:", text)
        self.assertNotRegex(re.sub(r"secrets(?:\.GITHUB_TOKEN|\[['\"]GITHUB_TOKEN['\"]\])", "", text), r"\bsecrets\b")
        for event in ("push", "pull_request"):
            body = re.search(rf"(?ms)^  {event}:\n(.*?)(?=^\S|^  \S|\Z)", text)
            self.assertIsNotNone(body, event)
            self.assertRegex(body[1], r"branches:\s*\[\s*main\s*\]")
            paths = re.findall(r"(?m)^      - ['\"]?([^'\"\n]+)['\"]?\s*$", body[1])
            self.assertIn(".github/docs-site/**", paths)
            self.assertIn(".github/workflows/docs-quality.yml", paths)
            self.assertLessEqual(set(paths), {".github/docs-site/**", "docs/**", ".github/workflows/docs-quality.yml"})
            self.assertNotIn("paths-ignore:", body[1])
        lighthouse = [step for step in steps(text) if "foo-software/lighthouse-check-action@" in step]
        self.assertEqual(len(lighthouse), 1)
        self.assertIn("foo-software/lighthouse-check-action@a80267da2e0244b8a2e457a8575fc47590615852", lighthouse[0])
        self.assertRegex(lighthouse[0], r"http://127\.0\.0\.1:\d+/Aharou/?")
        self.assertEqual(set(re.findall(r"https?://([^/:\s'\"]+)", text)), {"127.0.0.1"})
        uploads = [step for step in steps(text) if "actions/upload-artifact@" in step]
        self.assertTrue(uploads, "Lighthouse report artifact missing")
        for step in uploads:
            self.assertRegex(step, r"(?m)^\s*if:\s*always\(\)\s*$")
            self.assertRegex(step, r"(?i)lighthouse|resultsPath")

    def test_summary_false_is_rejected_without_copying_workflows(self):
        text = f"uses: {DORNY}\nuse-actions-summary: true\n"
        summary(self, text)
        with self.assertRaises(AssertionError):
            summary(self, text.replace("summary: true", "summary: false"))

    def test_codebase_summarizer_import_is_adapted_for_node_26(self):
        text = self.workflow("codebase-summary.yml")
        pattern = (
            r"(?ms)^      - name: Prepare summarizer for Node 26\n"
            r"        working-directory: summary-tool\n"
            r"        run: \|\n          node <<'NODE'\n(.*?)^          NODE$"
        )
        script, = re.findall(pattern, text)
        node = shutil.which("node")
        self.assertIsNotNone(node, "Node.js is required for the JSON import regression")
        old_import = "import packageData from './package.json' assert { type: 'json' };"
        new_import = "import packageData from './package.json' with { type: 'json' };"
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / "package.json").write_text(
                json.dumps({"name": "fixture", "type": "module"}), encoding="utf-8",
            )
            module = root / "index.js"
            module.write_text(
                f"{old_import}\nif (packageData.name !== 'fixture') throw new Error('wrong package');\n",
                encoding="utf-8",
            )
            patched = subprocess.run(
                [node, "-e", textwrap.dedent(script)], cwd=root, text=True,
                capture_output=True, check=False, timeout=10,
            )
            self.assertEqual(patched.returncode, 0, patched.stderr)
            self.assertIn(new_import, module.read_text(encoding="utf-8"))
            self.assertNotIn(old_import, module.read_text(encoding="utf-8"))
            checked = subprocess.run(
                [node, "--check", str(module)], cwd=root, text=True,
                capture_output=True, check=False, timeout=10,
            )
            self.assertEqual(checked.returncode, 0, checked.stderr)
            executed = subprocess.run(
                [node, str(module)], cwd=root, text=True,
                capture_output=True, check=False, timeout=10,
            )
            self.assertEqual(executed.returncode, 0, executed.stderr)
            module.write_text("export const changed = true;\n", encoding="utf-8")
            drifted = subprocess.run(
                [node, "-e", textwrap.dedent(script)], cwd=root, text=True,
                capture_output=True, check=False, timeout=10,
            )
            self.assertNotEqual(drifted.returncode, 0)
            self.assertIn("Pinned summarizer JSON import changed", drifted.stderr)
            self.assertEqual(module.read_text(encoding="utf-8"), "export const changed = true;\n")

if __name__ == "__main__":
    unittest.main()
