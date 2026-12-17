import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).with_name("check_migrations.py")
CURRENT_DB = "app/core-storage/src/commonMain/kotlin/com/aharou/feature/agent/data/local/database/AgentDatabase.kt"
LEGACY_DB = "app/src/main/java/com/aharou/feature/agent/data/local/database/AgentDatabase.kt"
HISTORICAL_DB = 'app/src/main/java/com/aicode/feature/agent/data/local/database/AgentDatabase.kt'
MIGRATION = "app/android/src/main/assets/migrations/80_fixture.sql"


class CheckMigrationsTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        (self.root / ".github/scripts").mkdir(parents=True)
        shutil.copyfile(SCRIPT, self.root / ".github/scripts/check_migrations.py")
        self.git("init", "--quiet")
        self.write(MIGRATION, "SELECT 1;\n")

    def git(self, *args, input=None):
        return subprocess.run(
            ["git", "-C", str(self.root), *args],
            input=input, text=True, capture_output=True, check=True,
        ).stdout.strip()

    def write(self, relative, text):
        path = self.root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8")

    def publish(self, path, version=80, tag="v1.0.0", migration=MIGRATION):
        self.write(path, f'const val SCHEMA_VERSION = {version:d}\n')
        self.git("add", path, migration)
        tree = self.git("write-tree")
        # 在临时仓库构造标签对象，不提交或切换实际工作树。
        commit = self.git(
            "hash-object", "-t", "commit", "-w", "--stdin",
            input=(
                f'tree {tree!s}\nauthor Fixture <fixture@example.invalid> 1700000000 +0000\ncommitter Fixture <fixture@example.invalid> 1700000000 +0000\n\nfixture\n'
            ),
        )
        self.git("update-ref", "refs/tags/" + tag, commit)

    def run_gate(self, version=80):
        self.write(CURRENT_DB, f'const val SCHEMA_VERSION = {version:d}\n')
        return subprocess.run(
            [sys.executable, str(self.root / ".github/scripts/check_migrations.py")],
            text=True, capture_output=True, check=False,
        )

    def assert_frozen_rejection(self):
        self.write(MIGRATION, "SELECT 2;\n")
        result = self.run_gate()
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("已发布迁移不可修改或复用", result.stdout)

    def test_legacy_tag_unchanged_passes_and_reports_limit(self):
        self.publish(LEGACY_DB)
        result = self.run_gate()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("最大 SCHEMA_VERSION）= 80", result.stdout)
        self.assertNotIn("跳过已发布冻结校验", result.stdout)

    def test_legacy_tag_tampering_fails(self):
        self.publish(LEGACY_DB)
        self.assert_frozen_rejection()

    def test_current_tag_tampering_fails(self):
        self.publish(CURRENT_DB)
        self.assert_frozen_rejection()

    def test_unparseable_current_path_still_checks_legacy_path(self):
        self.write(CURRENT_DB, "// no schema constant here\n")
        self.git("add", CURRENT_DB)
        self.publish(LEGACY_DB)
        self.assert_frozen_rejection()

    def test_mixed_layout_tags_keep_highest_published_schema(self):
        self.publish(LEGACY_DB, tag="v1.0.0")
        self.publish(CURRENT_DB, version=79, tag="v1.1.0")
        result = self.run_gate()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("最大 SCHEMA_VERSION）= 80", result.stdout)

    def test_pre_layout_tags_keep_frozen_migrations(self):
        old_migration = "app/src/main/assets/migrations/80_fixture.sql"
        self.write(old_migration, "SELECT 1;\n")
        for index, path in enumerate((LEGACY_DB, CURRENT_DB.removeprefix("app/"))):
            with self.subTest(path=path):
                self.publish(path, tag=f'v0.0.{index:d}', migration=old_migration)
                self.assert_frozen_rejection()

    def test_unknown_release_schema_is_not_silently_skipped(self):
        self.publish("unknown/AgentDatabase.kt")
        result = self.run_gate()
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("SCHEMA_VERSION", result.stdout)
        self.assertIn("v1.0.0", result.stdout)

    def test_mixed_known_unknown_tag_tampering_fails(self):
        self.publish(LEGACY_DB)
        self.git("update-index", "--force-remove", LEGACY_DB)
        migration = "app/android/src/main/assets/migrations/81_fixture.sql"
        self.write(migration, "SELECT 1;\n")
        self.publish("unknown/AgentDatabase.kt", version=81, tag="v1.1.0", migration=migration)
        self.write(migration, "SELECT 2;\n")
        result = self.run_gate(version=81)
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("v1.1.0", result.stdout)
        self.assertIn("SCHEMA_VERSION", result.stdout)
        self.assertNotIn("不一致", result.stdout)

    def test_historical_aicode_tags_are_parseable(self):
        migration = "app/src/main/assets/migrations/56_fixture.sql"
        self.write(migration, "SELECT 1;\n")
        paths = (HISTORICAL_DB, HISTORICAL_DB.replace("app/src/", "app/android/src/", 1))
        for index, path in enumerate(paths):
            with self.subTest(path=path):
                self.publish(path, version=56, tag=f'v0.0.{index:d}', migration=migration)
                result = self.run_gate()
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertIn("最大 SCHEMA_VERSION）= 56", result.stdout)
                self.git("update-index", "--force-remove", path)

    def test_git_error_is_not_silently_skipped(self):
        blob = self.git("hash-object", "-w", "--stdin", input="not a commit\n")
        self.git("update-ref", "refs/tags/vbroken", blob)
        result = self.run_gate()
        self.assertEqual(1, result.returncode, result.stdout + result.stderr)
        self.assertIn("vbroken", result.stdout + result.stderr)
        self.assertIn("git", result.stdout + result.stderr)

    def test_no_tags_keeps_local_checks(self):
        for version in range(8, 87):
            self.write(f'app/android/src/main/assets/migrations/{version:d}_fixture.sql', "SELECT 1;\n")
        result = self.run_gate(version=86)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("迁移版本号对账通过", result.stdout)
        self.assertIn("本地迁移版本 8..86，共 79 个", result.stdout)


if __name__ == "__main__":
    unittest.main()
