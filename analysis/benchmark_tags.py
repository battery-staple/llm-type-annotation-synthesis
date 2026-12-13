"""Stdlib-only helpers for reading `expected_result` tags from `benchmarks.yaml`.

`expected_result` is an optional qualitative tag on benchmark entries in
`benchmarks.yaml` whose scale is determined dynamically by whatever values
appear in the manifest. The pipeline loader ignores it, agents never see it,
and it is joined to evaluation runs at analysis time.
"""

from __future__ import annotations

import re
from pathlib import Path
from typing import Any, Iterable, Mapping

UNTAGGED_LABEL = "(untagged)"

# Soft preferred ordering for common qualitative scales. Any custom label not
# in this table is sorted alphabetically after known labels, with `(untagged)`
# always last.
_PREFERRED_RANK: dict[str, int] = {
    "very_high": 10,
    "very high": 10,
    "high": 20,
    "likely": 21,
    "expected_pass": 22,
    "pass": 23,
    "good": 24,
    "yes": 25,
    "true": 26,
    "medium": 40,
    "moderate": 41,
    "uncertain": 42,
    "maybe": 43,
    "builtin_only": 44,
    "low": 60,
    "unlikely": 61,
    "expected_fail": 62,
    "fail": 63,
    "poor": 64,
    "no": 65,
    "false": 66,
    "very_low": 70,
    "very low": 70,
}

_TOP_LEVEL_KEY_RE = re.compile(r"^([A-Za-z0-9_-]+)\s*:")
_ITEM_KEY_RE = re.compile(r"^\s*-\s+([A-Za-z0-9_-]+)\s*:(.*)$")
_FIELD_KEY_RE = re.compile(r"^\s+([A-Za-z0-9_-]+)\s*:(.*)$")


def _parse_yaml_scalar(raw: str) -> str | None:
    """Parse a simple single-line YAML scalar (quoted or unquoted)."""
    value = raw.strip()
    if not value or value.startswith("#"):
        return None
    if value[0] in ('"', "'"):
        quote = value[0]
        end = value.find(quote, 1)
        if end != -1:
            value = value[1:end]
        else:
            value = value[1:]
    else:
        # Strip inline comment preceded by whitespace
        comment_idx = value.find(" #")
        if comment_idx != -1:
            value = value[:comment_idx]
        value = value.strip()
    if not value or value.lower() in ("null", "~"):
        return None
    return value


def load_expected_results(manifest_path: Path) -> dict[str, str]:
    """Return `{benchmark_id: expected_result}` from the `benchmarks:` section.

    Returns `{}` if `manifest_path` does not exist or cannot be read.
    """
    if not manifest_path.is_file():
        return {}
    try:
        lines = manifest_path.read_text(encoding="utf-8").splitlines()
    except OSError:
        return {}

    tags: dict[str, str] = {}
    in_benchmarks = False
    current_id: str | None = None
    current_expected: str | None = None

    def flush() -> None:
        nonlocal current_id, current_expected
        if current_id and current_expected:
            tags[current_id] = current_expected
        current_id = None
        current_expected = None

    for line in lines:
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue

        top_match = _TOP_LEVEL_KEY_RE.match(line)
        if top_match:
            flush()
            in_benchmarks = top_match.group(1) == "benchmarks"
            continue

        if not in_benchmarks:
            continue

        item_match = _ITEM_KEY_RE.match(line)
        if item_match:
            flush()
            key, rest = item_match.group(1), item_match.group(2)
            if key == "id":
                current_id = _parse_yaml_scalar(rest)
            elif key == "expected_result":
                current_expected = _parse_yaml_scalar(rest)
            continue

        field_match = _FIELD_KEY_RE.match(line)
        if field_match:
            key, rest = field_match.group(1), field_match.group(2)
            if key == "id":
                current_id = _parse_yaml_scalar(rest)
            elif key == "expected_result":
                current_expected = _parse_yaml_scalar(rest)

    flush()
    return tags


def sort_expected_result_keys(values: Iterable[str | None]) -> list[str]:
    """Sort distinct `expected_result` values with intuitive ordering."""
    unique = {v if (v is not None and str(v).strip()) else UNTAGGED_LABEL for v in values}

    def sort_key(val: str) -> tuple[int, int, str]:
        if val == UNTAGGED_LABEL:
            return (2, 0, val)
        rank = _PREFERRED_RANK.get(val.strip().lower())
        if rank is not None:
            return (0, rank, val.lower())
        return (1, 0, val.lower())

    return sorted(unique, key=sort_key)


def _format_rate(numerator: int, denominator: int) -> str:
    if denominator <= 0:
        return "n/a"
    return f"{(numerator / denominator) * 100.0:.1f}%"


def summarize_by_expected_result(
    rows: Iterable[Mapping[str, Any]],
    tags: Mapping[str, str],
) -> list[dict[str, Any]]:
    """Aggregate evaluation verdict rows by `expected_result` bucket."""
    buckets: dict[str, dict[str, int]] = {}
    for row in rows:
        benchmark_id = row["benchmark_id"] if "benchmark_id" in row.keys() else None
        tag = tags.get(benchmark_id) if benchmark_id else None
        bucket_key = tag if tag else UNTAGGED_LABEL

        acc = buckets.setdefault(
            bucket_key,
            {
                "runs": 0,
                "evaluated": 0,
                "full_success": 0,
                "reg_passed": 0,
                "type_ok_rt_fail": 0,
            },
        )
        acc["runs"] += 1

        status = row["status"] if "status" in row.keys() else None
        completed_at = row["completed_at"] if "completed_at" in row.keys() else None
        outcome_kind = row["outcome_kind"] if "outcome_kind" in row.keys() else None
        is_evaluated = (
            outcome_kind == "evaluated"
            if outcome_kind is not None
            else (status == "success" and completed_at is not None)
        )
        if is_evaluated:
            acc["evaluated"] += 1

        verdict = row["verdict"] if "verdict" in row.keys() else None
        reg_test_passed = row["reg_test_passed"] if "reg_test_passed" in row.keys() else None
        if verdict == "full_success":
            acc["full_success"] += 1
        if reg_test_passed == 1:
            acc["reg_passed"] += 1
        if verdict == "type_success_runtime_fail":
            acc["type_ok_rt_fail"] += 1

    ordered_keys = sort_expected_result_keys(buckets.keys())
    summary: list[dict[str, Any]] = []
    for key in ordered_keys:
        acc = buckets[key]
        evaluated = acc["evaluated"]
        summary.append(
            {
                "expected_result": key,
                "runs": acc["runs"],
                "evaluated": evaluated,
                "full_success": acc["full_success"],
                "success_rate": _format_rate(acc["full_success"], evaluated),
                "reg_passed": acc["reg_passed"],
                "reg_pass_rate": _format_rate(acc["reg_passed"], evaluated),
                "type_ok_rt_fail": acc["type_ok_rt_fail"],
            }
        )
    return summary
