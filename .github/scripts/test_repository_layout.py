"""Repository layout checks; do not replace build or device verification."""
import ast
import json
import re
import unittest
from pathlib import Path

ROOT = next(parent for parent in Path(__file__).resolve().parents if (parent / ".git").exists())


class RepositoryLayoutTest(unittest.TestCase):
    def test_primary_roots_and_discoverable_rules(self):
        for name in (".github", "app", "resources", "rules.d"):
            self.assertTrue((ROOT / name).is_dir(), name)
        for name in ("LICENSE", "CLAUDE.md", ".gitignore", ".gitattributes"):
            self.assertTrue((ROOT / name).is_file(), name)
        for name in ("benchmark", "core-agent", "core-storage", "desktop", "scripts", "tools", "data", "skills", "plugins"):
            self.assertFalse((ROOT / name).exists(), name)

    def test_gradle_logical_modules_keep_their_sources(self):
        settings = (ROOT / "app/settings.gradle.kts").read_text()
        modules = re.findall(r'include\(":([\w-]+)"\)', settings)
        self.assertEqual(set(modules), {"app", "core-agent", "core-storage", "terminal-emulator", "terminal-view", "benchmark"})
        self.assertRegex(settings, r'project\(":app"\)\.projectDir\s*=\s*file\("android"\)')
        self.assertFalse((ROOT / "app/desktop").exists(), "app/desktop")
        for module in modules:
            path = ROOT / "app" / ("android" if module == "app" else module)
            self.assertTrue((path / "build.gradle.kts").is_file(), module)
        self.assertTrue((ROOT / "app/gradle/wrapper/gradle-wrapper.properties").is_file())

    def test_fork_catalogs_resolve_to_moved_resources(self):
        source = ROOT / "app/android/src/main/java/com/aharou"
        fetcher = (source / "core/net/RepoDataFetcher.kt").read_text()
        self.assertIn('DEFAULT_OWNER = "dufuwuxin"', fetcher)
        self.assertIn('DEFAULT_BRANCH = "main"', fetcher)
        for relative, constant in (
            ("feature/plugin/domain/market/PluginMarketCatalog.kt", "REMOTE_CATALOG_PATH"),
            ("feature/agent/domain/skill/market/SkillMarketCatalog.kt", "REMOTE_CATALOG_PATH"),
            ("feature/agent/domain/knowledge/KnowledgeCatalog.kt", "REMOTE_CATALOG_PATH"),
            ("feature/agent/domain/container/ContainerImageCatalog.kt", "REMOTE_CATALOG_PATH"),
            ("feature/settings/data/local/ProviderPresetLibrary.kt", "REMOTE_PROVIDERS_PATH"),
            ("feature/settings/data/remote/ModelMetadataService.kt", "MODELS_REPO_PATH"),
        ):
            text = (source / relative).read_text()
            path = re.search(r'const val ' + constant + r' = "([^"]+)"', text).group(1)
            self.assertTrue(path.startswith("resources/data/"), relative)
            self.assertTrue((ROOT / path).is_file(), path)
        models = (source / "feature/settings/data/remote/ModelMetadataService.kt").read_text()
        self.assertNotIn('RepoDataFetcher(context, branch = "data")', models)
        for name, asset in (("plugins", "plugins-market.json"), ("skills", "skills-market.json")):
            catalog = json.loads((ROOT / f"resources/data/{name}.json").read_text())
            bundled = json.loads((ROOT / "app/android/src/main/assets" / asset).read_text())
            self.assertEqual(catalog["sources"]["aharou"], bundled["sources"]["aharou"])
            official = catalog["sources"]["aharou"]
            self.assertEqual((official["repo"], official["branch"]), ("dufuwuxin/Aharou", "main"))
            self.assertTrue((ROOT / official["path"]).exists())
            self.assertEqual({k: v for k, v in catalog["sources"].items() if k != "aharou"},
                             {k: v for k, v in bundled["sources"].items() if k != "aharou"})

    def test_moved_workflow_entrypoints_resolve(self):
        workflows = ROOT / ".github/workflows"
        route = (workflows / "route-regression.yml").read_text()
        command = ast.literal_eval(re.search(r"^\s+command = (.+)$", route, re.M).group(1))
        self.assertEqual(command[:3], ["./app/gradlew", "-p", "app"])
        self.assertTrue((ROOT / command[0]).is_file())
        docs = (workflows / "docs-quality.yml").read_text()
        self.assertIn("working-directory: .github/docs-site", docs)
        docs_config = (ROOT / ".github/docs-site/.vitepress/config.ts").read_text()
        self.assertEqual(2, docs_config.count("edit/main/.github/docs-site/docs/:path"))
        self.assertNotIn("edit/main/docs-site/docs/:path", docs_config)
        self.assertIn("node scripts/test-safe-markdown-path.mjs", docs)
        self.assertTrue((ROOT / ".github/docs-site/scripts/test-safe-markdown-path.mjs").is_file())
        for filename in ("docs-quality.yml", "nuclei-docs.yml"):
            text = (workflows / filename).read_text()
            self.assertIn("$GITHUB_WORKSPACE/.github/docs-site/.vitepress/dist", text)
            self.assertNotIn("$GITHUB_WORKSPACE/docs-site/", text)
        summary = (workflows / "codebase-summary.yml").read_text()
        self.assertNotIn("source/docs-site", summary)
        self.assertIn("source/.github/docs-site", summary)
        language = (workflows / "language-extensions.yml").read_text()
        self.assertIn("unittest discover -s .github/scripts", language)
        self.assertNotIn("unittest discover -s scripts", language)
        pyre = (workflows / "pyre.yml").read_text()
        self.assertIn('"search_path": [".github/scripts", ".github/scripts/push",', pyre)

    def test_assets_and_operational_entrypoints_exist(self):
        for relative in (
            ".github/scripts/check_architecture.py", ".github/scripts/check_migrations.py",
            ".github/scripts/check_task_list.py", ".github/docs-site/docs/guide/overview.md",
            "resources/data/plugins.json", "resources/data/skills.json", "resources/skills",
            "resources/plugins/index.json", "app/android/src/main/AndroidManifest.xml",
        ):
            self.assertTrue((ROOT / relative).exists(), relative)
        gate = (ROOT / "app/gradlew").read_text()
        self.assertIn('$(dirname "$0")/..', gate)
        self.assertIn('_gate="$_repo_dir/.aharou/build-allowed"', gate)


if __name__ == "__main__":
    unittest.main()
