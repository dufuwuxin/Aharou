import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from push import push_paths


class PushPathsTest(unittest.TestCase):
    def test_read_local_rejects_parent_symlink_swapped_after_validation(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            root = base / "repo"
            parent = root / "selected"
            parent.mkdir(parents=True)
            source = parent / "payload"
            source.write_bytes(b"inside")
            outside = base / "outside"
            outside.mkdir()
            secret = outside / "payload"
            secret.write_bytes(b"outside")

            rel, _ = push_paths.to_repo_path(root, source)
            parent.rename(root / "selected-original")
            parent.symlink_to(outside, target_is_directory=True)

            with self.assertRaises(SystemExit):
                push_paths.read_local(root, rel)
            self.assertEqual(b"outside", secret.read_bytes())

    def test_read_local_rejects_parent_symlink_swapped_after_realpath(self):
        with tempfile.TemporaryDirectory() as temporary:
            base = Path(temporary)
            root = base / "repo"
            parent = root / "selected"
            parent.mkdir(parents=True)
            source = parent / "payload"
            source.write_bytes(b"inside")
            outside = base / "outside"
            outside.mkdir()
            secret = outside / "payload"
            secret.write_bytes(b"outside")
            rel, _ = push_paths.to_repo_path(root, source)
            real_realpath = os.path.realpath
            realpaths = 0
            swapped = False

            def swap_after_realpath(path, *args, **kwargs):
                nonlocal realpaths, swapped
                resolved = real_realpath(path, *args, **kwargs)
                realpaths += 1
                if realpaths == 2 and not swapped:
                    parent.rename(root / "selected-original")
                    parent.symlink_to(outside, target_is_directory=True)
                    swapped = True
                return resolved

            with patch.object(push_paths.os.path, "realpath", side_effect=swap_after_realpath):
                with patch.object(push_paths.os, "fdopen", wraps=os.fdopen) as fdopen:
                    with self.assertRaises(OSError):
                        push_paths.read_local(root, rel)
                    fdopen.assert_not_called()
            self.assertEqual(b"outside", secret.read_bytes())

    def test_read_local_rejects_fifo_replaced_after_stat(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "repo"
            root.mkdir()
            (root / "payload").write_bytes(b"regular file")
            script = """
import os
import sys
from pathlib import Path
sys.path.insert(0, sys.argv[1])
from push import push_paths
root = Path(sys.argv[2])
fifo = root / "payload"
real_stat = os.stat
swapped = []
def replace_with_fifo(path, *args, **kwargs):
    result = real_stat(path, *args, **kwargs)
    if path == "payload" and kwargs.get("dir_fd") is not None:
        fifo.unlink()
        os.mkfifo(fifo)
        swapped.append(True)
    return result
os.stat = replace_with_fifo
try:
    push_paths.read_local(root, "payload")
except SystemExit:
    if not swapped:
        raise
    print("FIFO_REJECTED")
else:
    raise AssertionError("read_local accepted replacement FIFO")
"""
            try:
                result = subprocess.run(
                    [sys.executable, "-c", script, str(Path(__file__).resolve().parent), str(root)],
                    capture_output=True,
                    text=True,
                    timeout=2,
                    check=False,
                )
            except subprocess.TimeoutExpired:
                self.fail("replacement FIFO blocked beyond 2-second watchdog")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertIn("FIFO_REJECTED", result.stdout)

    def test_read_local_preserves_regular_file_mode_and_symlink_text(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary) / "repo"
            root.mkdir()
            executable = root / "tool"
            executable.write_bytes(b"binary")
            executable.chmod(0o755)
            self.assertEqual(("100755", b"binary"), push_paths.read_local(root, "tool"))

            link = root / "link"
            link.symlink_to("../outside")
            self.assertEqual(("120000", b"../outside"), push_paths.read_local(root, "link"))


if __name__ == "__main__":
    unittest.main()
