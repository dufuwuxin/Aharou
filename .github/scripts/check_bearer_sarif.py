"""Gate Bearer output on exact, reviewed false-positive fingerprints."""

from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path
from unittest import TestCase

ROOT = Path(__file__).resolve().parents[2]
REPORT = Path("bearer.sarif")
BASELINE = ROOT / ".github/security/bearer-reviewed-false-positives.json"


def finding_key(result: object) -> tuple[str, str, int, str, str]:
    if not isinstance(result, dict):
        raise ValueError("SARIF result must be an object")
    rule = result.get("ruleId")
    locations = result.get("locations")
    message = result.get("message")
    fingerprints = result.get("partialFingerprints")
    if not isinstance(rule, str) or not rule:
        raise ValueError("SARIF result has no ruleId")
    if not isinstance(locations, list) or not locations or not isinstance(locations[0], dict):
        raise ValueError(f"{rule}: SARIF result has no primary location")
    physical = locations[0].get("physicalLocation")
    if not isinstance(physical, dict):
        raise ValueError(f"{rule}: SARIF result has no physical location")
    artifact = physical.get("artifactLocation")
    region = physical.get("region")
    if not isinstance(artifact, dict) or not isinstance(artifact.get("uri"), str):
        raise ValueError(f"{rule}: SARIF result has no artifact URI")
    if not isinstance(region, dict) or type(region.get("startLine")) is not int:
        raise ValueError(f"{rule}: SARIF result has no startLine")
    if not isinstance(fingerprints, dict) or not isinstance(fingerprints.get("primaryLocationLineHash"), str):
        raise ValueError(f"{rule}: SARIF result has no primary-location fingerprint")
    if not isinstance(message, dict) or not isinstance(message.get("text"), str):
        raise ValueError(f"{rule}: SARIF result has no text message")
    message_hash = hashlib.sha256(message["text"].encode("utf-8")).hexdigest()
    return rule, artifact["uri"], region["startLine"], fingerprints["primaryLocationLineHash"], message_hash


def baseline_key(record: object) -> tuple[str, str, int, str, str]:
    if not isinstance(record, dict):
        raise ValueError("baseline finding must be an object")
    rule = record.get("rule")
    path = record.get("path")
    line = record.get("line")
    fingerprint = record.get("fingerprint")
    message_hash = record.get("message_sha256")
    justification = record.get("justification")
    if not all(isinstance(value, str) and value for value in (rule, path, fingerprint, message_hash, justification)):
        raise ValueError("baseline finding is missing an exact key or justification")
    if type(line) is not int:
        raise ValueError("baseline finding line must be an integer")
    return rule, path, line, fingerprint, message_hash


def validate_report(report: object, approved: set[tuple[str, str, int, str, str]]) -> tuple[int, int]:
    if not isinstance(report, dict) or report.get("version") != "2.1.0":
        raise ValueError("Bearer report must use SARIF 2.1.0")
    runs = report.get("runs")
    if not isinstance(runs, list) or not runs:
        raise ValueError("Bearer report must contain a SARIF run")
    actual: set[tuple[str, str, int, str, str]] = set()
    for run in runs:
        if not isinstance(run, dict):
            raise ValueError("SARIF run must be an object")
        tool = run.get("tool")
        driver = tool.get("driver") if isinstance(tool, dict) else None
        if not isinstance(driver, dict) or driver.get("name") != "Bearer":
            raise ValueError("SARIF run is not from Bearer")
        invocations = run.get("invocations", [])
        if not isinstance(invocations, list):
            raise ValueError("Bearer invocations must be a list")
        if any(not isinstance(item, dict) for item in invocations):
            raise ValueError("Bearer invocations must contain objects")
        for item in invocations:
            if "executionSuccessful" in item and type(item["executionSuccessful"]) is not bool:
                raise ValueError("Bearer invocation executionSuccessful must be boolean")
            if item.get("executionSuccessful") is False:
                raise ValueError("Bearer reports unsuccessful execution")
        notifications = run.get("toolExecutionNotifications", [])
        if not isinstance(notifications, list):
            raise ValueError("Bearer execution notifications must be a list")
        if any(not isinstance(item, dict) for item in notifications):
            raise ValueError("Bearer execution notifications must contain objects")
        allowed_levels = {"none", "note", "warning", "error"}
        for item in notifications:
            if "level" in item:
                level = item["level"]
                if not isinstance(level, str) or level not in allowed_levels:
                    raise ValueError("Bearer notification has an invalid SARIF level")
                if level == "error":
                    raise ValueError("Bearer reports an execution error")
        results = run.get("results")
        if not isinstance(results, list):
            raise ValueError("Bearer run has no results list")
        for result in results:
            key = finding_key(result)
            if key in actual:
                raise ValueError(f"Bearer report contains duplicate finding fingerprint: {key[0]} {key[1]}:{key[2]}")
            actual.add(key)
    unexpected = actual - approved
    missing = approved - actual
    if unexpected or missing:
        details = []
        if unexpected:
            details.append("unreviewed: " + "; ".join(f"{rule} {path}:{line}" for rule, path, line, _, _ in sorted(unexpected)[:10]))
        if missing:
            details.append(f"missing reviewed findings: {len(missing)}")
        raise ValueError("Bearer baseline mismatch: " + " | ".join(details))
    return len(actual), 0


def load_approved() -> set[tuple[str, str, int, str, str]]:
    baseline = json.loads(BASELINE.read_text(encoding="utf-8"))
    if not isinstance(baseline, dict) or baseline.get("schema") != 1:
        raise ValueError("Bearer suppression baseline has an unsupported schema")
    records = baseline.get("findings")
    if not isinstance(records, list):
        raise ValueError("Bearer suppression baseline has no findings list")
    keys = [baseline_key(record) for record in records]
    if len(keys) != len(set(keys)):
        raise ValueError("Bearer suppression baseline contains duplicate keys")
    return set(keys)


def self_test() -> None:
    check = TestCase()
    result = {
        "ruleId": "python_lang_path_traversal",
        "locations": [{"physicalLocation": {"artifactLocation": {"uri": "test.py"}, "region": {"startLine": 7}}}],
        "partialFingerprints": {"primaryLocationLineHash": "line-hash"},
        "message": {"text": "reviewed finding"},
    }
    report = {"version": "2.1.0", "runs": [{"tool": {"driver": {"name": "Bearer"}}, "results": [result]}]}
    key = finding_key(result)
    sample_key = key
    if validate_report(report, {sample_key}) != (1, 0):
        raise AssertionError("an exact reviewed finding must pass")
    shifted = json.loads(json.dumps(report))
    shifted["runs"][0]["results"][0]["locations"][0]["physicalLocation"]["region"]["startLine"] = 99
    with check.assertRaisesRegex(
        ValueError,
        r"^Bearer baseline mismatch: unreviewed: python_lang_path_traversal test\.py:99 \| missing reviewed findings: 1$",
    ):
        validate_report(shifted, {sample_key})
    for field, value in (("path", "other.py"), ("fingerprint", "changed"), ("message", "new message")):
        changed = json.loads(json.dumps(report))
        if field == "path":
            changed["runs"][0]["results"][0]["locations"][0]["physicalLocation"]["artifactLocation"]["uri"] = value
        elif field == "fingerprint":
            changed["runs"][0]["results"][0]["partialFingerprints"]["primaryLocationLineHash"] = value
        else:
            changed["runs"][0]["results"][0]["message"]["text"] = value
        expected_path = value if field == "path" else "test.py"
        expected_error = (
            "Bearer baseline mismatch: unreviewed: python_lang_path_traversal "
            f"{expected_path}:7 | missing reviewed findings: 1"
        )
        with check.assertRaises(ValueError) as raised:
            validate_report(changed, {sample_key})
        check.assertEqual(str(raised.exception), expected_error)
    for field in ("invocations", "toolExecutionNotifications"):
        invalid = json.loads(json.dumps(report))
        invalid["runs"][0][field] = [None]
        expected_error = (
            "Bearer invocations must contain objects"
            if field == "invocations"
            else "Bearer execution notifications must contain objects"
        )
        with check.assertRaisesRegex(ValueError, f"^{expected_error}$"):
            validate_report(invalid, {sample_key})
    for status in (False, "false"):
        invalid = json.loads(json.dumps(report))
        invalid["runs"][0]["invocations"] = [{"executionSuccessful": status}]
        expected_error = (
            "Bearer reports unsuccessful execution"
            if status is False
            else "Bearer invocation executionSuccessful must be boolean"
        )
        with check.assertRaisesRegex(ValueError, f"^{expected_error}$"):
            validate_report(invalid, {sample_key})
    invalid = json.loads(json.dumps(report))
    invalid["runs"][0]["toolExecutionNotifications"] = [{"level": "error"}]
    with check.assertRaisesRegex(ValueError, "^Bearer reports an execution error$"):
        validate_report(invalid, {sample_key})
    for level in (None, 17, "not-a-sarif-level"):
        invalid = json.loads(json.dumps(report))
        invalid["runs"][0]["toolExecutionNotifications"] = [{"level": level}]
        with check.assertRaisesRegex(ValueError, "^Bearer notification has an invalid SARIF level$"):
            validate_report(invalid, {sample_key})
    warning = json.loads(json.dumps(report))
    warning["runs"][0]["toolExecutionNotifications"] = [{"level": "warning"}]
    if validate_report(warning, {sample_key}) != (1, 0):
        raise AssertionError("a valid non-error notification must not reject findings")
    malformed = {"version": "2.1.0", "runs": [{"tool": {"driver": {"name": "Bearer"}}, "results": []}]}
    with check.assertRaisesRegex(ValueError, "^Bearer baseline mismatch: missing reviewed findings: 1$"):
        validate_report(malformed, {sample_key})
    if validate_report(malformed, set()) != (0, 0):
        raise AssertionError("a valid empty report with an empty baseline must pass")
    print("Bearer SARIF gate self-test: exact key passes; changed line, path, fingerprint, message, and malformed reports fail.")


def main() -> int:
    if sys.argv[1:] == ["--self-test"]:
        self_test()
        return 0
    if sys.argv[1:]:
        print("usage: check_bearer_sarif.py [--self-test]", file=sys.stderr)
        return 2
    try:
        report = json.loads(REPORT.read_text(encoding="utf-8"))
        total, _ = validate_report(report, load_approved())
    except (OSError, UnicodeError, json.JSONDecodeError, ValueError) as error:
        print(f"Bearer SARIF gate failed: {error}", file=sys.stderr)
        return 1
    print(f"Bearer SARIF gate passed: {total} exact reviewed findings; no new or missing findings.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
