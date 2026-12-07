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
        submission = {
            'GITHUB_EVENT_NAME': 'dynamic',
            'GITHUB_WORKFLOW': 'dynamic/dependency-graph/auto-submission',
            'GITHUB_JOB': 'submit-gradle',
            'GITHUB_WORKFLOW_REF': 'dufuwuxin/Aharou/dynamic/dependency-graph/auto-submission@refs/heads/main',
        }
        cases = [
            ({'GITHUB_ACTIONS': 'true', **submission}, True),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_EVENT_NAME': 'push'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_EVENT_NAME': 'workflow_dispatch'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_EVENT_NAME': ''}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_JOB': 'build'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_JOB': ''}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_JOB': 'other-submit-gradle'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_JOB': 'submit-gradle-other'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_WORKFLOW': 'other/dynamic/dependency-graph/auto-submission'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_WORKFLOW': 'dynamic/dependency-graph/auto-submission-other'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_WORKFLOW': 'dependency-graph/auto-submission'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_WORKFLOW': 'Other'}, False),
            ({'GITHUB_ACTIONS': 'true', **submission, 'GITHUB_WORKFLOW': ''}, False),
            ({'GITHUB_ACTIONS': 'false', **submission}, False),
            (submission, False),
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


    def test_denial_reports_only_set_ci_context_without_shell_expansion(self):
        source = Path(__file__).resolve().parents[1].joinpath('gradlew').read_text()
        start = source.index('_deny() {')
        guard = source[start:source.index('\n#\n# Copyright', start)]
        refusal = source.split("<<'MSG'\n", 1)[1].split('\nMSG', 1)[0] + '\n'
        context = {
            'GITHUB_EVENT_NAME': "push event ' $(printf injected-event >&2)",
            'GITHUB_WORKFLOW': "Other workflow ' $(printf injected-workflow >&2)",
            'GITHUB_JOB': "unknown job ' $(printf injected-job >&2)",
            'GITHUB_WORKFLOW_REF': "owner/repo/work flow ' $(printf injected-ref >&2)",
        }
        cases = [
            ({'GITHUB_ACTIONS': 'true', **context}, context),
            ({'GITHUB_ACTIONS': 'true', 'GITHUB_JOB': context['GITHUB_JOB']},
             {'GITHUB_JOB': context['GITHUB_JOB']}),
            ({'GITHUB_ACTIONS': 'true', 'GITHUB_WORKFLOW': ''},
             {'GITHUB_WORKFLOW': ''}),
            ({'GITHUB_ACTIONS': 'true'}, {}),
            (context, {}),
            ({'GITHUB_ACTIONS': 'false', **context}, {}),
        ]
        with tempfile.TemporaryDirectory() as home:
            for variables, reported in cases:
                with self.subTest(variables=variables):
                    result = subprocess.run(
                        ['sh', '-c', '_gate="$HOME/missing-build-allowed"; ' + guard],
                        capture_output=True,
                        text=True,
                        timeout=5,
                        env={
                            'PATH': '/usr/bin:/bin',
                            'HOME': home,
                            'PRIVATE_CONTEXT': 'private-context-must-not-appear',
                            'GITHUB_EVENT_PATH': '/private/event.json',
                            **variables,
                        },
                    )
                    expected = refusal + ''.join(
                        f'{name}={value}\n' for name, value in reported.items()
                    )
                    self.assertEqual(1, result.returncode, result.stderr)
                    self.assertEqual('', result.stdout)
                    self.assertEqual(expected, result.stderr)


if __name__ == '__main__':
    unittest.main()
