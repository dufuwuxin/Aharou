import gzip
import importlib.util
import json
import os
import stat
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

spec = importlib.util.spec_from_file_location("sync_maven_index", Path(__file__).with_name("sync-maven-index.py"))
assert spec is not None
loader = spec.loader
assert loader is not None
MODULE = importlib.util.module_from_spec(spec)
loader.exec_module(MODULE)
original_tempfile = tempfile


class PathProxy:
    def __init__(self, root):
        self.root = root

    def __getattr__(self, name):
        return getattr(os.path, name)

    def join(self, *parts):
        if parts[:1] == ("/tmp",):
            parts = (self.root, *parts[1:])
        return os.path.join(*parts)


class SyncMavenIndexTest(unittest.TestCase):
    def run_main(self, args, upload):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            (root / "maven-index-coordinates.txt").write_text("g:a\n", encoding="utf-8")
            protected = root / "protected"
            protected.write_bytes(b"keep")
            legacy = root / "maven-index.json.gz"
            legacy.symlink_to(protected)
            created = []

            def tempdir(*args, **kwargs):
                kwargs.setdefault("dir", root)
                item = original_tempfile.TemporaryDirectory(*args, **kwargs)
                created.append(item.name)
                return item

            fake_os = types.SimpleNamespace(path=PathProxy(str(root)))
            fake_tempfile = types.SimpleNamespace(TemporaryDirectory=tempdir)
            with mock.patch.object(MODULE, "HERE", str(root)), \
                    mock.patch.object(MODULE, "CNB_TOKEN", "offline-test"), \
                    mock.patch.object(MODULE, "os", fake_os), \
                    mock.patch.object(MODULE, "tempfile", fake_tempfile, create=True), \
                    mock.patch.object(MODULE, "fetch_one", return_value=("g", "a", {"versions": ["1"]}, None)), \
                    mock.patch.object(MODULE, "ensure_release", return_value={"id": 1}), \
                    mock.patch.object(MODULE, "upload_asset", side_effect=upload), \
                    mock.patch.object(sys, "argv", ["sync-maven-index.py", *args]):
                result = MODULE.main()
            return result, protected.read_bytes(), legacy.is_symlink(), created

    def test_legacy_symlink_is_not_followed(self):
        result, target, is_link, _ = self.run_main(["--dry-run"], lambda *_: self.fail("upload"))
        self.assertEqual(result, 0)
        self.assertEqual(target, b"keep")
        self.assertTrue(is_link)

    def test_upload_uses_private_regular_file_and_cleans_up(self):
        for upload_result, expected_rc in ((True, 0), (False, 1)):
            seen = []

            def upload(_, path):
                mode = os.lstat(path).st_mode
                parent_mode = stat.S_IMODE(os.stat(os.path.dirname(path)).st_mode)
                payload = json.loads(gzip.decompress(Path(path).read_bytes()))
                seen.append((path, stat.S_ISREG(mode), parent_mode, payload["coordinates"]))
                return upload_result

            with self.subTest(upload_result=upload_result):
                result, target, is_link, _ = self.run_main([], upload)
                self.assertEqual(result, expected_rc)
                self.assertEqual(target, b"keep")
                self.assertTrue(is_link)
                self.assertEqual(len(seen), 1)
                path, regular, parent_mode, coordinates = seen[0]
                self.assertTrue(regular)
                self.assertEqual(parent_mode, 0o700)
                self.assertEqual(coordinates, {"g:a": {"versions": ["1"]}})
                self.assertFalse(os.path.exists(path))

    def test_dry_run_cleans_temporary_directory(self):
        result, _, _, created = self.run_main(["--dry-run"], lambda *_: self.fail("upload"))
        self.assertEqual(result, 0)
        self.assertEqual(len(created), 1)
        self.assertFalse(os.path.exists(created[0]))


if __name__ == "__main__":
    unittest.main()
