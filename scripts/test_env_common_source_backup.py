#!/usr/bin/env python3
"""Check apt source backup failures using an extracted function and isolated paths."""
import shlex
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "app/src/main/assets/aharou/lib/env-common.sh"
WRAPPERS = r'''
_safe() { for arg; do case "$arg" in -*) ;; "$TEST_ROOT"/*) ;; *) exit 97 ;; esac; done; }
mkdir() { _safe "$@"; [ "$FAIL" = mkdir ] && return 7; command MKDIR "$@"; }
cp() { _safe "$@"; copies=$((copies+1)); [ "$FAIL" = "cp$copies" ] && return 7; command CP "$@"; }
rm() { _safe "$@"; printf '%s\n' "$@" >> "$TEST_ROOT/removals"; command RM "$@"; }
mv() { _safe "$@"; command MV "$@"; }
dpkg() { printf '%s\n' arm64; }
uname() { printf '%s\n' aarch64; }
apt-get() { command CP -a "$TEST_ROOT/etc/apt/mirror-backup" "$TEST_ROOT/checked-backup" || return 98; printf called > "$TEST_ROOT/update-called"; [ "$FAIL" != update ]; }
'''


class SourceBackupTest(unittest.TestCase):
    def test_backup_before_delete(self):
        text = SOURCE.read_text()
        body = "setup_apt_mirror() {" + text.split("setup_apt_mirror() {", 1)[1]
        body = body.split("\n}\n", 1)[0] + "\n}\n"
        wrappers = WRAPPERS
        for name in ("mkdir", "cp", "rm", "mv"):
            executable = shutil.which(name)
            self.assertIsNotNone(executable)
            wrappers = wrappers.replace(name.upper(), shlex.quote(executable))
        bash = shutil.which("bash")
        self.assertIsNotNone(bash)
        cases = (
            ("mkdir", True, True), ("cp1", True, True),
            ("cp2", True, True), ("success", True, True),
            ("update", True, True), ("list-only", True, False),
            ("directory-only", False, True), ("no-sources", False, False),
        )
        for fail, have_list, have_directory in cases:
            with self.subTest(case=fail), tempfile.TemporaryDirectory(prefix="apt-backup-check-") as temp:
                root = Path(temp)
                apt = root / "etc/apt"
                apt.mkdir(parents=True)
                (root / "etc/os-release").write_text("ID=debian\nVERSION_CODENAME=bookworm\n")
                original_list = apt / "sources.list"
                original_directory = apt / "sources.list.d"
                original_entry = original_directory / "vendor.sources"
                if have_list:
                    original_list.write_bytes(b"original list\n")
                if have_directory:
                    original_directory.mkdir()
                    original_entry.write_bytes(b"original directory\n")
                isolated = body.replace("/etc/", temp + "/etc/")
                isolated = isolated.replace("/usr/share/keyrings/", temp + "/keyrings/")
                self.assertNotIn("/etc/apt", isolated.replace(temp + "/etc/apt", ""))
                result = subprocess.run(
                    [bash, "--noprofile", "--norc"],
                    input=wrappers + isolated + "\ncopies=0\nsetup_apt_mirror\n",
                    text=True, capture_output=True, cwd=temp, timeout=5,
                    env={"PATH": "/nonexistent", "TEST_ROOT": temp,
                         "FAIL": fail, "MIRROR": "mirrors.huaweicloud.com"},
                )
                backup_failed = fail in ("mkdir", "cp1", "cp2")
                expected = 1 if backup_failed or fail == "update" else 0
                self.assertEqual(result.returncode, expected, result.stderr)
                self.assertEqual((root / "update-called").exists(), not backup_failed)
                if backup_failed or fail == "update":
                    self.assertEqual(original_list.read_bytes(), b"original list\n")
                    self.assertEqual(original_entry.read_bytes(), b"original directory\n")
                else:
                    mirror = original_directory / "aicode-mirror.sources"
                    self.assertIn("URIs: http://mirrors.huaweicloud.com/debian/", mirror.read_text())
                    self.assertFalse((apt / "mirror-backup").exists())
                    backup = root / "checked-backup"
                    self.assertEqual((backup / "sources.list").exists(), have_list)
                    self.assertEqual((backup / "sources.list.d").exists(), have_directory)
                    if have_list:
                        self.assertEqual((backup / "sources.list").read_bytes(), b"original list\n")
                    if have_directory:
                        self.assertEqual((backup / "sources.list.d/vendor.sources").read_bytes(), b"original directory\n")
                if backup_failed:
                    removals = (root / "removals").read_text().splitlines()
                    self.assertNotIn(str(original_list), removals)
                    self.assertNotIn(str(original_directory), removals)
                print(f"PASS {fail}: rc={result.returncode}; originals preserved={backup_failed or fail == 'update'}; fake update={not backup_failed}")


if __name__ == "__main__":
    unittest.main()
