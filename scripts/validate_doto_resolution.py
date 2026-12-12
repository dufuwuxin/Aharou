"""Validate and safely create Doto TODO-removal PRs from one commit snapshot."""

from __future__ import annotations

import base64
import json
import os
import re
import subprocess
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timezone
from pathlib import Path, PurePosixPath
from typing import Callable

MANAGED_MARKER = "<!-- doto-bot-managed -->"
LOCATIONS_START = "<!-- doto-locations-start -->"
LOCATIONS_END = "<!-- doto-locations-end -->"
API_BASE = "https://api.github.com"
SHA = re.compile(r"[0-9a-f]{40}")
# Match ECMAScript whitespace, trim and word boundaries used by the pinned Doto scanner.
JS_SPACE = "\t\n\v\f\r \u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a\u2028\u2029\u202f\u205f\u3000\ufeff"
TODO_REGEX = re.compile(
    rf"\bTODO[{JS_SPACE}]*[:({JS_SPACE}][{JS_SPACE}]*([^\n\r\u2028\u2029]+)",
    re.IGNORECASE | re.ASCII,
)
COMMENT_TODO = re.compile(rf"^[{JS_SPACE}]*(?://|#)[{JS_SPACE}]*TODO\b", re.IGNORECASE)
ACTION_LOCATION = re.compile(rf"\|[{JS_SPACE}]*\[([^\]#]+)#L([0-9]+)\]")
ROW = re.compile(
    r"\| \[([^\]#\r\n]+)#L([1-9][0-9]*)\]\(([^)\r\n]+)\) \| ([1-9][0-9]*) \| `([^\r\n]*)` \|"
)
Location = tuple[str, int, str]


class ApiRequestError(RuntimeError):
    """An API request failed without retaining response content or credentials."""

    def __init__(self, method: str, path: str, status: int | None = None) -> None:
        suffix = f" returned HTTP {status}" if status is not None else " failed"
        super().__init__(f"GitHub API {method} {path}{suffix}")
        self.status = status


class ResolutionWriteError(RuntimeError):
    """Validated local input or an API write response was unusable."""


def _api_url(path: str) -> str:
    url = API_BASE + path
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme != "https" or parsed.netloc != "api.github.com":
        raise ValueError("GitHub API host rejected")
    return url


def _api_request(method: str, path: str, payload: object | None = None) -> object:
    data = None if payload is None else json.dumps(payload, separators=(",", ":")).encode("utf-8")
    request = urllib.request.Request(
        _api_url(path),
        data=data,
        headers={
            "Accept": "application/vnd.github+json",
            "Authorization": "Bearer " + os.environ["GITHUB_TOKEN"],
            "Content-Type": "application/json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "Aharou-Doto-resolution-guard",
        },
        method=method,
    )
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        raise ApiRequestError(method, path, error.code) from None
    except (urllib.error.URLError, TimeoutError, OSError) as error:
        raise ApiRequestError(method, path) from error


def api_get(path: str) -> object:
    try:
        return _api_request("GET", path)
    except ApiRequestError as error:
        if error.status == 404:
            return None
        raise


def api_write(method: str, path: str, payload: object) -> object:
    return _api_request(method, path, payload)


def _issue_commit_date(issue: dict) -> str:
    value = issue.get("closed_at") or issue.get("updated_at")
    if not isinstance(value, str):
        raise ValueError("issue timestamp missing")
    parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ValueError("issue timestamp must include timezone")
    return parsed.astimezone(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def _validated_locations(body: str, root: Path, repository: str, branch: str) -> list[Location] | None:
    if not body.startswith(MANAGED_MARKER + "\n"):
        return None
    if any(body.count(marker) != 1 for marker in (MANAGED_MARKER, LOCATIONS_START, LOCATIONS_END)):
        return None
    start = body.index(LOCATIONS_START) + len(LOCATIONS_START)
    end = body.index(LOCATIONS_END)
    if start >= end:
        return None
    section = body[start:end]
    lines = section.strip("\n").split("\n")
    if lines[:2] != ["| File | Line | Code |", "|------|------|------|"] or len(lines) < 3:
        return None
    checked: list[Location] = []
    for row in lines[2:]:
        match = ROW.fullmatch(row)
        if match is None:
            return None
        file, line, link, column, snippet = match.groups()
        if line != column or link != f"https://github.com/{repository}/blob/{branch}/{file}#L{line}":
            return None
        relative = PurePosixPath(file)
        if (
            relative.is_absolute()
            or relative.as_posix() != file
            or any(part in ("", ".", "..", ".git") for part in relative.parts)
            or any(char in file for char in ("\\", "%", "?"))
            or any(ord(char) < 32 or ord(char) == 127 for char in file)
        ):
            return None
        target = root
        for part in relative.parts:
            target /= part
            if target.is_symlink():
                return None
        if not target.is_file() or target.resolve(strict=True) != root / file:
            return None
        try:
            current = target.read_bytes().decode("utf-8").split("\n")
        except (OSError, UnicodeError):
            return None
        number = int(line)
        # A truncated prefix cannot prove an unchanged line; long TODOs are skipped.
        if (
            number > len(current)
            or len(snippet.encode("utf-16-le")) > 240
            or current[number - 1].strip(JS_SPACE) != snippet
            or COMMENT_TODO.match(current[number - 1]) is None
            or TODO_REGEX.search(current[number - 1]) is None
            or (file, number, snippet) in checked
        ):
            return None
        checked.append((file, number, snippet))
    # Doto's permissive regex must not see extra locations outside validated rows.
    parsed_actions = [(file, int(line)) for file, line in ACTION_LOCATION.findall(body)]
    if parsed_actions != [(file, line) for file, line, _ in checked]:
        return None
    return checked


def valid_locations(body: str, root: Path, repository: str, branch: str) -> bool:
    return _validated_locations(body, root, repository, branch) is not None


def _snapshot(
    event: dict,
    root: Path,
    repository: str,
    head: str,
    get_json: Callable[[str], object],
) -> dict[str, object] | None:
    try:
        issue = event["issue"]
        repo = event["repository"]
        number = issue["number"]
        branch = repo["default_branch"]
        body = issue["body"]
        title = issue["title"]
        if (
            event.get("action") != "closed"
            or repo["full_name"] != repository
            or re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository) is None
            or type(number) is not int
            or number < 1
            or not isinstance(branch, str)
            or not branch
            or not isinstance(body, str)
            or not isinstance(title, str)
            or issue.get("state") != "closed"
            or issue.get("state_reason") not in (None, "completed")
            or "pull_request" in issue
            or issue.get("user", {}).get("login") != "github-actions[bot]"
            or issue.get("user", {}).get("type") != "Bot"
            or not any(label.get("name") == "todo" for label in issue.get("labels", []))
            or SHA.fullmatch(head) is None
        ):
            return None
        root = root.resolve(strict=True)
        locations = _validated_locations(body, root, repository, branch)
        if locations is None:
            return None
        commit_date = _issue_commit_date(issue)
        prefix = f"/repos/{repository}"
        live_repo = get_json(prefix)
        live_issue = get_json(f"{prefix}/issues/{number}")
        if not isinstance(live_repo, dict) or live_repo.get("default_branch") != branch:
            return None
        if not isinstance(live_issue, dict) or any(
            live_issue.get(key) != issue.get(key)
            for key in (
                "number", "body", "labels", "state", "state_reason", "user", "updated_at", "closed_at", "title",
            )
        ):
            return None
        ref = get_json(f"{prefix}/git/ref/heads/{urllib.parse.quote(branch, safe='')}")
        if not isinstance(ref, dict) or ref.get("object", {}).get("sha") != head:
            return None
        commit = get_json(f"{prefix}/git/commits/{head}")
        base_tree = commit.get("tree", {}).get("sha") if isinstance(commit, dict) else None
        if (
            not isinstance(commit, dict)
            or commit.get("sha") != head
            or not isinstance(base_tree, str)
            or SHA.fullmatch(base_tree) is None
        ):
            return None
        resolution_branch = f"doto-bot/resolve-issue-{number}"
        return {
            "body": body,
            "branch": branch,
            "commit_date": commit_date,
            "base_tree": base_tree,
            "head": head,
            "issue_number": number,
            "locations": locations,
            "repository": repository,
            "title": title,
            "resolution_branch": resolution_branch,
        }
    except (ApiRequestError, AttributeError, KeyError, OSError, TypeError, ValueError):
        return None


def validate_resolution(
    event: dict,
    root: Path,
    repository: str,
    head: str,
    get_json: Callable[[str], object],
) -> bool:
    return _snapshot(event, root, repository, head, get_json) is not None


def _changed_files(root: Path, locations: list[Location]) -> dict[str, bytes]:
    grouped: dict[str, list[tuple[int, str]]] = {}
    for file, line, snippet in locations:
        grouped.setdefault(file, []).append((line, snippet))
    changed: dict[str, tuple[bytes, str]] = {}
    for file, rows in grouped.items():
        relative = PurePosixPath(file)
        target = root / relative
        current_path = root
        for part in relative.parts:
            current_path /= part
            if current_path.is_symlink():
                raise ResolutionWriteError(f"validated path became a symlink: {file}")
        if not target.is_file() or target.resolve(strict=True) != root / relative:
            raise ResolutionWriteError(f"validated path changed: {file}")
        data = target.read_bytes()
        try:
            current = data.decode("utf-8").split("\n")
        except UnicodeError as error:
            raise ResolutionWriteError(f"validated file is not UTF-8: {file}") from error
        parts = data.split(b"\n")
        for line, snippet in sorted(rows, reverse=True):
            if (
                line > len(current)
                or current[line - 1].strip(JS_SPACE) != snippet
                or COMMENT_TODO.match(current[line - 1]) is None
                or TODO_REGEX.search(current[line - 1]) is None
            ):
                raise ResolutionWriteError(f"validated TODO changed before write: {file}#L{line}")
            del parts[line - 1]
        changed[file] = b"\n".join(parts)
    return changed


def _git_file_modes(root: Path, head: str, files: list[str]) -> dict[str, str]:
    arguments = ["git", "ls-tree", "-z", "--full-tree", head, "--"]
    arguments.extend(f":(literal){file}" for file in files)
    output = subprocess.check_output(arguments, cwd=root, stderr=subprocess.DEVNULL)
    modes: dict[str, str] = {}
    for entry in output.split(b"\0"):
        if not entry:
            continue
        metadata, separator, raw_path = entry.partition(b"\t")
        fields = metadata.split(b" ")
        if (
            len(fields) != 3
            or not separator
            or fields[0] not in (b"100644", b"100755")
            or fields[1] != b"blob"
            or SHA.fullmatch(fields[2].decode("ascii")) is None
        ):
            raise ResolutionWriteError("git ls-tree returned an invalid file entry")
        file = raw_path.decode("utf-8")
        if file not in files or file in modes:
            raise ResolutionWriteError("git ls-tree returned an unexpected file path")
        modes[file] = fields[0].decode("ascii")
    if set(modes) != set(files):
        raise ResolutionWriteError("git ls-tree omitted a validated file")
    return modes


def _sha(response: object, kind: str) -> str:
    value = response.get("sha") if isinstance(response, dict) else None
    if not isinstance(value, str) or SHA.fullmatch(value) is None:
        raise ResolutionWriteError(f"GitHub {kind} response missing SHA")
    return value


def _all_pull_requests(
    get_json: Callable[[str], object], repository: str, branch: str,
) -> list[dict]:
    owner = repository.split("/", 1)[0]
    prefix = f"/repos/{repository}/pulls?"
    page = 1
    results: list[dict] = []
    while True:
        query = urllib.parse.urlencode({
            "state": "all", "head": f"{owner}:{branch}", "per_page": 100, "page": page,
        })
        response = get_json(prefix + query)
        if not isinstance(response, list) or any(not isinstance(item, dict) for item in response):
            raise ResolutionWriteError("GitHub pull request list is invalid")
        results.extend(response)
        if len(response) < 100:
            return results
        page += 1


def _exact_open_pull_request(pr: dict, repository: str, branch: str, base: str, commit_sha: str) -> bool:
    head = pr.get("head")
    target = pr.get("base")
    return (
        pr.get("state") == "open"
        and isinstance(head, dict)
        and head.get("ref") == branch
        and head.get("sha") == commit_sha
        and isinstance(head.get("repo"), dict)
        and head["repo"].get("full_name") == repository
        and isinstance(target, dict)
        and target.get("ref") == base
        and isinstance(target.get("repo"), dict)
        and target["repo"].get("full_name") == repository
    )


def _stable_commit_payload(snapshot: dict[str, object], tree_sha: str) -> dict[str, object]:
    identity = {"name": "Doto Bot", "email": "doto-bot@users.noreply.github.com", "date": snapshot["commit_date"]}
    return {
        "message": f"Remove TODO from issue #{snapshot['issue_number']}",
        "parents": [snapshot["head"]],
        "tree": tree_sha,
        "author": identity,
        "committer": identity,
    }


def create_resolution(
    snapshot: dict[str, object],
    root: Path,
    write: Callable[[str, str, object], object],
    get_json: Callable[[str], object],
) -> None:
    repository = str(snapshot["repository"])
    head = str(snapshot["head"])
    locations = snapshot["locations"]
    if not isinstance(locations, list):
        raise ResolutionWriteError("snapshot locations missing")
    root = root.resolve(strict=True)
    changed = _changed_files(root, locations)
    modes = _git_file_modes(root, head, list(changed))
    entries = []
    for file, content in changed.items():
        blob = write(
            "POST",
            f"/repos/{repository}/git/blobs",
            {"content": base64.b64encode(content).decode("ascii"), "encoding": "base64"},
        )
        entries.append({"mode": modes[file], "path": file, "sha": _sha(blob, "blob"), "type": "blob"})
    tree = write(
        "POST",
        f"/repos/{repository}/git/trees",
        {"base_tree": snapshot["base_tree"], "tree": entries},
    )
    tree_sha = _sha(tree, "tree")
    commit = write(
        "POST",
        f"/repos/{repository}/git/commits",
        _stable_commit_payload(snapshot, tree_sha),
    )
    commit_sha = _sha(commit, "commit")

    branch = str(snapshot["resolution_branch"])
    ref_path = f"/repos/{repository}/git/ref/heads/{urllib.parse.quote(branch, safe='')}"
    existing_ref = get_json(ref_path)
    if existing_ref is None:
        try:
            created_ref = write(
                "POST", f"/repos/{repository}/git/refs",
                {"ref": f"refs/heads/{branch}", "sha": commit_sha},
            )
        except ApiRequestError as error:
            if error.status != 422:
                raise
            existing_ref = get_json(ref_path)
        else:
            existing_ref = created_ref
    remote_sha = existing_ref.get("object", {}).get("sha") if isinstance(existing_ref, dict) else None
    if remote_sha != commit_sha:
        raise ResolutionWriteError("existing resolution branch does not match expected commit")

    prs = _all_pull_requests(get_json, repository, branch)
    if prs:
        if len(prs) != 1 or not _exact_open_pull_request(prs[0], repository, branch, str(snapshot["branch"]), commit_sha):
            raise ResolutionWriteError("existing resolution pull request is not a unique exact open match")
        return

    pull = write(
        "POST",
        f"/repos/{repository}/pulls",
        {
            "base": snapshot["branch"],
            "body": (
                "## Automated TODO Removal\n\n"
                f"This PR removes TODO annotations from issue #{snapshot['issue_number']}."
            ),
            "head": branch,
            "title": f"Remove TODO: {str(snapshot['title']).replace('TODO: ', '', 1)}",
        },
    )
    if not isinstance(pull, dict) or not isinstance(pull.get("number"), int):
        raise ResolutionWriteError("GitHub pull request response missing number")


def _write_output(result: str) -> None:
    with Path(os.environ["GITHUB_OUTPUT"]).open("a", encoding="utf-8") as output:
        output.write(result + "\n")
    print(result)


def main() -> None:
    try:
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        root = Path(os.environ["GITHUB_WORKSPACE"])
        repository = os.environ["GITHUB_REPOSITORY"]
        head = subprocess.check_output(
            ["git", "rev-parse", "HEAD"], cwd=root, text=True, stderr=subprocess.DEVNULL,
        ).strip()
    except (KeyError, OSError, TypeError, ValueError, subprocess.CalledProcessError):
        _write_output("allowed=false")
        return
    snapshot = _snapshot(event, root, repository, head, api_get)
    if snapshot is None:
        _write_output("allowed=false")
        return
    create_resolution(snapshot, root, api_write, api_get)
    _write_output("allowed=true")


if __name__ == "__main__":
    main()
