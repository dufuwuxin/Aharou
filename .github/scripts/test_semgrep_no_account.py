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
        jobs = cls.workflow.split("jobs:\n", 1)[1]
        cls.job_names = [
            line.strip() for line in jobs.splitlines()
            if line.startswith("  ") and not line.startswith("   ") and line.endswith(":")
        ]
        cls.scan_job, cls.upload_job = jobs.split("  upload-sarif:\n", 1)
        cls.upload_header = cls.upload_job.split("    steps:\n", 1)[0]

    def test_public_cli_scan_needs_no_app_account(self):
        self.assertEqual(self.job_names, ["semgrep:", "upload-sarif:"])
        self.assertIn(
            "      image: semgrep/semgrep:1.189.0@sha256:"
            "2408c330d17e5454690bb878ecbe48161ca20dca131c763128f0dc4b01e27d40",
            self.scan_job,
        )
        self.assertIn(
            "      - uses: actions/checkout@"
            "3d3c42e5aac5ba805825da76410c181273ba90b1",
            self.scan_job,
        )
        self.assertIn("          persist-credentials: false", self.scan_job)
        self.assertIn("      contents: read", self.scan_job)
        self.assertEqual(
            self.scan_job.split("    permissions:\n", 1)[1].split("    name:", 1)[0],
            "      contents: read\n",
        )
        self.assertNotIn("security-events: write", self.scan_job)
        self.assertNotIn("actions: read", self.scan_job)
        self.assertNotRegex(
            self.scan_job,
            r"(?i)github\.token|secrets\.GITHUB_TOKEN|GITHUB_TOKEN",
        )
        self.assertIn(
            "      - run: semgrep scan --config p/ci --error --sarif "
            "--sarif-output=semgrep.sarif",
            self.scan_job,
        )
        self.assertNotRegex(
            self.workflow,
            r"semgrep-action|\bsemgrep ci\b|publishToken:|secrets\.|SEMGREP_APP_TOKEN",
        )

    def test_sarif_generation_and_github_upload_are_kept(self):
        self.assertIn(
            "        uses: github/codeql-action/upload-sarif@"
            "536ab0cf61cdc964bbc218ac93b5274e7c297b2c",
            self.upload_job,
        )
        self.assertIn("          sarif_file: semgrep.sarif", self.upload_job)
        self.assertIn("      security-events: write", self.upload_job)
        self.assertNotIn("security-events: write", self.scan_job)
        self.assertIn("      actions: read", self.upload_job)
        self.assertEqual(
            self.upload_job.split("    permissions:\n", 1)[1].split("    steps:\n", 1)[0],
            "      actions: read\n      contents: read\n      security-events: write\n",
        )
        self.assertNotIn("actions: read", self.scan_job)
        self.assertIn("needs: semgrep", self.upload_job)
        self.assertEqual(
            self.upload_header,
            "    name: Upload SARIF\n"
            "    if: always()\n"
            "    needs: semgrep\n"
            "    runs-on: ubuntu-latest\n"
            "    permissions:\n"
            "      actions: read\n"
            "      contents: read\n"
            "      security-events: write\n",
        )
        self.assertIn(
            "      - name: Preserve SARIF without write permission\n"
            "        if: always() && hashFiles('semgrep.sarif') != ''\n"
            "        uses: actions/upload-artifact@"
            "cf430e030ddbb5b0abf93d22962f4752f3646cd9 # v7.0.2\n"
            "        with:\n"
            "          name: semgrep-sarif\n"
            "          path: semgrep.sarif\n"
            "          if-no-files-found: error\n",
            self.scan_job,
        )
        self.assertEqual(
            self.upload_job.split("      - name: Download SARIF artifact\n", 1)[1].split(
                "      - name: Upload SARIF file\n", 1
            )[0],
            "        uses: actions/download-artifact@"
            "9000827ccba6bdab643e8b6fd33ac0654aef8333 # v8.0.2\n"
            "        with:\n"
            "          name: semgrep-sarif\n\n",
        )
        self.assertIn("      security-events: write", self.upload_job)
        upload_step = self.upload_job.split("      - name: Upload SARIF file\n", 1)[1]
        self.assertEqual(
            upload_step,
            "        uses: github/codeql-action/upload-sarif@"
            "536ab0cf61cdc964bbc218ac93b5274e7c297b2c # v4.39.7\n"
            "        with:\n"
            "          sarif_file: semgrep.sarif\n"
            "        if: always() && hashFiles('semgrep.sarif') != ''",
        )

    def test_failures_cannot_be_masked_or_scan_skipped(self):
        self.assertNotRegex(
            self.workflow, r"(?m)^\s+(?:continue-on-error|auditOn):"
        )
        commands = [
            line.strip() for line in self.workflow.splitlines()
            if line.strip().startswith("- run:")
        ]
        self.assertEqual(
            commands,
            ["- run: semgrep scan --config p/ci --error --sarif --sarif-output=semgrep.sarif"],
        )
        conditions = [
            line.strip() for line in self.workflow.splitlines()
            if line.strip().startswith("if:")
        ]
        self.assertEqual(
            [
                "if: always() && hashFiles('semgrep.sarif') != ''",
                "if: always()",
                "if: always() && hashFiles('semgrep.sarif') != ''",
            ],
            conditions,
        )
        gate = (WORKFLOW.parent / "workflow-lint.yml").read_text()
        self.assertIn("      - '.github/scripts/test_semgrep_no_account.py'", gate)
        self.assertIn("          python3 .github/scripts/test_semgrep_no_account.py", gate)


if __name__ == "__main__":
    unittest.main()
