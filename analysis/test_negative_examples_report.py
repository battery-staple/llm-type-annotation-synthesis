#!/usr/bin/env python3
"""Tests for analysis/negative_examples_report.py (synthetic SQLite fixture).

Run from the repository root: python3 -m unittest analysis.test_negative_examples_report
"""

from __future__ import annotations

import io
import json
import sqlite3
import tempfile
import unittest
from contextlib import redirect_stdout
from datetime import datetime, timedelta, timezone
from pathlib import Path

from analysis import negative_examples_report as ner

# Column subsets of src/main/kotlin/pipeline/db/Schema.kt that the report reads.
SCHEMA = """
CREATE TABLE evaluation_runs (run_id TEXT PRIMARY KEY, benchmark_id TEXT, status TEXT,
    started_at TIMESTAMP, completed_at TIMESTAMP, batch_id TEXT);
CREATE TABLE v_evaluation_verdicts (run_id TEXT, verdict TEXT, reg_test_passed INT, remaining_type_errors INT);
CREATE TABLE step_trajectories (step_id TEXT, run_id TEXT, step_number INT, attempt_number INT,
    step_name TEXT, cas_key TEXT, cache_hit BOOLEAN, success BOOLEAN, compiler_diagnostics TEXT,
    started_at TIMESTAMP, completed_at TIMESTAMP, created_at TIMESTAMP);
CREATE TABLE discarded_attempts (attempt_id TEXT, run_id TEXT, step_id TEXT, stage TEXT,
    stage_attempt_number INT, internal_attempt_number INT, started_at TEXT, completed_at TEXT,
    termination TEXT, discard_check TEXT, feedback TEXT, agent_failure_message TEXT, exit_code INT,
    timed_out BOOLEAN, steps_counted INT, created_at TIMESTAMP);
CREATE TABLE retry_events (run_id TEXT, step_id TEXT, stage TEXT, will_retry BOOLEAN, error_class TEXT,
    error_message TEXT, created_at TIMESTAMP);
CREATE TABLE subprocess_metrics (run_id TEXT, step_id TEXT, stage TEXT, exit_code INT, timed_out BOOLEAN,
    created_at TIMESTAMP);
CREATE TABLE test_runs (run_id TEXT, step_id TEXT, stage TEXT, exit_code INT, timed_out BOOLEAN,
    compile_failed BOOLEAN, created_at TIMESTAMP);
CREATE TABLE checker_runs (run_id TEXT, step_id TEXT, stage TEXT, exit_code INT, timed_out BOOLEAN,
    created_at TIMESTAMP);
CREATE TABLE preflight_results (run_id TEXT, benchmark_id TEXT, suite_duration_ms INTEGER, created_at TIMESTAMP);
"""

STAGES = ["ingestion", "triage", "abstraction", "synthesis", "application", "repair", "verification"]
BATCH = "batch-1"
T0 = datetime(2026, 12, 15, tzinfo=timezone.utc)


class Fixture:
    def __init__(self, path: Path):
        self.conn = sqlite3.connect(path)
        self.conn.executescript(SCHEMA)
        self.clock = 0

    def tick(self) -> datetime:
        self.clock += 1
        return T0 + timedelta(seconds=self.clock)

    def ts(self) -> str:
        return self.tick().strftime("%Y-%m-%dT%H:%M:%SZ")

    def run(self, rid, bench, status, verdict=None, reached="verification", failed_stage=None,
            batch=BATCH, completed=True, reg_passed=None):
        start = self.ts()
        for n, name in enumerate(STAGES[: STAGES.index(failed_stage or reached) + 1]):
            ok = not (failed_stage and name == failed_stage)
            self.conn.execute(
                "INSERT INTO step_trajectories VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                (f"{rid}-{name}", rid, n, 1, name, "k", 0, int(ok), None, self.ts(),
                 None if (not ok and not completed) else self.ts(), self.ts()))
        self.conn.execute("INSERT INTO evaluation_runs VALUES (?,?,?,?,?,?)",
                          (rid, bench, status, start, self.ts() if completed else None, batch))
        if verdict:
            self.conn.execute("INSERT INTO v_evaluation_verdicts VALUES (?,?,?,?)", (rid, verdict, reg_passed, 0))
        return rid

    def session(self, rid, stage, termination, timed_out=0, exit_code=0, agent_msg=None, steps=5, step_id=None):
        n = 1 + self.conn.execute("SELECT COUNT(*) FROM discarded_attempts WHERE run_id=? AND stage=?",
                                  (rid, stage)).fetchone()[0]
        start, end = self.ts(), self.ts()
        self.conn.execute("INSERT INTO discarded_attempts VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                          (f"{rid}-{stage}-{n}", rid, step_id or f"{rid}-{stage}", stage, 1, n, start, end,
                           termination.lower(), "CHECKER", "fb", agent_msg, exit_code, timed_out, steps, end))

    def retry(self, rid, stage, msg, will_retry=0, error_class="RuntimeException", step_id=None):
        self.conn.execute("INSERT INTO retry_events VALUES (?,?,?,?,?,?,?)",
                          (rid, step_id or f"{rid}-{stage}", stage, will_retry, error_class, msg, self.ts()))

    def earlier_attempt(self, rid, stage):
        """Turn the run's `stage` step into stage attempt 2 and add a failed attempt 1 (its own step_id)
        before it. Returns attempt 1's step_id."""
        row = self.conn.execute("SELECT step_number, started_at FROM step_trajectories WHERE step_id=?",
                                (f"{rid}-{stage}",)).fetchone()
        self.conn.execute("UPDATE step_trajectories SET attempt_number=2 WHERE step_id=?", (f"{rid}-{stage}",))
        sid = f"{rid}-{stage}-attempt1"
        self.conn.execute("INSERT INTO step_trajectories VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                          (sid, rid, row[0], 1, stage, "k", 0, 0, None, row[1], row[1], row[1]))
        return sid

    def harness(self, rid, stage, exit_code, timed_out=0, table="subprocess_metrics", compile_failed=0):
        if table == "test_runs":
            self.conn.execute("INSERT INTO test_runs VALUES (?,?,?,?,?,?,?)",
                              (rid, f"{rid}-{stage}", stage, exit_code, timed_out, compile_failed, self.ts()))
        else:
            self.conn.execute(f"INSERT INTO {table} VALUES (?,?,?,?,?,?)",
                              (rid, f"{rid}-{stage}", stage, exit_code, timed_out, self.ts()))

    def suite_duration(self, bench, ms, run_id="screen-run"):
        self.conn.execute("INSERT INTO preflight_results VALUES (?,?,?,?)", (run_id, bench, ms, self.ts()))

    def step_window(self, rid, stage):
        row = self.conn.execute("SELECT started_at, completed_at FROM step_trajectories WHERE step_id=?",
                                (f"{rid}-{stage}",)).fetchone()
        return ner._parse_ts(row[0]), ner._parse_ts(row[1]) if row[1] else None


class ClassifyTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.worktrees = self.dir / "worktrees"
        self.fx = Fixture(self.dir / "db.sqlite")

    def tearDown(self):
        self.fx.conn.close()
        self.tmp.cleanup()

    def summary(self, rid, message):
        d = self.worktrees / f"run_{rid}"
        d.mkdir(parents=True)
        (d / "incomplete_summary.json").write_text(json.dumps({"message": message}))

    def cls(self, rid, oom=(), timeout_ms=ner.DEFAULT_BUILD_TIMEOUT_MS):
        row = ner._q(self.fx.conn, "SELECT * FROM evaluation_runs WHERE run_id=?", (rid,))[0]
        return ner.classify(ner.load_evidence(self.fx.conn, row, self.worktrees), oom, timeout_ms)

    # --- status success -------------------------------------------------------------
    def test_success_verdicts(self):
        self.fx.run("a", "x-b1", "success", "full_success")
        self.fx.run("b", "x-b2", "success", "type_success_runtime_fail")
        self.fx.run("c", "x-b3", "success", "suite_failure")
        self.fx.run("d", "x-b4", "success", "fixer_incomplete")
        self.assertEqual(self.cls("a").bucket, ner.POS)
        self.assertEqual(self.cls("a").predicted, "positive")
        self.assertEqual(self.cls("b").bucket, ner.NEG_WRONG)
        self.assertEqual(self.cls("c").bucket, ner.NEG_WRONG)
        self.assertEqual(self.cls("c").tag, "suite_failure")
        self.assertEqual(self.cls("d").bucket, ner.NEG_HALTED)
        self.assertEqual(self.cls("d").predicted, "negative")

    def test_verification_missing_split(self):
        self.fx.run("a", "x-b1", "success", "verification_missing")
        self.fx.harness("a", "verification", 1, table="test_runs", compile_failed=1)
        self.fx.run("b", "x-b2", "success", "verification_missing")
        self.fx.run("c", "x-b3", "success", "verification_missing")
        self.fx.harness("c", "verification", 1, table="test_runs", compile_failed=1)
        self.fx.harness("c", "verification", 137)  # OOM checked first
        self.fx.run("d", "x-b4", "success", "verification_missing")
        self.fx.harness("d", "application", 1, table="test_runs", compile_failed=1)  # not the verification stage
        self.assertEqual(self.cls("a").bucket, ner.NEG_HALTED)
        self.assertEqual(self.cls("b").bucket, ner.IND_VERIFICATION_MISSING)
        self.assertIsNone(self.cls("b").predicted)
        self.assertEqual(self.cls("c").bucket, ner.IND_OOM)
        self.assertEqual(self.cls("d").bucket, ner.IND_VERIFICATION_MISSING)

    def test_suite_failure_with_verification_oom_is_indeterminate(self):
        self.fx.run("a", "x-b1", "success", "suite_failure")
        self.fx.harness("a", "verification", 137)
        self.assertEqual(self.cls("a").bucket, ner.IND_OOM)
        self.fx.run("b", "x-b2", "success", "suite_failure")
        self.fx.harness("b", "repair", 137)  # an OOM elsewhere in the run does not touch verification
        self.assertEqual(self.cls("b").bucket, ner.NEG_WRONG)
        self.fx.run("c", "x-b3", "success", "suite_failure")
        start, _ = self.fx.step_window("c", "verification")
        self.assertEqual(self.cls("c", oom=[ner.OomEvent(start, "c")]).bucket, ner.IND_OOM)
        self.assertEqual(self.cls("c", oom=[ner.OomEvent(start, "other")]).bucket, ner.NEG_WRONG)

    def test_simple_statuses(self):
        self.fx.run("a", "x-b1", "invalid_annotation", reached="application")
        self.fx.run("b", "x-b2", "interrupted", failed_stage="repair")
        self.fx.run("c", "x-b3", "unsupported", reached="ingestion")
        self.fx.run("d", "x-b4", "running", failed_stage="repair", completed=False)
        self.assertEqual(self.cls("a").bucket, ner.NEG_HALTED)
        self.assertEqual(self.cls("b").bucket, ner.IND_INTERRUPTED)
        self.assertEqual(self.cls("c").bucket, ner.OUT_OF_FRAME)
        self.assertEqual(self.cls("d").bucket, ner.IND_RUNNING)

    # --- status failed: substantive halts -------------------------------------------
    def test_non_triviality_halt_from_summary(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "NORMAL_EXIT")
        self.summary("a", "trivial application: selected checker reported zero errors")
        c = self.cls("a")
        self.assertEqual(c.bucket, ner.NEG_HALTED)
        self.assertEqual(c.failing_stage, "application")

    def test_substantive_halt_wins_over_timed_out_session(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "TIMEOUT", timed_out=1, exit_code=137)
        self.summary("a", "existing tests fail on annotated tree")
        self.assertEqual(self.cls("a").bucket, ner.NEG_HALTED)

    def test_synthesis_failure_after_sessions(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="synthesis")
        self.fx.session("a", "synthesis", "NORMAL_EXIT")
        self.fx.retry("a", "synthesis", "synthesis failed after 2 agent sessions: lattice invalid")
        self.assertEqual(self.cls("a").bucket, ner.NEG_HALTED)

    # --- timeouts and budgets ---------------------------------------------------------
    def test_agent_timeout_and_step_cap(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "NORMAL_EXIT")
        self.fx.session("a", "application", "TIMEOUT", timed_out=1, exit_code=137)
        self.fx.retry("a", "application", "application failed after 2 agent sessions: agent timed out")
        self.assertEqual(self.cls("a").bucket, ner.NEG_TIMEOUT)
        self.assertEqual(self.cls("a").tag, "agent_budget")
        # A step-capped session is killed with docker rm -f: exit 137, timed_out 0, but not an OOM.
        self.fx.run("b", "x-b2", "failed", failed_stage="application")
        self.fx.session("b", "application", "STEP_CAP", timed_out=0, exit_code=137)
        self.fx.retry("b", "application", "application failed after 1 agent sessions: step cap")
        self.assertEqual(self.cls("b").bucket, ner.NEG_TIMEOUT)
        # An earlier timed-out session followed by a normal last session is not a timeout.
        self.fx.run("c", "x-b3", "failed", failed_stage="application")
        self.fx.session("c", "application", "TIMEOUT", timed_out=1)
        self.fx.session("c", "application", "NORMAL_EXIT")
        self.fx.retry("c", "application", "application failed after 2 agent sessions: coverage gate")
        self.assertEqual(self.cls("c").bucket, ner.NEG_HALTED)

    def test_build_timeouts(self):
        for i, (stage, msg) in enumerate([
            ("repair", "Repair compile gate timed out"), ("repair", "Repair checker timed out"),
            ("repair", "Final repair compile gate timed out"), ("repair", "Final repair checker timed out"),
            ("verification", "Verification checker timed out"),
            ("verification", "Verification regression test timed out"),
            ("verification", "Verification suite timed out"),
        ]):
            rid = f"t{i}"
            self.fx.run(rid, f"x-b{i}", "failed", failed_stage=stage)
            self.fx.harness(rid, stage, 137, timed_out=1)  # timed-out kills are not OOM
            self.fx.retry(rid, stage, msg)
            c = self.cls(rid)
            self.assertEqual(c.bucket, ner.NEG_TIMEOUT, msg)
            self.assertEqual(c.tag, "build_timeout", msg)

    def test_slow_suite_guard(self):
        self.fx.run("a", "x-slow", "failed", failed_stage="verification")
        self.fx.suite_duration("x-slow", 700_000)
        self.fx.retry("a", "verification", "Verification suite timed out")
        self.assertEqual(self.cls("a").bucket, ner.IND_HARNESS)
        self.assertEqual(self.cls("a").tag, "slow_suite_guard")
        self.assertEqual(self.cls("a", timeout_ms=2_000_000).bucket, ner.NEG_TIMEOUT)
        self.fx.run("b", "x-fast", "failed", failed_stage="verification")
        self.fx.suite_duration("x-fast", 100_000)
        self.fx.retry("b", "verification", "Verification suite timed out")
        self.assertEqual(self.cls("b").bucket, ner.NEG_TIMEOUT)

    # --- OOM ------------------------------------------------------------------------
    def test_oom_evidence_scoped_to_failing_step(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="repair")
        self.fx.harness("a", "repair", 137, table="checker_runs")
        self.fx.retry("a", "repair", "Repair checker did not complete successfully; convergence cannot be established")
        self.assertEqual(self.cls("a").bucket, ner.IND_OOM)
        # exit 137 in a step that succeeded earlier does not explain the repair failure
        self.fx.run("b", "x-b2", "failed", failed_stage="repair")
        self.fx.harness("b", "application", 137)
        self.fx.session("b", "repair", "NORMAL_EXIT")
        self.fx.retry("b", "repair", "Repair compile gate timed out")
        self.assertEqual(self.cls("b").bucket, ner.NEG_TIMEOUT)

    def test_oom_in_earlier_session_then_substantive_failure(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "AGENT_FAILURE", exit_code=137)
        self.fx.harness("a", "application", 137)  # before the last session started
        self.fx.session("a", "application", "NORMAL_EXIT")
        self.fx.retry("a", "application", "application failed after 2 agent sessions: coverage gate")
        self.assertEqual(self.cls("a").bucket, ner.NEG_HALTED)
        # the last session itself killed with 137 (not a timeout, not a step cap) is OOM
        self.fx.run("b", "x-b2", "failed", failed_stage="application")
        self.fx.session("b", "application", "AGENT_FAILURE", exit_code=137)
        self.fx.retry("b", "application", "application failed after 1 agent sessions: agent exited with code 137")
        self.assertEqual(self.cls("b").bucket, ner.IND_OOM)

    def test_oom_events_window_and_label(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="repair")
        self.fx.retry("a", "repair", "Repair checker did not complete successfully; convergence cannot be established")
        start, _ = self.fx.step_window("a", "repair")
        self.assertEqual(self.cls("a").bucket, ner.IND_HARNESS)
        self.assertEqual(self.cls("a", oom=[ner.OomEvent(start)]).bucket, ner.IND_OOM)
        self.assertEqual(self.cls("a", oom=[ner.OomEvent(start, "a")]).bucket, ner.IND_OOM)
        self.assertEqual(self.cls("a", oom=[ner.OomEvent(start, "zzz")]).bucket, ner.IND_HARNESS)
        self.assertEqual(self.cls("a", oom=[ner.OomEvent(T0 - timedelta(days=1))]).bucket, ner.IND_HARNESS)

    # --- provider / harness / crash ------------------------------------------------
    def test_provider_failures(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="synthesis")
        self.fx.session("a", "synthesis", "STARTUP_FAILURE", agent_msg="anything")
        self.summary("a", "agent exited with code 1")
        self.assertEqual(self.cls("a").bucket, ner.IND_PROVIDER)
        self.fx.run("b", "x-b2", "failed", failed_stage="application")
        self.fx.session("b", "application", "AGENT_FAILURE",
                        agent_msg='agent exited with code 1: stderr:\n'
                                  '{"error":{"type":"provider.no-route","message":"Model unavailable"}}')
        self.fx.retry("b", "application", "application failed after 2 agent sessions: agent exited with code 1")
        self.assertEqual(self.cls("b").bucket, ner.IND_PROVIDER)
        self.fx.run("c", "x-b3", "failed", failed_stage="application")
        self.fx.session("c", "application", "AGENT_FAILURE", agent_msg="segfault in tool")
        self.fx.retry("c", "application", "application failed after 2 agent sessions: agent exited with code 1")
        self.assertEqual(self.cls("c").bucket, ner.IND_AGENT_FAILURE)

    def test_provider_failure_earlier_but_substantive_last(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "AGENT_FAILURE", agent_msg="provider.no-route")
        self.fx.session("a", "application", "NORMAL_EXIT")
        self.fx.retry("a", "application", "application failed after 2 agent sessions: coverage gate")
        self.assertEqual(self.cls("a").bucket, ner.NEG_HALTED)

    def test_harness_halts(self):
        for i, msg in enumerate([
            "application baseline checker did not complete on pristine C-1 (invoked=false, success=false)",
            "checker canary harness failure: boom",
            "annotations.patch does not apply cleanly to clean C-1: x",
            "repair stopped: benchmark checkout contamination was already detected",
            "Repair checker did not complete successfully; convergence cannot be established",
            "declaration validity evidence unreadable: /x/y.json",
            "declaration validity evidence version mismatch",
        ]):
            rid = f"h{i}"
            stage = "verification" if "declaration" in msg else "application"
            self.fx.run(rid, f"x-b{i}", "failed", failed_stage=stage)
            self.summary(rid, msg)
            self.assertEqual(self.cls(rid).bucket, ner.IND_HARNESS, msg)
        self.assertEqual(self.cls("h0").tag, "baseline_checker")

    def test_crash_and_pre_synthesis(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.assertEqual(self.cls("a").bucket, ner.IND_CRASH)
        self.fx.run("b", "x-b2", "failed", failed_stage="triage")
        self.fx.retry("b", "triage", "Triage C-1 build timed out")
        self.assertEqual(self.cls("b").bucket, ner.IND_PRE_SYNTHESIS)

    def test_verification_unknown_failure_is_harness(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="verification")
        self.fx.retry("a", "verification", "Verification checker exited abnormally")
        self.assertEqual(self.cls("a").bucket, ner.IND_HARNESS)

    def test_exhausted_retry_beats_earlier_retry_and_summary(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="repair")
        self.fx.retry("a", "repair", "provider.no-route", will_retry=1)
        self.fx.retry("a", "repair", "Repair checker timed out", will_retry=0)
        self.summary("a", "Repair checker timed out")
        self.assertEqual(self.cls("a").bucket, ner.NEG_TIMEOUT)


    # --- round-3 review regressions ----------------------------------------------------
    def test_provider_pattern_ignores_compiler_text(self):
        for i, msg in enumerate([
            "application failed after 2 agent sessions: coverage gate: io/github/resilience4j/ratelimiter/"
            "internal/SemaphoreBasedRateLimiter.java has no diagnostic in acquirePermission",
            "application failed after 2 agent sessions: AsciiEncoding.java:502 [argument] incompatible",
            "synthesis failed after 2 agent sessions: javac: Foo.java:429: error: cannot find symbol",
            "application failed after 2 agent sessions: stub returns HTTP status 503 in WireMockTest",
        ]):
            rid = f"p{i}"
            self.fx.run(rid, f"x-b{i}", "failed", failed_stage="application")
            self.fx.session(rid, "application", "NORMAL_EXIT")
            self.fx.retry(rid, "application", msg)
            self.assertEqual(self.cls(rid).bucket, ner.NEG_HALTED, msg)
        self.fx.run("q", "x-q", "failed", failed_stage="synthesis")  # no session rows: the message decides
        self.fx.retry("q", "synthesis", "synthesis failed after 2 agent sessions: agent exited with code 1: "
                                        "stderr:\nError: 429 Too Many Requests")
        self.assertEqual(self.cls("q").bucket, ner.IND_PROVIDER)

    # --- round-4 feasibility review regressions -----------------------------------------
    def test_provider_pattern_ignores_model_text_without_stderr(self):
        # A timeout with no stderr quotes the newest transcript message, i.e. the model's own words.
        self.fx.run("a", "x-b1", "failed", failed_stage="synthesis")
        self.fx.session("a", "synthesis", "TIMEOUT", timed_out=1,
                        agent_msg="agent timed out: I will now make the stub return HTTP 503 Service Unavailable")
        self.fx.retry("a", "synthesis", "synthesis failed after 3 agent sessions: agent timed out: "
                                        "I will now make the stub return HTTP 503 Service Unavailable")
        self.assertEqual(self.cls("a").bucket, ner.NEG_TIMEOUT)
        self.fx.run("b", "x-b2", "failed", failed_stage="application")
        self.fx.session("b", "application", "AGENT_FAILURE",
                        agent_msg="agent exited with code 1: the API returns 429 Too Many Requests here")
        self.fx.retry("b", "application", "application failed after 2 agent sessions: agent exited with code 1: "
                                          "the API returns 429 Too Many Requests here")
        self.assertEqual(self.cls("b").bucket, ner.IND_AGENT_FAILURE)

    # --- code review round 1 regressions ------------------------------------------------
    def test_all_canary_harness_failures(self):
        for i, kind in enumerate(("checker", "contract", "polymorphism", "purity")):
            rid = f"c{i}"
            self.fx.run(rid, f"x-c{i}", "failed", failed_stage="synthesis")
            self.summary(rid, f"{kind} canary harness failure: javac not found")
            self.assertEqual(self.cls(rid).bucket, ner.IND_HARNESS, kind)

    def test_segment_stops_before_compiler_output(self):
        # no session rows, so the terminal message's stderr is used, but only up to the first "; "
        self.fx.run("a", "x-b1", "failed", failed_stage="synthesis")
        self.fx.retry("a", "synthesis", "synthesis failed after 2 agent sessions: agent exited with code 1: "
                                        "stderr:\nboom; javac compilation failed: quals/Provider.java:3: error: "
                                        "HTTP 503 in a string literal")
        self.assertNotEqual(self.cls("a").bucket, ner.IND_PROVIDER)
        self.assertIsNone(ner.PROVIDER_RE.search("quals/Provider.java and KeyProvider.java"))
        self.assertIsNotNone(ner.PROVIDER_RE.search('{"type":"provider.no-route"}'))
        for text in ("502 Bad Gateway", "Internal Server Error", '"type":"rate_limit_error"', '"statusCode":429'):
            self.assertIsNotNone(ner.PROVIDER_RE.search(text), text)

    def test_timed_out_session_with_provider_stderr_is_budget(self):
        # Plan rule 12: only an AGENT_FAILURE session's stderr is checked; a timeout is the budget rule's.
        self.fx.run("a", "x-b1", "failed", failed_stage="synthesis")
        self.fx.session("a", "synthesis", "TIMEOUT", timed_out=1,
                        agent_msg="agent timed out: stderr:\n429 Too Many Requests")
        self.fx.retry("a", "synthesis", "synthesis failed after 3 agent sessions: agent timed out: "
                                        "stderr:\n429 Too Many Requests")
        self.assertEqual(self.cls("a").bucket, ner.NEG_TIMEOUT)

    def test_earlier_attempt_test_run_137_is_not_oom(self):
        # test_runs.created_at is the stage's end, so its exit codes cannot be placed in time
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "NORMAL_EXIT")
        self.fx.session("a", "application", "NORMAL_EXIT")
        # as in production: the row is stamped when the stage ends, after the last session started
        self.fx.harness("a", "application", 137, table="test_runs")
        self.fx.retry("a", "application", "application failed after 2 agent sessions: No file changes were "
                                          "detected in the worktree.")
        self.assertEqual(self.cls("a").bucket, ner.NEG_HALTED)

    def test_invalid_annotation_stage_from_failed_step(self):
        self.fx.run("a", "x-b1", "invalid_annotation", failed_stage="verification")
        c = self.cls("a")
        self.assertEqual((c.bucket, c.failing_stage), (ner.NEG_HALTED, "verification"))

    def test_stderr_must_be_the_detail(self):
        # model text that mentions "stderr:" mid-sentence is not stderr
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "AGENT_FAILURE",
                        agent_msg="agent exited with code 1: Checking the WireMock stub; its stderr: HTTP 503 "
                                  "Service Unavailable, so I will change the handler")
        self.fx.retry("a", "application", "application failed after 2 agent sessions: agent exited with code 1")
        self.assertEqual(self.cls("a").bucket, ner.IND_AGENT_FAILURE)
        # a CLI JSON error event on stdout is the CLI's own error output
        self.fx.run("b", "x-b2", "failed", failed_stage="application")
        self.fx.session("b", "application", "AGENT_FAILURE",
                        agent_msg='agent exited with code 1: {"type":"error","error":{"name":"APIError","data":'
                                  '{"message":"Too Many Requests","statusCode":429}}}')
        self.fx.retry("b", "application", "application failed after 2 agent sessions: agent exited with code 1")
        self.assertEqual(self.cls("b").bucket, ner.IND_PROVIDER)

    def test_missing_oom_log_is_an_error(self):
        with self.assertRaises(SystemExit):
            ner.load_oom_events([Path("/nonexistent/oom.jsonl")])

    def test_crash_after_timed_out_session_is_not_a_timeout(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "TIMEOUT", timed_out=1)
        self.assertEqual(self.cls("a").bucket, ner.IND_CRASH)

    def test_budget_rule_needs_exhausted_sessions_message(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="synthesis")
        self.fx.session("a", "synthesis", "TIMEOUT", timed_out=1)
        self.fx.retry("a", "synthesis", "synthesis prompt template missing: x")  # not "failed after"
        self.assertNotEqual(self.cls("a").bucket, ner.NEG_TIMEOUT)

    def test_first_contamination_detection_is_harness(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.summary("a", "application modified the benchmark repository; the checkout was rolled back. "
                          "Status was:\n M src/A.java")
        self.assertEqual(self.cls("a").bucket, ner.IND_HARNESS)

    def test_zero_step_last_session_is_suspect(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="application")
        self.fx.session("a", "application", "NORMAL_EXIT", steps=0)
        self.fx.retry("a", "application", "application failed after 1 agent sessions: no annotations")
        c = self.cls("a")
        self.assertEqual(c.bucket, ner.IND_AGENT_FAILURE)
        self.assertEqual(c.tag, "zero_step_session")

    def test_suite_duration_uses_screening_row(self):
        self.fx.run("a", "x-slow", "failed", failed_stage="verification")
        self.fx.suite_duration("x-slow", 700_000)                       # in-run screening row
        self.fx.suite_duration("x-slow", 100_000, run_id=None)          # later standalone recheck
        self.fx.retry("a", "verification", "Verification suite timed out")
        self.assertEqual(self.cls("a").tag, "slow_suite_guard")

    # --- origin/main pipeline (abstraction stage, in-stage retry rows) ---------------------
    def test_abstraction_failures(self):
        # Timed out / step-capped without bug_abstraction.md: the agent budget ran out.
        self.fx.run("a", "x-b1", "failed", failed_stage="abstraction")
        self.fx.session("a", "abstraction", "TIMEOUT", timed_out=1, exit_code=137)
        self.fx.retry("a", "abstraction", "abstraction agent timed out without writing bug_abstraction.md")
        self.assertEqual((self.cls("a").bucket, self.cls("a").tag), (ner.NEG_TIMEOUT, "agent_budget"))
        self.fx.run("b", "x-b2", "failed", failed_stage="abstraction")
        self.fx.session("b", "abstraction", "STEP_CAP", exit_code=137)
        self.fx.retry("b", "abstraction", "abstraction agent hit its step cap without writing bug_abstraction.md")
        self.assertEqual(self.cls("b").bucket, ner.NEG_TIMEOUT)
        # A non-zero exit with provider stderr is a provider failure; without it, an agent failure.
        self.fx.run("c", "x-b3", "failed", failed_stage="abstraction")
        self.fx.session("c", "abstraction", "AGENT_FAILURE", exit_code=1,
                        agent_msg="agent exited with code 1: stderr:\nprovider.no-route: Model unavailable")
        self.fx.retry("c", "abstraction", "abstraction agent exited with code 1 without writing bug_abstraction.md")
        self.assertEqual(self.cls("c").bucket, ner.IND_PROVIDER)
        self.fx.run("d", "x-b4", "failed", failed_stage="abstraction")
        self.fx.session("d", "abstraction", "AGENT_FAILURE", exit_code=1, agent_msg="agent exited with code 1: oops")
        self.fx.retry("d", "abstraction", "abstraction agent exited with code 1 without writing bug_abstraction.md")
        self.assertEqual(self.cls("d").bucket, ner.IND_AGENT_FAILURE)
        # A permanent startup failure halts abstraction without a session row.
        self.fx.run("e", "x-b5", "failed", failed_stage="abstraction")
        self.summary("e", "agent exited with code 1: stderr:\nunknown model opencode-go/x")
        self.assertEqual((self.cls("e").bucket, self.cls("e").tag), (ner.IND_PROVIDER, "startup_failure"))
        # A failure in abstraction is never left unclassified or counted as a pre-synthesis failure.
        self.fx.run("f", "x-b6", "failed", failed_stage="abstraction")
        self.fx.retry("f", "abstraction", "abstraction prompt template missing: x")
        self.assertEqual(self.cls("f").bucket, ner.IND_HARNESS)

    def test_exhausted_startup_retries_are_provider_failures(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="synthesis")
        for n in range(3):
            self.fx.retry("a", "synthesis", "agent exited with code 1: stderr:\nECONNRESET", will_retry=1,
                          error_class="AgentStartupTransientFailure")
        self.fx.retry("a", "synthesis", "agent exited with code 1: stderr:\nECONNRESET", will_retry=0,
                      error_class="AgentStartupTransientFailure")
        self.fx.retry("a", "synthesis", "agent exited with code 1: stderr:\nECONNRESET")
        cls = self.cls("a")
        self.assertEqual((cls.bucket, cls.tag), (ner.IND_PROVIDER, "startup_retries_exhausted"))

    def test_in_stage_retry_rows_are_never_the_terminal_message(self):
        # A flake absorbed in application, then a crash of repair with no retry or summary: still a crash.
        self.fx.run("a", "x-b1", "failed", failed_stage="repair")
        self.fx.retry("a", "application", "com.example.FlakyTest.flaky", will_retry=1, error_class="FlakyTestAbsorbed")
        self.fx.retry("a", "application", "com.example.FlakyTest.flaky", will_retry=1,
                      error_class="FlakyTestRetryPassedAfterCrash")
        self.assertEqual(self.cls("a").bucket, ner.IND_CRASH)
        # A recovered startup blip before a substantive halt does not make the halt a provider failure.
        self.fx.run("b", "x-b2", "failed", failed_stage="application")
        self.fx.retry("b", "application", "agent exited with code 1: stderr:\nECONNRESET", will_retry=1,
                      error_class="AgentStartupTransientFailure")
        self.fx.session("b", "application", "NORMAL_EXIT")
        self.summary("b", "existing tests fail on annotated tree")
        self.assertEqual(self.cls("b").bucket, ner.NEG_HALTED)

    def test_sessions_and_startup_rows_of_an_earlier_stage_attempt_do_not_leak(self):
        # Abstraction attempt 1 timed out (session row), attempt 2 never started: provider, not a halt.
        self.fx.run("a", "x-b1", "failed", failed_stage="abstraction")
        a1 = self.fx.earlier_attempt("a", "abstraction")
        self.fx.session("a", "abstraction", "TIMEOUT", timed_out=1, step_id=a1)
        self.fx.retry("a", "abstraction", "abstraction agent timed out without writing bug_abstraction.md",
                      will_retry=1, step_id=a1)
        self.summary("a", "agent exited with code 1: stderr:\nconnection refused")
        self.assertEqual((self.cls("a").bucket, self.cls("a").tag), (ner.IND_PROVIDER, "startup_failure"))
        # Startup retries exhausted on application attempt 1, then a substantive halt on attempt 2.
        self.fx.run("b", "x-b2", "failed", failed_stage="application")
        b1 = self.fx.earlier_attempt("b", "application")
        self.fx.retry("b", "application", "agent exited with code 1: stderr:\nECONNRESET",
                      error_class="AgentStartupTransientFailure", step_id=b1)
        self.fx.retry("b", "application", "application failed after 1 agent sessions", will_retry=1, step_id=b1)
        self.fx.session("b", "application", "NORMAL_EXIT")
        self.summary("b", "existing tests fail on annotated tree")
        self.assertEqual(self.cls("b").bucket, ner.NEG_HALTED)

    def test_unknown_retry_class_fails_loudly(self):
        self.fx.run("a", "x-b1", "failed", failed_stage="repair")
        self.fx.retry("a", "repair", "x", error_class="SomeNewInStageLabel")
        with self.assertRaisesRegex(ValueError, "SomeNewInStageLabel"):
            self.cls("a")
        self.fx.run("b", "x-b2", "failed", failed_stage="repair")
        self.fx.retry("b", "repair", "boom", error_class="IllegalStateException")
        self.assertEqual(self.cls("b").bucket, ner.NEG_HALTED)

    def test_reg_test_passed_is_read_from_view(self):
        self.fx.run("a", "x-b1", "success", "suite_failure", reg_passed=1)
        row = ner._q(self.fx.conn, "SELECT * FROM evaluation_runs WHERE run_id='a'")[0]
        ev = ner.load_evidence(self.fx.conn, row, self.worktrees)
        self.assertEqual(ev.reg_test_passed, 1)


class SelectionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self.tmp.name)
        self.fx = Fixture(self.dir / "db.sqlite")

    def tearDown(self):
        self.fx.conn.close()
        self.tmp.cleanup()

    def test_superseded_runs_are_dropped_before_selection(self):
        fx = self.fx
        fx.run("old", "agrona-b1", "failed", failed_stage="application")      # a determinate negative
        fx.session("old", "application", "TIMEOUT", timed_out=1, exit_code=137)
        fx.retry("old", "application", "application failed after 2 agent sessions: agent timed out")
        fx.run("new", "agrona-b1", "success", "full_success", batch="v2")
        chosen = ner.select_runs(fx.conn, [BATCH, "v2"], None, [])
        self.assertEqual(chosen["agrona-b1"][0].run_id, "old")
        chosen = ner.select_runs(fx.conn, [BATCH, "v2"], None, [], superseded={"old": "timeout on old checker"})
        ev, cls, nruns = chosen["agrona-b1"]
        self.assertEqual((ev.run_id, ev.batch_id, cls.bucket, nruns), ("new", "v2", ner.POS, 1))
        with self.assertRaisesRegex(ValueError, "not in the selected batches"):
            ner.select_runs(fx.conn, [BATCH, "v2"], None, [], superseded={"nope": "x"})
        with self.assertRaisesRegex(ValueError, "has no later run"):
            ner.select_runs(fx.conn, [BATCH, "v2"], None, [], superseded={"new": "x"})
        with self.assertRaisesRegex(ValueError, "has no later run"):
            ner.select_runs(fx.conn, [BATCH, "v2"], None, [], superseded={"old": "x", "new": "y"})

    def test_superseded_runs_are_reported_with_their_own_classification(self):
        fx = self.fx
        fx.run("old", "agrona-b1", "failed", failed_stage="application")      # a determinate negative
        fx.session("old", "application", "TIMEOUT", timed_out=1)
        fx.retry("old", "application", "application failed after 2 agent sessions: agent timed out")
        fx.run("int", "agrona-b2", "interrupted", failed_stage="repair")      # indeterminate
        fx.run("new", "agrona-b1", "success", "full_success", batch="v2")
        fx.run("new2", "agrona-b2", "success", "fixer_incomplete", batch="v2")
        sup = {"old": "timeout on old checker", "int": "interrupted by the switch"}
        chosen = ner.select_runs(fx.conn, [BATCH, "v2"], None, [], superseded=sup)
        batches = [BATCH, "v2"]
        with self.assertRaisesRegex(ValueError, "determinate.*old"):
            ner.describe_superseded(fx.conn, batches, None, [], sup, chosen)
        recs = {r["run_id"]: r for r in ner.describe_superseded(fx.conn, batches, None, [], sup, chosen,
                                                                 allow_determinate=True)}
        old = recs["old"]
        self.assertEqual((old["bucket"], old["would_have_counted"], old["counted_run"], old["counted_run_is_later"],
                          old["counted_bucket"]), (ner.NEG_TIMEOUT, True, "new", True, ner.POS))
        self.assertEqual(old["superseded_because"], "timeout on old checker")
        self.assertEqual((recs["int"]["bucket"], recs["int"]["counted_run"]), (ner.IND_INTERRUPTED, "new2"))
        chosen_int = ner.select_runs(fx.conn, batches, None, [], superseded={"int": "x"})
        self.assertEqual(len(ner.describe_superseded(fx.conn, batches, None, [], {"int": "x"}, chosen_int)), 1)
        buf = io.StringIO()
        ner.print_superseded(list(recs.values()), buf.write)
        self.assertIn("timeout on old checker", buf.getvalue())

    def _baseline_failure(self, rid, bench, wt, batch=BATCH):
        self.fx.run(rid, bench, "failed", failed_stage="application", batch=batch)
        d = wt / f"run_{rid}"
        d.mkdir(parents=True)
        (d / "incomplete_summary.json").write_text(json.dumps(
            {"message": "application baseline checker did not complete on pristine C-1 (invoked=true)"}))

    def test_superseding_a_recurrence_negative_needs_the_flag(self):
        fx, wt = self.fx, self.dir / "wt"
        self._baseline_failure("r1", "agrona-b1", wt)
        self._baseline_failure("r2", "agrona-b1", wt)          # counts as baseline_recurred (determinate)
        fx.run("r3", "agrona-b1", "success", "full_success", batch="v2")
        wt.mkdir(exist_ok=True)
        sup = {"r2": "checker bug fixed on the new pipeline"}
        chosen = ner.select_runs(fx.conn, [BATCH, "v2"], wt, [], superseded=sup)
        self.assertEqual(chosen["agrona-b1"][0].run_id, "r3")
        with self.assertRaisesRegex(ValueError, "determinate.*r2"):
            ner.describe_superseded(fx.conn, [BATCH, "v2"], wt, [], sup, chosen)
        rec = ner.describe_superseded(fx.conn, [BATCH, "v2"], wt, [], sup, chosen, allow_determinate=True)[0]
        self.assertEqual((rec["would_have_counted"], rec["bucket"], rec["tag"]),
                         (True, ner.NEG_HALTED, "baseline_recurred"))

    def test_superseding_the_first_run_of_a_recurrence_pair_needs_the_flag(self):
        fx, wt = self.fx, self.dir / "wt"
        self._baseline_failure("r1", "agrona-b1", wt)
        self._baseline_failure("r2", "agrona-b1", wt)          # r2 counts as baseline_recurred
        fx.run("r3", "agrona-b1", "success", "full_success", batch="v2")
        pipes = {BATCH: "old", "v2": "new"}
        sup = {"r1": "harness bug"}
        chosen = ner.select_runs(fx.conn, [BATCH, "v2"], wt, [], superseded=sup, batch_pipeline=pipes)
        self.assertEqual((chosen["agrona-b1"][0].run_id, chosen["agrona-b1"][1].bucket), ("r3", ner.POS))
        with self.assertRaisesRegex(ValueError, "changes a determinate outcome.*baseline_recurred"):
            ner.describe_superseded(fx.conn, [BATCH, "v2"], wt, [], sup, chosen, batch_pipeline=pipes)
        rec = ner.describe_superseded(fx.conn, [BATCH, "v2"], wt, [], sup, chosen, allow_determinate=True,
                                      batch_pipeline=pipes)[0]
        self.assertEqual((rec["would_have_counted"], rec["before_run"], rec["before_tag"], rec["counted_run"]),
                         (False, "r2", "baseline_recurred", "r3"))

    def test_recurrence_rule_does_not_pair_runs_of_different_pipelines(self):
        fx, wt = self.fx, self.dir / "wt"
        self._baseline_failure("r1", "agrona-b1", wt)
        self._baseline_failure("r2", "agrona-b1", wt, batch="v2")
        same = ner.select_runs(fx.conn, [BATCH, "v2"], wt, [])["agrona-b1"]
        self.assertEqual((same[0].run_id, same[1].tag), ("r2", "baseline_recurred"))
        split = ner.select_runs(fx.conn, [BATCH, "v2"], wt, [],
                                batch_pipeline={BATCH: "old", "v2": "origin-main"})["agrona-b1"]
        self.assertEqual((split[0].run_id, split[1].bucket, split[1].tag),
                         ("r2", ner.IND_HARNESS, "baseline_checker"))
        self.assertEqual(ner.parse_batch_pipeline(["v2=new", f"{BATCH}=old"], [BATCH, "v2"]),
                         {"v2": "new", BATCH: "old"})
        for bad in (["v2"], ["nope=x"], ["v2=a", "v2=b"], ["=x"]):
            with self.assertRaises(SystemExit):
                ner.parse_batch_pipeline(bad + [f"{BATCH}=old"], [BATCH, "v2"])
        with self.assertRaisesRegex(SystemExit, "label every batch"):
            ner.parse_batch_pipeline(["v2=new"], [BATCH, "v2"])

    def test_batches_of_different_pipelines_need_labels(self):
        fx = self.fx
        fx.run("r1", "agrona-b1", "success", "fixer_incomplete")                      # no abstraction step
        fx.conn.execute("DELETE FROM step_trajectories WHERE step_id='r1-abstraction'")
        fx.run("r2", "agrona-b2", "success", "fixer_incomplete", batch="v2")          # has one
        with self.assertRaisesRegex(SystemExit, "abstraction steps"):
            ner.check_batch_pipeline(fx.conn, [BATCH, "v2"], {})
        ner.check_batch_pipeline(fx.conn, [BATCH, "v2"], {BATCH: "old", "v2": "new"})
        with self.assertRaisesRegex(SystemExit, "different pipeline versions"):
            ner.check_batch_pipeline(fx.conn, [BATCH, "v2"], {BATCH: "same", "v2": "same"})
        ner.check_batch_pipeline(fx.conn, ["v2"], {})

    def test_superseded_replacement_must_be_considered(self):
        fx = self.fx
        fx.run("r1", "agrona-b1", "interrupted", failed_stage="repair")
        fx.run("r2", "agrona-b1", "failed", failed_stage="application")
        fx.run("r3", "agrona-b1", "interrupted", failed_stage="repair", batch="v2")
        fx.run("r4", "agrona-b1", "success", "full_success", batch="v2")
        # r2 superseded: its replacement r3 is run 2 of [r1, r3, r4], so it is considered.
        ner.select_runs(fx.conn, [BATCH, "v2"], None, [], superseded={"r2": "x"})
        fx.run("q1", "agrona-b2", "interrupted", failed_stage="repair")
        fx.run("q2", "agrona-b2", "interrupted", failed_stage="repair")
        fx.run("q3", "agrona-b2", "failed", failed_stage="application")
        fx.run("q4", "agrona-b2", "success", "full_success", batch="v2")
        with self.assertRaisesRegex(ValueError, "past the first 2"):
            ner.select_runs(fx.conn, [BATCH, "v2"], None, [], superseded={"q3": "x"})

    def test_superseded_file_needs_reasons(self):
        p = self.dir / "sup.json"
        p.write_text(json.dumps({"r1": " "}))
        with self.assertRaises(SystemExit):
            ner.load_superseded(p)
        p.write_text(json.dumps(["r1"]))
        with self.assertRaises(SystemExit):
            ner.load_superseded(p)
        p.write_text('{"r1": "a", "r1": "b"}')
        with self.assertRaisesRegex(SystemExit, "duplicate"):
            ner.load_superseded(p)
        p.write_text(json.dumps({"r1": "timeout on old checker"}))
        self.assertEqual(ner.load_superseded(p), {"r1": "timeout on old checker"})

    def test_first_determinate_run_counts(self):
        fx = self.fx
        fx.run("r1", "agrona-b1", "interrupted", failed_stage="repair")
        fx.run("r2", "agrona-b1", "success", "fixer_incomplete")
        fx.run("r3", "agrona-b1", "success", "full_success")  # an outcome-chosen rerun must not count
        fx.run("q1", "agrona-b2", "failed", failed_stage="application")  # crash only
        fx.run("z1", "agrona-b3", "success", "full_success", batch="other")
        chosen = ner.select_runs(fx.conn, [BATCH], None, [])
        self.assertEqual(chosen["agrona-b1"][0].run_id, "r2")
        self.assertEqual(chosen["agrona-b1"][2], 3)
        self.assertEqual(chosen["agrona-b2"][1].bucket, ner.IND_CRASH)
        self.assertNotIn("agrona-b3", chosen)

    def test_only_first_two_runs_considered(self):
        fx = self.fx
        fx.run("r1", "agrona-b1", "interrupted", failed_stage="repair")
        fx.run("r2", "agrona-b1", "interrupted", failed_stage="repair")
        fx.run("r3", "agrona-b1", "success", "full_success")
        chosen = ner.select_runs(fx.conn, [BATCH], None, [])
        self.assertEqual(chosen["agrona-b1"][0].run_id, "r2")
        self.assertEqual(chosen["agrona-b1"][1].bucket, ner.IND_INTERRUPTED)

    def test_baseline_failure_recurring_on_rerun_is_negative(self):
        fx = self.fx
        wt = self.dir / "wt"
        for rid in ("r1", "r2"):
            fx.run(rid, "agrona-b1", "failed", failed_stage="application")
            d = wt / f"run_{rid}"
            d.mkdir(parents=True)
            (d / "incomplete_summary.json").write_text(json.dumps(
                {"message": "application baseline checker did not complete on pristine C-1 (invoked=true)"}))
        chosen = ner.select_runs(fx.conn, [BATCH], wt, [])
        ev, cls, _ = chosen["agrona-b1"]
        self.assertEqual(ev.run_id, "r2")
        self.assertEqual(cls.bucket, ner.NEG_HALTED)
        self.assertEqual(cls.tag, "baseline_recurred")


    def test_repair_checker_incomplete_recurring_is_negative(self):
        fx = self.fx
        wt = self.dir / "wt"
        for rid in ("r1", "r2"):
            fx.run(rid, "agrona-b1", "failed", failed_stage="repair")
            fx.retry(rid, "repair", "Repair checker did not complete successfully; convergence cannot be established")
        wt.mkdir()
        ev, cls, _ = ner.select_runs(fx.conn, [BATCH], wt, [])["agrona-b1"]
        self.assertEqual((ev.run_id, cls.bucket, cls.tag), ("r2", ner.NEG_HALTED, "repair_checker_recurred"))


class StatsTest(unittest.TestCase):
    def test_wilson(self):
        lo, hi = ner.wilson(0, 29)
        self.assertAlmostEqual(lo, 0.0)
        self.assertAlmostEqual(hi, 3.8415 / (29 + 3.8415), places=3)
        lo, hi = ner.wilson(5, 10)
        self.assertAlmostEqual(lo, 0.2366, places=3)
        self.assertAlmostEqual(hi, 0.7634, places=3)
        self.assertEqual(ner.wilson(0, 0), (None, None))

    def test_newcombe(self):
        d, lo, hi = ner.newcombe_diff(56, 70, 48, 80)  # Newcombe (1998) example: 0.0524 to 0.3339
        self.assertAlmostEqual(d, 0.2, places=6)
        self.assertAlmostEqual(lo, 0.0524, places=3)
        self.assertAlmostEqual(hi, 0.3339, places=3)

    def test_auc(self):
        self.assertEqual(ner.auc([0.9, 0.8], [0.1, 0.2]), 1.0)
        self.assertEqual(ner.auc([0.5], [0.5]), 0.5)
        self.assertIsNone(ner.auc([], [0.1]))

    def test_lr_bounds_when_no_false_positive(self):
        r = ner.rates({"TP": 8, "FN": 2, "FP": 0, "TN": 30})
        self.assertIsNone(r["LR+"])
        self.assertAlmostEqual(r["LR+_lower_bound"], ner.wilson(8, 10)[0] / ner.wilson(0, 30)[1])
        self.assertAlmostEqual(r["LR+_cc0.5"], (8.5 / 11) / (0.5 / 31))

    def test_prevalence_adjusted(self):
        r = ner.rates({"TP": 8, "FN": 2, "FP": 3, "TN": 27})
        adj = ner.prevalence_adjusted(r)
        tpr, fpr = 0.8, 0.1
        self.assertAlmostEqual(adj["0.25"]["PPV"], tpr * 0.25 / (tpr * 0.25 + fpr * 0.75))
        self.assertAlmostEqual(adj["0.1"]["NPV"], 0.9 * 0.9 / (0.9 * 0.9 + 0.2 * 0.1))

    def test_success_diff_testability_and_one_sided_rule(self):
        hi = [ner.Item(f"h{i}", "r", "high", 0.9, "original", "positive", ner.POS, localized_fix="yes")
              for i in range(6)]
        lo = [ner.Item(f"l{i}", "r", "low", 0.1, "negative_near_miss", "negative", ner.NEG_HALTED,
                       localized_fix="yes") for i in range(6)]
        d = ner.success_diff(hi + lo, lambda i: i.label == "high", lambda i: i.label == "low")
        self.assertTrue(d["testable"])
        self.assertTrue(d["supported_one_sided_0.05"])
        self.assertLess(d["newcombe95"][0], d["newcombe90"][0])
        d = ner.success_diff(hi[:4] + lo, lambda i: i.label == "high", lambda i: i.label == "low")
        self.assertFalse(d["testable"])
        self.assertFalse(d["supported_one_sided_0.05"])

    def test_cluster_bootstrap_uses_clusters(self):
        items = [ner.Item(f"b{i}", "onlyrepo", "low", 0.1, "s", "negative" if i % 3 else "positive",
                          ner.NEG_HALTED if i % 3 else ner.POS, cluster=f"c{i}") for i in range(12)]
        bs = ner.cluster_bootstrap(items, ner._rate_stat("FPR"), reps=300)
        lo, hi = bs["ci"]
        self.assertIsNotNone(lo)  # one repository, but twelve clusters
        self.assertEqual(bs["undefined"], 0)
        self.assertEqual(bs["reps"], 300)
        self.assertLessEqual(lo, 1 / 3)
        self.assertGreaterEqual(hi, 1 / 3)

    def test_confusion_and_analyse(self):
        items = [
            ner.Item("a", "r1", "high", 0.9, "original", "positive", ner.POS, localized_fix="yes"),
            ner.Item("b", "r1", "high", 0.8, "original", "negative", ner.NEG_HALTED),
            ner.Item("c", "r2", "low", 0.1, "negative_near_miss", "positive", ner.POS),
            ner.Item("d", "r2", "low", 0.2, "negative_obvious", "negative", ner.NEG_WRONG,
                     verdict="suite_failure", reg_passed=1),
            ner.Item("d2", "r2", "low", 0.2, "negative_obvious", "negative", ner.NEG_WRONG,
                     verdict="suite_failure", reg_passed=0),
            ner.Item("e", "r2", "low", 0.2, "negative_obvious", "negative", ner.NEG_TIMEOUT),
            ner.Item("f", "r3", "medium", 0.5, "negative_near_miss", "positive", ner.POS),
            ner.Item("g", "r3", "low", 0.1, "negative_near_miss", None, ner.IND_OOM),
            ner.Item("h", "r3", "high", 0.7, "negative_near_miss", "positive", ner.POS),
        ]
        cm = ner.confusion(items)
        self.assertEqual(cm, {"TP": 2, "FN": 1, "FP": 1, "TN": 3})
        r = ner.rates(cm)
        self.assertAlmostEqual(r["TPR"]["rate"], 2 / 3)
        self.assertAlmostEqual(r["FPR"]["rate"], 1 / 4)
        self.assertAlmostEqual(r["LR+"], 8 / 3)
        res = ner.analyse(items)
        nm = res["co_primary"]["fpr_near_miss_by_intent_low_or_medium"]
        self.assertEqual((nm["k"], nm["n"]), (2, 2))  # c and f; h is rated high; g is indeterminate
        sens = res["sensitivity"]
        self.assertEqual(sens["timeouts_excluded"]["TNR"]["n"], 3)
        self.assertEqual(sens["indeterminate_best_case"]["TNR"]["k"], 4)
        self.assertEqual(sens["indeterminate_worst_case"]["FPR"]["k"], 2)
        self.assertEqual(sens["checker_clean_and_regression_test_passes"]["FPR"]["k"], 2)  # d counts, d2 not
        self.assertFalse(res["primary_H1_localized"]["testable"])

    def test_h1_indeterminate_bounds(self):
        hi = [ner.Item(f"h{i}", "r", "high", 0.9, "original", "positive", ner.POS, localized_fix="yes")
              for i in range(5)]
        lo = [ner.Item(f"l{i}", "r", "low", 0.1, "negative_obvious", "negative", ner.NEG_HALTED,
                       localized_fix="yes") for i in range(5)]
        ind = [ner.Item("hx", "r", "high", 0.9, "original", None, ner.IND_OOM, localized_fix="yes"),
               ner.Item("lx", "r", "low", 0.1, "negative_obvious", None, ner.IND_OOM, localized_fix="yes")]
        res = ner.analyse(hi + lo + ind)
        b = res["primary_H1_localized_indeterminate_bounds"]
        self.assertEqual((b["best_case"]["a"], b["best_case"]["b"]), ([6, 6], [0, 6]))
        self.assertEqual((b["worst_case"]["a"], b["worst_case"]["b"]), ([5, 6], [1, 6]))
        self.assertEqual(res["primary_H1_localized"]["a"], [5, 5])  # the inputs are not mutated

    def test_build_items_review_regressions(self):
        ev = ner.RunEvidence("r", "x-b1", "success", None, None, verdict="suite_failure")
        ev.in_stage_retries = [{"error_class": "FlakyTestRetryPassedAfterCrash"}, {"error_class": "FlakyTestAbsorbed"}]
        chosen = {"x-b1": (ev, ner.Classification(ner.NEG_WRONG, "suite_failure", "verification",
                                                   tag="suite_failure"), 1)}
        idmap = {"x-b1": {"id": "one"}, "x-b2": {"id": "two"}}
        # in_frame must be a boolean for every benchmark, or a missing run would vanish
        with self.assertRaises(ValueError):
            ner.build_items(chosen, {"one": {"label": "low", "in_frame": True}, "two": {"label": "low"}}, idmap)
        labels = {"one": {"label": "low", "in_frame": True}, "two": {"label": "low", "in_frame": True}}
        items, rows = ner.build_items(chosen, labels, idmap, {"suite_failure_indeterminate": ["x-b1"]})
        by = {i.bench: i for i in items}
        self.assertEqual({r["benchmark"]: r["worker_crash_retries"] for r in rows}, {"one": 1, "two": 0})
        self.assertEqual(by["one"].bucket, ner.IND_SUITE_FLAKY)  # opaque id accepted
        self.assertEqual(by["two"].bucket, ner.NOT_RUN)
        self.assertIsNone(by["one"].prior_runs)  # unknown, not 0
        self.assertEqual(by["one"].run_id, "r")
        with self.assertRaises(ValueError):
            ner.build_items(chosen, labels, idmap, {"flake_suspect": ["x-b9"]})
        with self.assertRaises(ValueError):  # a misspelt key would silently apply nothing
            ner.build_items(chosen, labels, idmap, {"flake_suspects": ["x-b1"]})
        res = ner.analyse(items)
        self.assertEqual(res["sensitivity"]["no_prior_runs_subset"]["unknown_prior_runs_excluded"], 1)
        self.assertEqual(res["counts"]["indeterminate_by_stratum"], {"unknown": {ner.IND_SUITE_FLAKY: 1}})

    def test_subtype_summary(self):
        items = [
            ner.Item("h1", "r", "high", 0.9, "original", "positive", ner.POS, subtype="attributed"),
            ner.Item("h2", "r", "high", 0.9, "original", "positive", ner.POS, subtype="bypass"),
            ner.Item("h3", "r", "high", 0.9, "original", "positive", ner.POS),  # not audited yet
            ner.Item("h4", "r", "high", 0.9, "original", "negative", ner.NEG_HALTED),
            ner.Item("l1", "r", "low", 0.1, "negative_near_miss", "positive", ner.POS, subtype="attributed"),
            ner.Item("l2", "r", "low", 0.1, "negative_near_miss", "positive", ner.POS, subtype="leak"),
            ner.Item("l3", "r", "low", 0.1, "negative_near_miss", "negative", ner.NEG_HALTED),
            ner.Item("l4", "r", "low", 0.1, "negative_near_miss", None, ner.IND_OOM),
        ]
        st = ner.analyse(items)["subtypes"]
        self.assertEqual(st["by_label"]["high"]["attributed"], 1)
        self.assertEqual(st["by_label"]["high"]["bypass"], 1)
        self.assertEqual(st["by_label"]["high"]["pending"], 1)
        self.assertEqual(st["by_label"]["low"]["leak"], 1)
        self.assertEqual((st["audited_TPR"]["k"], st["audited_TPR"]["n"], st["audited_TPR"]["pending"]), (1, 4, 1))
        self.assertEqual((st["attributed_FPR"]["k"], st["attributed_FPR"]["n"]), (1, 3))  # indeterminate excluded

    def test_flake_and_suite_adjustments(self):
        ev = ner.RunEvidence("r", "x-b1", "success", None, None, verdict="suite_failure")
        ev2 = ner.RunEvidence("s", "x-b2", "success", None, None, verdict="full_success")
        chosen = {"x-b1": (ev, ner.Classification(ner.NEG_WRONG, "suite_failure", "verification",
                                                   tag="suite_failure"), 1),
                  "x-b2": (ev2, ner.Classification(ner.POS, "full_success"), 1)}
        idmap = {"x-b1": {"id": "one"}, "x-b2": {"id": "two"}}
        labels = {"one": {"label": "low", "in_frame": True}, "two": {"label": "low", "in_frame": True}}
        items, _ = ner.build_items(chosen, labels, idmap,
                                   {"suite_failure_indeterminate": ["one"], "flake_suspect": ["two"]})
        by = {i.bench: i for i in items}
        self.assertEqual(by["one"].bucket, ner.IND_SUITE_FLAKY)
        self.assertIsNone(by["one"].predicted)
        self.assertTrue(by["two"].flake_suspect)
        res = ner.analyse(items)
        self.assertEqual(res["rates"]["FPR"]["k"], 1)
        self.assertEqual(res["sensitivity"]["flake_suspect_excluded"]["FPR"]["n"], 0)


    def test_patch_tests_only_adjustment(self):
        def ev_of(run, bench, verdict, reg, batch="B3"):
            e = ner.RunEvidence(run, bench, "success", None, None, verdict=verdict)
            e.reg_test_passed = reg
            e.batch_id = batch
            return e
        sf = ner.Classification(ner.NEG_WRONG, "suite_failure", "verification", tag="suite_failure")
        chosen = {"x-b1": (ev_of("r1", "x-b1", "suite_failure", 1), sf, 1),
                  "x-b2": (ev_of("r2", "x-b2", "suite_failure", 0), sf, 1),
                  "x-b3": (ev_of("r3", "x-b3", "type_success_runtime_fail", 0),
                           ner.Classification(ner.NEG_WRONG, "type_success_runtime_fail", "verification",
                                              tag="type_success_runtime_fail"), 1)}
        idmap = {"x-b1": {"id": "one"}, "x-b2": {"id": "two"}, "x-b3": {"id": "three"}}
        labels = {k: {"label": "low", "in_frame": True} for k in ("one", "two", "three")}
        key = ner.PATCH_TESTS_ONLY_KEY
        pipes = {"B3": ner.PATCH_TESTS_ONLY_PIPELINE, "B2": "v2"}
        items, rows = ner.build_items(chosen, labels, idmap, {key: ["r1"]}, pipes)
        by = {i.bench: i for i in items}
        self.assertEqual((by["one"].bucket, by["one"].predicted), (ner.POS, "positive"))
        self.assertEqual((by["two"].bucket, by["two"].predicted), (ner.NEG_WRONG, "negative"))
        self.assertEqual({r["benchmark"]: r["patch_tests_only_adjusted"] for r in rows if r["run_id"]},
                         {"one": True, "two": False, "three": False})
        self.assertEqual(ner.analyse(items)["rates"]["FPR"]["k"], 1)
        for bad in (["r2"],            # T_reg failed
                    ["r3"],            # not a suite_failure
                    ["r9"],            # not a chosen run
                    ["x-b1"]):         # a benchmark id, not a run id
            with self.assertRaises(ValueError):
                ner.build_items(chosen, labels, idmap, {key: bad}, pipes)
        with self.assertRaises(ValueError):  # contradicts the suite recheck adjustment
            ner.build_items(chosen, labels, idmap, {key: ["r1"], "suite_failure_indeterminate": ["one"]}, pipes)
        with self.assertRaises(ValueError):  # no pipeline labels: the run's version is unknown
            ner.build_items(chosen, labels, idmap, {key: ["r1"]})
        chosen["x-b1"][0].batch_id = "B2"
        with self.assertRaises(ValueError):  # a v2 run ran the patched tests: its failure is genuine
            ner.build_items(chosen, labels, idmap, {key: ["r1"]}, pipes)


class OomLogTest(unittest.TestCase):
    def test_parse_json_and_text_lines(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "oom.jsonl"
            p.write_text("\n".join([
                json.dumps({"Type": "container", "Action": "oom", "time": 1765700000,
                            "timeNano": 1765700000123456789,
                            "Actor": {"ID": "x", "Attributes": {"lltas.run_id": "run-1", "lltas.kind": "agent",
                                                                "name": "c"}}}),
                json.dumps({"Type": "container", "Action": "die", "time": 1765700001}),
                json.dumps({"Type": "container", "Action": "oom", "time": 1765700003,
                            "Actor": {"ID": "y", "Attributes": {"name": "someone-elses-container"}}}),
                "1765700002 lltas-build-1 oom",
                "1765700004 antigravity-sandbox oom",
            ]))
            events = ner.load_oom_events([p])
            self.assertEqual(len(events), 2)
            self.assertEqual(events[0].run_id, "run-1")
            self.assertEqual(int(events[0].time.timestamp()), 1765700000)
            self.assertIsNone(events[1].run_id)
            # a line in any other format would drop OOM evidence silently, so it is an error
            for bad in ("not json", "2026-12-14T05:50:01.123456789Z container oom 3f2a (name=lltas-build-1)"):
                q = Path(tmp) / "bad.log"
                q.write_text("1765700002 lltas-build-1 oom\n" + bad + "\n")
                with self.assertRaises(SystemExit):
                    ner.load_oom_events([q])


class EndToEndTest(unittest.TestCase):
    def test_main_runs_and_reports_not_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            fx = Fixture(tmp / "db.sqlite")
            fx.run("r1", "agrona-b101", "success", "full_success")
            fx.run("r2", "roaringbitmap-b102", "success", "fixer_incomplete")
            fx.run("r3", "synthetic-b103", "success", "full_success")
            fx.conn.commit()
            fx.conn.close()
            idmap = {"agrona-b101": {"id": "agrona-x"}, "roaringbitmap-b102": {"id": "roaringbitmap-y"},
                     "synthetic-b103": {"id": "synthetic-id-swap"}, "wiremock-b104": {"id": "wiremock-z"},
                     "jobrunr-b105": {"id": "jobrunr-q"}}
            labels = {"agrona-x": {"label": "high", "p_fit": 0.9, "curation_stratum": "original", "in_frame": True,
                                   "repo": "agrona", "cluster": "fam-1"},
                      "roaringbitmap-y": {"label": "low", "p_fit": 0.1, "curation_stratum": "negative_near_miss",
                                          "in_frame": True, "repo": "roaringbitmap"},
                      "synthetic-id-swap": {"label": "high", "p_fit": 0.95, "curation_stratum": "original",
                                            "in_frame": True, "repo": "synthetic"},
                      "wiremock-z": {"label": "low", "p_fit": 0.1, "curation_stratum": "negative_obvious",
                                     "in_frame": True, "repo": "wiremock"},
                      "jobrunr-q": {"label": "low", "p_fit": 0.2, "curation_stratum": "original",
                                    "in_frame": False, "repo": "jobrunr"}}
            (tmp / "idmap.json").write_text(json.dumps(idmap))
            (tmp / "labels.json").write_text(json.dumps(labels))
            buf = io.StringIO()
            (tmp / "wt").mkdir()
            with redirect_stdout(buf):
                rc = ner.main(["--db", str(tmp / "db.sqlite"), "--batch-ids", BATCH,
                               "--labels", str(tmp / "labels.json"), "--idmap", str(tmp / "idmap.json"),
                               "--worktrees", str(tmp / "wt"), "--json-out", str(tmp / "out.json")])
            self.assertEqual(rc, 0)
            out = json.loads((tmp / "out.json").read_text())
            res = out["result"]
            self.assertEqual(res["confusion"], {"TP": 1, "FN": 0, "FP": 0, "TN": 1})
            self.assertEqual(res["counts"]["not_run"], 1)
            self.assertEqual(res["counts"]["excluded_toy"], 1)
            self.assertIn("TP 1", buf.getvalue())
            buckets = {r["benchmark"]: r["bucket"] for r in out["runs"]}
            self.assertEqual(buckets["wiremock-z"], ner.NOT_RUN)
            self.assertNotIn("jobrunr-q", buckets)
            self.assertEqual(res["subtypes"]["by_label"]["high"]["pending"], 1)
            # second pass with the audit's sub-types
            (tmp / "subtypes.json").write_text(json.dumps({"subtypes": {"r1": {"subtype": "attributed"}}}))
            (tmp / "audit.json").write_text(json.dumps({"covariates": {
                "agrona-x": {"repo": "agrona", "prod_lines": 4, "prod_files": 1, "hunks": 2, "parent_year": 2020,
                             "coverage_targets": 3, "test_new": True},
                "roaringbitmap-y": {"repo": "roaringbitmap", "prod_lines": 10, "prod_files": 2, "hunks": 1,
                                    "parent_year": 2019, "test_new": None}}}))
            buf2 = io.StringIO()
            with redirect_stdout(buf2):
                ner.main(["--db", str(tmp / "db.sqlite"), "--batch-ids", BATCH, "--labels", str(tmp / "labels.json"),
                          "--idmap", str(tmp / "idmap.json"), "--worktrees", str(tmp / "wt"),
                          "--subtypes", str(tmp / "subtypes.json"), "--covariates", str(tmp / "audit.json"),
                          "--json-out", str(tmp / "out2.json")])
            out2 = json.loads((tmp / "out2.json").read_text())
            bal = out2["result"]["covariate_balance"]
            self.assertEqual(bal["high / original"]["median_hunks"], 2)
            self.assertEqual(bal["high / original"]["share_test_new"], 1.0)
            self.assertIsNone(bal["low / negative_near_miss"]["share_test_new"])
            self.assertIn("Covariate balance", buf2.getvalue())
            r1 = {r["benchmark"]: r for r in out2["runs"]}["agrona-x"]
            self.assertEqual(r1["stage_reached"], "verification")
            self.assertEqual(out2["result"]["subtypes"]["audited_TPR"]["k"], 1)
            self.assertEqual({r["benchmark"]: r.get("subtype") for r in out2["runs"]}["agrona-x"], "attributed")


if __name__ == "__main__":
    unittest.main()
