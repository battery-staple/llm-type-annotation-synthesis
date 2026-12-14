#!/usr/bin/env python3
"""Tests for analysis/negative_examples_frame.py.

Run from the repository root: python3 -m unittest analysis.test_negative_examples_frame
"""

from __future__ import annotations

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

from analysis import negative_examples_frame as fr

IDMAP = {
    "a-b1": {"id": "pass-1", "kind": "original", "commit": "c1"},
    "a-b2": {"id": "unsup-2", "kind": "original", "commit": "c2"},
    "a-b3": {"id": "disc-3", "kind": "candidate", "commit": "c3"},
    "a-b4": {"id": "halt-4", "kind": "candidate", "commit": "c4"},
    "a-b5": {"id": "oom-5", "kind": "candidate", "commit": "c5"},
    "a-b6": {"id": "flaky-6", "kind": "candidate", "commit": "c6"},
    "synthetic-b7": {"id": "synthetic-id-swap", "kind": "original", "commit": "c7"},
    "a-b8": {"id": "early-8", "kind": "original", "commit": "c8"},
    "a-b9": {"id": "cached-9", "kind": "candidate", "commit": "c9"},
    "a-b10": {"id": "cachedpf-10", "kind": "candidate", "commit": "c10"},
}
CUTOFF = "2026-12-14T05:43:13Z"


def make_db(path: Path) -> None:
    conn = sqlite3.connect(path)
    conn.executescript("""
        CREATE TABLE evaluation_runs (run_id TEXT, benchmark_id TEXT, commit_hash TEXT, status TEXT,
            started_at TEXT, completed_at TEXT, batch_id TEXT);
        CREATE TABLE preflight_results (run_id TEXT, failed_check TEXT, reason_code TEXT, message TEXT, created_at TEXT,
            cache_hit INT DEFAULT 0);
        CREATE TABLE step_trajectories (run_id TEXT, step_name TEXT, success INT, step_number INT,
            attempt_number INT, compiler_diagnostics TEXT, cache_hit INT DEFAULT 0);
        CREATE TABLE subprocess_metrics (run_id TEXT, exit_code INT, timed_out INT);
    """)
    runs = [
        ("r1", "a-b1", "c1", "stopped_after_triage", "2026-12-14T06:00:00Z", "2026-12-14T06:10:00Z", "S"),
        ("r2", "a-b2", "c2", "unsupported", "2026-12-14T06:00:00Z", "2026-12-14T06:05:00Z", "S"),
        ("r3", "a-b3", "c3", "failed", "2026-12-14T06:00:00Z", "2026-12-14T06:20:00Z", "S"),
        ("r4", "a-b4", "c4", "failed", "2026-12-14T06:00:00Z", "2026-12-14T06:20:00Z", "S"),
        ("r5", "a-b5", "c5", "failed", "2026-12-14T06:30:00Z", "2026-12-14T06:40:00Z", "S"),
        ("r6", "a-b6", "c6", "stopped_after_triage", "2026-12-14T06:00:00Z", "2026-12-14T06:10:00Z", "S"),
        ("r7", "synthetic-b7", "c7", "stopped_after_triage", "2026-12-14T06:00:00Z", "2026-12-14T06:10:00Z", "S"),
        ("r8", "a-b8", "c8", "failed", "2026-12-14T05:43:13Z", "2026-12-14T05:50:00Z", "S"),
        ("r9", "a-b9", "c9", "failed", "2026-12-14T06:00:00Z", "2026-12-14T06:01:00Z", "S"),
        ("r10", "a-b10", "c10", "unsupported", "2026-12-14T06:00:00Z", "2026-12-14T06:01:00Z", "S"),
        # development runs before the study, and a run of another batch that is not considered
        ("p1", "pass-1", "c1", "success", "2026-11-02T10:00:00Z", "2026-11-02T11:00:00Z", "dev"),
        ("p2", "pass-1", "c1", "failed", "2026-12-01T10:00:00Z", "2026-12-01T11:00:00Z", "dev"),
        ("p4", "pass-1", "c1", "failed", "2026-12-14T01:00:00Z", "2026-12-14T02:00:00Z", "dev"),   # that evening
        ("p3", "a-b1", "c1", "failed", "2026-12-14T07:00:00Z", None, "OTHER"),
    ]
    conn.executemany("INSERT INTO evaluation_runs VALUES (?,?,?,?,?,?,?)", runs)
    conn.execute("INSERT INTO preflight_results VALUES ('r2','P5','checker_prerequisite_failed','npmInstall failed\nmore','t',0)")
    conn.execute("INSERT INTO preflight_results VALUES ('r10','P5','checker_prerequisite_failed','cached','t',1)")
    for rid in ("r3", "r5", "r8"):
        conn.execute("INSERT INTO step_trajectories VALUES (?,'triage',0,3,1,'T_reg passed on C-1\ndetails',0)", (rid,))
    conn.execute("INSERT INTO step_trajectories VALUES ('r9','triage',0,3,1,'T_reg passed on C-1',1)")
    conn.execute("INSERT INTO subprocess_metrics VALUES ('r3', 137, 1)")   # timed out: not an OOM signal
    conn.commit()
    conn.close()


def summaries(root: Path) -> Path:
    wt = root / ".worktrees"
    for rid, msg in (("r1", "stopped after triage"), ("r2", "unsupported: P5 checker_prerequisite_failed: x"),
                     ("r3", "automated triage discarded the sample"), ("r4", "Stage repair halted: boom"),
                     ("r5", "triage discarded the sample"), ("r8", "triage discarded the sample"),
                     ("r9", "triage discarded the sample")):
        (wt / f"run_{rid}").mkdir(parents=True)
        (wt / f"run_{rid}" / "incomplete_summary.json").write_text(json.dumps({"message": msg}))
    return wt


class FrameTest(unittest.TestCase):
    def test_build(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            make_db(root / "db.sqlite")
            wt = summaries(root)
            events = [fr.OomEvent(fr._parse_ts("2026-12-14T06:35:00Z"), None)]
            conn = sqlite3.connect(root / "db.sqlite")
            frame, prior, table = fr.build(conn, ["S"], IDMAP, wt, events, fr._parse_ts("2026-12-14T05:44:52Z"),
                                           ["flaky-6"], CUTOFF)
            conn.close()
            rows = {t["id"]: t for t in table}
            self.assertIs(frame["pass-1"]["in_frame"], True)
            self.assertIs(frame["unsup-2"]["in_frame"], False)
            self.assertIn("P5 checker_prerequisite_failed: npmInstall failed", frame["unsup-2"]["reason"])
            self.assertNotIn("more", frame["unsup-2"]["reason"])
            self.assertIs(frame["disc-3"]["in_frame"], False)
            self.assertIn("triage: T_reg passed on C-1", frame["disc-3"]["reason"])
            self.assertEqual(rows["disc-3"]["oom_suspect"], [])        # exit 137 with timed_out=1 is not OOM
            self.assertIsNone(frame["halt-4"]["in_frame"])               # a halt is not a discard
            self.assertEqual(rows["halt-4"]["outcome"], "undecided")
            self.assertTrue(any("inside the run window" in w for w in rows["oom-5"]["oom_suspect"]))
            self.assertTrue(any("before the OOM log" in w for w in rows["early-8"]["oom_suspect"]))
            self.assertIs(frame["flaky-6"]["in_frame"], False)
            self.assertIn("flake-rule drop", frame["flaky-6"]["reason"])
            self.assertIs(frame["synthetic-id-swap"]["in_frame"], False)
            self.assertEqual(prior["pass-1"], 3)       # includes the run that evening, before screening
            self.assertEqual(prior["disc-3"], 0)
            # a verdict replayed from the cache: the producing run's OOM evidence is unchecked
            self.assertIn("the verdict was replayed from the cache", rows["cached-9"]["oom_suspect"])
            self.assertIn("the verdict was replayed from the cache", rows["cachedpf-10"]["oom_suspect"])
            self.assertNotIn("the verdict was replayed from the cache", rows["unsup-2"]["oom_suspect"])

    def test_rescreen_overrides_and_main(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            make_db(root / "db.sqlite")
            wt = summaries(root)
            oom = root / "oom.jsonl"
            oom.write_text(json.dumps({"Action": "oom", "time": 1, "Actor": {"Attributes": {
                "lltas.kind": "agent", "lltas.run_id": "r5"}}}) + "\n")
            args = ["--db", str(root / "db.sqlite"), "--batch-ids", "S", "--idmap", str(root / "idmap.json"),
                    "--worktrees", str(wt), "--oom-log", str(oom), "--oom-log-start", "2026-12-14T05:44:52Z",
                    "--flake-drops", "flaky-6", "--cutoff", CUTOFF, "--out-frame", str(root / "frame.json"),
                    "--out-prior-runs", str(root / "prior.json"), "--out-table", str(root / "table.json")]
            (root / "idmap.json").write_text(json.dumps(IDMAP))
            self.assertEqual(fr.main(args), 3)                    # undecided and suspect runs remain
            self.assertFalse((root / "frame.json").exists())
            table = {t["id"]: t for t in json.loads((root / "table.json").read_text())}
            self.assertTrue(any("with this run id" in w for w in table["oom-5"]["oom_suspect"]))
            # re-screen batch R: later batches override, so every benchmark is now decided
            conn = sqlite3.connect(root / "db.sqlite")
            for rid, bench, status in (("x4", "a-b4", "stopped_after_triage"), ("x5", "a-b5", "failed"),
                                       ("x8", "a-b8", "stopped_after_triage"), ("x9", "a-b9", "stopped_after_triage"),
                                       ("x10", "a-b10", "stopped_after_triage")):
                conn.execute("INSERT INTO evaluation_runs VALUES (?,?,'c','" + status + "',"
                             "'2026-12-14T08:00:00Z','2026-12-14T08:10:00Z','R')", (rid, bench))
            conn.execute("INSERT INTO step_trajectories VALUES ('x5','triage',0,3,1,'T_reg passed on C-1',0)")
            conn.commit()
            conn.close()
            (wt / "run_x5").mkdir()
            (wt / "run_x5" / "incomplete_summary.json").write_text(json.dumps({"message": "triage discarded the sample"}))
            args[args.index("S")] = "S,R"
            self.assertEqual(fr.main(args), 0)
            frame = json.loads((root / "frame.json").read_text())
            self.assertIs(frame["halt-4"]["in_frame"], True)
            self.assertIs(frame["oom-5"]["in_frame"], False)
            self.assertIs(frame["early-8"]["in_frame"], True)
            self.assertEqual(json.loads((root / "prior.json").read_text())["pass-1"], 3)
            with self.assertRaises(SystemExit):                   # no OOM log given
                fr.main([a for a in args if a not in ("--oom-log", str(oom))])

    def test_exclusions(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            make_db(root / "db.sqlite")
            wt = summaries(root)
            log_start = fr._parse_ts("2026-12-14T05:44:52Z")
            conn = sqlite3.connect(root / "db.sqlite")
            conn.executescript("""
                ALTER TABLE step_trajectories ADD COLUMN step_id TEXT;
                ALTER TABLE step_trajectories ADD COLUMN completed_at TEXT;
                CREATE TABLE retry_events (run_id TEXT, step_id TEXT, will_retry INT);
            """)

            def add_run(rid, bench, status="failed", batch="R0", start="2026-12-14T09:00:00Z"):
                conn.execute("INSERT INTO evaluation_runs VALUES (?,?,'c',?,?,?,?)",
                             (rid, bench, status, start, "2026-12-14T09:01:00Z", batch))

            def add_step(rid, name, ok, num, att=1, open_row=False, cache=0, exhausted=False, will_retry=None):
                sid = f"{rid}-{num}-{att}"
                conn.execute("INSERT INTO step_trajectories (run_id, step_name, success, step_number, attempt_number, "
                             "compiler_diagnostics, cache_hit, step_id, completed_at) VALUES (?,?,?,?,?,?,?,?,?)",
                             (rid, name, ok, num, att, "Could not find plugin", cache, sid,
                              None if open_row else "2026-12-14T09:01:00Z"))
                if exhausted:
                    conn.execute("INSERT INTO retry_events VALUES (?,?,0)", (rid, sid))
                if will_retry is not None:
                    conn.execute("INSERT INTO retry_events VALUES (?,?,?)", (rid, sid, will_retry))

            def summary(rid, message):
                (wt / f"run_{rid}").mkdir(exist_ok=True)
                (wt / f"run_{rid}" / "incomplete_summary.json").write_text(json.dumps({"message": message}))

            def passed(rid, *names):
                for i, name in enumerate(names, 1):
                    add_step(rid, name, 1, i)

            try:
                # halt-4: screening run r4 and re-screen r4b (batch R0, not among --batch-ids, so r4 stays the
                # latest) failed at ingestion with transient retries exhausted
                add_step("r4", "ingestion", 0, 1, exhausted=True)
                add_run("r4b", "a-b4")
                add_step("r4b", "ingestion", 0, 1, exhausted=True)
                add_run("r4h", "a-b4")                                       # ingestion halt with a summary
                add_step("r4h", "ingestion", 0, 1)
                summary("r4h", "Stage ingestion halted: no build file")
                add_run("r4d", "a-b4", batch="S", start="2026-12-14T05:50:00Z")   # same batch as r4
                add_step("r4d", "ingestion", 0, 1, exhausted=True)
                add_run("r4c", "a-b4")
                passed("r4c", "ingestion", "preflight")
                add_step("r4c", "repair", 0, 5, open_row=True)               # last step is past triage
                add_run("r4u", "a-b4", status="unsupported")
                add_step("r4u", "ingestion", 0, 1, exhausted=True)
                add_run("r4x", "a-b4")
                passed("r4x", "ingestion", "preflight")
                add_step("r4x", "triage", 0, 3)                              # a discard: its summary says so
                summary("r4x", "triage discarded the sample")
                add_run("r4z", "a-b4")
                passed("r4z", "ingestion", "preflight")
                add_step("r4z", "triage", 0, 3)                              # a discard whose summary is missing
                add_run("r4k", "a-b4")
                passed("r4k", "ingestion", "preflight")
                add_step("r4k", "triage", 0, 3, open_row=True, cache=1)      # failed step replayed from the cache
                add_run("r4e", "a-b4", batch="R1")
                add_step("r4e", "ingestion", 0, 1, 1, exhausted=False)
                add_step("r4e", "ingestion", 1, 1, 2)
                add_step("r4e", "preflight", 1, 2)
                add_step("r4e", "triage", 1, 3)                              # crashed after passing triage
                add_run("r4n", "a-b4", batch="R1")
                add_step("r4n", "ingestion", 1, 1)
                add_step("r4n", "preflight", 0, 2, 1, exhausted=False)
                add_step("r4n", "preflight", 1, 2, 2)                        # last step succeeded
                add_run("r4o", "a-b4", batch="R1")                           # failed before any step
                add_run("r4w", "a-b4", batch="R1")
                add_step("r4w", "ingestion", 0, 1, will_retry=1)             # died while waiting to retry
                add_run("r4t", "a-b4", batch="R2", start="2026-12-14T11:00:00Z")
                passed("r4t", "ingestion", "preflight")
                add_step("r4t", "triage", 0, 3, open_row=True)               # crashed in triage (missing file)
                add_run("r4p", "a-b4", batch="R3", start="2026-12-14T12:00:00Z")
                passed("r4p", "ingestion")
                add_step("r4p", "preflight", 0, 2, exhausted=True)           # preflight retries exhausted
                for rid, bench in (("r1x", "a-b1"), ("r3x", "a-b3"), ("r6x", "a-b6"), ("r7x", "synthetic-b7")):
                    for suffix, batch in (("", "R0"), ("y", "R1")):
                        add_run(rid + suffix, bench, batch=batch)
                        add_step(rid + suffix, "ingestion", 0, 1, exhausted=True)
                conn.commit()

                def frame_of(ex, batches=("S",), events=(), start=log_start, worktrees=wt):
                    return fr.build(conn, list(batches), IDMAP, worktrees, list(events), start, ["flaky-6"],
                                    CUTOFF, ex)

                def ev(*runs, **extra):
                    return {"reason": "x", "evidence_runs": list(runs), **extra}

                ok = {"halt-4": {"reason": "build plugin unresolvable", "evidence_runs": ["r4b", "r4"]}}
                frame, _, table = frame_of(ok)
                rows = {t["id"]: t for t in table}
                self.assertIs(frame["halt-4"]["in_frame"], False)
                self.assertEqual(rows["halt-4"]["outcome"], "excluded")
                self.assertEqual(rows["halt-4"]["evidence_runs"], ["r4", "r4b"])
                self.assertEqual(rows["halt-4"]["oom_suspect"], [])
                self.assertIsNone(rows["pass-1"]["evidence_runs"])
                self.assertEqual(frame["halt-4"]["reason"], "deterministic failure at ingestion, before a triage "
                                                            "verdict: build plugin unresolvable")
                self.assertIs(frame_of({"halt-4": ev("r4", "r4h")})[0]["halt-4"]["in_frame"], False)  # a halt
                # single runs by construction, ending at triage (an open row) and at preflight
                for rid, batch, stage in (("r4t", "R2", "triage"), ("r4p", "R3", "preflight")):
                    with self.subTest(rid=rid):
                        frame = frame_of({"halt-4": ev(rid, deterministic_by_construction=True)}, ("S", batch))[0]
                        self.assertEqual(frame["halt-4"]["reason"],
                                         f"deterministic failure at {stage}, before a triage verdict: x")

                bad = [  # (exclusions, the refusal that must fire)
                    ({"pass-1": ev("r1x", "r1xy")}, "outcome is passed"),
                    ({"disc-3": ev("r3x", "r3xy")}, "outcome is discarded"),
                    ({"flaky-6": ev("r6x", "r6xy")}, "already out of the frame"),
                    ({"synthetic-id-swap": ev("r7x", "r7xy")}, "already out of the frame"),
                    ({"nope": ev("r1x", "r1xy")}, "not in the id map"),
                    ({"halt-4": ev("r4b", deterministic_by_construction=True)}, "does not cite its latest"),
                    ({"halt-4": ev("r4", "r4d")}, "two batches"),
                    ({"halt-4": ev("r4")}, "two batches"),
                    ({"halt-4": ev("r4", "no-such-run")}, "no-such-run does not exist"),
                    ({"halt-4": ev("r4", "r3x")}, "r3x belongs to benchmark a-b3"),
                    ({"halt-4": ev("r4", "r4u")}, "r4u has status unsupported"),
                    ({"halt-4": ev("r4", "r4x")}, "r4x is a triage discard"),
                    ({"halt-4": ev("r4", "r4z")}, "r4z has no positive evidence of a non-discard failure"),
                    ({"halt-4": ev("r4", "r4k")}, "r4k ended in a step replayed from the cache"),
                    ({"halt-4": ev("r4", "r4e")}, "r4e passed triage"),
                    ({"halt-4": ev("r4", "r4n")}, "r4n did not end in a failed"),
                    ({"halt-4": ev("r4", "r4c")}, "r4c did not end in a failed"),
                    ({"halt-4": ev("r4", "r4o")}, "r4o did not end in a failed"),
                    ({"halt-4": ev("r4", "r4w")}, "r4w has no positive evidence of a non-discard failure"),
                    ({"halt-4": {"reason": " ", "evidence_runs": ["r4", "r4b"]}}, "needs a string reason"),
                    ({"halt-4": {"reason": 5, "evidence_runs": ["r4", "r4b"]}}, "needs a string reason"),
                    ({"halt-4": ev("r4", 7)}, "needs a string reason"),
                    ({"halt-4": ev()}, "needs a string reason"),
                    ({"halt-4": {"reason": "x", "evidence_runs": "r4"}}, "needs a string reason"),
                    ({"halt-4": ev("r4", deterministic_by_construction="yes")}, "needs a string reason"),
                    ({"halt-4": ev("r4", "r4b", note="?")}, "needs a string reason"),
                    ({"halt-4": "x"}, "needs a string reason"),
                ]
                for ex, why in bad:
                    with self.subTest(ex=ex), self.assertRaisesRegex(SystemExit, why):
                        frame_of(ex)
                for worktrees in (None, root / "missing"):
                    with self.subTest(worktrees=worktrees), self.assertRaisesRegex(SystemExit, "not a directory"):
                        frame_of(ok, worktrees=worktrees)
                # OOM signals on any evidence run make the exclusion suspect
                conn.execute("INSERT INTO subprocess_metrics VALUES ('r4b', 137, 0)")
                rows = {t["id"]: t for t in frame_of(ok)[2]}
                self.assertEqual(rows["halt-4"]["oom_suspect"],
                                 ["evidence run r4b: a subprocess exited 137 without timing out"])
                conn.execute("DELETE FROM subprocess_metrics WHERE run_id = 'r4b'")
                rows = {t["id"]: t for t in frame_of(ok, events=[fr.OomEvent(fr._parse_ts("2026-12-14T09:00:30Z"),
                                                                             None)])[2]}
                self.assertTrue(any(w.startswith("evidence run r4b: unattributed OOM event")
                                    for w in rows["halt-4"]["oom_suspect"]))
                # no evidence run inside the OOM log: suspect, unless deterministic by construction
                late = fr._parse_ts("2026-12-14T13:00:00Z")
                rows = {t["id"]: t for t in frame_of(ok, start=late)[2]}
                self.assertEqual(rows["halt-4"]["oom_suspect"], ["no evidence run started after the OOM log did"])
                rows = {t["id"]: t for t in frame_of({"halt-4": ev("r4", deterministic_by_construction=True)},
                                                     start=late)[2]}
                self.assertEqual(rows["halt-4"]["oom_suspect"], [])
                # a run that started exactly when the OOM log did is monitored (r4b started at 09:00:00Z)
                rows = {t["id"]: t for t in frame_of(ok, start=fr._parse_ts("2026-12-14T09:00:00Z"))[2]}
                self.assertEqual(rows["halt-4"]["oom_suspect"], [])
                # the latest run (batch R) is still running: refused
                add_run("y4", "a-b4", status="running", batch="R", start="2026-12-14T14:00:00Z")
                with self.assertRaisesRegex(SystemExit, "status running"):
                    frame_of({"halt-4": ev("r4", "r4b", "y4")}, ("S", "R"))
                with self.assertRaisesRegex(SystemExit, "outcome is undecided \\(status running\\)"):
                    frame_of(ok, ("S", "R"))
                # a re-screen that passes makes the exclusion stale: refused, not silently applied
                conn.execute("UPDATE evaluation_runs SET status = 'stopped_after_triage' WHERE run_id = 'y4'")
                with self.assertRaisesRegex(SystemExit, "outcome is passed"):
                    frame_of(ok, ("S", "R"))
                conn.commit()
            finally:
                conn.close()
            # CLI: the file must hold an object without duplicate ids
            (root / "idmap.json").write_text(json.dumps(IDMAP))
            oom = root / "oom.jsonl"
            oom.write_text("")
            cli = ["--db", str(root / "db.sqlite"), "--batch-ids", "S", "--idmap", str(root / "idmap.json"),
                   "--worktrees", str(wt), "--oom-log", str(oom), "--oom-log-start", "2026-12-14T05:44:52Z",
                   "--cutoff", CUTOFF, "--exclusions", str(root / "ex.json"),
                   "--out-frame", str(root / "f.json"), "--out-prior-runs", str(root / "p.json"),
                   "--out-table", str(root / "t.json")]
            entry = '{"reason": "x", "evidence_runs": ["r4", "r4b"]}'
            for text, why in (("[]", "JSON object"), ('{"halt-4": ' + entry + ', "halt-4": ' + entry + '}',
                                                      "duplicate keys")):
                (root / "ex.json").write_text(text)
                with self.subTest(text=text), self.assertRaisesRegex(SystemExit, why):
                    fr.main(cli)
            (root / "ex.json").write_text('{"halt-4": ' + entry + '}')
            self.assertEqual(fr.main(cli), 3)        # accepted; other benchmarks are still undecided or suspect
            table = {t["id"]: t for t in json.loads((root / "t.json").read_text())}
            self.assertEqual(table["halt-4"]["outcome"], "excluded")

if __name__ == "__main__":
    unittest.main()
