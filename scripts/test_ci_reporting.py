"""Offline reporting contracts; no Gradle, network, or YAML dependency."""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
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
        read_only(self, text)
        reports = [step for step in steps(text) if "dorny/test-reporter@" in step]
        self.assertTrue(reports, "JUnit reporting missing")
        for step in reports:
            summary(self, step)
            self.assertIn("reporter: java-junit", step)
            if "matrix.report" in step:
                self.assertIn("matrix.report != ''", step)
            if "app/build/test-results" in step:
                paths = re.search(r"(?m)^\s*path: (.+)$", step)[1].split(",")
                self.assertEqual(set(paths), {"app/build/test-results/ciGroups/*/TEST-*.xml", "core-agent/build/test-results/test/TEST-*.xml"})
        self.assertTrue(any("matrix.report" in step for step in reports))
        self.assertTrue(any("app/build/test-results" in step for step in reports))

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
            self.assertIn("docs-site/**", paths)
            self.assertIn(".github/workflows/docs-quality.yml", paths)
            self.assertLessEqual(set(paths), {"docs-site/**", "docs/**", ".github/workflows/docs-quality.yml"})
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

if __name__ == "__main__":
    unittest.main()
