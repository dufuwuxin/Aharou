import unittest
from pathlib import Path

WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/semgrep.yml"


class SemgrepNoAccountTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = "\n".join(
            line for line in WORKFLOW.read_text().splitlines()
            if not line.lstrip().startswith("#")
        )

    def test_public_rules_need_no_app_account(self):
        self.assertRegex(self.workflow, r"(?m)^          config: p/ci$")
        self.assertNotRegex(self.workflow, r"publishToken:|secrets\.|SEMGREP_APP_TOKEN")

    def test_original_scanner_pin_is_kept(self):
        self.assertIn(
            "      - uses: returntocorp/semgrep-action@"
            "fcd5ab7459e8d91cb1777481980d1b18b4fc6735\n        with:",
            self.workflow,
        )

    def test_sarif_generation_and_github_upload_are_kept(self):
        self.assertIn('          generateSarif: "1"', self.workflow)
        self.assertIn(
            "        uses: github/codeql-action/upload-sarif@"
            "536ab0cf61cdc964bbc218ac93b5274e7c297b2c",
            self.workflow,
        )
        self.assertIn("          sarif_file: semgrep.sarif", self.workflow)
        self.assertIn("      security-events: write", self.workflow)
        self.assertIn(
            "        if: always() && hashFiles('semgrep.sarif') != ''",
            self.workflow,
        )

    def test_failures_cannot_be_masked_or_scan_skipped(self):
        self.assertNotRegex(
            self.workflow, r"(?m)^\s+(?:continue-on-error|auditOn|run):"
        )
        conditions = [
            line.strip() for line in self.workflow.splitlines()
            if line.strip().startswith("if:")
        ]
        self.assertEqual(
            ["if: always() && hashFiles('semgrep.sarif') != ''"], conditions
        )
        gate = (WORKFLOW.parent / "workflow-lint.yml").read_text()
        self.assertIn("      - '.github/scripts/test_semgrep_no_account.py'", gate)
        self.assertIn("          python3 .github/scripts/test_semgrep_no_account.py", gate)


if __name__ == "__main__":
    unittest.main()
