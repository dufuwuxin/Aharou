#!/usr/bin/env python3
"""Offline rootfs sync regressions; no real network or upload is allowed."""

import ast
import contextlib
import copy
import errno
import hashlib
import importlib.util
import io
import json
import posixpath
import tarfile
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location("container_sync", ROOT / ".github/scripts/sync-container-images.py")
assert SPEC is not None
LOADER = SPEC.loader
assert LOADER is not None
SYNC = importlib.util.module_from_spec(SPEC)
LOADER.exec_module(SYNC)


class ContainerImageSyncTest(unittest.TestCase):
    def setUp(self):
        self.network = patch("urllib.request.urlopen", side_effect=AssertionError("real network forbidden"))
        self.network.start()
        self.addCleanup(self.network.stop)
        self.entry = {
            "id": "void-glibc", "name": "Void Linux (glibc)", "distro": "void",
            "version": "0", "sizeBytes": 0,
            "path": "live/current/void-{abi}-ROOTFS-0.tar.xz",
            "paths": {"aharou": "void-glibc-{abi}.tar.xz"},
            "abiNames": {"arm64": "aarch64"},
        }
        self.payload = b"isolated rootfs payload"
        self.digest = hashlib.sha256(self.payload).hexdigest()
        self.info = {
            "version": "20250202", "base": "https://repo-default.voidlinux.org",
            "urls": {"arm64": "https://repo-default.voidlinux.org/live/current/void-aarch64-ROOTFS-20250202.tar.xz"},
            "sizes": {"arm64": len(self.payload)}, "extra": "fixture",
        }

    def test_ensure_release_error_falls_back_to_existing_release(self):
        existing = {"id": "fixture", "tag_name": "container-images"}
        with patch.object(SYNC, "get_release", side_effect=[None, existing]) as get_release, \
                patch.object(SYNC, "cnb_post", side_effect=RuntimeError("network unavailable")), \
                contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(SYNC.ensure_release(), existing)
        self.assertEqual(get_release.call_count, 2)

    def test_arch_signature_requires_official_build_fingerprint(self):
        with patch.object(SYNC.subprocess, "run", return_value=SimpleNamespace(
                returncode=0,
                stdout="[GNUPG:] VALIDSIG 0000000000000000000000000000000000000000 20261208 0 0 4 0 1 10 00 "
                       "68B3537F39A313B3E574D06777193F152BDBE6A6\n",
                stderr="")):
            self.assertTrue(SYNC.verify_arch_signature("rootfs.tar.gz", "rootfs.tar.gz.sig"))

        with patch.object(SYNC.subprocess, "run", return_value=SimpleNamespace(
                returncode=0,
                stdout="[GNUPG:] VALIDSIG 0000000000000000000000000000000000000000 20261208 0 0 4 0 1 10 00\n",
                stderr="")):
            self.assertFalse(SYNC.verify_arch_signature("rootfs.tar.gz", "rootfs.tar.gz.sig"))

    def test_arch_signature_is_verified_before_extraction(self):
        entry = copy.deepcopy(self.entry)
        entry.update({"id": "arch-aarch64", "name": "Arch Linux ARM", "distro": "arch"})
        entry["paths"]["aharou"] = "arch-{abi}.tar.gz"
        url = "http://os.archlinuxarm.org/rootfs.tar.gz"
        info = {"version": "20261208", "urls": {"arm64": url}}
        events = []

        def download(source, dest):
            events.append(("download", source))
            return True

        def verify(archive, signature):
            events.append(("verify", archive, signature))
            return True

        def slim(archive, output, distro):
            events.append(("slim", archive, output, distro))
            Path(output).write_bytes(b"slim")

        with patch.object(SYNC, "ensure_release", return_value={"id": "fixture", "assets": []}), \
                patch.object(SYNC, "download", side_effect=download), \
                patch.object(SYNC, "verify_arch_signature", side_effect=verify), \
                patch.object(SYNC, "slim_rootfs", side_effect=slim), \
                patch.object(SYNC, "sha256_file", return_value="a" * 64), \
                patch.object(SYNC, "upload", return_value=True), \
                contextlib.redirect_stdout(io.StringIO()):
            applied, failed = SYNC.apply_changes([{"entry": entry, "info": info}])
        self.assertEqual(len(applied), 1)
        self.assertEqual(failed, [])
        self.assertEqual([event[0] for event in events], ["download", "download", "verify", "slim"])
        self.assertEqual(events[1][1], url + ".sig")

    def test_manjaro_digest_mismatch_stops_before_extraction(self):
        entry = copy.deepcopy(self.entry)
        entry.update({"id": "manjaro", "name": "Manjaro ARM", "distro": "manjaro"})
        entry["paths"]["aharou"] = "manjaro-{abi}.tar.gz"
        info = {"version": "20261208", "urls": {"arm64": "https://github.com/manjaro-arm/rootfs/rootfs.tar.gz"},
                "checksums": {"arm64": "0" * 64}}

        def download(source, dest):
            Path(dest).write_bytes(self.payload)
            return True

        with patch.object(SYNC, "ensure_release", return_value={"id": "fixture", "assets": []}), \
                patch.object(SYNC, "download", side_effect=download), \
                patch.object(SYNC, "slim_rootfs") as slim, patch.object(SYNC, "upload") as upload, \
                contextlib.redirect_stdout(io.StringIO()):
            applied, failed = SYNC.apply_changes([{"entry": entry, "info": info}])
        self.assertEqual(applied, [])
        self.assertTrue(failed)
        slim.assert_not_called()
        upload.assert_not_called()

    def test_download_replaces_links_without_following_victim(self):
        for kind in ("symlink", "hardlink"):
            with self.subTest(kind=kind), tempfile.TemporaryDirectory(prefix="download-output-") as temp:
                root = Path(temp)
                destination = Path(SYNC.safe_asset_path(str(root), "asset.tar.gz"))
                victim = root / "victim.txt"
                victim.write_bytes(b"old")
                if kind == "symlink":
                    destination.symlink_to(victim)
                else:
                    destination.hardlink_to(victim)
                response = contextlib.nullcontext(io.BytesIO(self.payload))
                with (
                        patch.object(SYNC.urllib.request, "urlopen", return_value=response),
                        patch.object(SYNC.time, "sleep"),
                ):
                    self.assertTrue(SYNC.download("https://fixture.invalid/asset.tar.gz", str(destination)))
                self.assertEqual(victim.read_bytes(), b"old")
                self.assertEqual(destination.read_bytes(), self.payload)
                self.assertFalse(destination.is_symlink())

    def test_download_retries_and_reports_cleanup_failure_context(self):
        with tempfile.TemporaryDirectory(prefix="download-retry-") as temp:
            destination = Path(temp) / "asset.tar.gz"
            response = contextlib.nullcontext(io.BytesIO(self.payload))
            original_unlink = SYNC.os.unlink
            original_close = SYNC.os.close
            original_open_temp = SYNC._open_temp_output
            directory_fds = []
            closed_fds = []
            unlink_calls = []

            def open_temp(dest):
                result = original_open_temp(dest)
                directory_fds.append(result[0])
                return result

            def unlink(name, *args, **kwargs):
                unlink_calls.append((name, kwargs.get("dir_fd")))
                if len(unlink_calls) == 1:
                    raise OSError(errno.EIO, "fixture cleanup failure")
                return original_unlink(name, *args, **kwargs)

            def close(fd):
                closed_fds.append(fd)
                return original_close(fd)

            output = io.StringIO()
            with (
                    patch.object(SYNC.urllib.request, "urlopen", side_effect=[
                        OSError(errno.ETIMEDOUT, "fixture transport failure"), response,
                    ]) as request,
                    patch.object(SYNC.os, "unlink", side_effect=unlink),
                    patch.object(SYNC.os, "close", side_effect=close),
                    patch.object(SYNC, "_open_temp_output", side_effect=open_temp),
                    patch.object(SYNC.time, "sleep") as sleep,
                    contextlib.redirect_stdout(output),
            ):
                self.assertTrue(SYNC.download("https://fixture.invalid/asset.tar.gz", str(destination)))

            self.assertEqual(request.call_count, 2)
            sleep.assert_called_once_with(2)
            self.assertIn("fixture cleanup failure", output.getvalue())
            self.assertIn("fixture transport failure", output.getvalue())
            self.assertNotIn(str(destination), output.getvalue())
            self.assertEqual(destination.read_bytes(), self.payload)
            self.assertEqual(len(directory_fds), 2)
            self.assertTrue(all(fd in closed_fds for fd in directory_fds))
            self.assertEqual(unlink_calls[0][1], directory_fds[0])

    def test_download_exhaustion_skips_final_sleep(self):
        with tempfile.TemporaryDirectory(prefix="download-exhausted-") as temp:
            destination = Path(temp) / "asset.tar.gz"
            original_unlink = SYNC.os.unlink
            unlink_calls = []
            output = io.StringIO()

            def unlink(name, *args, **kwargs):
                unlink_calls.append(name)
                if len(unlink_calls) == 3:
                    raise OSError(errno.EIO, "fixture final cleanup failure")
                return original_unlink(name, *args, **kwargs)

            with (
                    patch.object(
                        SYNC.urllib.request, "urlopen",
                        side_effect=OSError(errno.EIO, "fixture transport failure"),
                    ) as request,
                    patch.object(SYNC.os, "unlink", side_effect=unlink),
                    patch.object(SYNC.time, "sleep") as sleep,
                    contextlib.redirect_stdout(output),
            ):
                self.assertFalse(SYNC.download("https://fixture.invalid/asset.tar.gz", str(destination)))

            self.assertEqual(request.call_count, 3)
            self.assertEqual(len(unlink_calls), 3)
            self.assertEqual([call.args[0] for call in sleep.call_args_list], [2, 4])
            self.assertIn("fixture final cleanup failure", output.getvalue())
            self.assertIn("fixture transport failure", output.getvalue())
            self.assertFalse(destination.exists())


    def test_slim_rootfs_chains_cleanup_error_without_replacing_error(self):
        with tempfile.TemporaryDirectory(prefix="slim-rootfs-cleanup-") as temp:
            root = Path(temp)
            source = root / "rootfs.tar.gz"
            with tarfile.open(source, "w:gz") as archive:
                member = tarfile.TarInfo("etc/os-release")
                member.size = len(self.payload)
                archive.addfile(member, io.BytesIO(self.payload))

            destination = root / "slim.tar.gz"
            replace_error = OSError(errno.ENOSPC, "fixture publish failure")
            cleanup_error = OSError(errno.EIO, "fixture cleanup failure")
            original_unlink = SYNC.os.unlink
            original_close = SYNC.os.close
            original_open_temp = SYNC._open_temp_output
            directory_fds = []
            closed_fds = []
            unlink_calls = []

            def open_temp(dest):
                result = original_open_temp(dest)
                directory_fds.append(result[0])
                return result

            def unlink(name, *args, **kwargs):
                unlink_calls.append((name, kwargs.get("dir_fd")))
                if len(unlink_calls) == 1:
                    raise cleanup_error
                return original_unlink(name, *args, **kwargs)

            def close(fd):
                closed_fds.append(fd)
                return original_close(fd)

            with (
                    patch.object(SYNC.os, "replace", side_effect=replace_error),
                    patch.object(SYNC.os, "unlink", side_effect=unlink),
                    patch.object(SYNC.os, "close", side_effect=close),
                    patch.object(SYNC, "_open_temp_output", side_effect=open_temp),
            ):
                with self.assertRaises(OSError) as raised:
                    SYNC.slim_rootfs(str(source), str(destination))

            self.assertIs(raised.exception, replace_error)
            self.assertIs(raised.exception.__cause__, cleanup_error)
            self.assertEqual(len(directory_fds), 1)
            self.assertIn(directory_fds[0], closed_fds)
            self.assertEqual(unlink_calls[0][1], directory_fds[0])

    def test_temp_output_rejects_symlink_parent(self):
        with tempfile.TemporaryDirectory(prefix="temp-output-parent-") as temp:
            root = Path(temp)
            outside = root / "outside"
            outside.mkdir()
            link = root / "linked"
            link.symlink_to(outside, target_is_directory=True)
            with self.assertRaises(OSError):
                SYNC._open_temp_output(str(link / "asset.tar.gz"))
            self.assertEqual(list(outside.iterdir()), [])

    def test_failed_arch_signature_stops_before_extraction_and_upload(self):
        entry = copy.deepcopy(self.entry)
        entry.update({"id": "arch-aarch64", "name": "Arch Linux ARM", "distro": "arch"})
        entry["paths"]["aharou"] = "arch-{abi}.tar.gz"
        info = {"version": "20261208", "urls": {"arm64": "http://os.archlinuxarm.org/rootfs.tar.gz"}}
        change = {"entry": entry, "info": info}
        with patch.object(SYNC, "ensure_release", return_value={"id": "fixture", "assets": []}), \
                patch.object(SYNC, "download", return_value=True), \
                patch.object(SYNC, "verify_arch_signature", return_value=False), \
                patch.object(SYNC, "slim_rootfs") as slim, patch.object(SYNC, "upload") as upload, \
                contextlib.redirect_stdout(io.StringIO()):
            applied, failed = SYNC.apply_changes([change])
        self.assertEqual(applied, [])
        self.assertTrue(failed)
        slim.assert_not_called()
        upload.assert_not_called()

    def test_manjaro_discovery_requires_github_asset_digest(self):
        entry = copy.deepcopy(self.entry)
        entry.update({"id": "manjaro", "name": "Manjaro ARM", "distro": "manjaro"})
        response = {"tag_name": "20261208", "assets": [{
            "name": "Manjaro-ARM-aarch64-latest.tar.gz",
            "browser_download_url": "https://github.com/manjaro-arm/rootfs/releases/download/20261208/Manjaro-ARM-aarch64-latest.tar.gz",
            "digest": "sha256:" + "a" * 64,
        }]}
        with patch.object(SYNC, "http_text", return_value=json.dumps(response)):
            info = SYNC.discover(entry, None)
        self.assertEqual(info["checksums"], {"arm64": "a" * 64})
        response["assets"][0].pop("digest")
        with patch.object(SYNC, "http_text", return_value=json.dumps(response)):
            with self.assertRaisesRegex(RuntimeError, "SHA256"):
                SYNC.discover(entry, None)

    def test_slim_rootfs_rejects_path_traversal_members(self):
        with tempfile.TemporaryDirectory(prefix="slim-rootfs-test-") as temp:
            root = Path(temp)
            source = root / "hostile.tar.gz"
            outside = root / "outside.txt"
            payload = b"must not escape"
            with tarfile.open(source, "w:gz") as archive:
                member = tarfile.TarInfo("../outside.txt")
                member.size = len(payload)
                archive.addfile(member, io.BytesIO(payload))

            with self.assertRaises(tarfile.OutsideDestinationError):
                SYNC.slim_rootfs(str(source), str(root / "slim.tar.gz"))
            self.assertFalse(outside.exists())

    def test_slim_rootfs_rejects_external_symlink_members(self):
        with tempfile.TemporaryDirectory(prefix="slim-rootfs-test-") as temp:
            root = Path(temp)
            source = root / "hostile-link.tar.gz"
            work = root / "work"
            outside = root / "outside.txt"
            payload = b"must not escape"
            with tarfile.open(source, "w:gz") as archive:
                link = tarfile.TarInfo("escape")
                link.type = tarfile.SYMTYPE
                link.linkname = "../outside.txt"
                archive.addfile(link)
                member = tarfile.TarInfo("escape/outside.txt")
                member.size = len(payload)
                archive.addfile(member, io.BytesIO(payload))

            with patch.object(SYNC.tempfile, "mkdtemp", return_value=str(work)):
                with self.assertRaises(tarfile.FilterError):
                    SYNC.slim_rootfs(str(source), str(root / "slim.tar.gz"))
            self.assertFalse(outside.exists())

    def test_slim_rootfs_preserves_in_root_files(self):
        with tempfile.TemporaryDirectory(prefix="slim-rootfs-test-") as temp:
            root = Path(temp)
            source = root / "rootfs.tar.gz"
            payload = b"rootfs"
            with tarfile.open(source, "w:gz") as archive:
                member = tarfile.TarInfo("etc/os-release")
                member.size = len(payload)
                archive.addfile(member, io.BytesIO(payload))

            output = root / "slim.tar.gz"
            SYNC.slim_rootfs(str(source), str(output))
            with tarfile.open(output, "r:gz") as archive:
                self.assertEqual(archive.extractfile("etc/os-release").read(), payload)

    def test_slim_rootfs_replaces_links_without_following_victim(self):
        for kind in ("symlink", "hardlink"):
            with self.subTest(kind=kind), tempfile.TemporaryDirectory(prefix="slim-rootfs-link-") as temp:
                root = Path(temp)
                source = root / "rootfs.tar.gz"
                payload = b"rootfs"
                with tarfile.open(source, "w:gz") as archive:
                    member = tarfile.TarInfo("etc/os-release")
                    member.size = len(payload)
                    archive.addfile(member, io.BytesIO(payload))

                victim = root / "victim.tar.gz"
                victim.write_bytes(b"old")
                output = root / "slim.tar.gz"
                if kind == "symlink":
                    output.symlink_to(victim)
                else:
                    output.hardlink_to(victim)
                SYNC.slim_rootfs(str(source), str(output))
                self.assertEqual(victim.read_bytes(), b"old")
                with tarfile.open(output, "r:gz") as archive:
                    self.assertEqual(archive.extractfile("etc/os-release").read(), payload)

    def test_rootfs_filter_rewrites_safe_absolute_symlink_inside_root(self):
        member = tarfile.TarInfo("bin")
        member.type = tarfile.SYMTYPE
        member.linkname = "/usr/bin"
        safe = SYNC.rootfs_data_filter(member, "/tmp/rootfs")
        self.assertEqual(safe.linkname, "usr/bin")
        self.assertEqual(posixpath.normpath(posixpath.join(posixpath.dirname(safe.name), safe.linkname)), "usr/bin")

    def test_rootfs_filter_rejects_absolute_symlink_outside_root(self):
        member = tarfile.TarInfo("etc/escape")
        member.type = tarfile.SYMTYPE
        member.linkname = "/../../outside"
        with self.assertRaises(tarfile.FilterError):
            SYNC.rootfs_data_filter(member, "/tmp/rootfs")

    def test_rootfs_filter_keeps_absolute_hardlink_inside_root(self):
        member = tarfile.TarInfo("etc/os-release.hard")
        member.type = tarfile.LNKTYPE
        member.linkname = "/etc/os-release"
        safe = SYNC.rootfs_data_filter(member, "/tmp/rootfs")
        self.assertEqual(safe.linkname, "etc/os-release")

    def test_safe_data_filter_preserves_in_root_links(self):
        with tempfile.TemporaryDirectory(prefix="slim-rootfs-test-") as temp:
            root = Path(temp)
            source = root / "rootfs.tar.gz"
            extracted = root / "extracted"
            payload = b"rootfs"
            with tarfile.open(source, "w:gz") as archive:
                member = tarfile.TarInfo("etc/os-release")
                member.size = len(payload)
                archive.addfile(member, io.BytesIO(payload))
                symlink = tarfile.TarInfo("etc/os-release.link")
                symlink.type = tarfile.SYMTYPE
                symlink.linkname = "os-release"
                archive.addfile(symlink)
                hardlink = tarfile.TarInfo("etc/os-release.hard")
                hardlink.type = tarfile.LNKTYPE
                hardlink.linkname = "etc/os-release"
                archive.addfile(hardlink)

            with tarfile.open(source, "r:gz") as archive:
                safe_symlink = tarfile.data_filter(archive.getmember("etc/os-release.link"), str(extracted))
                safe_hardlink = tarfile.data_filter(archive.getmember("etc/os-release.hard"), str(extracted))
            self.assertTrue(safe_symlink.issym())
            self.assertTrue(safe_hardlink.islnk())
            self.assertEqual(safe_hardlink.linkname, "etc/os-release")

    def test_manifest_asset_names_cannot_escape_download_directory(self):
        for name in ("../outside.tar.xz", "/tmp/outside.tar.xz", "nested/file.tar", "nested\\\\file.tar", ""):
            entry = copy.deepcopy(self.entry)
            entry["paths"]["aharou"] = name
            with self.subTest(name=name), self.assertRaises(ValueError):
                SYNC.asset_name(entry, "arm64")

        entry = copy.deepcopy(self.entry)
        entry.update({"distro": "arch", "version": "0"})
        entry["paths"]["aharou"] = "../outside.tar.xz"
        info = {"version": "20250202", "urls": {"arm64": "https://fixture.invalid/rootfs.tar.gz"}}
        with patch.object(SYNC, "ensure_release", return_value={"id": "fixture", "assets": []}), patch.object(SYNC, "download") as download:
            with self.assertRaises(ValueError):
                SYNC.apply_changes([{"entry": entry, "info": info}])
        download.assert_not_called()

    def test_safe_asset_path_rejects_existing_symlink(self):
        with tempfile.TemporaryDirectory(prefix="asset-path-test-") as temp:
            root = Path(temp)
            outside = root / "outside"
            outside.write_text("secret", encoding="utf-8")
            link = root / "asset.tar.xz"
            link.symlink_to(outside)
            with self.assertRaisesRegex(ValueError, "unsafe release asset path"):
                SYNC.safe_asset_path(temp, link.name)

    def test_cnb_release_asset_names_cannot_escape_download_directory(self):
        path = ROOT / ".github/scripts" / "sync-cnb-releases.py"
        spec = importlib.util.spec_from_file_location("cnb_release_sync", path)
        assert spec is not None and spec.loader is not None
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        self.assertEqual(module.validate_asset_name("voice-model.tar.gz"), "voice-model.tar.gz")
        for name in ("../outside", "nested/file.tar", "nested\\file.tar", "..", ""):
            with self.subTest(name=name), self.assertRaises(ValueError):
                module.validate_asset_name(name)

    def test_http_json_preserves_retry_error_contract(self):
        for filename in ("sync-container-images.py", "sync-cnb-releases.py"):
            spec = importlib.util.spec_from_file_location("fixture_sync", ROOT / ".github/scripts" / filename)
            assert spec is not None
            loader = spec.loader
            assert loader is not None
            module = importlib.util.module_from_spec(spec)
            loader.exec_module(module)
            with self.subTest(module=filename), self.assertRaisesRegex(
                    TypeError, "exceptions must derive from BaseException"):
                module.http_json("https://fixture.invalid", retries=0)
            error = OSError("fixture transport failure")
            with patch.object(module.urllib.request, "urlopen", side_effect=error) as request, \
                    patch.object(module.time, "sleep"), contextlib.redirect_stdout(io.StringIO()):
                with self.assertRaises(OSError) as raised:
                    module.http_json("https://fixture.invalid", retries=2)
            self.assertIs(raised.exception, error)
            self.assertEqual(request.call_count, 2)

    def test_import_fixtures_reject_missing_spec_and_loader(self):
        for name in ("test_check_tawcroot_assets.py", "test_container_image_sync.py",
                     "test_plugin_preflight.py", "test_security_audit.py"):
            path = ROOT / ".github/scripts" / name
            tree = ast.parse(path.read_text())
            prefix = ast.Module(body=tree.body[:next(
                index for index, node in enumerate(tree.body) if isinstance(node, ast.ClassDef)
            )], type_ignores=[])
            for spec in (None, importlib.machinery.ModuleSpec("fixture", None)):
                with self.subTest(module=name, spec=spec), \
                        patch.object(importlib.util, "spec_from_file_location", return_value=spec), \
                        self.assertRaises(AssertionError):
                    exec(compile(prefix, str(path), "exec"), {"__file__": str(path)})

    def test_retire_offline_removes_alpine_and_foreign_architectures(self):
        original = {"sources": {"official": {"distros": {"alpine": "old", "ubuntu": "keep"}}},
                    "images": [dict(self.entry),
                               dict(self.entry, id="alpine-old", distro="alpine"),
                               dict(self.entry, id="amd64-only", abiNames={"x86_64": "amd64"})]}
        original["images"][0]["sha256ByAbi"] = {"arm64": "preserved", "x86_64": "remove"}
        with tempfile.TemporaryDirectory() as directory:
            paths = [str(Path(directory) / name) for name in ("one.json", "two.json")]
            for path in paths:
                Path(path).write_text(json.dumps(original))
            with patch.object(SYNC, "MANIFESTS", paths), patch("sys.argv", ["sync", "--retire-unsupported"]):
                self.assertEqual(0, SYNC.main())
                first = Path(paths[0]).read_bytes()
                self.assertEqual(0, SYNC.main())
                self.assertEqual(first, Path(paths[1]).read_bytes())
            data = json.loads(first)
            self.assertEqual(["void-glibc"], [e["id"] for e in data["images"]])
            self.assertEqual({"arm64": "preserved"}, data["images"][0]["sha256ByAbi"])
            self.assertEqual({"ubuntu": "keep"}, data["sources"]["official"]["distros"])

    def test_void_is_a_supported_cli_distro(self):
        with patch("sys.argv", ["sync", "--distro", "void"]):
            self.assertEqual(SYNC.parse_args().distro, "void")

    def test_void_path_is_glibc_rootfs_not_iso_or_musl(self):
        self.assertEqual(SYNC.path_for(self.entry, "20250202"),
                         "live/current/void-{abi}-ROOTFS-20250202.tar.xz")

    def test_discovery_excludes_musl_iso_and_platformfs(self):
        entries = {"void-aarch64-ROOTFS-20250202.tar.xz", "void-aarch64-ROOTFS-20240101.tar.xz",
                   "void-aarch64-musl-ROOTFS-20990101.tar.xz", "void-live-aarch64-20990101-base.iso",
                   "void-rpi-aarch64-PLATFORMFS-20990101.tar.xz"}
        with patch.object(SYNC, "dir_entries", return_value=entries):
            found = SYNC.discover(self.entry, self.info["base"])
        self.assertEqual(found["version"], "20250202")
        self.assertEqual(found["urls"], self.info["urls"])

    def test_discovery_requires_glibc_candidate(self):
        with patch.object(SYNC, "dir_entries", return_value={"void-aarch64-musl-ROOTFS-20250202.tar.xz"}):
            with self.assertRaises(RuntimeError):
                SYNC.discover(self.entry, self.info["base"])

    def test_bsd_checksum_is_matched_by_exact_filename(self):
        text = (f"SHA256 (void-aarch64-musl-ROOTFS-20250202.tar.xz) = {'f' * 64}\n"
                f"SHA256 (void-aarch64-ROOTFS-20250202.tar.xz) = {self.digest.upper()}\n")
        with patch.object(SYNC, "http_text", return_value=text) as fetch:
            self.assertEqual(SYNC.fetch_checksums(self.entry, self.info), {"arm64": self.digest})
        fetch.assert_called_once_with(self.info["base"] + "/live/current/sha256sum.txt")

    def test_missing_malformed_or_duplicate_checksum_is_rejected(self):
        good = f"SHA256 (void-aarch64-ROOTFS-20250202.tar.xz) = {self.digest}\n"
        for text in ("", good.replace(self.digest, "oops"), good + good):
            with self.subTest(text=text), patch.object(SYNC, "http_text", return_value=text):
                with self.assertRaises(RuntimeError):
                    SYNC.fetch_checksums(self.entry, self.info)

    def run_apply(self, *, checksum=None, upload_ok=True, download_ok=True, size=None):
        change = {"entry": self.entry, "info": copy.deepcopy(self.info)}
        before = copy.deepcopy(self.entry)

        def fake_download(url, dest):
            Path(dest).write_bytes(self.payload)
            return download_ok

        release = {"id": "fixture", "assets": [{"name": "void-glibc-aarch64.tar.xz", "size": len(self.payload)}]}
        with patch.object(SYNC, "ensure_release", return_value=release), \
                patch.object(SYNC, "fetch_checksums", return_value={"arm64": checksum or self.digest}), \
                patch.object(SYNC, "download", side_effect=fake_download) as download, \
                patch.object(SYNC, "upload", return_value=upload_ok) as upload, \
                contextlib.redirect_stdout(io.StringIO()):
            if size is not None:
                change["info"]["sizes"]["arm64"] = size
            applied, failed = SYNC.apply_changes([change])
        return applied, failed, download, upload, before

    def test_apply_rechecks_same_size_asset_before_manifest_update(self):
        applied, failed, download, upload, _ = self.run_apply()
        self.assertEqual(len(applied), 1)
        self.assertEqual(failed, [])
        download.assert_called_once()
        upload.assert_called_once()
        self.assertEqual(self.entry["sha256ByAbi"], {"arm64": self.digest})
        self.assertEqual(self.entry["version"], "20250202")
        self.assertEqual(self.entry["sizeBytes"], len(self.payload))

    def test_checksum_mismatch_never_uploads_or_changes_entry(self):
        applied, failed, _, upload, before = self.run_apply(checksum="0" * 64)
        self.assertEqual(applied, [])
        self.assertTrue(failed)
        upload.assert_not_called()
        self.assertEqual(self.entry, before)

    def test_download_size_or_upload_failure_keeps_entry_unchanged(self):
        for kwargs in ({"download_ok": False}, {"size": 999}, {"upload_ok": False}):
            with self.subTest(kwargs=kwargs):
                applied, failed, _, _, before = self.run_apply(**kwargs)
                self.assertEqual(applied, [])
                self.assertTrue(failed)
                self.assertEqual(self.entry, before)

    def test_missing_checksum_prevents_download_and_upload(self):
        change = {"entry": self.entry, "info": self.info}
        with patch.object(SYNC, "ensure_release", return_value={"id": "fixture"}), \
                patch.object(SYNC, "fetch_checksums", side_effect=RuntimeError("missing")), \
                patch.object(SYNC, "download") as download, patch.object(SYNC, "upload") as upload, \
                contextlib.redirect_stdout(io.StringIO()):
            applied, failed = SYNC.apply_changes([change])
        self.assertEqual(applied, [])
        self.assertTrue(failed)
        download.assert_not_called()
        upload.assert_not_called()

    def run_main(self, apply=False, token="", upload_ok=True):
        data = json.loads((ROOT / "resources/data/container-images.json").read_text())
        before = copy.deepcopy(data)
        with tempfile.TemporaryDirectory() as directory, contextlib.ExitStack() as stack:
            manifests = [str(Path(directory) / name) for name in ("assets.json", "data.json")]
            for path in manifests:
                Path(path).write_text(json.dumps(data))
            stack.enter_context(patch.object(SYNC, "MANIFESTS", manifests))
            stack.enter_context(patch.object(SYNC, "parse_args", return_value=SimpleNamespace(
                apply=apply, distro="void", prune_unsupported_abis=False)))
            stack.enter_context(patch.object(SYNC, "CNB_TOKEN", token))
            stack.enter_context(patch.object(SYNC, "probe_versions", return_value=(copy.deepcopy(self.info), None)))
            stack.enter_context(patch.object(SYNC, "probe_artifacts", return_value=(copy.deepcopy(self.info), None)))
            stack.enter_context(patch.object(SYNC, "sync_eol_fields", return_value=[]))
            stack.enter_context(patch.object(SYNC, "report_unlisted_series"))
            stack.enter_context(patch.object(SYNC, "ensure_release", return_value={"id": "fixture"}))
            stack.enter_context(patch.object(SYNC, "fetch_checksums", return_value={"arm64": self.digest}))
            stack.enter_context(patch.object(SYNC, "upload", return_value=upload_ok))

            def fake_download(url, dest):
                Path(dest).write_bytes(self.payload)
                return True

            download = stack.enter_context(patch.object(SYNC, "download", side_effect=fake_download))
            stack.enter_context(contextlib.redirect_stdout(io.StringIO()))
            rc = SYNC.main()
            self.assertEqual(Path(manifests[0]).read_bytes(), Path(manifests[1]).read_bytes())
            return rc, before, json.loads(Path(manifests[0]).read_text()), download.call_count

    def test_dry_run_never_publishes_seed_or_writes_manifest(self):
        rc, before, after, count = self.run_main()
        self.assertEqual(rc, 0)
        self.assertEqual(before, after)
        self.assertEqual(count, 0)

    def test_no_token_never_claims_void_downloadable(self):
        rc, before, after, count = self.run_main(apply=True)
        self.assertEqual(rc, 1)
        self.assertEqual(before, after)
        self.assertEqual(count, 0)

    def test_success_generates_both_manifests_preserving_existing_images(self):
        rc, before, after, count = self.run_main(apply=True, token="fixture")
        self.assertEqual(rc, 0)
        self.assertEqual(count, 1)
        self.assertEqual(after["images"][:-1], before["images"])
        void = after["images"][-1]
        self.assertEqual(void["distro"], "void")
        self.assertEqual(void["sha256ByAbi"], {"arm64": self.digest})
        self.assertEqual(void["abiNames"], {"arm64": "aarch64"})
        self.assertEqual(after["sources"]["official"]["distros"]["void"], self.info["base"])
        self.assertIn("void", after["sources"]["aharou"]["distros"])

    def test_failed_upload_does_not_publish_seed(self):
        rc, before, after, _ = self.run_main(apply=True, token="fixture", upload_ok=False)
        self.assertEqual(rc, 1)
        self.assertEqual(before, after)


if __name__ == "__main__":
    unittest.main()
