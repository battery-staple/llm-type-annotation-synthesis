#!/usr/bin/env python3
"""Print offline pipeline metrics from the SQLite telemetry database.

Uses only the Python standard library. Example:
    python3 analysis/evaluate_metrics.py --db data/pipeline.db
"""

from __future__ import annotations

import argparse
import sqlite3
import sys
from pathlib import Path
from typing import Iterable, Mapping, Sequence

try:
    from analysis.benchmark_tags import (
        UNTAGGED_LABEL,
        load_expected_results,
        summarize_by_expected_result,
    )
except ImportError:
    from benchmark_tags import (  # type: ignore[no-redef]
        UNTAGGED_LABEL,
        load_expected_results,
        summarize_by_expected_result,
    )

REPO_ROOT = Path(__file__).resolve().parent.parent


def connect(path: Path) -> sqlite3.Connection:
    if not path.is_file():
        raise SystemExit(f"Database not found: {path}")
    connection = sqlite3.connect(f"file:{path}?mode=ro", uri=True)
    connection.row_factory = sqlite3.Row
    return connection


def query(connection: sqlite3.Connection, sql: str, params: Sequence = ()) -> list[sqlite3.Row]:
    try:
        return connection.execute(sql, params).fetchall()
    except sqlite3.Error as exc:
        print(f"[skipped: {exc}]", file=sys.stderr)
        return []


def print_table(rows: Iterable[Mapping[str, object]], columns: Sequence[str] | None = None) -> None:
    rows = list(rows)
    if not rows:
        print("  (no rows)")
        return
    if columns is None:
        columns = list(rows[0].keys())
    widths = {column: len(column) for column in columns}
    for row in rows:
        for column in columns:
            widths[column] = max(widths[column], len(format_value(row[column])))
    header = "  ".join(column.ljust(widths[column]) for column in columns)
    print("  " + header)
    print("  " + "  ".join("-" * widths[column] for column in columns))
    for row in rows:
        print("  " + "  ".join(format_value(row[column]).ljust(widths[column]) for column in columns))


def format_value(value: object) -> str:
    if value is None:
        return "NULL"
    if isinstance(value, float):
        return f"{value:g}"
    return str(value)


def section(title: str) -> None:
    print()
    print(title)
    print("=" * len(title))


def has_view(connection: sqlite3.Connection, name: str) -> bool:
    return connection.execute("SELECT 1 FROM sqlite_master WHERE type='view' AND name=?", (name,)).fetchone() is not None


def columns(connection: sqlite3.Connection, table: str) -> set[str]:
    """Column names of a table/view, so old databases keep working."""
    return {row[1] for row in connection.execute(f"PRAGMA table_info({table})")}


def resolve_manifest_path(raw: str) -> Path:
    path = Path(raw)
    if path.is_file():
        return path
    repo_candidate = REPO_ROOT / raw
    if repo_candidate.is_file():
        return repo_candidate
    return path


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db", default="data/pipeline.db", help="path to the SQLite database")
    parser.add_argument(
        "--manifest",
        default="benchmarks.yaml",
        help="path to benchmarks.yaml for expected_result tags",
    )
    args = parser.parse_args()

    connection = connect(Path(args.db))
    expected_results = load_expected_results(resolve_manifest_path(args.manifest))

    invocation_cols = columns(connection, "llm_invocations")
    step_cols = columns(connection, "step_trajectories")
    view_cols = columns(connection, "v_step_summaries")
    reasoning_col = "reasoning_tokens" if "reasoning_tokens" in invocation_cols else "0"
    cache_read_col = "cache_read_tokens" if "cache_read_tokens" in invocation_cols else "0"
    cache_write_col = "cache_write_tokens" if "cache_write_tokens" in invocation_cols else "0"
    unmetered_col = "unmetered_steps" if "unmetered_steps" in step_cols else "0"

    def step_token_expr(view_col: str, inv_col: str) -> str:
        if view_col in view_cols:
            return f"vs.{view_col}"
        if inv_col in invocation_cols:
            return (
                f"(SELECT COALESCE(SUM(llm.{inv_col}), 0) FROM llm_invocations llm "
                "WHERE llm.step_id = st.step_id)"
            )
        return "0"

    step_reasoning = step_token_expr("total_reasoning_tokens", "reasoning_tokens")
    step_cache_read = step_token_expr("total_cache_read_tokens", "cache_read_tokens")
    step_cache_write = step_token_expr("total_cache_write_tokens", "cache_write_tokens")
    unmetered_select = (
        "COALESCE(st.unmetered_steps, 0) AS unmetered_steps"
        if unmetered_col == "unmetered_steps"
        else "0 AS unmetered_steps"
    )

    section("Run lifecycle / outcome kinds")
    if has_view(connection, "v_evaluation_verdicts"):
        print_table(query(connection, """
            SELECT outcome_kind, status, COUNT(*) AS runs
            FROM v_evaluation_verdicts GROUP BY outcome_kind, status
            ORDER BY outcome_kind, status
        """))
    else:
        print("  Lifecycle summary unavailable (v_evaluation_verdicts view missing).")

    section("Evaluation verdicts (v_evaluation_verdicts)")
    verdict_rows = query(connection, """
        SELECT run_id, benchmark_id, status, completed_at,
               CASE WHEN status = 'triage_only' THEN 'triage_only'
                    WHEN status = 'success' AND completed_at IS NOT NULL THEN 'evaluated'
                    ELSE 'not_evaluated' END AS outcome_kind,
               CASE WHEN status = 'triage_only' THEN 'not evaluated (limit)' ELSE verdict END AS verdict,
               remaining_type_errors, reg_test_passed, unit_tests_passed, skipped_tests
        FROM v_evaluation_verdicts
        ORDER BY benchmark_id, run_id
    """)
    enriched_verdicts = [
        {
            "run_id": row["run_id"],
            "benchmark_id": row["benchmark_id"],
            "expected_result": expected_results.get(row["benchmark_id"], UNTAGGED_LABEL),
            "status": row["status"],
            "outcome_kind": row["outcome_kind"],
            "verdict": row["verdict"],
            "remaining_type_errors": row["remaining_type_errors"],
            "reg_test_passed": row["reg_test_passed"],
            "unit_tests_passed": row["unit_tests_passed"],
            "skipped_tests": row["skipped_tests"],
        }
        for row in verdict_rows
    ]
    print_table(enriched_verdicts)

    section("Success rate by expected_result")
    print_table(summarize_by_expected_result(verdict_rows, expected_results))
    print("  Rates are computed over evaluated runs; compare expected-success vs. expected-fail buckets.")

    section("Database operation performance")
    if has_view(connection, "v_db_operation_summary"):
        print_table(query(connection, """
            SELECT operation, calls, failures, avg_duration_ms, max_duration_ms
            FROM v_db_operation_summary ORDER BY avg_duration_ms DESC
        """))
    else:
        print("  Unavailable: this database predates v_db_operation_summary.")

    section("Subprocess timing (Gradle / checker vs. LLM)")
    if has_view(connection, "v_subprocess_summary"):
        print_table(query(connection, """
            SELECT stage, kind, calls, failures, timeouts,
                   avg_duration_ms, max_duration_ms, total_duration_ms
            FROM v_subprocess_summary ORDER BY total_duration_ms DESC
        """))
        print("  Compare subprocess wall time by stage/kind with the LLM latency and token totals below.")
    else:
        print("  Unavailable: this database predates v_subprocess_summary (or subprocess_metrics).")

    section("Retry telemetry")
    if has_view(connection, "v_retry_summary"):
        print_table(query(connection, """
            SELECT stage, error_class, attempts, retries,
                   attempts - retries AS final_failures
            FROM v_retry_summary ORDER BY attempts DESC
        """))
    else:
        print("  Unavailable: this database predates v_retry_summary.")
    if connection.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='retry_events'").fetchone():
        print("  Recent retry events (delay and message):")
        print_table(query(connection, """
            SELECT stage, error_class, attempt_number, max_attempts, will_retry,
                   delay_ms, error_message
            FROM retry_events ORDER BY created_at DESC LIMIT 30
        """))
    else:
        print("  Detailed retry delays/messages unavailable (retry_events table missing).")

    section("Step summaries (v_step_summaries)")
    print_table(query(connection, f"""
        SELECT vs.run_id, vs.step_number, vs.attempt_number, vs.step_name,
               vs.success, vs.cache_hit, vs.turns_taken,
               vs.total_prompt_tokens AS prompt_tokens,
               vs.total_completion_tokens AS completion_tokens,
               {step_reasoning} AS reasoning_tokens,
               {step_cache_read} AS cache_read_tokens,
               {step_cache_write} AS cache_write_tokens,
               vs.total_tokens,
               {unmetered_select},
               vs.checker_invocations, vs.test_invocations
        FROM v_step_summaries vs
        LEFT JOIN step_trajectories st ON st.step_id = vs.step_id
        ORDER BY vs.run_id, vs.step_number, vs.attempt_number
    """))
    print("  reasoning_tokens and cache_read/cache_write_tokens are included in total_tokens;")
    print("  unmetered_steps counts agent steps that consumed provider calls but reported no token usage (0 tokens != free).")

    section("Token totals")
    totals = query(connection, f"""
        SELECT COUNT(*) AS calls,
               COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
               COALESCE(SUM(completion_tokens), 0) AS completion_tokens,
               COALESCE(SUM({reasoning_col}), 0) AS reasoning_tokens,
               COALESCE(SUM({cache_read_col}), 0) AS cache_read_tokens,
               COALESCE(SUM({cache_write_col}), 0) AS cache_write_tokens,
               COALESCE(SUM(total_tokens), 0) AS total_tokens
        FROM llm_invocations
    """)
    print_table(totals)
    print("  total_tokens = prompt + completion + reasoning + cache_read + cache_write (none double-counted).")
    print()
    print("  By stage (includes triage calls that have no step_id):")
    print_table(query(connection, f"""
        SELECT stage, COUNT(*) AS calls,
               COALESCE(SUM(prompt_tokens), 0) AS prompt_tokens,
               COALESCE(SUM(completion_tokens), 0) AS completion_tokens,
               COALESCE(SUM({reasoning_col}), 0) AS reasoning_tokens,
               COALESCE(SUM({cache_read_col}), 0) AS cache_read_tokens,
               COALESCE(SUM({cache_write_col}), 0) AS cache_write_tokens,
               COALESCE(SUM(total_tokens), 0) AS total_tokens
        FROM llm_invocations
        GROUP BY stage
        ORDER BY total_tokens DESC
    """))

    section("Unmetered agent steps")
    if unmetered_col == "unmetered_steps":
        print_table(query(connection, """
            SELECT run_id, step_number, attempt_number, step_name, unmetered_steps
            FROM step_trajectories
            WHERE COALESCE(unmetered_steps, 0) > 0
            ORDER BY run_id, step_number, attempt_number
        """))
        print("  These steps made provider calls but reported no token usage; their token")
        print("  totals are understated even when the displayed total is 0.")
    else:
        print("  Unavailable: this database predates step_trajectories.unmetered_steps.")

    section("Guardrail breakdown")
    print_table(query(connection, """
        SELECT violation_category, guard_type, action_blocked, COUNT(*) AS events
        FROM guardrail_events
        GROUP BY violation_category, guard_type, action_blocked
        ORDER BY events DESC, violation_category
    """))
    print()
    print("  By run and stage:")
    print_table(query(connection, """
        SELECT run_id, stage, violation_category, COUNT(*) AS events
        FROM guardrail_events
        GROUP BY run_id, stage, violation_category
        ORDER BY run_id, events DESC
    """))

    section("Agent checker runs")
    if columns(connection, "agent_checker_use"):
        print("  Per run and stage, counted from the agents' shell commands (a lower bound).")
        print("  helper_runs: run-checker.sh, budgeted and redacted. by_hand_runs: Gradle directly, neither.")
        print_table(query(connection, """
            SELECT run_id, stage, COUNT(*) AS sessions,
                   SUM(helper_runs) AS helper_runs, SUM(by_hand_runs) AS by_hand_runs
            FROM agent_checker_use
            GROUP BY run_id, stage
            ORDER BY run_id, stage
        """))
    else:
        print("  Unavailable: this database predates agent_checker_use.")

    section("Final checker errors")
    print_table(query(connection, """
        WITH latest AS (
            SELECT run_id, checker_run_id, error_count, warning_count,
                   checker_invoked, success,
                   ROW_NUMBER() OVER (
                       PARTITION BY run_id
                       ORDER BY attempt_number DESC, created_at DESC, checker_run_id DESC
                   ) AS rn
            FROM checker_runs
            WHERE stage = 'verification_final'
        )
        SELECT run_id, error_count, warning_count, checker_invoked, success
        FROM latest
        WHERE rn = 1
        ORDER BY run_id
    """))
    print()
    print("  Diagnostics from the latest final checker run:")
    print_table(query(connection, """
        WITH latest AS (
            SELECT run_id, checker_run_id,
                   ROW_NUMBER() OVER (
                       PARTITION BY run_id
                       ORDER BY attempt_number DESC, created_at DESC, checker_run_id DESC
                   ) AS rn
            FROM checker_runs
            WHERE stage = 'verification_final'
        )
        SELECT d.run_id, d.severity, d.file_path, d.line_number, d.message
        FROM checker_diagnostics d
        JOIN latest l
          ON l.run_id = d.run_id AND l.checker_run_id = d.checker_run_id
        WHERE l.rn = 1
        ORDER BY d.run_id, d.file_path, d.line_number
    """))

    section("Lattice generalizability")
    run_cols = columns(connection, "evaluation_runs")
    if {"family_id", "lattice_source_benchmark_id"}.issubset(run_cols) and has_view(connection, "v_evaluation_verdicts"):
        gen_rows = query(connection, """
            SELECT
                COALESCE(r.family_id, '(ad-hoc)') AS family_id,
                COALESCE(r.lattice_source_benchmark_id, r.benchmark_id) AS source_benchmark,
                CASE WHEN r.lattice_source_benchmark_id IS NULL THEN 'source' ELSE 'target' END AS role,
                COUNT(*) AS runs,
                SUM(CASE WHEN v.verdict = 'full_success' THEN 1 ELSE 0 END) AS full_success,
                SUM(CASE WHEN v.reg_test_passed = 1 THEN 1 ELSE 0 END) AS reg_passed,
                SUM(CASE WHEN v.verdict = 'type_success_runtime_fail' THEN 1 ELSE 0 END) AS type_ok_rt_fail
            FROM evaluation_runs r
            LEFT JOIN v_evaluation_verdicts v ON r.run_id = v.run_id
            WHERE r.family_id IS NOT NULL OR r.lattice_source_benchmark_id IS NOT NULL
            GROUP BY 1, 2, 3
            ORDER BY 1, 2, 3
        """)
        if gen_rows:
            print_table(gen_rows)
        else:
            print("  (none)")
    else:
        print("  Unavailable: this database predates lattice generalizability provenance.")

    connection.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
