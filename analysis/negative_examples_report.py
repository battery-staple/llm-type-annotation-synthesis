#!/usr/bin/env python3
"""Negative-examples study: classify batch runs and report TP/FP/TN/FN.

Implements docs/negative_examples_plan.md sections 2 and 7. Stdlib only. The
database is opened read-only; run this only when no pipeline process is
running (AGENTS.md).

Inputs:
  --db          data/pipeline.db
  --batch-ids   comma-separated evaluation_runs.batch_id values of the study
  --labels      docs/negative_examples/labels.json  (original id -> label record)
  --idmap       docs/negative_examples/id_map.json  (opaque id -> original id)
  --oom-log     docker events log(s): JSON lines ({{json .}}) or "<unix time> <name> oom" lines
  --adjustments post-batch adjustments JSON: {"flake_suspect": [...], "suite_failure_indeterminate": [...],
                "suite_failure_patch_tests_only": [run ids]}
  --worktrees   .worktrees (for run_<id>/incomplete_summary.json)
  --json-out    optional path for the machine-readable result
"""

from __future__ import annotations

import argparse
import json
import math
import random
import re
import sqlite3
import statistics
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass, field, replace
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable, Optional, Sequence

# --------------------------------------------------------------------------
# Buckets (plan section 2.3 / 7.1)
# --------------------------------------------------------------------------

POS = "pos"
NEG_HALTED = "neg_halted"
NEG_WRONG = "neg_clean_but_wrong"
NEG_TIMEOUT = "neg_timed_out"
IND_OOM = "ind_oom"
IND_PROVIDER = "ind_provider"
IND_HARNESS = "ind_harness"
IND_CRASH = "ind_crash"
IND_INTERRUPTED = "ind_interrupted"
IND_RUNNING = "ind_running"
IND_PRE_SYNTHESIS = "ind_pre_synthesis"
IND_AGENT_FAILURE = "ind_agent_failure"  # suspect infrastructure
IND_VERIFICATION_MISSING = "ind_verification_missing"  # suspect infrastructure
UNCLASSIFIED = "unclassified"  # counted as indeterminate; suspect infrastructure
OUT_OF_FRAME = "out_of_frame"
NOT_RUN = "not_run"  # in frame, never run (stopping rule); never imputed
IND_SUITE_FLAKY = "ind_suite_flaky"  # suite_failure whose suite also fails at clean C-1 on recheck
PATCH_TESTS_ONLY_KEY = "suite_failure_patch_tests_only"  # adjustments key; run ids (plan 11, deviation 6)
PATCH_TESTS_ONLY_PIPELINE = "v3"  # the --batch-pipeline label whose verification ran C-1 test sources
TOY_BENCHMARK = "synthetic-id-swap"

NEGATIVE_BUCKETS = {NEG_HALTED, NEG_WRONG, NEG_TIMEOUT}
SUSPECT_BUCKETS = {IND_AGENT_FAILURE, IND_VERIFICATION_MISSING, UNCLASSIFIED}

# Provider/network failures. Applied only to the agent CLI's stderr as quoted in agent-failure
# text (a session's agent_failure_message, or the "agent exited with code N: ..." / "agent timed
# out: ..." segment of a terminal message), never to whole messages, which quote compiler output.
# Without stderr, agentFailureMessage falls back to the newest transcript message, which can be
# the model's own words (StageSupport.kt agentFailureMessage), so that text is never matched.
PROVIDER_RE = re.compile(
    r"\bprovider\.(?!java\b)|no-route|model unavailable|too many requests|"
    r"rate[ _-]limit(?:ed| exceeded| reached|_error)|bad gateway|internal server error|gateway time-?out|"
    r"\"?status_?code\"?\s*[:=]\s*(?:429|50[0-4])\b|"
    r"http[ /]?(?:429|50[0-4])\b|status(?: code)?[ :=]+(?:429|50[0-4])\b|econnreset|econnrefused|"
    r"etimedout|enotfound|socket hang up|network error|fetch failed|timeout connecting|"
    r"service unavailable|overloaded|insufficient (?:credit|balance|quota)",
    re.IGNORECASE,
)
AGENT_FAILURE_SEGMENT_RE = re.compile(r"agent (?:exited with code -?\d+|timed out)(?::\s*(.*))?",
                                      re.IGNORECASE | re.DOTALL)


_STDERR_DETAIL_RE = re.compile(r"agent (?:exited with code -?\d+|timed out): stderr:\n")
_JSON_ERROR_DETAIL_RE = re.compile(r"agent (?:exited with code -?\d+|timed out): (\{\s*\"type\"\s*:\s*\"error\")")


def _stderr_part(text: str) -> str:
    """The agent CLI's own error output quoted in agent-failure text, else ''.

    agentFailureMessage writes 'agent exited with code N: <detail>', where the detail is the
    'stderr:\\n...' event when there is one, else the newest transcript message. Only a detail that
    starts with 'stderr:' or is a CLI JSON error event ('{"type":"error"...', which the runner turns
    into a message when the CLI reports an API error on stdout) counts; anything else is the
    model's own words.
    """
    m = _STDERR_DETAIL_RE.search(text)
    if m:
        return text[m.end():]
    m = _JSON_ERROR_DETAIL_RE.search(text)
    return text[m.start(1):] if m else ""


def _segment_stderr(message: str) -> str:
    """The agent stderr quoted in a terminal message, cut at the first '; '.

    SynthesisStage joins an attempt's problems with '; ', so compiler output can follow the agent
    failure in the same message; cutting there may lose part of the stderr but never adds
    compiler text.
    """
    m = AGENT_FAILURE_SEGMENT_RE.search(message)
    return _stderr_part(m.group(0)).split("; ", 1)[0] if m else ""
HARNESS_RE = re.compile(
    r"baseline checker did not complete on pristine|canary harness failure|"
    r"annotations\.patch does not apply|failed to apply annotations\.patch|contamination|"
    r"could not verify benchmark checkout|prompt template missing|declaration validity evidence|"
    r"does not apply cleanly to its declared baseline|failed to apply:|discarded unexpectedly|"
    r"did not complete successfully|evidence unreadable|version mismatch|"
    r"modified the benchmark repository; the checkout was rolled back",
    re.IGNORECASE,
)
TIMEOUT_RE = re.compile(r"timed out|timeout", re.IGNORECASE)
BASELINE_RE = re.compile(r"baseline checker did not complete on pristine", re.IGNORECASE)
REPAIR_CHECKER_INCOMPLETE_RE = re.compile(r"repair checker did not complete successfully", re.IGNORECASE)
# Recurrence rule (plan section 6.4): these harness tags become negative: halted when the
# rerun hits the same failure, because they can also be caused by what the agents produced.
RECURRENCE_TAGS = {"baseline_checker": "baseline_recurred", "repair_checker_incomplete": "repair_checker_recurred"}
# Repair and verification build timeouts (RepairStage / VerificationStage TransientFailure messages).
BUILD_TIMEOUT_RE = re.compile(
    r"(compile gate|checker|regression test|suite) timed out", re.IGNORECASE)
DEFAULT_BUILD_TIMEOUT_MS = 1_200_000  # project_config build timeout_ms
# "abstraction" exists from origin/main 2207030 on: an agent stage between triage and synthesis.
LLM_STAGES = ("abstraction", "synthesis", "application", "repair")
PRE_SYNTHESIS_STAGES = ("ingestion", "preflight", "triage")
# retry_events rows that a stage writes about its own internal retries (origin/main 0199e37):
# flaky-test absorption and agent startup retries. They are never the stage's terminal cause; the
# orchestrator writes its own row when the stage fails. An exhausted startup retry is used only as
# provider evidence (see classify).
IN_STAGE_RETRY_CLASSES = ("FlakyTestAbsorbed", "FlakyTestRetryFailed", "FlakyTestRetryPassedAfterCrash",
                          "AgentStartupTransientFailure")
WORKER_CRASH_RETRY_CLASS = "FlakyTestRetryPassedAfterCrash"


def _is_stage_retry(error_class: Optional[str]) -> bool:
    """True for the orchestrator's stage-retry rows, False for the in-stage rows of StageSupport.

    The orchestrator records the thrown exception's simple class name; StageSupport records the fixed
    labels in IN_STAGE_RETRY_CLASSES. Any other label is a new in-stage class this script does not know:
    treating it as a stage retry could make it a run's terminal message, so it fails loudly instead.
    """
    if error_class in IN_STAGE_RETRY_CLASSES:
        return False
    if not error_class or error_class.endswith(("Exception", "Error", "Throwable")):
        return True
    raise ValueError(f"unknown retry_events.error_class {error_class!r}: add it to IN_STAGE_RETRY_CLASSES "
                     "or teach _is_stage_retry about it")
# AbstractionStage's own failure messages (agentStartupFailure, and the no-artifact session failure).
ABSTRACTION_STARTUP_RE = re.compile(r"^agent exited with code -?\d+", re.IGNORECASE)


def _parse_ts(raw) -> Optional[datetime]:
    """ISO-8601 text (with or without 'Z'), or epoch seconds/milliseconds."""
    if raw is None or raw == "":
        return None
    if isinstance(raw, (int, float)) or (isinstance(raw, str) and raw.strip().isdigit()):
        value = float(raw)
        return datetime.fromtimestamp(value / 1000 if value > 1e11 else value, tz=timezone.utc)
    text = str(raw).strip().replace("Z", "+00:00")
    try:
        ts = datetime.fromisoformat(text)
    except ValueError:
        return None
    return ts if ts.tzinfo else ts.replace(tzinfo=timezone.utc)


@dataclass
class OomEvent:
    time: datetime
    run_id: Optional[str] = None   # lltas.run_id label, when the event carries one


@dataclass
class RunEvidence:
    run_id: str
    benchmark_id: str
    status: str
    started_at: Optional[str]
    completed_at: Optional[str]
    verdict: Optional[str] = None
    reg_test_passed: Optional[int] = None              # v_evaluation_verdicts.reg_test_passed
    remaining_type_errors: Optional[int] = None        # v_evaluation_verdicts.remaining_type_errors
    steps: list = field(default_factory=list)          # dict rows, ordered
    discarded: list = field(default_factory=list)      # dict rows, ordered by attempt
    retries: list = field(default_factory=list)        # dict rows, ordered by time; no in-stage rows
    in_stage_retries: list = field(default_factory=list)  # IN_STAGE_RETRY_CLASSES rows, ordered by time
    exit137: list = field(default_factory=list)        # harness rows: exit 137, not timed out
    verification_compile_failed: bool = False
    summary_message: Optional[str] = None
    suite_duration_ms: Optional[int] = None            # screening P7 duration for this benchmark
    batch_id: Optional[str] = None


@dataclass
class Classification:
    bucket: str
    reason: str
    failing_stage: Optional[str] = None
    tag: Optional[str] = None   # machine-readable sub-reason, e.g. "baseline_checker"

    @property
    def predicted(self) -> Optional[str]:
        if self.bucket == POS:
            return "positive"
        if self.bucket in NEGATIVE_BUCKETS:
            return "negative"
        return None


def _q(conn: sqlite3.Connection, sql: str, params: Sequence = ()) -> list[dict]:
    cur = conn.execute(sql, params)
    cols = [c[0] for c in cur.description]
    return [dict(zip(cols, row)) for row in cur.fetchall()]


def _has_table(conn: sqlite3.Connection, name: str) -> bool:
    return conn.execute(
        "SELECT 1 FROM sqlite_master WHERE name = ? AND type IN ('table','view')", (name,)
    ).fetchone() is not None


def load_evidence(conn: sqlite3.Connection, run: dict, worktrees: Optional[Path]) -> RunEvidence:
    rid = run["run_id"]
    ev = RunEvidence(rid, run["benchmark_id"], run["status"] or "", run.get("started_at"), run.get("completed_at"))
    ev.batch_id = run.get("batch_id")
    if _has_table(conn, "v_evaluation_verdicts"):
        rows = _q(conn, "SELECT * FROM v_evaluation_verdicts WHERE run_id = ?", (rid,))
        if rows:
            ev.verdict = rows[0].get("verdict")
            ev.reg_test_passed = rows[0].get("reg_test_passed")
            ev.remaining_type_errors = rows[0].get("remaining_type_errors")
    ev.steps = _q(conn, "SELECT step_id, step_name, step_number, attempt_number, success, started_at, "
                        "completed_at, cache_hit, compiler_diagnostics, cas_key FROM step_trajectories "
                        "WHERE run_id = ? ORDER BY step_number, attempt_number, created_at", (rid,))
    if _has_table(conn, "discarded_attempts"):
        ev.discarded = _q(conn, "SELECT step_id, stage, stage_attempt_number, internal_attempt_number, started_at, "
                                "completed_at, termination, discard_check, timed_out, exit_code, feedback, "
                                "agent_failure_message, steps_counted, created_at FROM discarded_attempts WHERE run_id = ? "
                                "ORDER BY stage_attempt_number, internal_attempt_number, created_at", (rid,))
    if _has_table(conn, "retry_events"):
        ev.retries = _q(conn, "SELECT step_id, stage, will_retry, error_class, error_message, created_at "
                              "FROM retry_events WHERE run_id = ? ORDER BY created_at", (rid,))
        rows, ev.retries = ev.retries, []
        for r in rows:
            (ev.retries if _is_stage_retry(r["error_class"]) else ev.in_stage_retries).append(r)
    # test_runs.created_at defaults to the row insert time at the end of the stage, so an earlier
    # attempt's test run would look recent; subprocess_metrics covers the same Gradle processes.
    for table in ("subprocess_metrics", "checker_runs"):
        if _has_table(conn, table):
            ev.exit137.extend(_q(conn, f"SELECT step_id, stage, created_at FROM {table} WHERE run_id = ? "
                                       f"AND exit_code = 137 AND NOT timed_out", (rid,)))
    if _has_table(conn, "test_runs"):
        ev.verification_compile_failed = conn.execute(
            "SELECT 1 FROM test_runs WHERE run_id = ? AND stage = 'verification' AND compile_failed = 1",
            (rid,)).fetchone() is not None
    if _has_table(conn, "preflight_results"):
        # The in-run screening row (run_id set), earliest first: later standalone rechecks
        # (plan section 6.5) must not replace the screening measurement.
        row = conn.execute("SELECT suite_duration_ms FROM preflight_results WHERE benchmark_id = ? "
                           "AND suite_duration_ms IS NOT NULL ORDER BY (run_id IS NULL), created_at ASC LIMIT 1",
                           (ev.benchmark_id,)).fetchone()
        ev.suite_duration_ms = row[0] if row else None
    if worktrees is not None:
        path = worktrees / f"run_{rid}" / "incomplete_summary.json"
        if path.is_file():
            try:
                ev.summary_message = json.loads(path.read_text(encoding="utf-8")).get("message")
            except (OSError, ValueError, AttributeError):
                ev.summary_message = None
    return ev


def _failing_step(ev: RunEvidence) -> Optional[dict]:
    for step in reversed(ev.steps):
        if not step["success"] or step["completed_at"] is None:
            return step
    return None


def _step_named(ev: RunEvidence, name: str) -> Optional[dict]:
    return next((s for s in reversed(ev.steps) if s["step_name"] == name), None)


def _sessions_of(ev: RunEvidence, step: Optional[dict], stage: Optional[str]) -> list[dict]:
    """Discarded sessions of the failing step (by step_id; by stage if session rows cannot be linked to steps).

    Each stage attempt has its own step_id, so when the rows are linkable an attempt without sessions (an
    agent that never started) has none, rather than inheriting an earlier attempt's last session.
    """
    step_ids = {s["step_id"] for s in ev.steps if s.get("step_id")}
    linkable = any(d.get("step_id") in step_ids for d in ev.discarded)
    if step is not None and step.get("step_id") and linkable:
        return [d for d in ev.discarded if d.get("step_id") == step["step_id"]]
    return [d for d in ev.discarded if d["stage"] == stage]


def _window(ev: RunEvidence, step: Optional[dict], last_session: Optional[dict]) -> tuple[Optional[datetime], datetime]:
    """Time window of the terminal cause: from the last session (or the step) to the step's or run's end."""
    start = None
    if last_session is not None:
        start = _parse_ts(last_session.get("started_at")) or _parse_ts(last_session.get("created_at"))
    if start is None and step is not None:
        start = _parse_ts(step.get("started_at"))
    if start is None:
        start = _parse_ts(ev.started_at)
    end = (_parse_ts(step.get("completed_at")) if step is not None else None) or _parse_ts(ev.completed_at) \
        or datetime.max.replace(tzinfo=timezone.utc)
    return start, end


def _oom_evidence(ev: RunEvidence, step: Optional[dict], last_session: Optional[dict],
                  oom_events: Sequence[OomEvent]) -> Optional[str]:
    """OOM attributable to the terminal cause: the failing step's last session or the harness work after it."""
    start, end = _window(ev, step, last_session)
    if last_session is not None and last_session["exit_code"] == 137 and not last_session["timed_out"] \
            and (last_session["termination"] or "").upper() != "STEP_CAP":
        return "last session exit 137 (not timed out, not step cap)"
    step_id = step.get("step_id") if step is not None else None
    for row in ev.exit137:
        if step_id and row.get("step_id") and row["step_id"] != step_id:
            continue
        if not step_id and step is not None and row.get("stage") != step["step_name"]:
            continue
        t = _parse_ts(row.get("created_at"))
        # Fail closed: a row that cannot be placed in time is not evidence about the terminal cause.
        if t is not None and (start is None or t >= start):
            return "harness subprocess exit 137 (not timed out)"
    for e in oom_events:
        if e.run_id and e.run_id != ev.run_id:
            continue
        if start is not None and start <= e.time <= end:
            return "docker oom event" + (" (run label)" if e.run_id else " (time window)")
    return None


def _terminal_message(ev: RunEvidence, step: Optional[dict]) -> tuple[str, str]:
    """The run's terminal cause and its source.

    An exhausted retry of the failing stage (a TransientFailure) comes first; otherwise the
    incomplete_summary.json message, which is then a StageHaltException's message ("halt").
    """
    stage = step["step_name"] if step is not None else None
    exhausted = [r for r in ev.retries if not r["will_retry"] and (stage is None or r["stage"] == stage)]
    if exhausted:
        return exhausted[-1]["error_message"] or "", "retry"
    if ev.summary_message:
        return ev.summary_message, "halt"
    if ev.retries:
        return ev.retries[-1]["error_message"] or "", "retry"
    return (step or {}).get("compiler_diagnostics") or "", "diagnostics"


def classify(ev: RunEvidence, oom_events: Sequence[OomEvent] = (),
             build_timeout_ms: int = DEFAULT_BUILD_TIMEOUT_MS) -> Classification:
    """Map one run's evidence to a bucket (plan section 7.1). Order matters."""
    status = ev.status
    if status == "running":
        return Classification(IND_RUNNING, "run still marked running")
    if status == "interrupted":
        return Classification(IND_INTERRUPTED, "interrupted")
    if status in ("unsupported", "triage_only") or status.startswith("stopped_after_"):
        return Classification(OUT_OF_FRAME, f"status {status}")
    if status == "invalid_annotation":
        failed = _failing_step(ev)
        return Classification(NEG_HALTED, "invalid_annotation",
                              failed["step_name"] if failed is not None else "application")
    if status == "success":
        verdict = (ev.verdict or "").lower()
        if verdict == "full_success":
            return Classification(POS, "full_success")
        vstep = _step_named(ev, "verification")
        oom = _oom_evidence(ev, vstep, None, oom_events) if vstep is not None else None
        if verdict in ("type_success_runtime_fail", "suite_failure"):
            if oom:
                return Classification(IND_OOM, f"{verdict} with {oom} in verification", "verification")
            return Classification(NEG_WRONG, verdict, "verification", tag=verdict)
        if verdict == "fixer_incomplete":
            return Classification(NEG_HALTED, "fixer_incomplete", "repair")
        if verdict == "verification_missing":
            if oom:
                return Classification(IND_OOM, f"verification_missing with {oom}", "verification")
            if ev.verification_compile_failed:
                return Classification(NEG_HALTED, "fixer broke the build", "verification", tag="compile_failed")
            return Classification(IND_VERIFICATION_MISSING, "verification_missing", "verification")
        return Classification(UNCLASSIFIED, f"status success, verdict {verdict or 'none'}")
    if status != "failed":
        return Classification(UNCLASSIFIED, f"status {status}")

    # status == failed
    step = _failing_step(ev)
    stage = step["step_name"] if step is not None else None
    if stage is None and ev.retries:
        stage = ev.retries[-1]["stage"]
    message, source = _terminal_message(ev, step)
    if stage is None and not ev.retries and not ev.summary_message:
        return Classification(IND_CRASH, "failed with no failing step, retry or summary")
    if stage in PRE_SYNTHESIS_STAGES:
        return Classification(IND_PRE_SYNTHESIS, f"{stage}: {message[:160]}", stage)
    sessions = _sessions_of(ev, step, stage)
    last = sessions[-1] if sessions else None
    termination = ((last or {}).get("termination") or "").upper()
    # The stage gave up after its agent sessions (a TransientFailure of synthesis or application, or
    # abstraction's "abstraction agent <timed out|hit its step cap|exited with code N> without ...").
    sessions_exhausted = source == "retry" and stage is not None and (
        message.lower().startswith(f"{stage} failed after")
        or (stage == "abstraction" and message.lower().startswith("abstraction agent ")))
    oom = _oom_evidence(ev, step, last, oom_events)
    if oom:
        return Classification(IND_OOM, f"{oom}; {message[:140]}", stage)
    # The stage's agent never started after its in-stage startup retries (provider or network).
    step_id = step.get("step_id") if step is not None else None
    startup_exhausted = [r for r in ev.in_stage_retries
                         if r["error_class"] == "AgentStartupTransientFailure" and not r["will_retry"]
                         and r["stage"] == stage and (not step_id or not r.get("step_id") or r["step_id"] == step_id)]
    if startup_exhausted:
        return Classification(IND_PROVIDER, "agent startup retries exhausted: "
                              + (startup_exhausted[-1]["error_message"] or "")[:160], stage,
                              tag="startup_retries_exhausted")
    # AbstractionStage records no session row when its agent fails to start (it halts with the
    # agentStartupFailure text); synthesis records STARTUP_FAILURE for the same event. Its session
    # failures read "abstraction agent ...", so only a startup failure starts with "agent exited".
    if stage == "abstraction" and ABSTRACTION_STARTUP_RE.match(message):
        return Classification(IND_PROVIDER, f"abstraction agent failed to start: {message[:160]}", stage,
                              tag="startup_failure")
    agent_msg = (last or {}).get("agent_failure_message") or ""
    if termination == "STARTUP_FAILURE" or (termination == "AGENT_FAILURE"
                                            and PROVIDER_RE.search(_stderr_part(agent_msg))):
        return Classification(IND_PROVIDER, f"{termination}: {agent_msg[:160]}", stage)
    # Without session rows, fall back to the stderr quoted in the terminal message. A TIMEOUT or
    # STEP_CAP last session is never a provider failure: the budget rule decides it (plan rule 12).
    if last is None and PROVIDER_RE.search(_segment_stderr(message)):
        return Classification(IND_PROVIDER, message[:200], stage)
    if BASELINE_RE.search(message):
        return Classification(IND_HARNESS, message[:200], stage, tag="baseline_checker")
    if REPAIR_CHECKER_INCOMPLETE_RE.search(message):
        return Classification(IND_HARNESS, message[:200], stage, tag="repair_checker_incomplete")
    if HARNESS_RE.search(message):
        return Classification(IND_HARNESS, message[:200], stage)
    if stage not in LLM_STAGES and stage != "verification":
        if not ev.retries and not ev.summary_message:
            return Classification(IND_CRASH, f"incomplete {stage} step without message", stage)
        return Classification(UNCLASSIFIED, f"{stage}: {message[:160]}", stage)
    if stage in ("repair", "verification") and BUILD_TIMEOUT_RE.search(message):
        if ev.suite_duration_ms is not None and ev.suite_duration_ms > build_timeout_ms / 2:
            return Classification(IND_HARNESS, f"build timeout on a slow suite "
                                               f"({ev.suite_duration_ms} ms at screening): {message[:120]}",
                                  stage, tag="slow_suite_guard")
        return Classification(NEG_TIMEOUT, message[:200], stage, tag="build_timeout")
    # Agent budget: only when the stage ran out of sessions. A substantive halt wins over how the
    # last session ended, and a crash (no retry, no summary) is never a timeout.
    if sessions_exhausted and last is not None and (termination in ("TIMEOUT", "STEP_CAP") or bool(last["timed_out"])):
        return Classification(NEG_TIMEOUT, f"last session {termination.lower() or 'timed out'}: {message[:160]}",
                              stage, tag="agent_budget")
    if stage == "verification":
        if source == "retry" and TIMEOUT_RE.search(message):
            return Classification(NEG_TIMEOUT, message[:200], stage, tag="build_timeout")
        return Classification(IND_HARNESS, f"verification failed: {message[:160]}", stage)
    if termination == "AGENT_FAILURE":
        return Classification(IND_AGENT_FAILURE, f"agent failure: {agent_msg[:160]}", stage)
    if sessions_exhausted and termination == "NORMAL_EXIT" and last is not None and last.get("steps_counted") == 0:
        return Classification(IND_AGENT_FAILURE, f"last session took zero steps: {message[:160]}", stage,
                              tag="zero_step_session")
    if source == "diagnostics":
        return Classification(IND_CRASH, f"incomplete {stage} step without retry or halt message", stage)
    return Classification(NEG_HALTED, message[:200] or f"{stage} failed", stage)


# --------------------------------------------------------------------------
# Run selection (plan section 6.4)
# --------------------------------------------------------------------------

MAX_RUNS_CONSIDERED = 2  # the first run plus its single rerun (a restart counts as the rerun)


def load_superseded(path: Path) -> dict[str, str]:
    """{run_id: reason} from a JSON object; every reason must be a non-blank string, every run id unique."""
    def no_duplicates(pairs):
        keys = [k for k, _ in pairs]
        dup = sorted({k for k in keys if keys.count(k) > 1})
        if dup:
            raise SystemExit(f"--superseded {path}: duplicate run id(s) {dup}")
        return dict(pairs)
    data = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=no_duplicates)
    if not isinstance(data, dict):
        raise SystemExit(f"--superseded {path}: expected a JSON object of run_id -> reason")
    for rid, reason in data.items():
        if not isinstance(reason, str) or not reason.strip():
            raise SystemExit(f"--superseded {path}: run {rid} needs a non-blank reason")
    return data


def select_runs(conn: sqlite3.Connection, batch_ids: Sequence[str], worktrees: Optional[Path],
                oom_events: Sequence[OomEvent], build_timeout_ms: int = DEFAULT_BUILD_TIMEOUT_MS,
                superseded: Optional[dict[str, str]] = None,
                batch_pipeline: Optional[dict[str, str]] = None
                ) -> dict[str, tuple[RunEvidence, Classification, int]]:
    """Per opaque benchmark id: the first determinate run among the first two (by start time), else the last.

    `superseded` lists runs that a later run replaces (the 2026-12-14 switch to the origin/main pipeline:
    a run that failed because of a pipeline error is rerun on the new code and its old run is set aside).
    Superseded runs are dropped before selection. Each must be in the batches and must have a later,
    not superseded run of the same benchmark there, or selection would silently fall back to nothing.
    """
    superseded = superseded or {}
    batch_pipeline = batch_pipeline or {}
    placeholders = ",".join("?" for _ in batch_ids)
    runs = _q(conn, f"SELECT run_id, benchmark_id, status, started_at, completed_at, batch_id FROM evaluation_runs "
                    f"WHERE batch_id IN ({placeholders}) ORDER BY started_at, run_id", tuple(batch_ids))
    known = {r["run_id"]: r for r in runs}
    for rid in superseded:
        if rid not in known:
            raise ValueError(f"superseded run {rid} is not in the selected batches")
        later = [r for r in runs if r["benchmark_id"] == known[rid]["benchmark_id"]
                 and (r["started_at"] or "") > (known[rid]["started_at"] or "") and r["run_id"] not in superseded]
        if not later:
            raise ValueError(f"superseded run {rid} has no later run of {known[rid]['benchmark_id']}")
    by_bench: dict[str, list[dict]] = defaultdict(list)
    for run in runs:
        if run["run_id"] not in superseded:
            by_bench[run["benchmark_id"]].append(run)
    for rid in superseded:
        bench_runs = by_bench[known[rid]["benchmark_id"]]
        first_later = next(i for i, r in enumerate(bench_runs)
                           if (r["started_at"] or "") > (known[rid]["started_at"] or ""))
        if first_later >= MAX_RUNS_CONSIDERED:
            raise ValueError(f"superseded run {rid}: its replacement {bench_runs[first_later]['run_id']} is run "
                             f"{first_later + 1} of {known[rid]['benchmark_id']}, past the first "
                             f"{MAX_RUNS_CONSIDERED} that selection considers")
    chosen = {}
    for bench, bench_runs in by_bench.items():
        picked = None
        previous: Optional[Classification] = None
        previous_batch: Optional[str] = None
        for run in bench_runs[:MAX_RUNS_CONSIDERED]:
            ev = load_evidence(conn, run, worktrees)
            cls = classify(ev, oom_events, build_timeout_ms)
            if cls.tag in RECURRENCE_TAGS and previous is not None and previous.tag == cls.tag \
                    and batch_pipeline.get(previous_batch) == batch_pipeline.get(run["batch_id"]):
                # Pre-registered (plan section 6.4): the same harness failure on the rerun, with the earlier
                # stages replayed from cache, points at what the agents produced, not at the infrastructure.
                # Across pipeline versions nothing is replayed (every cache key differs), so the premise
                # fails and the rule does not apply.
                cls = Classification(NEG_HALTED, "failure recurred on rerun: " + cls.reason[:150],
                                     cls.failing_stage, tag=RECURRENCE_TAGS[cls.tag])
            picked = (ev, cls, len(bench_runs))
            previous, previous_batch = cls, run["batch_id"]
            if cls.predicted is not None:
                break
        chosen[bench] = picked
    return chosen


def describe_superseded(conn: sqlite3.Connection, batch_ids: Sequence[str], worktrees: Optional[Path],
                        oom_events: Sequence[OomEvent], superseded: dict[str, str],
                        chosen: dict[str, tuple[RunEvidence, Classification, int]],
                        build_timeout_ms: int = DEFAULT_BUILD_TIMEOUT_MS, allow_determinate: bool = False,
                        batch_pipeline: Optional[dict[str, str]] = None) -> list[dict]:
    """Classify every superseded run, so that what was set aside, and what replaced it, is reported.

    A run that selection without superseding would have counted is classified as selection would have
    (the recurrence rule included), so `would_have_counted` and the bucket show exactly what was set aside.
    The guard is per benchmark: where the outcome selection gives without superseding is determinate
    (a TP/FP/TN/FN) and superseding changes the counted run or its classification, the change is refused
    unless `allow_determinate`. Setting a determinate outcome aside is a judgement that it came from a
    pipeline error, and it must be made deliberately. This also covers superseding the first run of a
    recurrence pair, which changes how the run after it is classified.
    """
    out, refused = [], {}
    unsuperseded = select_runs(conn, batch_ids, worktrees, oom_events, build_timeout_ms,
                               batch_pipeline=batch_pipeline) if superseded else {}
    for rid, why in superseded.items():
        rows = _q(conn, "SELECT run_id, benchmark_id, status, started_at, completed_at, batch_id "
                        "FROM evaluation_runs WHERE run_id = ?", (rid,))
        if not rows:
            raise ValueError(f"superseded run {rid} is not in the database")
        ev = load_evidence(conn, rows[0], worktrees)
        would = unsuperseded.get(ev.benchmark_id)
        would_have_counted = would is not None and would[0].run_id == rid
        cls = would[1] if would_have_counted else classify(ev, oom_events, build_timeout_ms)
        counted = chosen.get(ev.benchmark_id)
        if would is not None and would[1].predicted is not None and (
                counted is None or counted[0].run_id != would[0].run_id
                or (counted[1].bucket, counted[1].tag) != (would[1].bucket, would[1].tag)):
            refused[ev.benchmark_id] = (f"{ev.benchmark_id}: {would[0].run_id[:8]} {would[1].bucket}"
                                        f"{'/' + would[1].tag if would[1].tag else ''} -> "
                                        f"{counted[0].run_id[:8] if counted else None} "
                                        f"{counted[1].bucket if counted else None}")
        out.append({"run_id": rid, "benchmark_id": ev.benchmark_id, "batch_id": ev.batch_id,
                    "superseded_because": why, "status": ev.status, "verdict": ev.verdict,
                    "would_have_counted": would_have_counted,
                    "bucket": cls.bucket, "tag": cls.tag, "predicted": cls.predicted,
                    "failing_stage": cls.failing_stage, "reason": cls.reason,
                    # the run that counts for the benchmark now; normally the later replacement
                    "counted_run": counted[0].run_id if counted else None,
                    "counted_run_is_later": bool(counted) and (counted[0].started_at or "") > (ev.started_at or ""),
                    "counted_bucket": counted[1].bucket if counted else None,
                    # what counted for the benchmark before superseding
                    "before_run": would[0].run_id if would else None,
                    "before_bucket": would[1].bucket if would else None,
                    "before_tag": would[1].tag if would else None})
    if refused and not allow_determinate:
        raise ValueError("superseding changes a determinate outcome; pass --allow-determinate-superseded "
                         "to set it aside deliberately: " + "; ".join(refused.values()))
    return out


# --------------------------------------------------------------------------
# Statistics
# --------------------------------------------------------------------------

def wilson(k: int, n: int, z: float = 1.959963984540054) -> tuple[Optional[float], Optional[float]]:
    if n == 0:
        return (None, None)
    p = k / n
    denom = 1 + z * z / n
    centre = (p + z * z / (2 * n)) / denom
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / denom
    return (max(0.0, centre - half), min(1.0, centre + half))


def newcombe_diff(k1: int, n1: int, k2: int, n2: int) -> tuple[Optional[float], Optional[float], Optional[float]]:
    """Newcombe hybrid score interval (method 10) for p1 - p2, 95%."""
    return _newcombe_z(k1, n1, k2, n2, 1.959963984540054)


def auc(scores_pos: Sequence[float], scores_neg: Sequence[float]) -> Optional[float]:
    """Mann-Whitney AUC: P(score of a success > score of a non-success), ties count 1/2."""
    if not scores_pos or not scores_neg:
        return None
    total = 0.0
    for a in scores_pos:
        for b in scores_neg:
            total += 1.0 if a > b else 0.5 if a == b else 0.0
    return total / (len(scores_pos) * len(scores_neg))


@dataclass
class Item:
    bench: str           # original benchmark id
    repo: str
    label: Optional[str]  # high / medium / low
    p_fit: Optional[float]
    stratum: str
    predicted: Optional[str]   # positive / negative / None
    bucket: str
    localized_fix: Optional[str] = None
    label_no_f3: Optional[str] = None
    old_fit: Optional[str] = None
    prior_runs: Optional[int] = None   # earlier runs of this benchmark in data/; None if unknown
    cluster: Optional[str] = None      # benchmark family, else the benchmark itself
    p_findable: Optional[float] = None
    verdict: Optional[str] = None
    flake_suspect: bool = False
    reg_passed: Optional[int] = None   # v_evaluation_verdicts.reg_test_passed
    run_id: Optional[str] = None
    subtype: Optional[str] = None      # audit sub-type of a full_success (negative_examples_subtypes.py)


def confusion(items: Iterable[Item], label_of: Callable[[Item], Optional[str]] = lambda i: i.label,
              predicted_of: Callable[[Item], Optional[str]] = lambda i: i.predicted) -> dict:
    c = Counter()
    for it in items:
        lab, pred = label_of(it), predicted_of(it)
        if pred is None or lab not in ("high", "low"):
            continue
        if lab == "high":
            c["TP" if pred == "positive" else "FN"] += 1
        else:
            c["FP" if pred == "positive" else "TN"] += 1
    return {k: c.get(k, 0) for k in ("TP", "FN", "FP", "TN")}


def rates(cm: dict) -> dict:
    tp, fn, fp, tn = cm["TP"], cm["FN"], cm["FP"], cm["TN"]
    out = {}
    for name, k, n in (("TPR", tp, tp + fn), ("FNR", fn, tp + fn), ("FPR", fp, fp + tn), ("TNR", tn, fp + tn)):
        lo, hi = wilson(k, n)
        out[name] = {"k": k, "n": n, "rate": (k / n) if n else None, "wilson95": [lo, hi]}
    tpr, fpr = out["TPR"]["rate"], out["FPR"]["rate"]
    out["LR+"] = (tpr / fpr) if (tpr is not None and fpr) else None
    tpr_lo, fpr_hi = out["TPR"]["wilson95"][0], out["FPR"]["wilson95"][1]
    out["LR+_lower_bound"] = (tpr_lo / fpr_hi) if (tpr_lo is not None and fpr_hi) else None
    out["LR+_cc0.5"] = (((tp + 0.5) / (tp + fn + 1)) / ((fp + 0.5) / (fp + tn + 1))) if (tp + fn and fp + tn) else None
    out["balanced_accuracy"] = ((tpr + out["TNR"]["rate"]) / 2) if (tpr is not None and out["TNR"]["rate"] is not None) else None
    d, lo, hi = newcombe_diff(tp, tp + fn, fp, fp + tn)
    out["success_high_minus_low"] = {"diff": d, "newcombe95": [lo, hi]}
    return out


def cluster_bootstrap(items: Sequence[Item], stat: Callable[[Sequence[Item]], Optional[float]],
                      reps: int = 2000, seed: int = 20261214) -> dict:
    """Percentile 95% interval, resampling clusters (benchmark families, else single benchmarks).

    Returns {"ci": [lo, hi], "undefined": resamples where the statistic was undefined, "reps": reps}.
    The interval is omitted when more than half of the resamples are undefined.
    """
    clusters: dict[str, list[Item]] = defaultdict(list)
    for it in items:
        clusters[it.cluster or it.bench].append(it)
    keys = sorted(clusters)
    if len(keys) < 2:
        return {"ci": [None, None], "undefined": None, "reps": 0}
    rng = random.Random(seed)
    values = []
    for _ in range(reps):
        sample = []
        for _k in keys:
            sample.extend(clusters[rng.choice(keys)])
        v = stat(sample)
        if v is not None:
            values.append(v)
    undefined = reps - len(values)
    if len(values) < reps * 0.5:
        return {"ci": [None, None], "undefined": undefined, "reps": reps}
    values.sort()
    return {"ci": [values[int(0.025 * (len(values) - 1))], values[int(0.975 * (len(values) - 1))]],
            "undefined": undefined, "reps": reps}


def _rate_stat(name: str, label_of=lambda i: i.label, predicted_of=lambda i: i.predicted):
    def stat(sample):
        return rates(confusion(sample, label_of, predicted_of))[name]["rate"]
    return stat


def _ba_stat(sample):
    return rates(confusion(sample))["balanced_accuracy"]


def _diff_stat(sample):
    return rates(confusion(sample))["success_high_minus_low"]["diff"]


def _auc_stat(sample):
    det = [i for i in sample if i.predicted is not None and i.p_fit is not None]
    return auc([i.p_fit for i in det if i.predicted == "positive"],
               [i.p_fit for i in det if i.predicted == "negative"])


def _auc_findable_stat(sample):
    det = [i for i in sample if i.predicted is not None and i.p_findable is not None]
    return auc([i.p_findable for i in det if i.predicted == "positive"],
               [i.p_findable for i in det if i.predicted == "negative"])


def success_diff(items: Sequence[Item], arm_a: Callable[[Item], bool], arm_b: Callable[[Item], bool],
                 min_n: int = 5) -> dict:
    """Success-rate difference arm_a - arm_b over determinate runs, with Newcombe 90% and 95% intervals."""
    a = [i for i in items if arm_a(i) and i.predicted is not None]
    b = [i for i in items if arm_b(i) and i.predicted is not None]
    ka, kb = sum(i.predicted == "positive" for i in a), sum(i.predicted == "positive" for i in b)
    d, lo95, hi95 = newcombe_diff(ka, len(a), kb, len(b))
    _, lo90, hi90 = _newcombe_z(ka, len(a), kb, len(b), 1.6448536269514722)
    testable = len(a) >= min_n and len(b) >= min_n
    return {"a": [ka, len(a)], "b": [kb, len(b)], "diff": d, "newcombe95": [lo95, hi95],
            "newcombe90": [lo90, hi90], "testable": testable,
            "supported_one_sided_0.05": (testable and lo90 is not None and lo90 > 0)}


def _newcombe_z(k1: int, n1: int, k2: int, n2: int, z: float):
    if n1 == 0 or n2 == 0:
        return (None, None, None)
    p1, p2 = k1 / n1, k2 / n2
    l1, u1 = wilson(k1, n1, z)
    l2, u2 = wilson(k2, n2, z)
    d = p1 - p2
    return (d, d - math.sqrt((p1 - l1) ** 2 + (u2 - p2) ** 2), d + math.sqrt((u1 - p1) ** 2 + (p2 - l2) ** 2))


PREVALENCES = (0.10, 0.25, 0.50)


def prevalence_adjusted(r: dict) -> dict:
    """PPV / NPV / accuracy at pre-registered prevalences of type-fit bugs (plan section 2.4)."""
    tpr, fpr, tnr, fnr = (r[k]["rate"] for k in ("TPR", "FPR", "TNR", "FNR"))
    out = {}
    for pi in PREVALENCES:
        if None in (tpr, fpr, tnr, fnr):
            out[str(pi)] = None
            continue
        ppv_den = tpr * pi + fpr * (1 - pi)
        npv_den = tnr * (1 - pi) + fnr * pi
        out[str(pi)] = {"PPV": (tpr * pi / ppv_den) if ppv_den else None,
                        "NPV": (tnr * (1 - pi) / npv_den) if npv_den else None,
                        "accuracy": tpr * pi + tnr * (1 - pi)}
    return out


def fpr_subset(items: Iterable[Item], keep: Callable[[Item], bool]) -> dict:
    sel = [i for i in items if keep(i) and i.predicted is not None]
    k = sum(1 for i in sel if i.predicted == "positive")
    lo, hi = wilson(k, len(sel))
    return {"k": k, "n": len(sel), "rate": (k / len(sel)) if sel else None, "wilson95": [lo, hi]}


# --------------------------------------------------------------------------
# Report
# --------------------------------------------------------------------------

def _item(orig: str, lab: dict, predicted: Optional[str], bucket: str, verdict: Optional[str] = None) -> Item:
    return Item(
        bench=orig, repo=lab.get("repo") or orig.split("-")[0], label=lab.get("label"),
        p_fit=lab.get("p_fit"), stratum=lab.get("curation_stratum", "unknown"),
        predicted=predicted, bucket=bucket, localized_fix=lab.get("localized_fix"),
        label_no_f3=lab.get("label_without_f3"), old_fit=lab.get("old_expected_fit"),
        prior_runs=None if lab.get("prior_runs") is None else int(lab["prior_runs"]),
        cluster=lab.get("cluster") or orig,
        p_findable=lab.get("p_findable"), verdict=verdict,
    )


def build_items(chosen: dict, labels: dict, idmap: dict,
                adjustments: Optional[dict] = None,
                batch_pipeline: Optional[dict[str, str]] = None) -> tuple[list[Item], list[dict]]:
    """Join runs to labels; apply the pre-registered post-batch adjustments (plan sections 6.5 and 8).

    adjustments = {"flake_suspect": [ids], "suite_failure_indeterminate": [ids]}, ids original or opaque.
    "suite_failure_patch_tests_only" lists RUN ids (plan section 11, deviation 6): v3 runs whose
    verification reset the tests to C-1 before the pre-existing suite, so a test the fix modified ran
    in its C-1 form. A listed run must be the chosen run, a suite_failure with T_reg passed; it counts
    as full_success (`negative_examples_suite_patch_tests.py` derives the list from test_executions).
    Its batch must carry the --batch-pipeline label PATCH_TESTS_ONLY_PIPELINE: earlier versions ran
    the patched tests, so a failure there is genuine.
    Every benchmark in the id map needs a label entry with a boolean in_frame, so that a benchmark
    with no run is reported as not run rather than dropped.
    """
    no_frame = sorted(meta.get("id", o) for o, meta in idmap.items()
                      if not isinstance(labels.get(meta.get("id", o), {}).get("in_frame"), bool))
    if no_frame:
        raise ValueError(f"labels lack a boolean in_frame for {len(no_frame)} benchmark(s): {no_frame[:10]}")
    adjustments = adjustments or {}
    known = set(idmap) | {meta.get("id", o) for o, meta in idmap.items()}
    unknown_keys = set(adjustments) - {"flake_suspect", "suite_failure_indeterminate",
                                       PATCH_TESTS_ONLY_KEY}
    if unknown_keys:
        raise ValueError(f"adjustments: unknown key(s) {sorted(unknown_keys)}")
    patch_only = set(adjustments.get(PATCH_TESTS_ONLY_KEY, []))
    chosen_runs = {ev.run_id: opaque for opaque, (ev, _cls, _n) in chosen.items()}
    not_chosen = sorted(patch_only - set(chosen_runs))
    if not_chosen:
        raise ValueError(f"adjustments {PATCH_TESTS_ONLY_KEY}: run id(s) not among the chosen runs {not_chosen}")
    batch_of = {ev.run_id: ev.batch_id for ev, _cls, _n in chosen.values()}
    wrong_version = sorted(r for r in patch_only
                           if (batch_pipeline or {}).get(batch_of[r]) != PATCH_TESTS_ONLY_PIPELINE)
    if wrong_version:
        raise ValueError(f"adjustments {PATCH_TESTS_ONLY_KEY}: run(s) {wrong_version} are not from a batch "
                         f"labelled {PATCH_TESTS_ONLY_PIPELINE!r} with --batch-pipeline")
    for key, ids in adjustments.items():
        if key == PATCH_TESTS_ONLY_KEY:
            continue
        unknown = sorted(set(ids) - known)
        if unknown:
            raise ValueError(f"adjustments {key}: unknown benchmark id(s) {unknown}")
    flaky = set(adjustments.get("flake_suspect", []))
    suite_ind = set(adjustments.get("suite_failure_indeterminate", []))
    items, rows = [], []
    for opaque, (ev, cls, nruns) in sorted(chosen.items()):
        orig = idmap.get(opaque, {}).get("id", opaque)
        lab = labels.get(orig, {})
        bucket, predicted, reason = cls.bucket, cls.predicted, cls.reason
        if lab.get("in_frame") is False:
            bucket, predicted = OUT_OF_FRAME, None
        elif ev.run_id in patch_only:
            if cls.tag != "suite_failure" or ev.reg_test_passed != 1:
                raise ValueError(f"adjustments {PATCH_TESTS_ONLY_KEY}: run {ev.run_id} is not a suite_failure "
                                 f"with T_reg passed (bucket {cls.bucket}, tag {cls.tag}, "
                                 f"reg_test_passed {ev.reg_test_passed})")
            if orig in suite_ind or opaque in suite_ind:
                raise ValueError(f"adjustments: {orig} is both {PATCH_TESTS_ONLY_KEY} and suite_failure_indeterminate")
            bucket, predicted = POS, "positive"
            reason = ("suite_failure whose only failing pre-existing-suite tests are tests the test patch adds "
                      "or modifies (v3 verification ran them in their C-1 form): counted as full_success")
        elif (orig in suite_ind or opaque in suite_ind) and cls.tag == "suite_failure":
            bucket, predicted = IND_SUITE_FLAKY, None
            reason = "suite_failure; the same suite tests fail at clean C-1 on recheck"
        item = _item(orig, lab, predicted, bucket, ev.verdict)
        item.flake_suspect = orig in flaky or opaque in flaky
        item.reg_passed = ev.reg_test_passed
        item.run_id = ev.run_id
        items.append(item)
        rows.append({"opaque_id": opaque, "benchmark": orig, "run_id": ev.run_id, "batch_id": ev.batch_id,
                     "runs_in_batch": nruns, "patch_tests_only_adjusted": ev.run_id in patch_only,
                     "status": ev.status, "verdict": ev.verdict, "bucket": bucket, "tag": cls.tag,
                     "predicted": predicted, "failing_stage": cls.failing_stage, "reason": reason,
                     "label": item.label, "p_fit": item.p_fit, "stratum": item.stratum,
                     "flake_suspect": item.flake_suspect,
                     "stage_reached": ev.steps[-1]["step_name"] if ev.steps else None,
                     "agent_sessions": len(ev.discarded) + sum(
                         1 for st in ev.steps if st["step_name"] in LLM_STAGES and st["success"]
                         and not st["cache_hit"]),
                     "cache_hits": [s["step_name"] for s in ev.steps if s["cache_hit"]],
                     # A flake retry that passed after a test worker crashed (an infrastructure signal the
                     # pre-registered rules do not use): listed for review in the printed report.
                     "worker_crash_retries": sum(1 for r in ev.in_stage_retries
                                                 if r["error_class"] == WORKER_CRASH_RETRY_CLASS)})
    # Benchmarks in the frame with no run in the batch: reported as not run, never imputed.
    for opaque, meta in sorted(idmap.items()):
        orig = meta.get("id", opaque)
        lab = labels.get(orig, {})
        if opaque in chosen or lab["in_frame"] is False:
            continue
        items.append(_item(orig, lab, None, NOT_RUN))
        rows.append({"opaque_id": opaque, "benchmark": orig, "run_id": None, "batch_id": None, "runs_in_batch": 0,
                     "status": None, "verdict": None, "bucket": NOT_RUN, "tag": None, "predicted": None,
                     "failing_stage": None, "reason": "no run in the selected batches",
                     "label": lab.get("label"), "p_fit": lab.get("p_fit"),
                     "stratum": lab.get("curation_stratum", "unknown"), "flake_suspect": False, "cache_hits": [],
                     "worker_crash_retries": 0})
    return items, rows


def in_matrix_frame(it: Item) -> bool:
    return it.bucket not in (OUT_OF_FRAME, NOT_RUN) and it.bench != TOY_BENCHMARK


def _bins(items: Sequence[Item], score: Callable[[Item], Optional[float]]) -> dict:
    bins = defaultdict(lambda: [0, 0])
    for i in items:
        v = score(i)
        if i.predicted is None or v is None:
            continue
        b = min(int(v * 5), 4)
        bins[b][1] += 1
        bins[b][0] += i.predicted == "positive"
    return {f"{b / 5:.1f}-{(b + 1) / 5:.1f}": {"successes": v[0], "n": v[1]} for b, v in sorted(bins.items())}


def _h1_bounds(frame: Sequence[Item]) -> dict:
    """H1 with indeterminate runs in either arm assigned best case, then worst case (plan section 2.4)."""
    def arm_hi(i: Item) -> bool:
        return i.label == "high" and i.localized_fix == "yes"

    def arm_lo(i: Item) -> bool:
        return i.label == "low" and i.localized_fix == "yes"

    def assigned(best: bool) -> list[Item]:
        out = []
        for i in frame:
            if i.predicted is None and (arm_hi(i) or arm_lo(i)):
                success = arm_hi(i) if best else arm_lo(i)
                i = replace(i, predicted="positive" if success else "negative")
            out.append(i)
        return out

    return {"best_case": success_diff(assigned(True), arm_hi, arm_lo),
            "worst_case": success_diff(assigned(False), arm_hi, arm_lo)}


def _with_prev(r: dict) -> dict:
    r["prevalence_adjusted"] = prevalence_adjusted(r)
    return r


SUBTYPES = ("leak", "bypass", "incorrect", "attributed", "unattributed")


def subtype_summary(frame: Sequence[Item]) -> dict:
    """One rule for both cells (plan section 2.5): sub-type counts of full_successes by label, the
    audited TPR (TP-attributed / (TP + FN)) and the attributed FPR (FP-typedriven / (FP + TN))."""
    det = [i for i in frame if i.predicted is not None]
    by_label: dict = {}
    for lab in ("high", "medium", "low"):
        pos = [i for i in det if i.label == lab and i.predicted == "positive"]
        c = Counter(i.subtype or "pending" for i in pos)
        by_label[lab] = {k: c.get(k, 0) for k in SUBTYPES + ("pending",)}

    def share(lab: str) -> dict:
        arm = [i for i in det if i.label == lab]
        k = sum(1 for i in arm if i.predicted == "positive" and i.subtype == "attributed")
        lo, hi = wilson(k, len(arm))
        return {"k": k, "n": len(arm), "rate": (k / len(arm)) if arm else None, "wilson95": [lo, hi],
                "pending": sum(1 for i in arm if i.predicted == "positive" and i.subtype is None)}

    return {"by_label": by_label, "audited_TPR": share("high"), "attributed_FPR": share("low")}


COVARIATES = ("prod_lines", "prod_files", "hunks", "parent_year", "coverage_targets")


def covariate_balance(frame: Sequence[Item], covariates: dict) -> dict:
    """Plan section 7.2: per label x stratum cell, medians of the covariates and the share of new tests."""
    cells: dict = defaultdict(list)
    for i in frame:
        cells[f"{i.label or 'unlabelled'} / {i.stratum}"].append(covariates.get(i.bench) or {})
    out = {}
    for cell, covs in sorted(cells.items()):
        row: dict = {"n": len(covs), "repos": len({c.get("repo") for c in covs if c.get("repo")})}
        for key in COVARIATES:
            vals = [c[key] for c in covs if c.get(key) is not None]
            row[f"median_{key}"] = statistics.median(vals) if vals else None
        known = [c["test_new"] for c in covs if c.get("test_new") is not None]
        row["share_test_new"] = (sum(known) / len(known)) if known else None
        row["test_from_test_patch"] = sum(1 for c in covs if c.get("test_source") == "test_patch")
        row["test_unknown"] = sum(1 for c in covs if c.get("test_new") is None
                                  and c.get("test_source") != "test_patch")
        out[cell] = row
    return out


def analyse(items: list[Item], covariates: Optional[dict] = None) -> dict:
    frame = [i for i in items if in_matrix_frame(i)]
    res: dict = {}
    # Primary hypothesis H1 (one-sided, alpha 0.05): locally fixable high vs locally fixable low.
    res["primary_H1_localized"] = success_diff(
        frame, lambda i: i.label == "high" and i.localized_fix == "yes",
        lambda i: i.label == "low" and i.localized_fix == "yes")
    res["primary_H1_localized_indeterminate_bounds"] = _h1_bounds(frame)
    res["secondary_H1_all"] = success_diff(frame, lambda i: i.label == "high", lambda i: i.label == "low")
    cm = confusion(frame)
    res["confusion"] = cm
    res["rates"] = _with_prev(rates(cm))
    res["cluster_bootstrap95"] = {
        "TPR": cluster_bootstrap(frame, _rate_stat("TPR")),
        "FPR": cluster_bootstrap(frame, _rate_stat("FPR")),
        "TNR": cluster_bootstrap(frame, _rate_stat("TNR")),
        "FNR": cluster_bootstrap(frame, _rate_stat("FNR")),
        "balanced_accuracy": cluster_bootstrap(frame, _ba_stat),
        "success_high_minus_low": cluster_bootstrap(frame, _diff_stat),
    }
    det = [i for i in frame if i.predicted is not None and i.p_fit is not None]
    res["auc_pfit"] = {"auc": _auc_stat(frame), "n": len(det),
                       "cluster_bootstrap95": cluster_bootstrap(frame, _auc_stat)}
    det_f = [i for i in frame if i.predicted is not None and i.p_findable is not None]
    res["auc_pfindable"] = {"auc": _auc_findable_stat(frame), "n": len(det_f),
                            "cluster_bootstrap95": cluster_bootstrap(frame, _auc_findable_stat)}
    res["co_primary"] = {
        "fpr_near_miss_by_intent_low_or_medium": fpr_subset(
            frame, lambda i: i.stratum == "negative_near_miss" and i.label in ("low", "medium")),
        "fpr_low_and_localized_fix": fpr_subset(frame, lambda i: i.label == "low" and i.localized_fix == "yes"),
    }
    res["descriptive"] = {
        "fpr_obvious_by_intent_low_or_medium": fpr_subset(
            frame, lambda i: i.stratum == "negative_obvious" and i.label in ("low", "medium")),
        "success_medium": fpr_subset(frame, lambda i: i.label == "medium"),
    }
    three = defaultdict(Counter)
    for i in frame:
        three[i.label or "unlabelled"][i.bucket] += 1
    res["outcomes_by_label"] = {k: dict(v) for k, v in sorted(three.items())}
    strat = defaultdict(Counter)
    for i in items:
        strat[i.stratum][i.label or "unlabelled"] += 1
    res["label_by_stratum"] = {k: dict(v) for k, v in sorted(strat.items())}
    res["success_by_pfit_bin"] = _bins(frame, lambda i: i.p_fit)
    res["success_by_pfindable_bin"] = _bins(frame, lambda i: i.p_findable)
    # sensitivity analyses (plan section 2.4)
    sens = {}
    sens["threshold_0.5_including_medium"] = rates(confusion(
        frame, label_of=lambda i: None if i.p_fit is None else ("high" if i.p_fit >= 0.5 else "low")))
    sens["labels_without_f3"] = rates(confusion(frame, label_of=lambda i: i.label_no_f3))
    old_map = {"good": "high", "poor": "low", "builtin_only": "low"}
    sens["labels_2026_11_22_expected_fit"] = rates(confusion(
        [i for i in frame if i.old_fit], label_of=lambda i: old_map.get(i.old_fit)))
    sens["no_prior_runs_subset"] = rates(confusion([i for i in frame if i.prior_runs == 0]))
    sens["no_prior_runs_subset"]["unknown_prior_runs_excluded"] = sum(1 for i in frame if i.prior_runs is None)
    sens["timeouts_excluded"] = rates(confusion(
        frame, predicted_of=lambda i: None if i.bucket == NEG_TIMEOUT else i.predicted))
    sens["suspect_infrastructure_as_negative"] = rates(confusion(
        frame, predicted_of=lambda i: "negative" if i.bucket in SUSPECT_BUCKETS else i.predicted))
    ind = [i for i in frame if i.predicted is None and i.label in ("high", "low")]
    best, worst = dict(cm), dict(cm)
    for i in ind:  # best case: indeterminate highs succeed, lows fail; worst case: the reverse
        if i.label == "high":
            best["TP"] += 1
            worst["FN"] += 1
        else:
            best["TN"] += 1
            worst["FP"] += 1
    sens["indeterminate_best_case"] = rates(best)
    sens["indeterminate_worst_case"] = rates(worst)
    # A suite_failure verdict does not imply the regression test passed (the view checks the suite
    # first), so reg_test_passed must be 1; suite_failure itself implies a clean final checker.
    sens["checker_clean_and_regression_test_passes"] = rates(confusion(
        frame, predicted_of=lambda i: "positive" if (i.bucket == NEG_WRONG and i.verdict == "suite_failure"
                                                     and i.reg_passed == 1) else i.predicted))
    sens["flake_suspect_excluded"] = rates(confusion(
        frame, predicted_of=lambda i: None if i.flake_suspect else i.predicted))
    loro = {}
    for repo in sorted({i.repo for i in frame}):
        loro[repo] = rates(confusion([i for i in frame if i.repo != repo]))
    sens["leave_one_repo_out"] = loro
    res["sensitivity"] = sens
    res["subtypes"] = subtype_summary(frame)
    res["covariate_balance"] = covariate_balance(frame, covariates) if covariates is not None else None
    res["counts"] = {
        "items": len(items), "frame": len(frame),
        "determinate": sum(1 for i in frame if i.predicted is not None),
        "indeterminate_by_bucket": dict(Counter(i.bucket for i in frame if i.predicted is None)),
        "indeterminate_by_stratum": {st: dict(Counter(i.bucket for i in frame
                                                      if i.predicted is None and i.stratum == st))
                                     for st in sorted({i.stratum for i in frame if i.predicted is None})},
        "out_of_frame": sum(1 for i in items if i.bucket == OUT_OF_FRAME),
        "not_run": sum(1 for i in items if i.bucket == NOT_RUN),
        "excluded_toy": sum(1 for i in items if i.bench == TOY_BENCHMARK),
        "flake_suspect": sum(1 for i in frame if i.flake_suspect),
        "clusters": len({i.cluster or i.bench for i in frame}),
    }
    return res


def _fmt_rate(r: dict) -> str:
    if r["rate"] is None:
        return f"{r['k']}/{r['n']}  n/a"
    lo, hi = r["wilson95"]
    return f"{r['k']}/{r['n']} = {r['rate']:.2f}  [{lo:.2f}, {hi:.2f}]"


def _fmt(v, digits: int = 2) -> str:
    return "n/a" if v is None else f"{v:.{digits}f}"


def _fmt_diff(d: dict) -> str:
    a, b = d["a"], d["b"]
    return (f"{a[0]}/{a[1]} vs {b[0]}/{b[1]}: diff {_fmt(d['diff'])}, Newcombe 90% [{_fmt(d['newcombe90'][0])}, "
            f"{_fmt(d['newcombe90'][1])}], 95% [{_fmt(d['newcombe95'][0])}, {_fmt(d['newcombe95'][1])}]; "
            f"testable {d['testable']}; supported (one-sided 0.05) {d['supported_one_sided_0.05']}")


def print_superseded(superseded_runs: Sequence[dict], out: Optional[Callable[[str], object]] = None) -> None:
    out = out or sys.stdout.write
    out("\n## Superseded runs (set aside; a later run replaces each)\n\n")
    if not superseded_runs:
        out("- none\n")
        return
    out("| run | benchmark | batch | would have counted | its bucket | its reason | superseded because "
        "| counted before | counted now |\n|---|---|---|---|---|---|---|---|---|\n")
    for s in superseded_runs:
        before = f"{(s['before_run'] or '')[:8]} {s['before_bucket'] or ''}" + (
            f"/{s['before_tag']}" if s["before_tag"] else "")
        counted = f"{(s['counted_run'] or '')[:8]}{'' if s['counted_run_is_later'] else ' (earlier)'} " \
                  f"{s['counted_bucket'] or ''}"
        cells = [s["run_id"][:8], s["benchmark_id"], (s["batch_id"] or "")[:8],
                 "yes" if s["would_have_counted"] else "no", s["bucket"], (s["reason"] or "")[:70],
                 s["superseded_because"][:70], before, counted]
        out("| " + " | ".join(str(c).replace("|", "/").replace("\n", " ") for c in cells) + " |\n")


def print_report(res: dict, rows: list[dict]) -> None:
    out = sys.stdout.write
    out("# Negative-examples study report\n\n")
    c = res["counts"]
    out(f"Benchmarks: {c['items']}; in matrix frame: {c['frame']} ({c['clusters']} clusters); determinate: "
        f"{c['determinate']}; out of frame: {c['out_of_frame']}; not run: {c['not_run']}; toy excluded: "
        f"{c['excluded_toy']}; flake-suspect: {c['flake_suspect']}\n"
        f"Indeterminate by bucket: {c['indeterminate_by_bucket']}\n"
        f"Indeterminate by stratum: {c['indeterminate_by_stratum']}\n\n")
    out("## Primary hypothesis H1 (locally fixable high vs low)\n\n")
    out(f"- {_fmt_diff(res['primary_H1_localized'])}\n")
    b = res["primary_H1_localized_indeterminate_bounds"]
    out(f"- indeterminates best case: {_fmt_diff(b['best_case'])}\n")
    out(f"- indeterminates worst case: {_fmt_diff(b['worst_case'])}\n")
    out(f"- secondary, all high vs low: {_fmt_diff(res['secondary_H1_all'])}\n\n")
    cm = res["confusion"]
    out("## Verdict-level confusion matrix (high vs low)\n\n")
    out("| | predicted positive | predicted negative |\n|---|---|---|\n")
    out(f"| condition positive (high) | TP {cm['TP']} | FN {cm['FN']} |\n")
    out(f"| condition negative (low) | FP {cm['FP']} | TN {cm['TN']} |\n\n")
    r = res["rates"]
    for name in ("TPR", "FNR", "FPR", "TNR"):
        bs = res["cluster_bootstrap95"][name]
        bs_txt = (f"; cluster bootstrap [{bs['ci'][0]:.2f}, {bs['ci'][1]:.2f}] ({bs['undefined']} of "
                  f"{bs['reps']} resamples undefined)") if bs["ci"][0] is not None else ""
        out(f"- {name}: {_fmt_rate(r[name])}{bs_txt}\n")
    out(f"- LR+: {_fmt(r['LR+'])} (lower bound {_fmt(r['LR+_lower_bound'])}, 0.5-corrected {_fmt(r['LR+_cc0.5'])})\n")
    out(f"- balanced accuracy: {_fmt(r['balanced_accuracy'])}\n")
    for pi, v in r["prevalence_adjusted"].items():
        if v:
            out(f"- prevalence {pi}: PPV {_fmt(v['PPV'])}, NPV {_fmt(v['NPV'])}, accuracy {_fmt(v['accuracy'])}\n")
    for key, name in (("auc_pfit", "p_fit"), ("auc_pfindable", "p_findable")):
        a = res[key]
        bs = a["cluster_bootstrap95"]
        ci = bs.get("ci") or [None, None]
        boot = (f"cluster bootstrap 95% [{_fmt(ci[0])}, {_fmt(ci[1])}], {bs['undefined']} of {bs['reps']} "
                f"resamples undefined" if ci[0] is not None else "cluster bootstrap n/a")
        out(f"- AUC({name} -> full_success): {_fmt(a['auc'])} (n={a['n']}; {boot})\n")
    st = res["subtypes"]
    out("\n## Audit sub-types of full_successes (one rule for TP and FP)\n\n")
    for lab, v in st["by_label"].items():
        out(f"- {lab}: {v}\n")
    out(f"- audited TPR (TP-attributed / (TP+FN)): {_fmt_rate(st['audited_TPR'])}; "
        f"pending {st['audited_TPR']['pending']}\n")
    out(f"- attributed FPR (FP-typedriven / (FP+TN)): {_fmt_rate(st['attributed_FPR'])}; "
        f"pending {st['attributed_FPR']['pending']}\n")
    if res.get("covariate_balance"):
        out("\n## Covariate balance (label / stratum; medians)\n\n| cell | n | repos | prod lines | prod files | "
            "hunks | parent year | coverage targets | new test | test_patch / unknown |\n"
            "|---|---|---|---|---|---|---|---|---|---|\n")
        for cell, v in res["covariate_balance"].items():
            out(f"| {cell} | {v['n']} | {v['repos']} | {v['median_prod_lines']} | {v['median_prod_files']} | "
                f"{v['median_hunks']} | {v['median_parent_year']} | {v['median_coverage_targets']} | "
                f"{_fmt(v['share_test_new'])} | {v['test_from_test_patch']} / {v['test_unknown']} |\n")
    out("\n## Co-primary FPR endpoints\n\n")
    for k, v in res["co_primary"].items():
        out(f"- {k}: {_fmt_rate(v)}\n")
    for k, v in res["descriptive"].items():
        out(f"- (descriptive) {k}: {_fmt_rate(v)}\n")
    out("\n## Outcomes by label\n\n")
    for k, v in res["outcomes_by_label"].items():
        out(f"- {k}: {v}\n")
    out("\n## Label by curation stratum\n\n")
    for k, v in res["label_by_stratum"].items():
        out(f"- {k}: {v}\n")
    for key, name in (("success_by_pfit_bin", "p_fit"), ("success_by_pfindable_bin", "p_findable")):
        out(f"\n## Success by {name} bin\n\n")
        for k, v in res[key].items():
            out(f"- {k}: {v['successes']}/{v['n']}\n")
    out("\n## Sensitivity analyses (TPR / FPR)\n\n")
    for k, v in res["sensitivity"].items():
        if k == "leave_one_repo_out":
            for repo, rv in v.items():
                out(f"- leave out {repo}: TPR {_fmt_rate(rv['TPR'])}; FPR {_fmt_rate(rv['FPR'])}\n")
        else:
            out(f"- {k}: TPR {_fmt_rate(v['TPR'])}; FPR {_fmt_rate(v['FPR'])}\n")
    out("\n## Per-run classification\n\n| benchmark | label | p_fit | stratum | bucket | verdict | reason |\n"
        "|---|---|---|---|---|---|---|\n")
    for row in sorted(rows, key=lambda x: (x["label"] or "", x["benchmark"])):
        reason = (row["reason"] or "").replace("|", "/").replace("\n", " ")[:90]
        out(f"| {row['benchmark']} | {row['label']} | {row['p_fit']} | {row['stratum']} | {row['bucket']} | "
            f"{row['verdict']} | {reason} |\n")
    crashed = [row for row in rows if row.get("worker_crash_retries")]
    out("\n## Runs with a crashed test worker whose flake retry passed (review)\n\n")
    for row in sorted(crashed, key=lambda x: x["benchmark"]):
        out(f"- {row['benchmark']} (run {row['run_id']}): {row['worker_crash_retries']} row(s); "
            f"bucket {row['bucket']}\n")
    if not crashed:
        out("- none\n")


def load_oom_events(paths: Sequence[Path]) -> list[OomEvent]:
    """Parse `docker events --format '{{json .}}'` lines; also accepts '<unix time> <name> oom' lines.

    Any other non-empty line is an error: a line in an unexpected format would otherwise be
    skipped silently, dropping OOM evidence."""
    events = []
    unparsed: list[str] = []
    for path in paths:
        if not path.is_file():
            # A silently skipped log would drop all OOM evidence.
            raise SystemExit(f"--oom-log {path} does not exist")
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line:
                continue
            if line.startswith("{"):
                try:
                    obj = json.loads(line)
                except ValueError:
                    unparsed.append(f"{path}: {line[:120]}")
                    continue
                if (obj.get("Action") or obj.get("status")) != "oom":
                    continue
                if obj.get("timeNano"):
                    t = datetime.fromtimestamp(int(obj["timeNano"]) / 1e9, tz=timezone.utc)
                elif obj.get("time"):
                    t = datetime.fromtimestamp(int(obj["time"]), tz=timezone.utc)
                else:
                    unparsed.append(f"{path}: {line[:120]}")
                    continue
                attrs = (obj.get("Actor") or {}).get("Attributes") or {}
                if "lltas.kind" not in attrs and not str(attrs.get("name", "")).startswith("lltas-"):
                    continue  # not a pipeline container
                events.append(OomEvent(t, attrs.get("lltas.run_id") or None))
            else:
                parts = line.split()
                if len(parts) >= 2 and parts[0].isdigit():
                    if parts[1].startswith("lltas-"):
                        events.append(OomEvent(datetime.fromtimestamp(int(parts[0]), tz=timezone.utc)))
                else:
                    unparsed.append(f"{path}: {line[:120]}")
    if unparsed:
        raise SystemExit(f"{len(unparsed)} OOM log line(s) in an unexpected format, e.g. {unparsed[0]}")
    return events


def parse_batch_pipeline(specs: Sequence[str], batch_ids: Sequence[str]) -> dict[str, str]:
    out: dict[str, str] = {}
    for spec in specs:
        bid, sep, label = spec.partition("=")
        bid, label = bid.strip(), label.strip()
        if not sep or not bid or not label:
            raise SystemExit(f"--batch-pipeline {spec!r}: expected BATCH_ID=LABEL")
        if bid not in batch_ids:
            raise SystemExit(f"--batch-pipeline {spec!r}: {bid} is not in --batch-ids")
        if bid in out:
            raise SystemExit(f"--batch-pipeline: {bid} given twice")
        out[bid] = label
    missing = [b for b in batch_ids if b not in out]
    if out and missing:
        # an unlabelled batch would silently form its own version and lose (or gain) recurrence pairs
        raise SystemExit(f"--batch-pipeline: label every batch once any is labelled; missing {missing}")
    return out


def check_batch_pipeline(conn: sqlite3.Connection, batch_ids: Sequence[str], batch_pipeline: dict[str, str]) -> None:
    """Only the origin/main pipeline writes an `abstraction` step by default. Batches that differ in that
    must carry different --batch-pipeline labels, or the recurrence rule would treat them as one version."""
    if not batch_ids:
        return
    placeholders = ",".join("?" for _ in batch_ids)
    with_abstraction = {r["batch_id"] for r in _q(
        conn, f"SELECT DISTINCT r.batch_id FROM evaluation_runs r JOIN step_trajectories s ON s.run_id = r.run_id "
              f"WHERE s.step_name = 'abstraction' AND r.batch_id IN ({placeholders})", tuple(batch_ids))}
    with_runs = {r["batch_id"] for r in _q(
        conn, f"SELECT DISTINCT batch_id FROM evaluation_runs WHERE batch_id IN ({placeholders})", tuple(batch_ids))}
    without = with_runs - with_abstraction
    if not (with_abstraction and without):
        return
    if not batch_pipeline:
        raise SystemExit(f"batches {sorted(with_abstraction)} have abstraction steps and "
                         f"{sorted(without)} do not: give --batch-pipeline for every batch")
    shared = {batch_pipeline[b] for b in with_abstraction} & {batch_pipeline[b] for b in without}
    if shared:
        raise SystemExit(f"--batch-pipeline label(s) {sorted(shared)} cover batches with abstraction steps "
                         f"and batches without: they are different pipeline versions")


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--db", required=True)
    ap.add_argument("--batch-ids", required=True, help="comma-separated batch ids")
    ap.add_argument("--labels", required=True)
    ap.add_argument("--idmap", required=True)
    ap.add_argument("--oom-log", action="append", default=[], help="docker events log (repeatable)")
    ap.add_argument("--adjustments", help="post-batch adjustments JSON (flake_suspect, suite_failure_indeterminate, suite_failure_patch_tests_only)")
    ap.add_argument("--build-timeout-ms", type=int, default=DEFAULT_BUILD_TIMEOUT_MS)
    ap.add_argument("--worktrees", default=".worktrees")
    ap.add_argument("--subtypes", help="output of negative_examples_subtypes.py (after the audit)")
    ap.add_argument("--covariates", help="the audit's --json-out; its covariates give the section 7.2 table")
    ap.add_argument("--superseded", help="JSON object run_id -> reason: runs replaced by a later run "
                                         "(pipeline-error runs rerun on the new pipeline)")
    ap.add_argument("--allow-determinate-superseded", action="store_true",
                    help="allow superseding runs whose own classification is determinate")
    ap.add_argument("--batch-pipeline", action="append", default=[], metavar="BATCH_ID=LABEL",
                    help="pipeline version of a batch (repeatable); the plan 6.4 recurrence rule only pairs runs "
                         "of the same version. Unlisted batches share one version.")
    ap.add_argument("--json-out")
    args = ap.parse_args(argv)
    if not Path(args.worktrees).is_dir():
        # Without run_<id>/incomplete_summary.json every halt would be classified as a crash.
        raise SystemExit(f"--worktrees {args.worktrees} is not a directory")
    conn = sqlite3.connect(f"file:{Path(args.db).resolve()}?mode=ro", uri=True)
    try:
        batch_ids = [b.strip() for b in args.batch_ids.split(",") if b.strip()]
        oom = load_oom_events([Path(p) for p in args.oom_log])
        superseded = load_superseded(Path(args.superseded)) if args.superseded else {}
        batch_pipeline = parse_batch_pipeline(args.batch_pipeline, batch_ids)
        check_batch_pipeline(conn, batch_ids, batch_pipeline)
        try:
            chosen = select_runs(conn, batch_ids, Path(args.worktrees), oom, args.build_timeout_ms, superseded,
                                 batch_pipeline)
            superseded_runs = describe_superseded(conn, batch_ids, Path(args.worktrees), oom, superseded, chosen,
                                                  args.build_timeout_ms, args.allow_determinate_superseded,
                                                  batch_pipeline)
        except ValueError as e:
            raise SystemExit(f"run selection: {e}")
    finally:
        conn.close()
    labels = json.loads(Path(args.labels).read_text(encoding="utf-8"))
    idmap = json.loads(Path(args.idmap).read_text(encoding="utf-8"))
    adjustments = json.loads(Path(args.adjustments).read_text(encoding="utf-8")) if args.adjustments else None
    try:
        items, rows = build_items(chosen, labels, idmap, adjustments, batch_pipeline)
    except ValueError as e:
        raise SystemExit(f"adjustments: {e}")
    if args.subtypes:
        subtypes = json.loads(Path(args.subtypes).read_text(encoding="utf-8"))["subtypes"]
        for it, row in zip(items, rows):
            it.subtype = (subtypes.get(it.run_id) or {}).get("subtype") if it.run_id else None
            row["subtype"] = it.subtype
    covariates = (json.loads(Path(args.covariates).read_text(encoding="utf-8"))["covariates"]
                  if args.covariates else None)
    res = analyse(items, covariates)
    selection = {"batch_ids": batch_ids, "batch_pipeline": batch_pipeline,
                 "superseded_file": args.superseded, "allow_determinate_superseded": args.allow_determinate_superseded}
    print_report(res, rows)
    print_superseded(superseded_runs)
    sys.stdout.write(f"\nSelection settings: {json.dumps(selection)}\n")
    if args.json_out:
        Path(args.json_out).write_text(json.dumps({"result": res, "runs": rows, "superseded": superseded_runs,
                                                   "selection": selection},
                                                  indent=1, default=str), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
