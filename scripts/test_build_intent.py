import subprocess
import tempfile
import unittest
from pathlib import Path


class BuildIntentTest(unittest.TestCase):
    def test_exact_gate_case_recognizes_build_and_rejects_unrelated_permission(self):
        source = Path(__file__).resolve().parents[1].joinpath('gradlew').read_text()
        case = source[source.index('  case "$_quote" in'):source.index('  # commit 绑定')]
        for quote, allowed in [('完成后先构建 ci ，成功后再发布 release', True), ('编译', True), ('可以', False), ('检查项目', False)]:
            result = subprocess.run(['sh', '-c', '_quote="$1"; ' + case, 'fixture', quote], capture_output=True)
            self.assertEqual(allowed, result.returncode == 0, quote)

    def test_dynamic_dependency_submission_is_the_only_extra_ci_bypass(self):
        source = Path(__file__).resolve().parents[1].joinpath('gradlew').read_text()
        start = source.index('_deny() {')
        end = source.index('\n#\n# Copyright', start)
        guard = source[start:end]
        cases = [
            ({'GITHUB_ACTIONS': 'true', 'GITHUB_EVENT_NAME': 'dynamic', 'GITHUB_WORKFLOW': 'Automatic Dependency Submission (Gradle)'}, True),
            ({'AHAROU_CI_BUILD': '1', 'GITHUB_ACTIONS': 'true'}, True),
            ({'AHAROU_CI_BUILD': '1'}, False),
            ({'GITHUB_ACTIONS': 'true', 'GITHUB_EVENT_NAME': 'push', 'GITHUB_WORKFLOW': 'CI'}, False),
            ({'GITHUB_ACTIONS': 'true', 'GITHUB_EVENT_NAME': 'dynamic', 'GITHUB_WORKFLOW': 'Other'}, False),
            ({'GITHUB_ACTIONS': 'true', 'GITHUB_EVENT_NAME': 'push', 'GITHUB_WORKFLOW': 'Automatic Dependency Submission (Gradle)'}, False),
            ({'GITHUB_ACTIONS': 'true', 'GITHUB_EVENT_NAME': 'dynamic', 'GITHUB_WORKFLOW': 'Automatic Dependency Submission'}, False),
            ({'GITHUB_EVENT_NAME': 'dynamic', 'GITHUB_WORKFLOW': 'Automatic Dependency Submission (Gradle)'}, False),
        ]
        with tempfile.TemporaryDirectory() as home:
            for variables, allowed in cases:
                with self.subTest(variables=variables):
                    result = subprocess.run(
                        ['sh', '-c', guard],
                        capture_output=True,
                        env={'PATH': '/usr/bin:/bin', 'HOME': home, **variables},
                    )
                    self.assertEqual(allowed, result.returncode == 0, result.stderr.decode())


if __name__ == '__main__':
    unittest.main()
