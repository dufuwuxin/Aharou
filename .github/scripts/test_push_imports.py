import base64
import hashlib
import os
import socket
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from io import StringIO
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
SCRIPTS = ('gh_api_push', 'push_paths', 'push_tag')
sys.path.insert(0, str(ROOT / '.github/scripts'))
with patch.object(socket, 'getaddrinfo', socket.getaddrinfo):
    from push import push_paths  # noqa: E402


class PushImportsTest(unittest.TestCase):
    def test_blob_payload_preserves_encoding_and_content(self):
        for content, encoding, expected in (
            (b'', 'utf-8', ''),
            (b'ASCII\n', 'utf-8', 'ASCII\n'),
            ('中文 café'.encode('utf-8'), 'utf-8', '中文 café'),
            (b'\xff', 'base64', '/w=='),
            (b'\xc3', 'base64', 'ww=='),
            (b'\0', 'base64', 'AA=='),
            (b'a\0b', 'base64', 'YQBi'),
            (bytes(range(256)), 'base64', base64.b64encode(bytes(range(256))).decode('ascii')),
        ):
            with self.subTest(content=content):
                payload = push_paths._gh.blob_payload(content)
                self.assertEqual({'content': expected, 'encoding': encoding}, payload)
                restored = (
                    base64.b64decode(payload['content'], validate=True)
                    if encoding == 'base64'
                    else payload['content'].encode('utf-8')
                )
                self.assertEqual(content, restored)

    def test_git_blob_sha_uses_nonsecurity_hash_mode(self):
        real_sha1 = hashlib.sha1
        with patch.object(hashlib, "sha1", wraps=real_sha1) as sha1:
            self.assertEqual(
                "ce013625030ba8dba906f756967f9e9ca394464a",
                push_paths._gh.git_blob_sha(b"hello\n"),
            )
        self.assertIs(sha1.call_args.kwargs.get("usedforsecurity"), False)

    def test_help_from_repo_outside_and_module(self):
        with tempfile.TemporaryDirectory() as outside:
            for name in SCRIPTS:
                script = ROOT / '.github/scripts' / 'push' / f'{name}.py'
                for cwd, args in [
                    (ROOT, [str(script), '--help']),
                    (outside, [str(script), '--help']),
                    (ROOT, ['-m', f'scripts.push.{name}', '--help']),
                ]:
                    with self.subTest(name=name, cwd=str(cwd), args=args):
                        result = subprocess.run(
                            [sys.executable, *args], cwd=cwd,
                            capture_output=True, text=True, timeout=10,
                            env={**os.environ, 'PYTHONDONTWRITEBYTECODE': '1', 'PYTHONPATH': str(ROOT / '.github')},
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
                         str(ROOT / '.github'), f'scripts.push.{name}'],
                        cwd=outside, capture_output=True, text=True, timeout=10,
                        env={**os.environ, 'PYTHONDONTWRITEBYTECODE': '1', 'PYTHONPATH': str(ROOT / '.github')},
                    )
                    self.assertEqual(0, result.returncode, result.stderr)


class PushPathsBoundaryTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.root = self.base / 'repo'
        self.root.mkdir()

    def test_rejects_parent_symlink_escape(self):
        outside = self.base / 'repo-outside'
        outside.mkdir()
        (outside / 'payload').write_bytes(b'outside fixture')
        (outside / 'leaf-link').symlink_to('payload')
        (self.root / 'escape').symlink_to(outside, target_is_directory=True)
        root_alias = self.base / 'repo-alias'
        root_alias.symlink_to(self.root, target_is_directory=True)
        for root in (self.root, root_alias):
            for name in ('payload', 'leaf-link', 'removed', 'missing/removed'):
                with self.subTest(root=str(root), name=name), redirect_stderr(StringIO()):
                    with self.assertRaises(SystemExit) as failure:
                        push_paths.to_repo_path(root, root / 'escape' / name)
                    self.assertEqual(1, failure.exception.code)

    def test_preserves_leaf_symlink_text(self):
        outside = self.base / 'outside-file'
        outside.write_bytes(b'not uploaded')
        for name, target in (
            ('external', str(outside)),
            ('dangling', str(self.base / 'missing')),
            ('relative', '../outside-file'),
        ):
            with self.subTest(name=name):
                link = self.root / name
                link.symlink_to(target)
                rel, absolute = push_paths.to_repo_path(self.root, link)
                self.assertEqual(name, rel)
                self.assertEqual(str(link), absolute)
                self.assertEqual(
                    ('120000', target.encode('utf-8', 'surrogateescape')),
                    push_paths.read_local(self.root, rel),
                )

    def test_allows_internal_parent_symlink_and_executable(self):
        directory = self.root / 'real'
        directory.mkdir()
        script = directory / 'run'
        script.write_bytes(b'executable fixture')
        script.chmod(0o755)
        (self.root / 'alias').symlink_to(directory, target_is_directory=True)
        rel, absolute = push_paths.to_repo_path(self.root, self.root / 'alias/run')
        self.assertEqual('alias/run', rel)
        self.assertEqual(str(self.root / 'alias/run'), absolute)
        self.assertEqual(('100755', b'executable fixture'), push_paths.read_local(self.root, rel))
        rel, absolute = push_paths.to_repo_path(self.root, self.root / 'alias/missing/removed')
        self.assertEqual('alias/missing/removed', rel)
        self.assertFalse(os.path.lexists(absolute))

    def test_allows_repository_root_symlink(self):
        (self.root / 'plain').write_bytes(b'root alias fixture')
        root_alias = self.base / 'repo-alias'
        root_alias.symlink_to(self.root, target_is_directory=True)
        rel, absolute = push_paths.to_repo_path(root_alias, root_alias / 'plain')
        self.assertEqual('plain', rel)
        self.assertEqual(str(root_alias / 'plain'), absolute)
        self.assertEqual(('100644', b'root alias fixture'), push_paths.read_local(root_alias, rel))

    def test_preserves_regular_files_including_dot_prefix(self):
        for name in ('plain', '..foo'):
            with self.subTest(name=name):
                path = self.root / name
                path.write_bytes(b'regular fixture')
                path.chmod(0o644)
                rel, absolute = push_paths.to_repo_path(self.root, path)
                self.assertEqual(name, rel)
                self.assertEqual(('100644', b'regular fixture'), push_paths.read_local(self.root, rel))

    def test_preserves_missing_paths(self):
        for name in ('removed', 'missing/removed', '..foo'):
            with self.subTest(name=name):
                rel, absolute = push_paths.to_repo_path(self.root, self.root / name)
                self.assertEqual(name, rel)
                self.assertFalse(os.path.lexists(absolute))

    def test_rejects_lexical_escape(self):
        for path in (self.base / 'repo-outside/payload', self.root / '../outside'):
            with self.subTest(path=str(path)), redirect_stderr(StringIO()):
                with self.assertRaises(SystemExit) as failure:
                    push_paths.to_repo_path(self.root, path)
                self.assertEqual(1, failure.exception.code)


if __name__ == '__main__':
    unittest.main()
