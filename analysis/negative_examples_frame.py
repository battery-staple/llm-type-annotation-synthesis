#!/usr/bin/env python3
"""Negative-examples study: fix the sample frame from the screening run (plan sections 2.1, 6.1).

For every benchmark of the id map, the latest screening run among --batch-ids (list a re-screen
batch after the screening batch, so its runs override) decides:

* `stopped_after_triage`: in the frame;
* `unsupported`: out of the frame, with the preflight check and reason code;
* `failed` whose incomplete summary is a triage discard (`finishDiscarded`): out of the frame,
  with the discarding step's diagnostics;
* anything else (a halt, a crash, a run still marked running, no run): undecided.

Flake-rule drops (plan section 4) and the toy benchmark are out of the frame whatever their
screening outcome.

An undecided benchmark leaves the frame only through --exclusions, a JSON object mapping its
original id to {"reason": str, "evidence_runs": [run ids], "deterministic_by_construction": bool
(optional)}: a failure before a triage verdict that does not depend on the pipeline's decisions and
was shown to be deterministic (plan section 6.1). Each entry must name an undecided benchmark that
is neither the toy nor a flake drop and whose latest screening run has status `failed`. Its
evidence must include that latest run, so an exclusion cannot outlive a re-screen. Every evidence
run must be a `failed` run of the same benchmark that has no successful triage step and whose last
recorded step (highest step number, then attempt) is a failed ingestion, preflight or triage step,
not replayed from the cache. Its failure must be shown positively not to be a discard, because a
discard and a crash look alike in step_trajectories:

* the last step row is still open (`completed_at` NULL: an exception escaped the stage);
* a retry event for that step has `will_retry = 0` (transient retries exhausted); or
* its incomplete_summary.json under --worktrees holds a message that is not a discard (a halt).

A summary holding a discard message refuses the run, and --worktrees must be a directory. There
must be at least two evidence runs from at least two batches (the screening and a cache-disabled
re-screen; the batch config is not checked) unless the entry sets deterministic_by_construction
(e.g. a file missing from the registry). Duplicate ids in the file are refused. Every evidence run
gets the OOM checks (exit 137 without a timeout, an OOM event with its run id or inside its time
window), and unless the entry is deterministic_by_construction at least one evidence run must have
started at or after the OOM log's start; any hit makes the exclusion suspect.

A discard or unsupported verdict is *suspect* when it may be an out-of-memory artefact (plan
section 6.1): a subprocess of the run exited 137 without timing out, a pipeline container's OOM
event carries the run's id or (unattributed) falls inside the run's time window, the run
started before the OOM log did (--oom-log-start; stricter than "recorded before", since part of
the run was unmonitored), or the verdict was replayed from the cache (the producing run's OOM
evidence is not checked). Suspect runs must be re-screened with the cache disabled.

frame.json is written only when no benchmark is undecided and no verdict is suspect; otherwise
the script lists them and exits 3. The table of every decision is always written to --out-table.

prior_runs.json counts, per original id, the evaluation runs of the same fix commit that started
before --cutoff, the screening start (the pipeline's earlier development runs).

Stdlib only. Reads the DB read-only: run it only when no pipeline process runs.

  python3 -m analysis.negative_examples_frame --db data/pipeline.db --batch-ids SCREEN[,RESCREEN] \\
      --idmap docs/negative_examples/id_map.json --worktrees .worktrees \\
      --oom-log logs/negatives-2026-12-14/docker-oom-events.jsonl \\
      --oom-log logs/negatives-2026-12-14/docker-oom-events.log --oom-log-start 2026-12-14T05:44:52Z \\
      --cutoff 2026-12-14T05:43:13Z --flake-drops ID1,ID2,ID3 \\
      --exclusions docs/negative_examples/frame_exclusions.json --out-frame docs/negative_examples/frame.json \\
      --out-prior-runs docs/negative_examples/prior_runs.json --out-table logs/negatives-2026-12-14/frame_table.json
"""

from __future__ import annotations

import argparse
import json
import sqlite3
from datetime import datetime, timezone
from pathlib import Path
from typing import Mapping, Optional, Sequence

from analysis.negative_examples_report import OomEvent, _parse_ts, load_oom_events

TOY_BENCHMARK = "synthetic-id-swap"
IN_FRAME_STATUS = "stopped_after_triage"
# PipelineOrchestrator.finishDiscarded messages (incomplete_summary.json "message")
DISCARD_MESSAGES = ("triage discarded the sample", "automated triage discarded the sample",
                    "triage preconditions failed during ingestion")
DISCARD_PREFIXES = ("merge commit (",)
EXIT_OOM = 137
PRE_VERDICT_STEPS = ("ingestion", "preflight", "triage")


def _summary_message(worktrees: Optional[Path], run_id: str) -> Optional[str]:
    if worktrees is None:
        return None
    path = worktrees / f"run_{run_id}" / "incomplete_summary.json"
    if not path.is_file():
        return None
    try:
        return str(json.loads(path.read_text(encoding="utf-8")).get("message") or "")
    except ValueError:
        return None


def is_discard_message(message: Optional[str]) -> bool:
    return message is not None and (message in DISCARD_MESSAGES or message.startswith(DISCARD_PREFIXES))


def _first_line(text: Optional[str], limit: int = 240) -> str:
    line = (text or "").strip().split("\n", 1)[0]
    return line if len(line) <= limit else line[:limit] + "..."


def decide(run: Optional[dict], summary_message: Optional[str], preflight: Optional[dict],
           failed_step: Optional[dict]) -> tuple[Optional[bool], str, str]:
    """(in_frame, outcome, reason) of one benchmark's latest screening run."""
    if run is None:
        return None, "no_run", "no screening run"
    status = run["status"]
    if status == IN_FRAME_STATUS:
        return True, "passed", "passed screening (preflight P1-P8 and triage)"
    if status == "unsupported":
        if preflight is not None:
            return False, "unsupported", (f"preflight {preflight.get('failed_check') or '?'} "
                                          f"{preflight.get('reason_code') or '?'}: {_first_line(preflight.get('message'))}")
        return False, "unsupported", f"preflight unsupported: {_first_line(summary_message)}"
    if status == "failed" and is_discard_message(summary_message):
        step = f"{failed_step['step_name']}: {_first_line(failed_step.get('compiler_diagnostics'))}" if failed_step else ""
        return False, "discarded", f"{summary_message}" + (f" ({step})" if step else "")
    return None, "undecided", f"status {status}: {_first_line(summary_message) or 'no incomplete summary'}"


def oom_suspicion(run: dict, exit137: bool, events: Sequence[OomEvent], log_start: Optional[datetime],
                  cache_hit: bool = False) -> list[str]:
    """Why a discard or unsupported verdict may be an OOM artefact (empty: not suspect)."""
    why = []
    if cache_hit:
        why.append("the verdict was replayed from the cache")
    if exit137:
        why.append("a subprocess exited 137 without timing out")
    start, end = _parse_ts(run.get("started_at")), _parse_ts(run.get("completed_at"))
    for e in events:
        if e.run_id == run["run_id"]:
            why.append(f"OOM event with this run id at {e.time.isoformat()}")
        elif e.run_id is None and start is not None and end is not None and start <= e.time <= end:
            why.append(f"unattributed OOM event inside the run window at {e.time.isoformat()}")
    if log_start is not None and (start is None or start < log_start):
        why.append("the run started before the OOM log did")
    return why


def _failed_step(conn: sqlite3.Connection, run_id: str) -> Optional[dict]:
    row = conn.execute("SELECT step_name, compiler_diagnostics, cache_hit FROM step_trajectories "
                       "WHERE run_id = ? AND success = 0 ORDER BY step_number DESC, attempt_number DESC "
                       "LIMIT 1", (run_id,)).fetchone()
    return dict(row) if row else None


def _last_step(conn: sqlite3.Connection, run_id: str) -> Optional[dict]:
    row = conn.execute("SELECT step_id, step_name, success, cache_hit, completed_at FROM step_trajectories "
                       "WHERE run_id = ? ORDER BY step_number DESC, attempt_number DESC LIMIT 1",
                       (run_id,)).fetchone()
    return dict(row) if row else None


def _exit137(conn: sqlite3.Connection, run_id: str) -> bool:
    return conn.execute("SELECT 1 FROM subprocess_metrics WHERE run_id = ? AND exit_code = ? "
                        "AND timed_out = 0 LIMIT 1", (run_id, EXIT_OOM)).fetchone() is not None


def check_exclusion(conn: sqlite3.Connection, orig: str, ex: object, opaque: str, out_already: bool,
                    worktrees: Optional[Path], events: Sequence[OomEvent],
                    log_start: Optional[datetime]) -> list[str]:
    """Validate one exclusion's evidence (SystemExit if invalid); return its OOM warnings."""
    if worktrees is None or not worktrees.is_dir():
        raise SystemExit(f"exclusion for {orig}: --worktrees {worktrees} is not a directory, so discards "
                         f"cannot be recognised")
    if out_already:
        raise SystemExit(f"exclusion for {orig}, which is already out of the frame (toy or flake drop)")
    if not isinstance(ex, dict) or not isinstance(ex.get("reason"), str) or not ex["reason"].strip() \
            or not isinstance(ex.get("evidence_runs"), list) or not ex["evidence_runs"] \
            or not all(isinstance(e, str) for e in ex["evidence_runs"]) \
            or not isinstance(ex.get("deterministic_by_construction", False), bool) \
            or set(ex) - {"reason", "evidence_runs", "deterministic_by_construction"}:
        raise SystemExit(f"exclusion for {orig} needs a string reason, a non-empty list of evidence run ids, "
                         f"an optional boolean deterministic_by_construction, and no other keys")
    batches, warnings, monitored = set(), [], False
    for rid in sorted(set(ex["evidence_runs"])):
        row = conn.execute("SELECT run_id, benchmark_id, status, batch_id, started_at, completed_at "
                           "FROM evaluation_runs WHERE run_id = ?", (rid,)).fetchone()
        where = f"exclusion for {orig}: evidence run {rid}"
        if row is None:
            raise SystemExit(f"{where} does not exist")
        if row["benchmark_id"] != opaque:
            raise SystemExit(f"{where} belongs to benchmark {row['benchmark_id']}, not {opaque}")
        if row["status"] != "failed":
            raise SystemExit(f"{where} has status {row['status']}, not failed")
        summary = _summary_message(worktrees, rid)
        if is_discard_message(summary):
            raise SystemExit(f"{where} is a triage discard")
        if conn.execute("SELECT 1 FROM step_trajectories WHERE run_id = ? AND step_name = 'triage' "
                        "AND success = 1 LIMIT 1", (rid,)).fetchone() is not None:
            raise SystemExit(f"{where} passed triage")
        last = _last_step(conn, rid)
        if last is None or last["success"] != 0 or last["step_name"] not in PRE_VERDICT_STEPS:
            raise SystemExit(f"{where} did not end in a failed {'/'.join(PRE_VERDICT_STEPS)} step")
        if last["cache_hit"]:
            raise SystemExit(f"{where} ended in a step replayed from the cache (only discards are cached)")
        crashed = last["completed_at"] is None
        exhausted = conn.execute("SELECT 1 FROM retry_events WHERE step_id = ? AND will_retry = 0 LIMIT 1",
                                 (last["step_id"],)).fetchone() is not None
        halted = bool(summary)
        if not (crashed or exhausted or halted):
            raise SystemExit(f"{where} has no positive evidence of a non-discard failure (an open step row, an "
                             f"exhausted retry, or a halt summary)")
        batches.add(row["batch_id"])
        start = _parse_ts(row["started_at"])
        monitored |= log_start is not None and start is not None and start >= log_start
        warnings += [f"evidence run {rid}: {w}" for w in oom_suspicion(dict(row), _exit137(conn, rid), events, None)]
    if len(batches) < 2 and not ex.get("deterministic_by_construction"):
        raise SystemExit(f"exclusion for {orig} needs evidence runs from two batches (screening and a "
                         f"cache-disabled re-screen) unless it is deterministic_by_construction")
    if not monitored and not ex.get("deterministic_by_construction"):
        warnings.append("no evidence run started after the OOM log did")
    return warnings


def build(conn: sqlite3.Connection, batch_ids: Sequence[str], idmap: dict, worktrees: Optional[Path],
          events: Sequence[OomEvent], log_start: Optional[datetime], flake_drops: Sequence[str],
          cutoff: str, exclusions: Optional[Mapping[str, dict]] = None) -> tuple[dict, dict, list[dict]]:
    """(frame, prior_runs, table)."""
    exclusions = dict(exclusions or {})
    conn.row_factory = sqlite3.Row
    ph = ",".join("?" for _ in batch_ids)
    order = {b: i for i, b in enumerate(batch_ids)}
    latest: dict[str, dict] = {}
    for r in conn.execute(f"SELECT run_id, benchmark_id, status, started_at, completed_at, batch_id "
                          f"FROM evaluation_runs WHERE batch_id IN ({ph})", list(batch_ids)):
        r = dict(r)
        key = (order[r["batch_id"]], _parse_ts(r["started_at"]) or datetime.min.replace(tzinfo=timezone.utc),
               r["run_id"])
        cur = latest.get(r["benchmark_id"])
        if cur is None or key > cur["_key"]:
            latest[r["benchmark_id"]] = {**r, "_key": key}
    unknown_drops = set(flake_drops) - {m["id"] for m in idmap.values()}
    if unknown_drops:
        raise SystemExit(f"flake drops not in the id map: {sorted(unknown_drops)}")
    unknown_exclusions = set(exclusions) - {m["id"] for m in idmap.values()}
    if unknown_exclusions:
        raise SystemExit(f"exclusions not in the id map: {sorted(unknown_exclusions)}")
    opaque_of = {m["id"]: o for o, m in idmap.items()}
    exclusion_oom = {orig: check_exclusion(conn, orig, ex, opaque_of[orig],
                                           orig == TOY_BENCHMARK or orig in flake_drops, worktrees, events,
                                           log_start)
                     for orig, ex in exclusions.items()}
    frame, table = {}, []
    for opaque, meta in sorted(idmap.items(), key=lambda kv: kv[1]["id"]):
        orig = meta["id"]
        run = latest.get(opaque)
        preflight = failed_step = None
        exit137 = cache_hit = False
        message = None
        if run is not None:
            rid = run["run_id"]
            message = _summary_message(worktrees, rid)
            row = conn.execute("SELECT failed_check, reason_code, message, cache_hit FROM preflight_results "
                               "WHERE run_id = ? ORDER BY created_at DESC LIMIT 1", (rid,)).fetchone()
            preflight = dict(row) if row else None
            failed_step = _failed_step(conn, rid)
            exit137 = _exit137(conn, rid)
        in_frame, outcome, reason = decide(run, message, preflight, failed_step)
        if outcome == "unsupported":
            cache_hit = bool(preflight and preflight.get("cache_hit"))
        elif outcome == "discarded":
            cache_hit = bool(failed_step and failed_step.get("cache_hit"))
        suspect = (oom_suspicion(run, exit137, events, log_start, cache_hit)
                   if outcome in ("unsupported", "discarded") else [])
        evidence_runs = None
        if orig in exclusions:
            ex = exclusions[orig]
            if outcome != "undecided" or run["status"] != "failed":
                raise SystemExit(f"exclusion for {orig}, whose screening outcome is {outcome} "
                                 f"(status {run['status'] if run else None}), not an undecided failure")
            if run["run_id"] not in ex["evidence_runs"]:
                raise SystemExit(f"exclusion for {orig} does not cite its latest screening run {run['run_id']}")
            in_frame, outcome, evidence_runs = False, "excluded", sorted(set(ex["evidence_runs"]))
            reason = (f"deterministic failure at {_last_step(conn, run['run_id'])['step_name']}, before a "
                      f"triage verdict: {ex['reason'].strip()}")
            suspect = exclusion_oom[orig]
        if orig == TOY_BENCHMARK:
            in_frame, reason = False, f"toy benchmark, reported separately (screening: {outcome})"
            suspect = []
        elif orig in flake_drops:
            in_frame, reason = False, f"flake-rule drop, plan section 4 (screening: {outcome})"
            suspect = []
        frame[orig] = {"in_frame": in_frame, "reason": reason}
        table.append({"id": orig, "opaque_id": opaque, "kind": meta.get("kind"),
                      "run_id": run["run_id"] if run else None, "batch_id": run["batch_id"] if run else None,
                      "status": run["status"] if run else None, "outcome": outcome, "in_frame": in_frame,
                      "reason": reason, "oom_suspect": suspect, "evidence_runs": evidence_runs})
    prior = {}
    limit = _parse_ts(cutoff)
    for opaque, meta in idmap.items():
        commit = meta.get("commit")
        if not commit:
            prior[meta["id"]] = None
            continue
        starts = [_parse_ts(r[0]) for r in conn.execute(
            "SELECT started_at FROM evaluation_runs WHERE commit_hash = ?", (commit,))]
        prior[meta["id"]] = sum(1 for t in starts if t is not None and t < limit)
    return frame, prior, table


def _no_duplicates(pairs: list) -> dict:
    keys = [k for k, _ in pairs]
    dupes = sorted({k for k in keys if keys.count(k) > 1})
    if dupes:
        raise SystemExit(f"duplicate keys in the exclusions file: {dupes}")
    return dict(pairs)


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--db", required=True)
    ap.add_argument("--batch-ids", required=True, help="screening batch first, then any re-screen batches")
    ap.add_argument("--idmap", required=True)
    ap.add_argument("--worktrees", default=".worktrees")
    ap.add_argument("--oom-log", action="append", default=[], help="docker events log (repeatable)")
    ap.add_argument("--oom-log-start", required=True,
                    help="UTC time the OOM log started; verdicts of runs that started earlier are suspect")
    ap.add_argument("--flake-drops", default="", help="comma-separated original ids")
    ap.add_argument("--exclusions", help="JSON file: original id -> {reason, evidence_runs} (undecided only)")
    ap.add_argument("--cutoff", required=True,
                    help="the screening start (UTC): prior runs are those that started before it")
    ap.add_argument("--out-frame", required=True)
    ap.add_argument("--out-prior-runs", required=True)
    ap.add_argument("--out-table", required=True)
    args = ap.parse_args(argv)
    if not args.oom_log:
        raise SystemExit("at least one --oom-log is required (plan section 6.1)")
    events = load_oom_events([Path(p) for p in args.oom_log])
    log_start = _parse_ts(args.oom_log_start)
    if log_start is None or _parse_ts(args.cutoff) is None:
        raise SystemExit("--oom-log-start and --cutoff must be UTC ISO-8601 times")
    idmap = json.loads(Path(args.idmap).read_text(encoding="utf-8"))
    exclusions = (json.loads(Path(args.exclusions).read_text(encoding="utf-8"), object_pairs_hook=_no_duplicates)
                  if args.exclusions else {})
    if not isinstance(exclusions, dict):
        raise SystemExit("--exclusions must hold a JSON object")
    conn = sqlite3.connect(f"file:{Path(args.db).resolve()}?mode=ro", uri=True)
    try:
        frame, prior, table = build(conn, [b.strip() for b in args.batch_ids.split(",") if b.strip()], idmap,
                                    Path(args.worktrees), events, log_start,
                                    [d.strip() for d in args.flake_drops.split(",") if d.strip()], args.cutoff,
                                    exclusions)
    finally:
        conn.close()
    Path(args.out_table).write_text(json.dumps(table, indent=1), encoding="utf-8")
    undecided = [t for t in table if t["in_frame"] is None]
    suspect = [t for t in table if t["oom_suspect"]]
    counts = {"in_frame": sum(1 for v in frame.values() if v["in_frame"] is True),
              "out_of_frame": sum(1 for v in frame.values() if v["in_frame"] is False),
              "undecided": len(undecided), "oom_suspect": len(suspect)}
    print(json.dumps(counts, indent=1))
    for t in undecided:
        print(f"UNDECIDED {t['id']} ({t['run_id']}): {t['reason']}")
    for t in suspect:
        print(f"SUSPECT {t['id']} ({t['run_id']}): {'; '.join(t['oom_suspect'])}")
    if undecided or suspect:
        print("frame.json not written: re-screen the runs above first")
        return 3
    Path(args.out_frame).write_text(json.dumps(frame, indent=1, sort_keys=True), encoding="utf-8")
    Path(args.out_prior_runs).write_text(json.dumps(prior, indent=1, sort_keys=True), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
