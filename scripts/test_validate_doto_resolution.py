"""Offline regressions for Doto's destructive, line-number-based resolver."""

from __future__ import annotations

import base64
import copy
import importlib
import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

sys.dont_write_bytecode = True
guard = importlib.import_module("validate_doto_resolution")
HEAD = "1" * 40
TREE_SHA = "3" * 40
BLOB_SHA = "2" * 40
COMMIT_SHA = "4" * 40
REPOSITORY = "owner/repo"


class DotoResolutionTest(unittest.TestCase):
    def setUp(self) -> None:
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "repo"
        (self.root / "src").mkdir(parents=True)
        self.source = self.root / "src/sample.py"
        self.source.write_text("header\n    # TODO: keep this task\n", encoding="utf-8")
        self.event = {
            "action": "closed",
            "repository": {"full_name": REPOSITORY, "default_branch": "main"},
            "issue": {
                "number": 17,
                "title": "TODO: keep this task",
                "state": "closed",
                "state_reason": "completed",
                "html_url": "https://github.com/owner/repo/issues/17",
                "user": {"login": "github-actions[bot]", "type": "Bot"},
                "labels": [{"name": "todo"}],
                "updated_at": "2026-12-12T00:00:00Z",
                "body": self.body(self.row()),
            },
        }
        self.existing_ref = None
        self.existing_prs = []
        self.remote_issue = None
        self.remote_head = HEAD
        self.write_calls = []

    @staticmethod
    def row(path: str = "src/sample.py", line: int = 2, snippet: str = "# TODO: keep this task") -> str:
        link = f"https://github.com/{REPOSITORY}/blob/main/{path}#L{line}"
        return f"| [{path}#L{line}]({link}) | {line} | `{snippet}` |"

    @staticmethod
    def body(rows: str) -> str:
        return (
            f"{guard.MANAGED_MARKER}\n\n## TODO\n\n{guard.LOCATIONS_START}\n\n"
            "| File | Line | Code |\n|------|------|------|\n"
            f"{rows}\n\n{guard.LOCATIONS_END}\n"
        )

    def exact_pr(self, state: str = "open", sha: str = COMMIT_SHA, base: str = "main") -> dict:
        return {
            "state": state,
            "head": {"ref": "doto-bot/resolve-issue-17", "sha": sha, "repo": {"full_name": REPOSITORY}},
            "base": {"ref": base, "repo": {"full_name": REPOSITORY}},
        }

    def get_json(self, path: str):
        prefix = f"/repos/{REPOSITORY}"
        routes = {
            prefix: {"default_branch": "main"},
            f"{prefix}/issues/17": self.remote_issue or self.event["issue"],
            f"{prefix}/git/ref/heads/main": {"object": {"sha": self.remote_head}},
            f"{prefix}/git/commits/{HEAD}": {"sha": HEAD, "tree": {"sha": TREE_SHA}},
            f"{prefix}/git/ref/heads/doto-bot%2Fresolve-issue-17": self.existing_ref,
            f"{prefix}/pulls?state=all&head=owner%3Adoto-bot%2Fresolve-issue-17&per_page=100&page=1": self.existing_prs,
        }
        if path not in routes:
            raise AssertionError(f"Unexpected API route: {path}")
        return copy.deepcopy(routes[path])

    def write_api(self, method: str, path: str, payload):
        self.write_calls.append((method, path, copy.deepcopy(payload)))
        if path.endswith("/git/blobs"):
            return {"sha": BLOB_SHA}
        if path.endswith("/git/trees"):
            self.assertEqual(payload["base_tree"], TREE_SHA)
            return {"sha": TREE_SHA}
        if path.endswith("/git/commits"):
            self.assertEqual(payload["parents"], [HEAD])
            return {"sha": COMMIT_SHA}
        if path.endswith("/git/refs"):
            self.existing_ref = {"object": {"sha": payload["sha"]}}
            return self.existing_ref
        if path.endswith("/pulls"):
            self.existing_prs = [self.exact_pr()]
            return {"number": 99}
        raise AssertionError(f"Unexpected write route: {path}")

    def allowed(self) -> bool:
        before = self.source.read_bytes()
        result = guard.validate_resolution(self.event, self.root, REPOSITORY, HEAD, self.get_json)
        self.assertEqual(self.source.read_bytes(), before, "Guard must never change source files")
        return result

    def test_valid_original_todo_is_allowed(self) -> None:
        self.assertTrue(self.allowed())

    def test_multiple_locations_are_allowed(self) -> None:
        self.source.write_text("header\n# TODO: keep this task\n# TODO: keep this task\n", encoding="utf-8")
        self.event["issue"]["body"] = self.body(self.row() + "\n" + self.row(line=3))
        self.assertTrue(self.allowed())

    def test_removed_changed_and_moved_todo_are_rejected(self) -> None:
        for content in ("header\n", "header\nprint('done')\n", "header\n# TODO: changed task\n", "header\nnew line\n# TODO: keep this task\n"):
            with self.subTest(content=content):
                self.source.write_text(content, encoding="utf-8")
                self.assertFalse(self.allowed())

    def test_line_number_and_link_mismatch_are_rejected(self) -> None:
        for row in (self.row(line=3), self.row().replace(" | 2 | ", " | 1 | "), self.row().replace("/sample.py#L2)", "/sample.py#L1)")):
            with self.subTest(row=row):
                self.event["issue"]["body"] = self.body(row)
                self.assertFalse(self.allowed())

    def test_missing_marker_label_or_trusted_author_are_rejected(self) -> None:
        original = copy.deepcopy(self.event["issue"])
        for changes in (
            {"body": self.body(self.row()).replace(guard.MANAGED_MARKER, "", 1)},
            {"labels": []},
            {"user": {"login": "human", "type": "User"}},
            {"state": "open"},
            {"state_reason": "not_planned"},
            {"pull_request": {}},
        ):
            with self.subTest(changes=changes):
                self.event["issue"] = {**original, **changes}
                self.assertFalse(self.allowed())

    def test_traversal_absolute_and_noncanonical_paths_are_rejected(self) -> None:
        outside = Path(self.temp.name) / "outside.py"
        outside.write_text("# TODO: keep this task\n", encoding="utf-8")
        for path in ("../outside.py", str(outside), "src/../src/sample.py", "src//sample.py", "src/./sample.py", "src\\sample.py"):
            with self.subTest(path=path):
                self.event["issue"]["body"] = self.body(self.row(path=path))
                self.assertFalse(self.allowed())

    def test_file_and_directory_symlinks_are_rejected(self) -> None:
        (self.root / "linked.py").symlink_to(self.source)
        (self.root / "linked").symlink_to(self.root / "src", target_is_directory=True)
        for path in ("linked.py", "linked/sample.py"):
            with self.subTest(path=path):
                self.event["issue"]["body"] = self.body(self.row(path=path))
                self.assertFalse(self.allowed())

    def test_unparsed_extra_action_locations_are_rejected(self) -> None:
        embedded = "# TODO: keep | [other.py#L1]"
        for rows in (self.row() + "\n| [other.py#L1] unparsed", self.row(snippet=embedded)):
            with self.subTest(rows=rows):
                self.source.write_text(f"header\n{embedded}\n", encoding="utf-8")
                self.event["issue"]["body"] = self.body(rows)
                self.assertFalse(self.allowed())

    def test_duplicate_and_incomplete_locations_are_rejected(self) -> None:
        for body in (
            self.body(self.row() + "\n" + self.row()),
            self.body(self.row()).replace(guard.LOCATIONS_END, ""),
            self.body(self.row()) + guard.LOCATIONS_START,
            self.body(self.row() + "\nmalformed row"),
            self.body(""),
        ):
            with self.subTest(body=body):
                self.event["issue"]["body"] = body
                self.assertFalse(self.allowed())
        self.event["issue"]["body"] = self.body(self.row()) + "\n| [other.py#L1] outside table"
        self.assertFalse(self.allowed())

    def test_truncated_lines_and_non_todo_lines_are_rejected(self) -> None:
        for line in ("# TODO: " + "x" * 130, "# Finished this task"):
            with self.subTest(line=line):
                self.source.write_text(f"header\n{line}\n", encoding="utf-8")
                self.event["issue"]["body"] = self.body(self.row(snippet=line[:120]))
                self.assertFalse(self.allowed())

    def test_only_full_line_comment_todos_are_allowed(self) -> None:
        for line in (
            "value = 1  # TODO: keep this task",
            "/* TODO: keep this task */",
            "    * TODO: keep this task",
        ):
            with self.subTest(line=line):
                self.source.write_text(f"header\n{line}\n", encoding="utf-8")
                self.event["issue"]["body"] = self.body(self.row(snippet=line))
                self.assertFalse(self.allowed())

    def test_existing_branch_or_pull_request_is_not_rewritten_by_validation(self) -> None:
        self.existing_ref = {"object": {"sha": HEAD}}
        self.existing_prs = [self.exact_pr(state="closed")]
        self.assertTrue(self.allowed())

    def test_changed_live_issue_and_default_branch_head_are_rejected(self) -> None:
        self.remote_issue = copy.deepcopy(self.event["issue"])
        self.remote_issue["body"] += "edited"
        self.assertFalse(self.allowed())
        self.remote_issue = None
        self.remote_head = "2" * 40
        self.assertFalse(self.allowed())
        self.event["repository"]["default_branch"] = "other"
        self.assertFalse(self.allowed())

    def test_api_failure_is_a_safe_skip(self) -> None:
        def unavailable(_path):
            raise OSError("offline")

        self.assertFalse(guard.validate_resolution(self.event, self.root, REPOSITORY, HEAD, unavailable))

    def test_snapshot_writes_old_body_after_event_changes(self) -> None:
        self.source.chmod(0o755)
        snapshot = guard._snapshot(self.event, self.root, REPOSITORY, HEAD, self.get_json)
        self.assertIsNotNone(snapshot)
        self.event["issue"]["body"] = self.body(self.row(line=3))
        self.remote_head = "2" * 40
        with patch.object(guard, "_git_file_modes", return_value={"src/sample.py": "100755"}):
            guard.create_resolution(snapshot, self.root, self.write_api, self.get_json)
        blob_payload = next(payload for _, path, payload in self.write_calls if path.endswith("/git/blobs"))
        tree_payload = next(payload for _, path, payload in self.write_calls if path.endswith("/git/trees"))
        self.assertEqual(tree_payload["tree"][0]["mode"], "100755")
        self.assertEqual(base64.b64decode(blob_payload["content"]), b"header\n")
        pull_payload = next(payload for _, path, payload in self.write_calls if path.endswith("/pulls"))
        self.assertEqual(pull_payload["head"], "doto-bot/resolve-issue-17")
        self.assertEqual(pull_payload["base"], "main")

    def test_branch_422_reuses_only_matching_sha_without_updating_ref(self) -> None:
        snapshot = guard._snapshot(self.event, self.root, REPOSITORY, HEAD, self.get_json)
        attempts = []

        def appeared(method: str, path: str, payload):
            attempts.append((method, path, copy.deepcopy(payload)))
            if path.endswith("/git/refs"):
                self.existing_ref = {"object": {"sha": payload["sha"]}}
                raise guard.ApiRequestError(method, path, 422)
            return self.write_api(method, path, payload)

        with patch.object(guard, "_git_file_modes", return_value={"src/sample.py": "100755"}):
            guard.create_resolution(snapshot, self.root, appeared, self.get_json)
        self.assertEqual(sum(path.endswith("/git/refs") for _, path, _ in attempts), 1)
        self.assertFalse(any("update" in path.lower() for _, path, _ in attempts))
        self.assertTrue(any(path.endswith("/pulls") for _, path, _ in attempts))

    def test_existing_mismatched_branch_sha_is_never_overwritten(self) -> None:
        snapshot = guard._snapshot(self.event, self.root, REPOSITORY, HEAD, self.get_json)
        self.existing_ref = {"object": {"sha": "5" * 40}}
        writes = []

        def record(method: str, path: str, payload):
            writes.append((method, path, payload))
            return self.write_api(method, path, payload)

        with patch.object(guard, "_git_file_modes", return_value={"src/sample.py": "100755"}):
            with self.assertRaisesRegex(guard.ResolutionWriteError, "does not match"):
                guard.create_resolution(snapshot, self.root, record, self.get_json)
        self.assertFalse(any(path.endswith("/git/refs") or path.endswith("/pulls") for _, path, _ in writes))

    def test_exact_open_pr_is_reused_but_closed_or_duplicate_prs_are_rejected(self) -> None:
        snapshot = guard._snapshot(self.event, self.root, REPOSITORY, HEAD, self.get_json)
        self.existing_ref = {"object": {"sha": COMMIT_SHA}}
        with patch.object(guard, "_git_file_modes", return_value={"src/sample.py": "100755"}):
            self.existing_prs = [self.exact_pr()]
            guard.create_resolution(snapshot, self.root, self.write_api, self.get_json)
            self.assertFalse(any(path.endswith("/pulls") for _, path, _ in self.write_calls))
            for prs in ([self.exact_pr(state="closed")], [self.exact_pr(), self.exact_pr()]):
                with self.subTest(pr_count=len(prs), state=prs[0]["state"]):
                    self.existing_prs = prs
                    with self.assertRaises(guard.ResolutionWriteError):
                        guard.create_resolution(snapshot, self.root, self.write_api, self.get_json)

    def test_pr_create_failure_retries_same_commit_and_creates_pr(self) -> None:
        snapshot = guard._snapshot(self.event, self.root, REPOSITORY, HEAD, self.get_json)
        fail_once = True

        def fail_first_pr(method: str, path: str, payload):
            nonlocal fail_once
            if path.endswith("/pulls") and fail_once:
                fail_once = False
                raise guard.ApiRequestError(method, path, 500)
            return self.write_api(method, path, payload)

        with patch.object(guard, "_git_file_modes", return_value={"src/sample.py": "100755"}):
            with self.assertRaises(guard.ApiRequestError):
                guard.create_resolution(snapshot, self.root, fail_first_pr, self.get_json)
            self.assertEqual(self.existing_ref, {"object": {"sha": COMMIT_SHA}})
            guard.create_resolution(snapshot, self.root, fail_first_pr, self.get_json)
        commit_payloads = [payload for _, path, payload in self.write_calls if path.endswith("/git/commits")]
        self.assertEqual(len(commit_payloads), 2)
        self.assertEqual(commit_payloads[0], commit_payloads[1])
        self.assertEqual(len(self.existing_prs), 1)

    def test_stable_commit_payload_and_timezone_normalization(self) -> None:
        self.event["issue"]["closed_at"] = "2026-12-12T01:30:00+01:30"
        snapshot = guard._snapshot(self.event, self.root, REPOSITORY, HEAD, self.get_json)
        self.assertEqual(snapshot["commit_date"], "2026-12-12T00:00:00Z")
        first = guard._stable_commit_payload(snapshot, TREE_SHA)
        second = guard._stable_commit_payload(snapshot, TREE_SHA)
        self.assertEqual(first, second)
        self.assertEqual(first["author"], first["committer"])

    def test_invalid_issue_timestamp_is_rejected(self) -> None:
        self.event["issue"]["updated_at"] = "2026-12-12T00:00:00"
        self.assertFalse(self.allowed())

    def test_workflow_has_isolated_scan_and_per_issue_resolution_groups(self) -> None:
        workflow = Path(__file__).resolve().parents[1] / ".github/workflows/doto-bot.yml"
        text = workflow.read_text(encoding="utf-8")
        self.assertNotRegex(text, r"(?m)^concurrency:")
        self.assertEqual(text.count("group: doto-bot-scan-${{ github.repository }}"), 1)
        self.assertEqual(
            text.count("group: doto-bot-resolve-${{ github.repository }}-${{ github.event.issue.number }}"), 1,
        )

    def test_write_failure_is_not_silent(self) -> None:
        snapshot = guard._snapshot(self.event, self.root, REPOSITORY, HEAD, self.get_json)

        def failed(method: str, path: str, payload):
            raise guard.ApiRequestError(method, path, 500)

        with patch.object(guard, "_git_file_modes", return_value={"src/sample.py": "100755"}):
            with self.assertRaises(guard.ApiRequestError):
                guard.create_resolution(snapshot, self.root, failed, self.get_json)

    def test_git_file_modes_parse_expected_executable_entry(self) -> None:
        raw = f"100755 blob {BLOB_SHA}\tsrc/sample.py\0".encode()
        with patch.object(guard.subprocess, "check_output", return_value=raw) as check:
            modes = guard._git_file_modes(self.root, HEAD, ["src/sample.py"])
        self.assertEqual(modes, {"src/sample.py": "100755"})
        self.assertEqual(check.call_args.args[0][:5], ["git", "ls-tree", "-z", "--full-tree", HEAD])

    def test_cli_writes_boolean_output_without_network_or_source_changes(self) -> None:
        event_file = Path(self.temp.name) / "event.json"
        output_file = Path(self.temp.name) / "output"
        event_file.write_text(json.dumps(self.event), encoding="utf-8")
        env = {
            "GITHUB_EVENT_PATH": str(event_file),
            "GITHUB_WORKSPACE": str(self.root),
            "GITHUB_REPOSITORY": REPOSITORY,
            "GITHUB_OUTPUT": str(output_file),
        }
        before = self.source.read_bytes()
        stdout = io.StringIO()
        with (
            patch.dict(os.environ, env),
            patch.object(guard.subprocess, "check_output", return_value=HEAD),
            patch.object(guard, "_git_file_modes", return_value={"src/sample.py": "100755"}),
            patch.object(guard, "api_get", side_effect=self.get_json),
            patch.object(guard, "api_write", side_effect=self.write_api),
            redirect_stdout(stdout),
        ):
            guard.main()
        self.assertEqual(output_file.read_text(encoding="utf-8"), "allowed=true\n")
        self.assertEqual(stdout.getvalue(), "allowed=true\n")
        self.assertEqual(self.source.read_bytes(), before)

    def test_cli_malformed_event_outputs_false_without_network(self) -> None:
        event_file = Path(self.temp.name) / "malformed.json"
        output_file = Path(self.temp.name) / "output"
        event_file.write_text("{", encoding="utf-8")
        stdout = io.StringIO()
        with patch.dict(os.environ, {"GITHUB_EVENT_PATH": str(event_file), "GITHUB_OUTPUT": str(output_file)}), patch.object(guard, "api_get") as api, redirect_stdout(stdout):
            guard.main()
        self.assertEqual(output_file.read_text(encoding="utf-8"), "allowed=false\n")
        self.assertEqual(stdout.getvalue(), "allowed=false\n")
        api.assert_not_called()


if __name__ == "__main__":
    unittest.main()
