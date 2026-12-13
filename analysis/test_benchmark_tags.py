#!/usr/bin/env python3
"""Tests for expected_result tagging in benchmark_tags, evaluate_metrics, and viewer."""

from __future__ import annotations

import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from analysis.benchmark_tags import (
    UNTAGGED_LABEL,
    load_expected_results,
    sort_expected_result_keys,
    summarize_by_expected_result,
)
from analysis import viewer


def _create_minimal_db(db_path: Path) -> None:
    conn = sqlite3.connect(db_path)
    conn.executescript(
        """
        CREATE TABLE repositories (
            repo_id TEXT PRIMARY KEY,
            name TEXT,
            git_url TEXT,
            default_branch TEXT
        );
        CREATE TABLE commits (
            commit_hash TEXT PRIMARY KEY,
            repo_id TEXT,
            parent_commit TEXT,
            author_date TEXT,
            commit_msg TEXT,
            pr_number INTEGER,
            pr_title TEXT,
            pr_body TEXT,
            classification TEXT,
            bugfix_score REAL,
            regression_tests_found INTEGER,
            test_methods_extracted INTEGER,
            regression_test_class TEXT,
            regression_test_method TEXT,
            test_patch TEXT,
            triage_status TEXT,
            discard_reason TEXT,
            compiler_error_log TEXT
        );
        CREATE TABLE evaluation_runs (
            run_id TEXT PRIMARY KEY,
            benchmark_id TEXT,
            commit_hash TEXT,
            status TEXT,
            started_at TEXT,
            completed_at TEXT,
            config_snapshot TEXT,
            batch_id TEXT,
            family_id TEXT,
            lattice_source_benchmark_id TEXT,
            lattice_source_run_id TEXT,
            sample_index INTEGER DEFAULT 0,
            sample_temperature REAL,
            guardrails_mode TEXT,
            verification_scope TEXT
        );
        CREATE TABLE step_trajectories (
            step_id TEXT PRIMARY KEY,
            run_id TEXT,
            step_number INTEGER,
            attempt_number INTEGER,
            step_name TEXT,
            success INTEGER,
            cache_hit INTEGER,
            started_at TEXT,
            completed_at TEXT,
            compiler_diagnostics TEXT,
            unmetered_steps INTEGER DEFAULT 0
        );
        CREATE TABLE llm_invocations (
            invocation_id TEXT PRIMARY KEY,
            run_id TEXT,
            step_id TEXT,
            stage TEXT,
            prompt_tokens INTEGER DEFAULT 0,
            completion_tokens INTEGER DEFAULT 0,
            reasoning_tokens INTEGER DEFAULT 0,
            total_tokens INTEGER DEFAULT 0,
            latency_ms INTEGER DEFAULT 0
        );
        CREATE TABLE guardrail_events (
            event_id TEXT PRIMARY KEY,
            run_id TEXT,
            stage TEXT,
            violation_category TEXT,
            guard_type TEXT,
            action_blocked INTEGER
        );
        CREATE TABLE checker_runs (
            checker_run_id TEXT PRIMARY KEY,
            run_id TEXT,
            stage TEXT,
            attempt_number INTEGER,
            error_count INTEGER,
            warning_count INTEGER,
            checker_invoked INTEGER,
            success INTEGER,
            created_at TEXT
        );
        CREATE TABLE checker_diagnostics (
            diag_id TEXT PRIMARY KEY,
            run_id TEXT,
            checker_run_id TEXT,
            severity TEXT,
            file_path TEXT,
            line_number INTEGER,
            message TEXT
        );
        CREATE VIEW v_step_summaries AS
        SELECT
            step_id, run_id, step_number, attempt_number, step_name,
            success, cache_hit,
            0 AS turns_taken,
            0 AS total_prompt_tokens,
            0 AS total_completion_tokens,
            0 AS total_reasoning_tokens,
            0 AS total_tokens,
            0 AS checker_invocations,
            0 AS test_invocations,
            0 AS checker_diagnostic_count
        FROM step_trajectories;

        CREATE VIEW v_evaluation_verdicts AS
        SELECT
            run_id,
            benchmark_id,
            status,
            completed_at,
            CASE WHEN status = 'triage_only' THEN 'triage_only'
                 WHEN status = 'success' AND completed_at IS NOT NULL THEN 'evaluated'
                 ELSE 'not_evaluated' END AS outcome_kind,
            CASE WHEN run_id = 'run-1' THEN 'full_success'
                 WHEN run_id = 'run-2' THEN 'type_success_runtime_fail'
                 WHEN run_id = 'run-3' THEN 'full_success'
                 ELSE 'failed' END AS verdict,
            0 AS remaining_type_errors,
            CASE WHEN run_id IN ('run-1', 'run-3') THEN 1 ELSE 0 END AS reg_test_passed,
            1 AS unit_tests_passed,
            0 AS skipped_tests
        FROM evaluation_runs;

        INSERT INTO repositories VALUES ('repo-1', 'demo/repo', 'https://example.com/repo.git', 'main');
        INSERT INTO commits (commit_hash, repo_id) VALUES ('abc111', 'repo-1'), ('abc222', 'repo-1'), ('abc333', 'repo-1');
        INSERT INTO evaluation_runs (run_id, benchmark_id, commit_hash, status, started_at, completed_at, config_snapshot)
        VALUES
            ('run-1', 'bench-high-1', 'abc111', 'success', '2026-01-01T00:00:00Z', '2026-01-01T00:05:00Z', '{}'),
            ('run-2', 'bench-high-2', 'abc222', 'success', '2026-01-01T00:00:00Z', '2026-01-01T00:05:00Z', '{}'),
            ('run-3', 'bench-low-1',  'abc333', 'success', '2026-01-01T00:00:00Z', '2026-01-01T00:05:00Z', '{}');
        """
    )
    conn.commit()
    conn.close()


class BenchmarkTagsTest(unittest.TestCase):
    def test_load_expected_results_parses_dynamic_values_and_ignores_families(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            manifest = Path(tmp) / "benchmarks.yaml"
            manifest.write_text(
                """
# Header comment
benchmarks:
  - id: "bench-high-1"
    expected_result: "high"
  - id: 'bench-high-2'
    expected_result: high  # inline comment
  - id: bench-low-1
    expected_result: "custom_bucket"
  - id: bench-untagged
    expected_fit: "good"
  - id: bench-null
    expected_result: null

families:
  - id: "family-1"
    expected_result: "should_not_be_loaded"
""".strip()
                + "\n",
                encoding="utf-8",
            )
            tags = load_expected_results(manifest)
            self.assertEqual(
                tags,
                {
                    "bench-high-1": "high",
                    "bench-high-2": "high",
                    "bench-low-1": "custom_bucket",
                },
            )

    def test_load_expected_results_missing_file_returns_empty(self) -> None:
        self.assertEqual(load_expected_results(Path("/nonexistent/benchmarks.yaml")), {})

    def test_sort_expected_result_keys_orders_known_then_custom_then_untagged(self) -> None:
        ordered = sort_expected_result_keys([None, "low", "zebra", "high", "alpha", "medium"])
        self.assertEqual(ordered, ["high", "medium", "low", "alpha", "zebra", UNTAGGED_LABEL])

    def test_summarize_by_expected_result(self) -> None:
        rows = [
            {"benchmark_id": "b1", "status": "success", "completed_at": "t", "outcome_kind": "evaluated", "verdict": "full_success", "reg_test_passed": 1},
            {"benchmark_id": "b2", "status": "success", "completed_at": "t", "outcome_kind": "evaluated", "verdict": "type_success_runtime_fail", "reg_test_passed": 0},
            {"benchmark_id": "b3", "status": "success", "completed_at": "t", "outcome_kind": "evaluated", "verdict": "full_success", "reg_test_passed": 1},
            {"benchmark_id": "b4", "status": "failed", "completed_at": None, "outcome_kind": "not_evaluated", "verdict": "failed", "reg_test_passed": 0},
        ]
        tags = {"b1": "high", "b2": "high", "b3": "low"}
        summary = summarize_by_expected_result(rows, tags)
        self.assertEqual([s["expected_result"] for s in summary], ["high", "low", UNTAGGED_LABEL])
        self.assertEqual(summary[0]["runs"], 2)
        self.assertEqual(summary[0]["evaluated"], 2)
        self.assertEqual(summary[0]["full_success"], 1)
        self.assertEqual(summary[0]["success_rate"], "50.0%")
        self.assertEqual(summary[0]["type_ok_rt_fail"], 1)
        self.assertEqual(summary[1]["success_rate"], "100.0%")
        self.assertEqual(summary[2]["success_rate"], "n/a")

    def test_evaluate_metrics_cli_outputs_expected_result_section(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "test.db"
            manifest = Path(tmp) / "benchmarks.yaml"
            _create_minimal_db(db_path)
            manifest.write_text(
                """
benchmarks:
  - id: "bench-high-1"
    expected_result: "high"
  - id: "bench-high-2"
    expected_result: "high"
  - id: "bench-low-1"
    expected_result: "low"
""".strip()
                + "\n",
                encoding="utf-8",
            )
            proc = subprocess.run(
                [sys.executable, "analysis/evaluate_metrics.py", "--db", str(db_path), "--manifest", str(manifest)],
                capture_output=True,
                text=True,
                check=True,
            )
            self.assertIn("Success rate by expected_result", proc.stdout)
            self.assertIn("high", proc.stdout)
            self.assertIn("50.0%", proc.stdout)
            self.assertIn("low", proc.stdout)
            self.assertIn("100.0%", proc.stdout)

    def test_viewer_fetch_runs_list_enriches_expected_result(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "test.db"
            manifest = Path(tmp) / "benchmarks.yaml"
            _create_minimal_db(db_path)
            manifest.write_text(
                """
benchmarks:
  - id: "bench-high-1"
    expected_result: "high"
  - id: "bench-low-1"
    expected_result: "unlikely"
""".strip()
                + "\n",
                encoding="utf-8",
            )
            runs = viewer.fetch_runs_list(db_path, manifest_path=manifest)
            by_id = {r["run_id"]: r["expected_result"] for r in runs}
            self.assertEqual(by_id["run-1"], "high")
            self.assertIsNone(by_id["run-2"])
            self.assertEqual(by_id["run-3"], "unlikely")


if __name__ == "__main__":
    unittest.main()
