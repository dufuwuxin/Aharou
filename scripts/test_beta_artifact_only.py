"""Source contracts for the retired Beta pipeline and retained release gates."""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
WORKFLOWS = ROOT / ".github/workflows"


def beta_builds(source: str) -> bool:
    active = "\n".join(line for line in source.splitlines() if not line.lstrip().startswith("#"))
    return bool(re.search(r"assemble\w*Beta|gh\s+release\s+\w+\s+beta-latest|Aharou-beta-", active))


class FormalReleaseOnlyTest(unittest.TestCase):
    def test_beta_workflow_is_retired(self) -> None:
        self.assertFalse((WORKFLOWS / "beta.yml").exists())
        for path in WORKFLOWS.glob("*.yml"):
            with self.subTest(workflow=path.name):
                self.assertFalse(beta_builds(path.read_text(encoding="utf-8")))

    def test_ci_keeps_debug_build_and_unit_tests(self) -> None:
        source = (WORKFLOWS / "ci.yml").read_text(encoding="utf-8")
        self.assertIn(":app:assembleArmsoloDebug", source)
        self.assertIn(":app:testArmsoloDebugUnitTest", source)
        for check in ("check_migrations.py", "check_skills.py", "check_architecture.py"):
            self.assertIn(check, source)

    def test_release_keeps_main_ancestry_signing_and_tests(self) -> None:
        source = (WORKFLOWS / "android-release.yml").read_text(encoding="utf-8")
        for gate in ("git merge-base --is-ancestor", "origin/main", "Restore release keystore",
                     ":app:testArmsoloDebugUnitTest", ":app:assembleArmsoloRelease",
                     "softprops/action-gh-release@"):
            self.assertIn(gate, source)

    def test_release_tag_suffixes_match_prerelease_classifier(self) -> None:
        source = (WORKFLOWS / "android-release.yml").read_text(encoding="utf-8")
        validation_line = next(line for line in source.splitlines() if 'if [[ ! "$GITHUB_REF_NAME" =~ ' in line)
        prerelease_line = next(line for line in source.splitlines() if 'elif [[ "$tag" =~ ' in line)
        validation = validation_line.split(" =~ ", 1)[1].split(" ]]; then", 1)[0]
        prerelease = prerelease_line.split(" =~ ", 1)[1].split(" ]]; then", 1)[0]
        allowed = {
            "v1.2.3": False,
            "v1.2.3-rc1": True,
            "v1.2.3-rc.1": True,
            "v1.2.3-dev2": True,
            "v1.2.3-beta": True,
            "v1.2.3-alpha.2": True,
        }
        for tag, is_prerelease in allowed.items():
            with self.subTest(tag=tag):
                self.assertIsNotNone(re.fullmatch(validation, tag))
                self.assertEqual(bool(re.search(prerelease, tag)), is_prerelease)
        for tag in ("1.2.3", "v1.2", "v1.2.3-preview.1", "v1.2.3-rc1-preview", "v1.2.3-rc.", "v1.2.3-rc..2", "v1.2.3-rc1..2"):
            with self.subTest(tag=tag):
                self.assertIsNone(re.fullmatch(validation, tag))

    def test_automation_keeps_a_single_main_branch(self) -> None:
        source = (WORKFLOWS / "ci.yml").read_text(encoding="utf-8")
        self.assertEqual(source.count("branches: [ main ]"), 2)
        sync = (WORKFLOWS / "sync-models.yml").read_text(encoding="utf-8")
        self.assertIn("git push origin HEAD:main", sync)
        self.assertNotIn("git push -f", sync)
        self.assertNotIn("checkout --orphan", sync)
        self.assertNotIn("HEAD:data", sync)

    def test_detector_rejects_reintroduced_beta_build_or_release(self) -> None:
        for source in ("run: ./gradlew :app:assembleArmsoloBeta", "run: gh release create beta-latest",
                       "name: Aharou-beta-${{ github.sha }}"):
            self.assertTrue(beta_builds(source), source)
        for source in ("run: ./gradlew :app:assembleArmsoloRelease", "# assembleArmsoloBeta retired"):
            self.assertFalse(beta_builds(source), source)


if __name__ == "__main__":
    unittest.main()
