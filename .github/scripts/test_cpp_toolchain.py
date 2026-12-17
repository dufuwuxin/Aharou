#!/usr/bin/env python3
"""Isolated C/C++ toolchain provisioning tests; no package install or network."""
import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LIB = ROOT / "app/android/src/main/assets/aharou/lib"
SCENARIO = LIB / "scenarios/cpp.sh"


class CppToolchainTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix=".cpp-toolchain-fixture-", dir=ROOT)
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.bin = self.root / "bin"
        self.bin.mkdir()
        for name in ("grep", "sed", "awk", "sort", "head", "readlink", "uname",
                     "mkdir", "rm", "cp", "chmod", "mv", "ln", "mktemp", "rmdir", "cat", "tr"):
            (self.bin / name).symlink_to(shutil.which(name))
        self.env = dict(os.environ, HOME=str(self.root), PATH=str(self.bin), TRACE=str(self.root / "trace"),
                        AICODE_LIB_DIR=str(LIB), AICODE_XBPS_CONF_DIR=str(self.root / "etc-xbps.d"),
                        AICODE_XBPS_SHARE_DIR=str(self.root / "share-xbps.d"),
                        EXPECTED_HASH="6d9442ead9ace3b3e4c3389bfef69f93f873305e0705e6cc60978ac895320872")
        self.tool("apt-get", 'printf "%s\n" "$*" >> "$TRACE"; exit "${APT_EXIT:-0}"')
        self.tool("curl", 'printf "%s\n" "$*" >> "$TRACE"; exit "${CURL_EXIT:-0}"')
        self.tool("sha256sum", 'line=$(cat); printf "hash: %s" "$line" >> "$TRACE"; [ "${line%% *}" = "$EXPECTED_HASH" ] || exit 1; exit "${HASH_EXIT:-0}"')
        self.tool("tar", 'printf "%s\n" "$*" >> "$TRACE"; exit "${TAR_EXIT:-0}"')
        self.tool("xbps-install", 'printf "%s\n" "$*" >> "$TRACE"; exit "${XBPS_EXIT:-0}"')

    def tool(self, name, body):
        path = self.bin / name
        if path.is_symlink():
            path.unlink()
        path.write_text(f"#!/bin/sh\n{body}\n")
        path.chmod(0o755)

    def shell(self, command, stdin="", **overrides):
        script = f'. "{LIB}/env-common.sh"; . "{SCENARIO}"; PMGR=apt; {command}'
        return subprocess.run(["/bin/sh", "-c", script], env=self.env | overrides,
                              input=stdin, capture_output=True, text=True, timeout=10)

    def test_scenario_is_registered_and_pins_official_toolchain(self):
        env = (LIB / "env-common.sh").read_text()
        source = SCENARIO.read_text()
        self.assertIn('SCENARIO_IDS="common python node android flutter java go rust php cpp base security_audit"', env)
        self.assertIn("scenario_name_cpp", source)
        self.assertIn("CPP_MINGW_VERSION=\"20261117\"", source)
        self.assertIn("CPP_MINGW_SHA256=\"6d9442ead9ace3b3e4c3389bfef69f93f873305e0705e6cc60978ac895320872\"", source)

    def test_unsupported_manager_fails_before_any_install(self):
        result = self.shell('PMGR=xbps; install_scenario_cpp')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Ubuntu 24.04 ARM64", result.stderr)
        self.assertFalse((self.root / "trace").exists())

    def test_archive_install_requires_pinned_official_https_asset(self):
        result = self.shell('install_cpp_llvm_mingw')
        self.assertEqual(result.returncode, 1)
        trace = (self.root / "trace").read_text()
        self.assertIn("https://github.com/mstorsjo/llvm-mingw/releases/download/20261117/", trace)
        self.assertIn("llvm-mingw-20261117-ucrt-ubuntu-22.04-aarch64.tar.xz", trace)
        self.assertIn("hash: 6d9442ead9ace3b3e4c3389bfef69f93f873305e0705e6cc60978ac895320872", trace)
        self.assertIn("-xJf", trace)
        self.assertFalse((self.root / ".local/share/aharou/toolchains/llvm-mingw/20261117").exists())
        self.assertFalse(list((self.root / ".local/share/aharou/toolchains/llvm-mingw").glob(".install.*")))

    def test_existing_version_link_switches_to_new_target(self):
        root = self.root / ".local/share/aharou/toolchains/llvm-mingw"
        old = root / "old"
        target = root / "20261117"
        old.mkdir(parents=True)
        (target / "bin").mkdir(parents=True)
        (target / ".aharou-sha256").write_text("6d9442ead9ace3b3e4c3389bfef69f93f873305e0705e6cc60978ac895320872")
        for arch in ("i686", "x86_64", "armv7", "aarch64"):
            for compiler in ("clang", "clang++"):
                binary = target / "bin" / f"{arch}-w64-mingw32-{compiler}"
                binary.write_text("fixture")
                binary.chmod(0o755)
        (root / "current").symlink_to(old.name)
        result = self.shell("install_cpp_llvm_mingw")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((root / "current").readlink(), Path("20261117"))
        self.assertEqual(list(old.iterdir()), [])

    def test_cancel_is_before_mirror_changes_and_package_index_update(self):
        source = SCENARIO.read_text().split("install_scenario_cpp()", 1)[1]
        self.assertLess(source.index("read answer"), source.index("ask_mirror"))
        self.assertLess(source.index("ask_mirror"), source.index("pkg_update"))

    def test_verified_archive_is_installed_and_activated(self):
        self.tool("curl", 'printf "%s\\n" "$*" >> "$TRACE"; while [ "$#" -gt 0 ]; do [ "$1" != -o ] || { shift; printf fixture > "$1"; }; shift; done')
        self.tool("tar", 'printf "%s\\n" "$*" >> "$TRACE"; while [ "$#" -gt 0 ]; do [ "$1" != -C ] || { shift; destination=$1; }; shift; done; mkdir -p "$destination/bin"; for arch in i686 x86_64 armv7 aarch64; do for compiler in clang clang++; do printf "#!/bin/sh\\nexit 0\\n" > "$destination/bin/$arch-w64-mingw32-$compiler"; chmod +x "$destination/bin/$arch-w64-mingw32-$compiler"; done; done')
        result = self.shell('install_cpp_llvm_mingw')
        self.assertEqual(result.returncode, 0, result.stderr)
        root = self.root / ".local/share/aharou/toolchains/llvm-mingw"
        self.assertEqual((root / "current").readlink(), Path("20261117"))
        self.assertEqual((root / "20261117/.aharou-sha256").read_text().strip(),
                         "6d9442ead9ace3b3e4c3389bfef69f93f873305e0705e6cc60978ac895320872")
        self.assertTrue((root / "current/bin/aarch64-w64-mingw32-clang").is_file())
        self.assertFalse(list(root.glob(".install.*")))

    def test_hash_failure_stops_before_unpacking_and_cleans_stage(self):
        result = self.shell('install_cpp_llvm_mingw', HASH_EXIT="1")
        self.assertEqual(result.returncode, 1)
        trace = (self.root / "trace").read_text()
        self.assertIn("hash: 6d9442ead9ace3b3e4c3389bfef69f93f873305e0705e6cc60978ac895320872", trace)
        self.assertNotIn("-xJf", trace)
        self.assertFalse(list((self.root / ".local/share/aharou/toolchains/llvm-mingw").glob(".install.*")))

    def test_existing_unverified_toolchain_is_never_overwritten(self):
        target = self.root / ".local/share/aharou/toolchains/llvm-mingw/20261117"
        target.mkdir(parents=True)
        (target / ".aharou-sha256").write_text("wrong")
        result = self.shell('install_cpp_llvm_mingw')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((target / ".aharou-sha256").read_text(), "wrong")
        self.assertFalse((self.root / "trace").exists())

    def test_required_toolchains_are_explicit_and_distinct(self):
        source = SCENARIO.read_text()
        for package in ("build-essential", "clangd", "lld", "musl-tools",
                        "gcc-mingw-w64-x86-64-posix", "g++-mingw-w64-x86-64-posix",
                        "gcc-mingw-w64-i686-posix", "g++-mingw-w64-i686-posix"):
            self.assertIn(package, source)
        self.assertIn("for target_arch in i686 x86_64 armv7 aarch64", source)
        self.assertIn('"$CPP_MINGW_DEST/bin/${target_arch}-w64-mingw32-clang"', source)
        self.assertIn('"$CPP_MINGW_DEST/bin/${target_arch}-w64-mingw32-clang++"', source)
        self.assertIn('command -v "$tool"', source)


if __name__ == "__main__":
    unittest.main()
