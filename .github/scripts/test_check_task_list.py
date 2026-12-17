import contextlib
import io
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import check_task_list


class CheckTaskListTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.task = self.root / '.aharou' / 'task-list.md'
        self.task.parent.mkdir()

    def run_check(self, *args):
        with (
            patch.object(check_task_list, 'TASK_FILE', self.task),
            patch.object(sys, 'argv', ['check_task_list.py', *args]),
            contextlib.redirect_stdout(io.StringIO()) as output,
            contextlib.redirect_stderr(io.StringIO()),
        ):
            result = check_task_list.main()
        return result, output.getvalue()

    def run_hook(self, content, source=None):
        self.task.write_bytes(content)
        scripts = self.root / '.github/scripts'
        scripts.mkdir(parents=True)
        script = scripts / 'check_task_list.py'
        script.write_bytes(source if source is not None else Path(check_task_list.__file__).read_bytes())
        env = {
            'PATH': os.defpath,
            'HOME': str(self.root),
            'GIT_CONFIG_NOSYSTEM': '1',
            'GIT_CONFIG_GLOBAL': os.devnull,
        }
        subprocess.run(
            ['git', '-c', 'init.templateDir=', 'init', '--quiet', str(self.root)],
            check=True, capture_output=True, text=True, env=env, timeout=5,
        )
        hook = Path(__file__).resolve().parents[1] / 'githooks' / 'pre-commit'
        self.assertTrue(os.access(hook, os.X_OK), str(hook))
        return subprocess.run(
            [str(hook)], cwd=self.root, env=env,
            capture_output=True, text=True, timeout=5,
        )

    def test_pending_default(self):
        self.task.write_text('- [ ] pending one\n- [x] done\n  - [ ] pending two\n', encoding='utf-8')
        before = self.task.read_bytes()
        result, output = self.run_check()
        self.assertEqual(1, result)
        self.assertIn('[FAIL]', output)
        self.assertIn('pending one', output)
        self.assertIn('pending two', output)
        self.assertNotIn('[OK]', output)
        self.assertEqual(before, self.task.read_bytes())

    def test_pending_checkpoint(self):
        self.task.write_text('- [ ] pending one\n- [x] done\n  - [ ] pending two\n', encoding='utf-8')
        before = self.task.read_bytes()
        result, output = self.run_check('--checkpoint')
        self.assertEqual(0, result)
        self.assertIn('pending one', output)
        self.assertIn('pending two', output)
        self.assertIn('仅验证提交，非完成/非发布', output)
        self.assertNotIn('OK', output)
        self.assertNotIn('已通过', output)
        self.assertEqual(before, self.task.read_bytes())

    def test_all_done_default(self):
        self.task.write_text('- [x] done\n', encoding='utf-8')
        result, output = self.run_check()
        self.assertEqual(0, result)
        self.assertIn('[OK]', output)

    def test_missing_default(self):
        result, output = self.run_check()
        self.assertEqual(0, result)
        self.assertIn('[OK]', output)

    def test_unknown_arg(self):
        for argument in ['--unknown', '--check']:
            with self.subTest(argument=argument), self.assertRaises(SystemExit) as caught:
                self.run_check(argument)
            self.assertEqual(2, caught.exception.code)

    def test_checkpoint_empty(self):
        for content in [None, '- [x] done\n']:
            with self.subTest(content=content):
                if content is not None:
                    self.task.write_text(content, encoding='utf-8')
                result, output = self.run_check('--checkpoint')
                self.assertEqual(0, result)
                self.assertIn('仅验证提交，非完成/非发布', output)
                self.assertNotIn('OK', output)
                self.assertNotIn('已通过', output)

    def test_hook_pending(self):
        content = b'- [ ] pending one\n- [ ] pending two\n'
        result = self.run_hook(content)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('仅验证提交，非完成/非发布', result.stdout)
        self.assertIn('pending one', result.stdout)
        self.assertIn('pending two', result.stdout)
        self.assertNotIn('OK', result.stdout)
        self.assertEqual(content, self.task.read_bytes())

    def test_read_failure(self):
        result = self.run_hook(b'\xff')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('UnicodeDecodeError', result.stderr)
        self.assertNotIn('OK', result.stdout)
        self.assertNotIn('已全部勾完', result.stdout)
        for args in [[], ['--checkpoint']]:
            with self.subTest(args=args):
                script = self.root / '.github/scripts' / 'check_task_list.py'
                result = subprocess.run(
                    [sys.executable, str(script), *args],
                    capture_output=True, text=True, timeout=5,
                )
                self.assertNotEqual(0, result.returncode)
                self.assertIn('UnicodeDecodeError', result.stderr)
                self.assertNotIn('OK', result.stdout)

    def test_hook_syntax_failure(self):
        result = self.run_hook(b'- [ ] pending\n', source=b'def broken(:\n')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('SyntaxError', result.stderr)
        self.assertNotIn('OK', result.stdout)


if __name__ == '__main__':
    unittest.main()
