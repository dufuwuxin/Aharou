#!/usr/bin/env python3
"""Check apt and Dnf source backup failures using isolated paths."""
import shlex
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "app/android/src/main/assets/aharou/lib/env-common.sh"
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
    def test_url_and_path_guards(self):
        shell = shutil.which("sh")
        rm = shutil.which("rm")
        self.assertIsNotNone(shell)
        self.assertIsNotNone(rm)
        hosts = (
            "mirrors.huaweicloud.com", "mirrors.tuna.tsinghua.edu.cn",
            "mirrors.ustc.edu.cn", "mirrors.cloud.tencent.com", "mirrors.aliyun.com",
            "mirrors.bfsu.edu.cn", "mirror.nju.edu.cn", "github.com", "v6.gh-proxy.org",
            "release-assets.githubusercontent.com",
        )
        cases = [(f"{scheme}://{host}/release?x=1#asset", 0)
                 for scheme in ("https", "http") for host in hosts]
        cases += [(url, 1) for url in (
            "file:///etc/passwd", "ftp://github.com/release", "https://example.com/release",
            "https://github.com.evil.test/release",
            "http://mirrors.huaweicloud.com.evil.test/release",
            "https://github.com@evil.test/release", "https://user@github.com/release",
            "https://github.com:443/release", "http://github.com:80/release",
            "https://127.0.0.1/release", "http://[::1]/release",
        )]
        script = r'''
rm() {
    [ "$#" -eq 3 ] && [ "$1" = -rf ] && [ "$2" = -- ] && [ "$3" = "$HOME/target" ] || return 97
    command RM "$@"
}
. "$1" || exit 96
shift
for url; do
    url_allowed "$url"
    printf '%s\n' "$?"
done
safe_path_under "$HOME" "$HOME/target"
printf 'normal_path:%s\n' "$?"
safe_path_under "$HOME" "$HOME/../protected/target"
printf 'traversal:%s\n' "$?"
safe_path_under "$HOME" "$HOME/target/.."
printf 'terminal_parent:%s\n' "$?"
safe_rm_tree_under "$HOME" "$HOME/link/target"
printf 'symlink_rm:%s\n' "$?"
safe_rm_tree_under "$HOME" "$HOME/target"
printf 'normal_rm:%s\n' "$?"
safe_rm_tree_under "$HOME" "$HOME/"
printf 'base_slash:%s\n' "$?"
'''.replace("RM", shlex.quote(rm))
        with tempfile.TemporaryDirectory(prefix="env-guards-") as temp:
            root = Path(temp).resolve()
            home = root / "home"
            target = home / "target"
            target.mkdir(parents=True)
            (target / "remove-me").write_bytes(b"temporary target\n")
            home_sentinel = home / "keep-me"
            home_sentinel.write_bytes(b"preserve base directory\n")
            protected = root / "protected/target"
            protected.mkdir(parents=True)
            sentinel = protected / "keep-me"
            sentinel.write_bytes(b"preserve symlink destination\n")
            link = home / "link"
            link.symlink_to(protected.parent, target_is_directory=True)
            result = subprocess.run(
                [shell, "-c", script, "guard-check", str(SOURCE),
                 *(url for url, _ in cases)],
                text=True, capture_output=True, cwd=root, timeout=5,
                env={"PATH": "/nonexistent", "HOME": str(home),
                     "TEST_ROOT": str(root), "AICODE_LIB_DIR": str(root / "no-lib")},
            )
            self.assertEqual(result.returncode, 0, result.stderr)
            statuses = result.stdout.splitlines()
            self.assertEqual(len(statuses), len(cases) + 6, result.stdout + result.stderr)
            for (url, expected), status in zip(cases, statuses):
                with self.subTest(url=url):
                    self.assertEqual(status, str(expected), result.stderr)
            self.assertEqual(statuses[len(cases):], [
                "normal_path:0", "traversal:1", "terminal_parent:1",
                "symlink_rm:1", "normal_rm:0", "base_slash:1",
            ], result.stderr)
            self.assertTrue(link.is_symlink())
            self.assertTrue(home.is_dir())
            self.assertEqual(home_sentinel.read_bytes(), b"preserve base directory\n")
            self.assertTrue(protected.is_dir())
            self.assertEqual(sentinel.read_bytes(), b"preserve symlink destination\n")
            self.assertFalse(target.exists())

    def test_http_code_ignores_curlrc(self):
        shell = shutil.which("sh")
        self.assertIsNotNone(shell)
        with tempfile.TemporaryDirectory(prefix="http-code-") as temp:
            root = Path(temp)
            home = root / "home"
            bin_dir = root / "bin"
            home.mkdir()
            bin_dir.mkdir()
            (home / ".curlrc").write_text("location\n")
            curl = bin_dir / "curl"
            curl.write_text(
                '#!/bin/sh\n'
                '[ -f "$HOME/.curlrc" ] && [ "$1" = -q ] && [ "$2" = -s ] || exit 97\n'
                'printf "%s" "$STATUS"\n'
                '[ "$STATUS" != 000 ] || exit 7\n'
            )
            curl.chmod(0o755)
            for status in ("200", "000"):
                with self.subTest(status=status):
                    result = subprocess.run(
                        [shell, "-c", '. "$1"; http_code "$2"',
                         "probe", str(SOURCE), "https://github.com/"],
                        text=True, capture_output=True, cwd=root, timeout=5,
                        env={"PATH": str(bin_dir), "HOME": str(home), "STATUS": status,
                             "AICODE_LIB_DIR": str(root / "no-lib")},
                    )
                    self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                    self.assertEqual(status, result.stdout)

    def test_wget_probe_returns_response_status(self):
        shell = shutil.which("sh")
        self.assertIsNotNone(shell)
        with tempfile.TemporaryDirectory(prefix="wget-status-") as temp:
            root = Path(temp)
            wget = root / "wget"
            wget.write_text(
                '#!/bin/sh\n'
                'case " $* " in *" --max-redirect=0 "*) ;; *) exit 97 ;; esac\n'
                'if [ "$STATUS" = 000 ]; then exit 4; fi\n'
                'printf "  HTTP/1.1 %s Test\\n  X-Status: HTTP/1.1 200 Fake\\n" "$STATUS" >&2\n'
                'case "$STATUS" in 2??) exit 0 ;; *) exit 8 ;; esac\n'
            )
            wget.chmod(0o755)
            for status in ("204", "302", "404", "500", "000"):
                with self.subTest(status=status):
                    result = subprocess.run(
                        [shell, "-c", '. "$1"; http_code "$2"',
                         "probe", str(SOURCE), "https://mirrors.huaweicloud.com/"],
                        text=True, capture_output=True, cwd=root, timeout=5,
                        env={"PATH": temp, "HOME": temp, "STATUS": status,
                             "AICODE_LIB_DIR": str(root / "no-lib")},
                    )
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertEqual(status, result.stdout.strip())

    def test_probe_mirror_restricts_hosts_to_package_manager_list(self):
        shell = shutil.which("sh")
        self.assertIsNotNone(shell)
        script = r'''
. "$1" || exit 96
PMGR=$2
if probe_mirror "$3"; then
    printf 'probe=0\n'
else
    printf 'probe=1\n'
fi
'''
        cases = (
            ("apk", "mirrors.huaweicloud.com", "http://mirrors.huaweicloud.com/alpine/v3.24/main/x86_64/APKINDEX.tar.gz"),
            ("apk", "mirrors.bfsu.edu.cn", None),
            ("apk", "github.com", None),
            ("apk", "v6.gh-proxy.org", None),
            ("apk", "release-assets.githubusercontent.com", None),
            ("apk", "example.test", None),
            ("apk", "mirrors.huaweicloud.com/path", None),
            ("apk", "mirrors.huaweicloud.com?x=1", None),
            ("apk", "mirrors.huaweicloud.com#asset", None),
            ("xbps", "mirrors.bfsu.edu.cn", "https://mirrors.bfsu.edu.cn/voidlinux/live/current/sha256sum.txt"),
            ("xbps", "mirrors.huaweicloud.com", None),
            ("xbps", "github.com", None),
            ("xbps", "v6.gh-proxy.org", None),
            ("xbps", "release-assets.githubusercontent.com", None),
            ("xbps", "example.test", None),
            ("xbps", "mirrors.bfsu.edu.cn/path", None),
            ("xbps", "mirrors.bfsu.edu.cn?x=1", None),
            ("xbps", "mirrors.bfsu.edu.cn#asset", None),
            ("apt:ubuntu", "mirrors.huaweicloud.com", "http://mirrors.huaweicloud.com/ubuntu/dists/jammy/Release"),
            ("apt:debian", "mirrors.huaweicloud.com", "http://mirrors.huaweicloud.com/debian/dists/stable/Release"),
            *((manager, "mirrors.huaweicloud.com", "https://mirrors.huaweicloud.com/archlinux/core/os/x86_64/core.db")
              for manager in ("dnf", "yum", "pacman")),
        )
        with tempfile.TemporaryDirectory(prefix="probe-mirror-") as temp:
            root = Path(temp)
            apt_source = root / "env-common.sh"
            apt_source.write_text(SOURCE.read_text().replace(". /etc/os-release", ". ./os-release"))
            for client in ("curl", "wget"):
                bin_dir = root / client
                bin_dir.mkdir()
                fake = bin_dir / client
                if client == "curl":
                    fake.write_text(
                        '#!/bin/sh\n'
                        '[ "$#" -eq 9 ] && [ "$1" = -q ] && [ "$2" = -s ] && '
                        '[ "$3" = -o ] && [ "$4" = /dev/null ] && '
                        '[ "$5" = --max-time ] && [ "$6" = 8 ] && '
                        '[ "$7" = -w ] && [ "$8" = "%{http_code}" ] || exit 97\n'
                        'printf "%s\\n" "$9" >> "$CALL_LOG" || exit\n'
                        'printf 200\n'
                    )
                else:
                    fake.write_text(
                        '#!/bin/sh\n'
                        '[ "$#" -eq 8 ] && [ "$1" = -q ] && [ "$2" = -S ] && '
                        '[ "$3" = -T ] && [ "$4" = 8 ] && [ "$5" = --max-redirect=0 ] && '
                        '[ "$6" = -O ] && [ "$7" = /dev/null ] || exit 97\n'
                        'printf "%s\\n" "$8" >> "$CALL_LOG" || exit\n'
                        'printf "  HTTP/1.1 200 OK\\n" >&2\n'
                    )
                fake.chmod(0o755)
                for index, (pmgr, host, expected_url) in enumerate(cases):
                    with self.subTest(client=client, pmgr=pmgr, host=host):
                        call_log = root / f"{client}-{index}.calls"
                        manager, _, distro = pmgr.partition(":")
                        if distro:
                            (root / "os-release").write_text(f"ID={distro}\n")
                        source = apt_source if distro else SOURCE
                        result = subprocess.run(
                            [shell, "-c", script, "probe-check", str(source), manager, host],
                            text=True, capture_output=True, cwd=root, timeout=5,
                            env={"PATH": str(bin_dir), "HOME": str(root / "home"),
                                 "CALL_LOG": str(call_log),
                                 "AICODE_LIB_DIR": str(root / "no-lib")},
                        )
                        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                        self.assertEqual("probe=0\n" if expected_url else "probe=1\n", result.stdout)
                        calls = call_log.read_text().splitlines() if call_log.exists() else []
                        self.assertEqual([expected_url] if expected_url else [], calls)

    def test_probe_status_and_offline_fallback(self):
        shell = shutil.which("sh")
        awk = shutil.which("awk")
        self.assertIsNotNone(shell)
        self.assertIsNotNone(awk)
        script = r'''
. "$1" || exit 10
PMGR=apk
MIRRORS="mirrors.huaweicloud.com mirrors.tuna.tsinghua.edu.cn"
if command -v curl >/dev/null || command -v wget >/dev/null; then exit 13; fi
probe_mirror mirrors.huaweicloud.com && exit 11
pick_mirror || exit 12
printf 'offline: %s\n' "$MIRROR"
http_code() { printf '%s' "$status"; }
for PMGR in apk xbps apt dnf yum pacman; do
    printf '%s:' "$PMGR"
    for status in 199 200 299 300 399 400 499 500 junk:200 200:junk 200000; do
        if probe_mirror mirrors.tuna.tsinghua.edu.cn; then printf ' %s' "$status"; fi
    done
    printf '\n'
done
'''
        with tempfile.TemporaryDirectory(prefix="probe-status-") as temp:
            root = Path(temp)
            (root / "awk").symlink_to(awk)
            result = subprocess.run(
                [shell, "-c", script, "probe", str(SOURCE)], cwd=root, timeout=5,
                text=True, capture_output=True,
                env={"PATH": temp, "HOME": temp, "AICODE_LIB_DIR": str(root / "no-lib")},
            )
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual([
                "offline: mirrors.huaweicloud.com", "apk: 200 299", "xbps: 200 299",
                "apt: 200 299 300 399", "dnf: 200 299 300 399 400 499",
                "yum: 200 299 300 399 400 499", "pacman: 200 299 300 399 400 499",
            ], result.stdout.splitlines())

    def _run_https_download(self, mode, location="", home_suffix="", home_name="home", run_launcher=False, fail_tar=False, symlink_bin=False, missing_binary=False):
        shell = shutil.which("sh")
        self.assertIsNotNone(shell)
        script = r'''
_safe() { for arg; do case "$arg" in "$TEST_ROOT"/*) ;; *) exit 97 ;; esac; done; }
mkdir() { [ "$1" = -p ] && shift; _safe "$@"; command MKDIR -p "$@"; }
chmod() { [ "$1" = +x ] || return 97; shift; _safe "$@"; printf 'chmod_path:%s\n' "$1"; command CHMOD +x "$@" || return; [ "${RUN_WRAPPER:-0}" != 1 ] || "$1" wrapper-argument; }
sed() { command SED "$@"; }
tar() {
    [ "$1" = -xzf ] && [ "$3" = -C ] || return 97
    _safe "$2" "$4" || return
    printf 'tar_dest:%s\n' "$4"
    mkdir -p "$4/bin" || return
    if [ "${MISSING_BINARY:-0}" != 1 ]; then
        printf '#!/bin/sh\nprintf "launcher_arg:%%s\n" "$@" >> "%s/launcher-args"\n' "$TEST_ROOT" > "$4/bin/lua-language-server" || return
        command CHMOD +x "$4/bin/lua-language-server" || return
    fi
    [ "${FAIL_TAR:-0}" != 1 ]
}
mktemp() { _safe "$@"; command MKTEMP "$@"; }
rm() { case "$1" in -f|-rf) _safe "$3"; command RM "$@" ;; *) return 97 ;; esac; }
uname() { printf '%s\n' aarch64; }
curl() {
    [ "$1" = -q ] || return 97
    headers= target= request=
    while [ "$#" -gt 0 ]; do
        case "$1" in
            -q|-sS) ;;
            --proto) shift; [ "$1" = '=https' ] || return 97 ;;
            --max-redirs) shift; [ "$1" = 0 ] || return 97 ;;
            -w) shift; [ "$1" = '%{http_code}' ] || return 97 ;;
            -D) shift; headers=$1 ;;
            -o) shift; target=$1 ;;
            --) shift; request=$1; shift; [ "$#" -eq 0 ] || return 97; break ;;
            *) return 97 ;;
        esac
        shift
    done
    _safe "$headers" "$target"
    printf '%s\n' "$request" >> "$TEST_ROOT/calls"
    status=302
    redirect=$LOCATION
    case "$MODE" in
        official)
            case "$request" in
                "$TEST_ORIGIN") redirect=/relative-asset ;;
                https://github.com/relative-asset) status=307; redirect=$TEST_ASSET ;;
                "$TEST_ASSET") status=200; redirect= ;;
                *) return 97 ;;
            esac
            ;;
        fallback|home-trailing|home-special|home-newline|tar-failure|tar-missing-binary|bin-symlink)
            case "$request" in
                "$LUA_LS_MIRROR$TEST_ORIGIN") status=503 ;;
                "$TEST_ORIGIN") redirect=$TEST_ASSET ;;
                "$TEST_ASSET") status=200; redirect= ;;
                *) return 97 ;;
            esac
            ;;
        loop) redirect=$TEST_ORIGIN ;;
        http-*) status=${MODE#http-}; redirect=$TEST_ASSET ;;
        curl-error) return 7 ;;
    esac
    printf 'HTTP/1.1 100 Continue\r\nLocation: https://external.test/ignored\r\n\r\nHTTP/2 %s\r\n' "$status" > "$headers"
    [ -z "$redirect" ] || printf 'lOcAtIoN:\t%s \t\r\n' "$redirect" >> "$headers"
    printf '\r\n' >> "$headers"
    printf 'asset payload\n' > "$target"
    printf '%s' "$status"
}
. "$1" || exit 96
TEST_ORIGIN="https://github.com/LuaLS/lua-language-server/releases/download/${LUA_LS_VERSION}/lua-language-server-${LUA_LS_VERSION}-linux-arm64.tar.gz"
TEST_ASSET='https://release-assets.githubusercontent.com/asset?download=1'
if [ "$MODE" = fallback ]; then
    # Stop before installation; only exercise mirror failure and direct download.
    safe_path_under() { return 1; }
    install_lua_ls_release
    operation_rc=$?
elif [ "$MODE" = home-trailing ] || [ "$MODE" = home-special ] || [ "$MODE" = home-newline ] || [ "$MODE" = tar-failure ] || [ "$MODE" = tar-missing-binary ] || [ "$MODE" = bin-symlink ]; then
    install_lua_ls_release
    operation_rc=$?
    printf 'install_rc:%s\n' "$operation_rc"
else
    download_https "$TEST_ORIGIN" "$TEST_ROOT/archive"
    operation_rc=$?
fi
[ ! -e "$TEST_ROOT/pwned" ] || printf 'wrapper_injected\n'
[ ! -e "$HOME/.aharou/bin/lua-language-server" ] || printf 'launcher_present\n'
[ ! -e "$HOME/.aharou/lsp/lua-language-server" ] || printf 'install_dir_present\n'
[ ! -e "$TEST_ROOT/outside/lua-language-server" ] || printf 'outside_launcher_present\n'
if [ -f "$TEST_ROOT/launcher-args" ]; then
    while IFS= read -r line; do printf 'launcher_result:%s\n' "$line"; done < "$TEST_ROOT/launcher-args"
fi
exit "$operation_rc"
'''
        for name in ("mktemp", "rm", "mkdir", "chmod", "sed"):
            executable = shutil.which(name)
            self.assertIsNotNone(executable)
            script = script.replace(name.upper(), shlex.quote(executable))
        with tempfile.TemporaryDirectory(prefix="env-download-") as temp:
            root = Path(temp).resolve()
            home = root / home_name
            home.parent.mkdir(parents=True, exist_ok=True)
            home.mkdir()
            if symlink_bin:
                (home / ".aharou").mkdir()
                outside = root / "outside"
                outside.mkdir()
                (home / ".aharou" / "bin").symlink_to(outside, target_is_directory=True)
            result = subprocess.run(
                [shell, "-c", script, "download-check", str(SOURCE)],
                text=True, capture_output=True, cwd=root, timeout=5,
                env={"PATH": "/nonexistent", "HOME": str(home) + home_suffix,
                     "TMPDIR": str(root), "TEST_ROOT": str(root), "MODE": mode,
                     "LOCATION": location, "AICODE_LIB_DIR": str(root / "no-lib"),
                     "RUN_WRAPPER": "1" if run_launcher else "0", "FAIL_TAR": "1" if fail_tar else "0",
                     "MISSING_BINARY": "1" if missing_binary else "0"},
            )
            calls = root / "calls"
            requests = calls.read_text().splitlines() if calls.exists() else []
            archive = root / "archive"
            payload = archive.read_bytes() if archive.exists() else None
            self.assertEqual(list(root.glob("aharou-lsp*")), [], result.stderr)
            return result, requests, payload

    def test_https_download_allows_official_asset_and_fallback(self):
        for mode, hosts in (
            ("official", ["github.com", "github.com", "release-assets.githubusercontent.com"]),
            ("fallback", ["v6.gh-proxy.org", "github.com", "release-assets.githubusercontent.com"]),
        ):
            with self.subTest(mode=mode):
                result, requests, payload = self._run_https_download(mode)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertEqual([url.split("/")[2] for url in requests], hosts)
                if mode == "official":
                    self.assertEqual(requests[1], "https://github.com/relative-asset")
                    self.assertEqual(payload, b"asset payload\n")

    def test_lua_ls_install_normalizes_home_trailing_slash(self):
        result, requests, _ = self._run_https_download("home-trailing", home_suffix="///")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertEqual([url.split("/")[2] for url in requests], [
            "v6.gh-proxy.org", "github.com", "release-assets.githubusercontent.com",
        ])
        self.assertIn("tar_dest:", result.stdout)
        self.assertIn("chmod_path:", result.stdout)
        self.assertNotIn("Lua 语言服务器安装路径不安全", result.stdout)
        self.assertIn("已安装 Lua 语言服务器 3.19.1", result.stdout)
        self.assertNotIn("//.aharou", result.stdout)

    def test_lua_ls_launcher_quotes_home_metacharacters(self):
        result, requests, payload = self._run_https_download(
            "home-special", home_name="""home with ' quote ;literal""", run_launcher=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("install_rc:0", result.stdout)
        self.assertNotIn("wrapper_injected", result.stdout)
        self.assertIn("launcher_result:launcher_arg:wrapper-argument", result.stdout)

    def test_lua_ls_tar_failure_cleans_partial_install(self):
        result, requests, payload = self._run_https_download("tar-failure", fail_tar=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("install_rc:0", result.stdout)
        self.assertNotIn("已安装 Lua 语言服务器", result.stdout)
        self.assertIn("解压失败", result.stdout)
        self.assertNotIn("launcher_present", result.stdout)
        self.assertNotIn("install_dir_present", result.stdout)

    def test_lua_ls_rejects_symlinked_launcher_directory(self):
        result, requests, payload = self._run_https_download("bin-symlink", symlink_bin=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("install_rc:0", result.stdout)
        self.assertIn("安装路径不安全", result.stdout)
        self.assertNotIn("outside_launcher_present", result.stdout)
        self.assertNotIn("launcher_present", result.stdout)

    def test_lua_ls_rejects_home_newline(self):
        result, _, _ = self._run_https_download("home-newline", home_name="home" + chr(10) + "line")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("HOME 路径含换行", result.stdout)
        self.assertNotIn("launcher_present", result.stdout)
        self.assertNotIn("install_dir_present", result.stdout)

    def test_lua_ls_tar_success_without_binary_cleans_partial_install(self):
        result, _, _ = self._run_https_download("tar-missing-binary", missing_binary=True)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("缺少可执行文件", result.stdout)
        self.assertNotIn("已安装 Lua 语言服务器", result.stdout)
        self.assertNotIn("launcher_present", result.stdout)
        self.assertNotIn("install_dir_present", result.stdout)

    def test_https_download_rejects_redirect_targets_before_next_request(self):
        for location in (
            "https://external.test/asset", "https://github.com.evil.test/asset",
            "https://127.0.0.1/asset", "https://[::1]/asset",
            "https://user@github.com/asset", "https://github.com:443/asset",
            "http://github.com/asset", "//github.com/asset", "../asset",
            "asset", "?asset=1", "#asset", "file:///etc/passwd",
            "https://github.com/a b", "https://github.com/a\tb",
            "https://github.com/a\\b", "/a b", "/a\\b",
        ):
            with self.subTest(location=location):
                result, requests, _ = self._run_https_download("denied", location)
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertEqual(len(requests), 1, requests)

    def test_https_download_stops_after_five_redirects(self):
        result, requests, _ = self._run_https_download("loop")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertEqual(len(requests), 6, requests)
        self.assertEqual(len(set(requests)), 1)

    def test_https_download_rejects_missing_location_and_errors(self):
        for mode, location in (
            ("missing-location", ""), ("missing-location", " \t"),
            ("http-400", ""), ("http-404", ""), ("http-503", ""),
            ("curl-error", ""),
        ):
            with self.subTest(mode=mode, location=location):
                result, requests, _ = self._run_https_download(mode, location)
                self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                self.assertEqual(len(requests), 1, requests)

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
