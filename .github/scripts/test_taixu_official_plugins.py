#!/usr/bin/env python3
"""Structural, integrity and reproducibility checks for bundled PROCESS plugins."""

import hashlib
import json
import subprocess
import unittest
import zipfile
from pathlib import Path
from typing import TypedDict

ROOT = Path(__file__).resolve().parents[2]
PLUGIN_ROOT = ROOT / "app/android/src/main/assets/plugins"


class PluginSource(TypedDict):
    directory: str
    id: str
    version: str
    downloads: dict[str, dict[str, int | str]]


SOURCES: dict[str, PluginSource] = {
    "android-cli": {
        "directory": "taixu-android-cli", "id": "taixu.android-cli", "version": "1.0.16625370",
        "downloads": {
            "launcher": {"size": 4_160_720, "sha256": "c56de0230dbbea470f13f1bf8f4d983584248c401eb5365bbbde6555949954cf"},
            "android-cli": {"size": 89_790_864, "sha256": "72d8ab31a3d7bab92793c37c7a72b5c854c09027c7975120e2c1413df983bcb4"},
        },
    },
    "lazygit": {
        "directory": "taixu-lazygit", "id": "taixu.lazygit", "version": "0.66.2",
        "downloads": {"archive": {"size": 6_654_577, "sha256": "79a3161eeb642f0473e23db6341f7baabd4a5933e921a9c1167c5d5c765c41a4"}},
    },
    "yazi": {
        "directory": "taixu-yazi", "id": "taixu.yazi", "version": "26.9.1",
        "downloads": {"archive": {"size": 14_035_517, "sha256": "dd569daecaae914185f295634109295ccd25c1b42b02eb89a74f651970024f2e"}},
    },
    "term-devtools": {
        "directory": "taixu-term-devtools", "id": "taixu.term-devtools", "version": "1.0.0",
        "downloads": {
            "fx": {"size": 20_193_994, "sha256": "90377fbdbe3a01f791032a289986867ff1f8fe20ce94b45f20ecb399f7b69411"},
            "btop": {"size": 973_166, "sha256": "95328e26ab08f42033af26628e2d169206a5a420f35669ce17459ef85114c14c"},
            "fxLicense": {"sha256": "f2c369e1796dc84c37cf34a966033e8850e535567fde32ef74b672726ed61d23"},
            "btopLicense": {"sha256": "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"},
        },
    },
    "rtk-suite-offline": {
        "directory": "taixu-rtk-suite-offline", "id": "taixu.rtk", "version": "0.47.0",
        "downloads": {
            "archive": {"size": 4_197_450, "sha256": "960ceb5f1f5f0b0939b32b5b1d41dec6d9a7113137b0703c68dca0d169a260fc"},
            "rtk": {"sha256": "e440fc61077925d98fdea5c6bf817df2c3c85e6b96aea5d02659c2a6f42d93ce"},
            "license": {"sha256": "4044ade9c21d8b084d3d16a03375cf3b7e166b946a327bb37a3fbbdb53287cfd"},
        },
    },
}


class OfficialPluginsTest(unittest.TestCase):
    def test_assets_are_reproducible_from_the_committed_source(self) -> None:
        subprocess.run(["python3", ".github/scripts/build_taixu_official_plugins.py", "--check"], cwd=ROOT, check=True)

    def test_manifest_identity_execution_version_and_installer_are_present(self) -> None:
        for key, expected in SOURCES.items():
            with self.subTest(plugin=key):
                directory = expected["directory"]
                package = PLUGIN_ROOT / f"{directory}.txplugin"
                with zipfile.ZipFile(package) as archive:
                    manifest = json.loads(archive.read("manifest.json"))
                    self.assertEqual(expected["id"], manifest["id"])
                    self.assertEqual(2, manifest["schemaVersion"])
                    self.assertEqual(expected["version"], manifest["version"])
                    self.assertEqual("PROCESS", manifest["plugin"]["execution"])
                    self.assertEqual("pty", manifest["launchType"])
                    self.assertTrue(manifest["installSteps"])
                    self.assertTrue(manifest["verifyCommand"])
                    self.assertEqual(set(manifest["plugin"]["integrity"]), {
                        name.removeprefix("payload/") for name in archive.namelist() if name.startswith("payload/") and not name.endswith("/")
                    })
                    self.assertIsNone(archive.testzip())

    def test_update_catalog_matches_every_bundled_package(self) -> None:
        catalog = (
            ROOT / "app/android/src/main/java/com/aharou/feature/plugin/presentation/PluginOfficialMarketPanel.kt"
        ).read_text(encoding="utf-8")
        for key, expected in SOURCES.items():
            with self.subTest(plugin=key), zipfile.ZipFile(PLUGIN_ROOT / f"{expected['directory']}.txplugin") as archive:
                manifest = json.loads(archive.read("manifest.json"))
                self.assertEqual(1, catalog.count(f'"{key}", "{manifest["id"]}", "{manifest["version"]}"'))

    def test_cli_uses_google_release_sha_and_explicit_approved_location(self) -> None:
        with zipfile.ZipFile(PLUGIN_ROOT / "taixu-android-cli.txplugin") as archive:
            manifest = json.loads(archive.read("manifest.json"))
            install = archive.read("payload/scripts/install.sh").decode()
            self.assertIn(SOURCES["android-cli"]["downloads"]["android-cli"]["sha256"], install)
            self.assertIn(SOURCES["android-cli"]["downloads"]["launcher"]["sha256"], install)
            self.assertEqual("https://developer.android.com/tools", manifest["homepage"])
            self.assertIn("dl.google.com/android/cli/", install)
            self.assertIn("android-user-home/bin/android-cli", install)
            self.assertIn("SCRIPT_DIR=$(CDPATH= cd --", install)
            self.assertIn('"${TAIXU_TOOL_DIR:-$(CDPATH= cd --', install)
            self.assertIn("--no-metrics", install)

    def test_tools_pin_upstream_archive_sha_and_preserve_license(self) -> None:
        for key in ("lazygit", "yazi"):
            with self.subTest(plugin=key):
                with zipfile.ZipFile(PLUGIN_ROOT / f"taixu-{key}.txplugin") as archive:
                    install = archive.read("payload/scripts/install.sh").decode()
                    self.assertIn(SOURCES[key]["downloads"]["archive"]["sha256"], install)
                    self.assertIn("LICENSE", install)
        with zipfile.ZipFile(PLUGIN_ROOT / "taixu-term-devtools.txplugin") as archive:
            install = archive.read("payload/scripts/install.sh").decode()
            for item in SOURCES["term-devtools"]["downloads"].values():
                self.assertIn(item["sha256"], install)
        with zipfile.ZipFile(PLUGIN_ROOT / "taixu-rtk-suite-offline.txplugin") as archive:
            install = archive.read("payload/scripts/install.sh").decode()
            for name in ("archive", "rtk"):
                self.assertIn(SOURCES["rtk-suite-offline"]["downloads"][name]["sha256"], install)
            self.assertEqual(
                SOURCES["rtk-suite-offline"]["downloads"]["license"]["sha256"],
                hashlib.sha256(archive.read("payload/licenses/LICENSE.apache-2.0")).hexdigest(),
            )

    def test_arm64_command_entrypoints_cannot_appear_before_installed_record(self) -> None:
        resolver = (ROOT / "app/android/src/main/java/com/aharou/feature/agent/domain/container/ProcessPluginBins.kt").read_text()
        self.assertIn("manifest.isProcessV2", resolver)
        self.assertIn("record.version", resolver)
        self.assertIn("PluginPaths.resolve", resolver)
        self.assertIn("Files.isSymbolicLink", resolver)
        self.assertIn("isExecutable", resolver)
        terminal = (ROOT / "app/android/src/main/java/com/aharou/feature/terminal/domain/TerminalSessionManager.kt").read_text()
        self.assertIn("createInteractiveTab", terminal)
        self.assertIn("startInteractiveCommand", terminal)


if __name__ == "__main__":
    unittest.main()
