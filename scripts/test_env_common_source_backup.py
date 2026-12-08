#!/usr/bin/env python3
"""Check apt and Dnf source backup failures using isolated paths."""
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


DNF_WRAPPERS = r'''
_safe() { for arg; do case "$arg" in -*) ;; "$TEST_ROOT"/*) ;; *) exit 97 ;; esac; done; }
mkdir() { _safe "$@"; [ "$FAIL" != mkdir ] || return 7; command MKDIR "$@"; }
cp() { _safe "$@"; copies=$((copies+1)); case "$FAIL:$copies" in cp:1|restore:2) return 7 ;; esac; command CP "$@"; }
rm() { _safe "$@"; printf '%s\n' "$@" >> "$TEST_ROOT/removals"; command RM "$@"; }
cat() { _safe "$@"; writes=$((writes+1)); [ "$FAIL" != "write$writes" ] || return 7; command CAT "$@"; }
mktemp() {
    _safe "$@"
    [ "$FAIL" != mktemp ] || return 7
    path=$(command MKTEMP "$@") || return
    printf '%s\n' "$path" > "$TEST_ROOT/backup-path"
    printf '%s\n' "$path"
}
dnf() { printf '%s\n' "$@" > "$TEST_ROOT/dnf-called"; [ "$FAIL" != dnf ] && [ "$FAIL" != restore ]; }
'''


class SourceBackupTest(unittest.TestCase):
    def test_dnf_backup_failure_never_replaces_repositories(self):
        text = SOURCE.read_text()
        body = "setup_dnf_mirror() {" + text.split("setup_dnf_mirror() {", 1)[1]
        body = body.split("\n}\n", 1)[0] + "\n}\n"
        wrappers = DNF_WRAPPERS
        for name in ("mkdir", "cp", "rm", "mktemp", "cat"):
            executable = shutil.which(name)
            self.assertIsNotNone(executable)
            wrappers = wrappers.replace(name.upper(), shlex.quote(executable))
        shell = shutil.which("sh")
        self.assertIsNotNone(shell)
        for failure in ("cp", "mkdir", "mktemp", "write1", "write2", "dnf", "restore", "success"):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory(prefix="dnf-backup-") as temp:
                root = Path(temp)
                repos = root / "etc/yum.repos.d"
                repos.mkdir(parents=True)
                original = repos / "custom.repo"
                original.write_bytes(b"keep original repositories\n")
                (repos / "vendor.conf").write_bytes(b"keep other configuration\n")
                saved = repos / "mirror-backup"
                saved.mkdir()
                (saved / "archived.repo").write_bytes(b"keep existing backup\n")
                before = {path.relative_to(repos): path.read_bytes()
                          for path in repos.rglob("*") if path.is_file()}
                isolated = body.replace("/etc/", temp + "/etc/")
                self.assertNotIn("/etc/", isolated.replace(temp + "/etc/", ""))
                result = subprocess.run(
                    [shell], check=False,
                    input=wrappers + isolated + "\ncopies=0\nwrites=0\nsetup_dnf_mirror\n",
                    text=True, capture_output=True, cwd=temp, timeout=5,
                    env={"PATH": "/nonexistent", "TEST_ROOT": temp,
                         "FAIL": failure, "MIRROR": "mirrors.example.invalid"},
                )
                backup_failed = failure in ("mkdir", "mktemp", "cp")
                self.assertEqual((root / "dnf-called").exists(), failure in ("dnf", "restore", "success"))
                if backup_failed:
                    removals = (root / "removals").read_text().splitlines() if (root / "removals").exists() else []
                    self.assertNotIn(str(original), removals)
                    self.assertNotIn(str(repos), removals)
                if failure not in ("success", "restore"):
                    self.assertTrue(original.is_file(), result.stderr)
                    self.assertEqual(before, {path.relative_to(repos): path.read_bytes()
                                              for path in repos.rglob("*") if path.is_file()})
                self.assertEqual(0 if failure == "success" else 1, result.returncode, result.stderr)
                backup_path_file = root / "backup-path"
                self.assertEqual(failure != "mktemp", backup_path_file.exists())
                if backup_path_file.exists():
                    backup = Path(backup_path_file.read_text().strip())
                    self.assertTrue(backup.is_relative_to(root / "etc"))
                    self.assertFalse(backup.is_relative_to(repos))
                    if failure == "restore":
                        self.assertEqual(before, {path.relative_to(backup): path.read_bytes()
                                                  for path in backup.rglob("*") if path.is_file()})
                        self.assertIn(str(backup), result.stderr)
                        self.assertNotIn("已恢复", result.stderr)
                    else:
                        self.assertFalse(backup.exists())
                if failure in ("dnf", "restore", "success"):
                    self.assertEqual(["makecache", "-y"], (root / "dnf-called").read_text().splitlines())
                if failure == "success":
                    self.assertFalse(original.exists())
                    self.assertEqual(before[Path("vendor.conf")], (repos / "vendor.conf").read_bytes())
                    self.assertEqual(before[Path("mirror-backup/archived.repo")], (saved / "archived.repo").read_bytes())
                    self.assertEqual({"fedora.repo", "fedora-updates.repo", "vendor.conf", "mirror-backup"},
                                     {path.name for path in repos.iterdir()})
                    for name, url in (("fedora.repo", "releases/$releasever/Everything/$basearch/os/"),
                                      ("fedora-updates.repo", "updates/$releasever/$basearch/")):
                        content = (repos / name).read_text()
                        self.assertIn("baseurl=https://mirrors.example.invalid/fedora/" + url, content)
                        self.assertIn("enabled=1\ngpgcheck=1\n", content)
                print(f"PASS dnf {failure}: rc={result.returncode}; isolated shell={shell}")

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
