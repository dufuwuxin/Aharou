import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ('gh_api_push', 'push_paths', 'push_tag')


class PushImportsTest(unittest.TestCase):
    def test_help_from_repo_outside_and_module(self):
        with tempfile.TemporaryDirectory() as outside:
            for name in SCRIPTS:
                script = ROOT / 'scripts' / 'push' / f'{name}.py'
                for cwd, args in [
                    (ROOT, [str(script), '--help']),
                    (outside, [str(script), '--help']),
                    (ROOT, ['-m', f'scripts.push.{name}', '--help']),
                ]:
                    with self.subTest(name=name, cwd=str(cwd), args=args):
                        result = subprocess.run(
                            [sys.executable, *args], cwd=cwd,
                            capture_output=True, text=True, timeout=10,
                            env={**os.environ, 'PYTHONDONTWRITEBYTECODE': '1'},
                        )
                        self.assertEqual(0, result.returncode, result.stderr)
                        self.assertIn('usage:', result.stdout, result.stderr)

    def test_shared_gh_error_class_from_outside(self):
        with tempfile.TemporaryDirectory() as outside:
            for name in SCRIPTS:
                with self.subTest(name=name):
                    result = subprocess.run(
                        [sys.executable, '-c',
                         "import importlib, sys\n"
                         "sys.path.insert(0, sys.argv[1])\n"
                         "module = importlib.import_module(sys.argv[2])\n"
                         "gh = importlib.import_module('push._gh')\n"
                         "assert module._gh is gh\n"
                         "try:\n"
                         "    raise gh.GhError('fixture')\n"
                         "except module._gh.GhError as exc:\n"
                         "    assert type(exc) is gh.GhError\n",
                         str(ROOT), f'scripts.push.{name}'],
                        cwd=outside, capture_output=True, text=True, timeout=10,
                        env={**os.environ, 'PYTHONDONTWRITEBYTECODE': '1'},
                    )
                    self.assertEqual(0, result.returncode, result.stderr)


if __name__ == '__main__':
    unittest.main()
