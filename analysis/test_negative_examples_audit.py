#!/usr/bin/env python3
"""Tests for analysis/negative_examples_audit.py.

Run from the repository root: python3 -m unittest analysis.test_negative_examples_audit
"""

from __future__ import annotations

import json
import sqlite3
import subprocess
import tempfile
import os
import unittest
from pathlib import Path
from unittest import mock

from analysis import negative_examples_audit as aud


def hunk(old_start, old_len, new_start, new_len, *lines):
    return aud.Hunk(old_start, old_len, new_start, new_len, list(lines))


ANNOTATIONS_PATCH = """diff --git a/src/main/java/p/A.java b/src/main/java/p/A.java
index 1..2 100644
--- a/src/main/java/p/A.java
+++ b/src/main/java/p/A.java
@@ -1,3 +1,5 @@
 package p;
+import q.Raw;
+import q.Escaped;

 class A {
@@ -18,5 +20,5 @@ class A {
   void f() {
     String s = in();
-    render(s);
+    render(/*@Raw*/ s);
   }
   void render(String x) {}
@@ -40,3 +42,3 @@ class A {
-  String a1;
+  @Escaped String a1;
   String a2;
-  String a3;
+  @Escaped String a3;
"""


class DiffParsingTest(unittest.TestCase):
    def test_parse_multi_file_and_special_lines(self):
        text = """diff --git a/x/A.java b/x/A.java
--- a/x/A.java
+++ b/x/A.java
@@ -5,2 +5,2 @@
--- a decremented line that looks like a header
+++ an added line that looks like a header
 context
diff --git a/x/New.java b/x/New.java
new file mode 100644
--- /dev/null
+++ b/x/New.java
@@ -0,0 +1,2 @@
+class New {}
+
\\ No newline at end of file
diff --git a/x/Gone.java b/x/Gone.java
--- a/x/Gone.java
+++ /dev/null
@@ -1 +0,0 @@
-class Gone {}
"""
        files = aud.parse_unified_diff(text)
        self.assertEqual(sorted(files), ["x/A.java", "x/Gone.java", "x/New.java"])
        h = files["x/A.java"][0]
        self.assertEqual(len(h.lines), 3)
        self.assertTrue(h.lines[0].startswith("--- a decremented"))
        self.assertEqual((files["x/New.java"][0].old_len, files["x/New.java"][0].new_len), (0, 2))
        self.assertEqual(files["x/Gone.java"][0].old_len, 1)

    def test_changed_old_lines(self):
        self.assertEqual(aud.changed_old_lines(hunk(10, 1, 10, 1, "-a", "+b")), ([10], []))
        self.assertEqual(aud.changed_old_lines(hunk(10, 0, 11, 2, "+a", "+b")), ([], [11]))
        self.assertEqual(aud.changed_old_lines(hunk(10, 2, 9, 0, "-a", "-b")), ([10, 11], []))
        self.assertEqual(aud.changed_old_lines(hunk(0, 0, 1, 1, "+a")), ([], [1]))
        # context, insertion, context, replacement
        self.assertEqual(aud.changed_old_lines(hunk(5, 4, 5, 5, " c", "+i", " c", "-x", "+y", " c")),
                         ([7], [6]))

    def test_map_old_to_new(self):
        hunks = aud.parse_unified_diff(ANNOTATIONS_PATCH)["src/main/java/p/A.java"]
        self.assertEqual(aud.map_old_to_new(hunks, 1), 1)
        self.assertEqual(aud.map_old_to_new(hunks, 2), 4)     # blank line after the two imports
        self.assertEqual(aud.map_old_to_new(hunks, 10), 12)
        self.assertEqual(aud.map_old_to_new(hunks, 20), 22)   # the modified render(s) line
        self.assertEqual(aud.map_old_to_new(hunks, 30), 32)
        self.assertEqual(aud.map_old_to_new(hunks, 42), 44)
        self.assertEqual(aud.map_old_to_new(hunks, 100), 102)
        # pure insertion hunk (-U0 form) and pure deletion
        self.assertEqual(aud.map_old_to_new([hunk(10, 0, 11, 2, "+a", "+b")], 10), 10)
        self.assertEqual(aud.map_old_to_new([hunk(10, 0, 11, 2, "+a", "+b")], 11), 13)
        self.assertEqual(aud.map_old_to_new([hunk(5, 2, 4, 0, "-a", "-b")], 9), 7)

    def test_map_old_to_new_multi_line_runs(self):
        # two consecutive annotated lines: each old line maps to its own replacement
        two = [hunk(17, 5, 17, 5, " c", " c", "-a", "-b", "+@A a", "+@A b", " c")]
        self.assertEqual([aud.map_old_to_new(two, n) for n in (19, 20, 21)], [19, 20, 21])
        three = [hunk(10, 5, 10, 5, " c", "-x", "-y", "-z", "+X", "+Y", "+Z", " c")]
        self.assertEqual([aud.map_old_to_new(three, n) for n in (11, 12, 13, 14)], [11, 12, 13, 14])
        # a run that adds more lines than it deletes: the upper bound covers all replacements
        grow = [hunk(10, 3, 10, 5, " c", "-x", "+@A", "+x", "+y", " c")]
        self.assertEqual(aud.map_old_to_new(grow, 11), 11)
        self.assertEqual(aud.map_old_to_new(grow, 11, end=True), 13)
        self.assertEqual(aud.map_old_to_new(grow, 12), 14)
        # mixed run: modified lines plus inserted annotation lines. The pairing is unknown, so a
        # one-line region inside the run covers the whole run and so reaches its content line.
        mixed = [hunk(10, 5, 10, 6, " c", "-a", "-b", "-c", "+@Q", "+@Q a", "+@Q b", "+@Q c", " c")]
        self.assertEqual(aud.map_old_to_new(mixed, 12), 11)
        self.assertEqual(aud.map_old_to_new(mixed, 12, end=True), 14)
        self.assertEqual(aud.map_old_to_new(mixed, 14), 15)
        # fewer added lines than deleted ones
        shrink = [hunk(10, 4, 10, 3, " c", "-x", "-y", "+xy", " c")]
        self.assertEqual([aud.map_old_to_new(shrink, n) for n in (11, 12, 13)], [11, 11, 12])

    def test_attribution_with_two_line_annotation_run(self):
        ann = """--- a/src/main/java/p/A.java
+++ b/src/main/java/p/A.java
@@ -17,5 +17,5 @@
 c
 c
-  int a;
-  int b;
+  @Q int a;
+  @Q int b;
 c
"""
        human = """--- a/src/main/java/p/A.java
+++ b/src/main/java/p/A.java
@@ -20 +20 @@
-  int b;
+  long b;
"""
        repair = """--- a/src/main/java/p/A.java
+++ b/src/main/java/p/A.java
@@ -20 +20 @@
-  @Q int b;
+  @Q long b;
"""
        a = aud.audit_run(human, ann, "/w/src/main/java/p/A.java:20: error: [assignment] x\n", repair, None,
                          ["Q"], "repair_bundle")
        self.assertTrue(a.diag_in_region)
        self.assertTrue(a.hunk_attributed)

    def test_form_feed_in_source_does_not_split_a_hunk(self):
        text = "--- a/p/A.java\n+++ b/p/A.java\n@@ -1,2 +1,2 @@\n ctx\x0cwith form feed\n-a\n+b\n"
        h = aud.parse_unified_diff(text)["p/A.java"][0]
        self.assertEqual(len(h.lines), 3)
        self.assertEqual(aud.changed_old_lines(h), ([2], []))

    def test_any_one_component_prefix_is_stripped(self):
        text = "--- c/p/A.java\n+++ w/p/A.java\n@@ -1 +1 @@\n-a\n+b\n"
        self.assertEqual(list(aud.parse_unified_diff(text)), ["p/A.java"])

    def test_human_regions(self):
        diff = """--- a/p/A.java
+++ b/p/A.java
@@ -20 +20 @@
-    render(s);
+    render(escape(s));
@@ -30,0 +31,2 @@
+    check();
+    check();
"""
        regions = aud.human_regions(diff)
        # the insertion's gap lies between old lines 30 and 31: lines 29-30 above it, 31-32 below
        self.assertEqual([(r.lo, r.hi, r.insertion_only) for r in regions], [(20, 20, False), (29, 32, True)])

    def test_checker_errors(self):
        log = "\n".join([
            "/work/.worktrees/run_x/application/src/main/java/p/A.java:22: error: [argument] incompatible",
            "/work/.worktrees/run_x/application/src/main/java/p/A.java:23: warning: [x] not counted",
            "/elsewhere/src/main/java/p/B.java:5: error: [argument] unknown file",
            "src/main/java/p/A.java:40: error: [assignment] relative path",
        ])
        errs = aud.checker_errors(log, ["src/main/java/p/A.java", "java/p/A.java"])
        self.assertEqual(errs, {"src/main/java/p/A.java": [22, 40]})

    def test_echoed_diagnostics_are_counted_once(self):
        line = "/w/src/main/java/p/A.java:22: error: [argument] incompatible"
        log = "\n".join([line, "  found: @Raw String", line, "  found: @Raw String",
                         "/w/src/main/java/p/Caller.java:7: error: [argument] incompatible",
                         "/w/src/main/java/p/A.java:22: error: [assignment] another message on the same line"])
        self.assertEqual(len(aud.distinct_errors(log)), 3)
        self.assertEqual(aud.checker_errors(log, ["src/main/java/p/A.java"]), {"src/main/java/p/A.java": [22, 22]})
        a = aud.audit_run(AuditRunTest.HUMAN, ANNOTATIONS_PATCH, log, None, None, [], None)
        self.assertEqual(a.errors_total, 3)        # every distinct error, in any file
        self.assertEqual(a.errors_in_regions, 2)   # distinct errors (not positions) inside regions


class QualifierNamesTest(unittest.TestCase):
    def test_custom_and_builtin(self):
        with tempfile.TemporaryDirectory() as tmp:
            syn = Path(tmp)
            (syn / "custom_quals_src").mkdir()       # always staged, empty for a built-in checker
            (syn / "synthesis_decision.json").write_text(json.dumps(
                {"checker_category": "builtin_checker", "processor": "org.checkerframework.checker.nullness.NullnessChecker"}))
            self.assertIn("Nullable", aud.qualifier_names(syn))
            (syn / "synthesis_decision.json").write_text(json.dumps(
                {"checker_category": "custom_qualifier_hierarchy", "processor": "x.MyChecker"}))
            self.assertEqual(aud.qualifier_names(syn), [])
            (syn / "custom_quals_src" / "q").mkdir()
            (syn / "custom_quals_src" / "q" / "Raw.java").write_text("@interface Raw {}")
            self.assertEqual(aud.qualifier_names(syn), ["Raw"])
            (syn / "synthesis_decision.json").write_text("not json")
            self.assertEqual(aud.qualifier_names(syn), ["Raw"])
            self.assertEqual(aud.qualifier_names(None), [])


class SourceRootsTest(unittest.TestCase):
    def test_mirrors_pipeline_source_roots(self):
        e = {"test_roots": [], "production_roots": []}
        self.assertTrue(aud._is_test(e, "module/src/test/java/p/X.java"))   # multi-segment root, any depth
        self.assertTrue(aud._is_test(e, "src/main/java/p/FooTest.java"))    # file-name fallback
        self.assertTrue(aud._is_prod(e, "module/src/main/java/p/X.java"))
        self.assertFalse(aud._is_prod(e, "buildSrc/p/X.java"))
        e = {"test_roots": ["test", "regression/src"], "production_roots": ["src"]}
        self.assertTrue(aud._is_test(e, "test/p/X.java"))
        self.assertFalse(aud._is_test(e, "lib/test/p/X.java"))              # single-segment roots anchor
        self.assertTrue(aud._is_test(e, "a/regression/src/X.java"))
        self.assertTrue(aud._is_prod(e, "src/p/X.java"))


class AuditRunTest(unittest.TestCase):
    HUMAN = """--- a/src/main/java/p/A.java
+++ b/src/main/java/p/A.java
@@ -20 +20 @@
-    render(s);
+    render(escape(s));
"""

    def repair(self, line):
        return f"""--- a/src/main/java/p/A.java
+++ b/src/main/java/p/A.java
@@ -{line} +{line} @@
-    old
+    new
"""

    def test_attributed_when_error_and_edit_in_mapped_region(self):
        log = "/w/src/main/java/p/A.java:22: error: [argument] incompatible types\n"
        a = aud.audit_run(self.HUMAN, ANNOTATIONS_PATCH, log, self.repair(22),
                          {"evaluated": True, "covered": [{"member": "f"}]}, ["Raw", "Escaped"], "repair_bundle")
        self.assertTrue(a.member_level)
        self.assertTrue(a.diag_in_region)
        self.assertTrue(a.edit_in_region)
        self.assertTrue(a.hunk_attributed)
        self.assertEqual(a.errors_in_regions, 1)

    def test_not_attributed_cases(self):
        on_c1_coordinates = "/w/src/main/java/p/A.java:20: error: [argument] x\n"  # unmapped line: wrong spot
        a = aud.audit_run(self.HUMAN, ANNOTATIONS_PATCH, on_c1_coordinates, self.repair(22),
                          {"evaluated": True, "covered": []}, [], "repair_bundle")
        self.assertFalse(a.member_level)
        self.assertFalse(a.diag_in_region)
        self.assertTrue(a.edit_in_region)
        self.assertFalse(a.hunk_attributed)
        log = "/w/src/main/java/p/A.java:22: error: [argument] x\n"
        far = aud.audit_run(self.HUMAN, ANNOTATIONS_PATCH, log, self.repair(60), None, [], "discarded_session")
        self.assertIsNone(far.member_level)
        self.assertFalse(far.hunk_attributed)
        near = aud.audit_run(self.HUMAN, ANNOTATIONS_PATCH, log, self.repair(25), None, [], "repair_bundle")
        self.assertTrue(near.hunk_attributed)  # within the +/- 3 edit tolerance
        none = aud.audit_run(self.HUMAN, ANNOTATIONS_PATCH, log, None, None, [], None)
        self.assertIsNone(none.hunk_attributed)
        self.assertTrue(none.diag_in_region)

    def test_qualifiers_outside_vicinity(self):
        a = aud.audit_run(self.HUMAN, ANNOTATIONS_PATCH, "", None, None, ["Raw", "Escaped"], None)
        # @Escaped on new lines 42 and 44: more than 10 lines from the mapped region (22)
        self.assertEqual(a.qualifiers_outside_vicinity, {"Escaped": 2})
        self.assertTrue(a.f4_empirical)
        self.assertEqual(a.annotated_lines, 3)  # the two @Escaped lines and the /*@Raw*/ line
        self.assertEqual(a.annotated_lines_outside_vicinity, 2)


class EndToEndTest(unittest.TestCase):
    def git(self, repo, *args):
        return subprocess.run(["git", "-C", str(repo), *args], capture_output=True, text=True, check=True).stdout

    def test_human_diff_ignores_user_git_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "eval-repos" / "demo"
            (repo / "src/main/java/p").mkdir(parents=True)
            self.git(repo, "init", "-q")
            self.git(repo, "config", "user.email", "t@example.invalid")
            self.git(repo, "config", "user.name", "t")
            lines = [f"// line {i}" for i in range(1, 31)]
            (repo / "src/main/java/p/A.java").write_text("\n".join(lines) + "\n")
            self.git(repo, "add", "-A")
            self.git(repo, "commit", "-qm", "c-1")
            parent = self.git(repo, "rev-parse", "HEAD").strip()
            lines[9], lines[15] = "// changed 10", "// changed 16"
            (repo / "src/main/java/p/A.java").write_text("\n".join(lines) + "\n")
            self.git(repo, "commit", "-qam", "fix")
            commit = self.git(repo, "rev-parse", "HEAD").strip()
            cfg = root / "gitconfig"
            cfg.write_text("[diff]\n\tinterHunkContext = 10\n\tnoprefix = true\n\tcontext = 7\n"
                           "[color]\n\tui = always\n[log]\n\tshowSignature = true\n")
            entry = {"repo_url": "eval-repos/demo", "parent": parent, "commit": commit, "test_roots": [],
                     "production_roots": [], "test_patch": "", "test_class": ""}
            with mock.patch.dict(os.environ, {"GIT_CONFIG_GLOBAL": str(cfg)}):
                regions = aud.human_regions(aud.human_diff(root, entry))
                cov = aud.benchmark_covariates(root, entry)
            self.assertEqual([(r.path, r.lo, r.hi) for r in regions],
                             [("src/main/java/p/A.java", 10, 10), ("src/main/java/p/A.java", 16, 16)])
            self.assertEqual(cov["hunks"], 2)
            self.assertIsInstance(cov["parent_year"], int)

    def test_main(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / "eval-repos" / "demo"
            src = repo / "src/main/java/p"
            src.mkdir(parents=True)
            (repo / "src/test/java/p").mkdir(parents=True)
            self.git(repo, "init", "-q")
            self.git(repo, "config", "user.email", "t@example.invalid")
            self.git(repo, "config", "user.name", "t")
            lines = [f"// line {i}" for i in range(1, 31)]
            lines[19] = "    render(s);"
            (src / "A.java").write_text("\n".join(lines) + "\n")
            (repo / "src/test/java/p/ATest.java").write_text("class ATest {}\n")
            self.git(repo, "add", "-A")
            self.git(repo, "commit", "-qm", "c-1")
            parent = self.git(repo, "rev-parse", "HEAD").strip()
            lines[19] = "    render(escape(s));"
            (src / "A.java").write_text("\n".join(lines) + "\n")
            (repo / "src/test/java/p/ATest.java").write_text("class ATest { void t() {} }\nclass OtherTest {}\n")
            self.git(repo, "commit", "-qam", "fix")
            commit = self.git(repo, "rev-parse", "HEAD").strip()
            manifest = root / "m.yaml"
            manifest.write_text(f'benchmarks:\n  - id: "demo-b001"\n    repo_url: "eval-repos/demo"\n'
                                f'    commit_hash: "{commit}"\n    parent_hash: "{parent}"\n'
                                f'    regression_test_class: "p.OtherTest$Inner"\n')
            (root / "idmap.json").write_text(json.dumps({"demo-b001": {"id": "demo-escape"}}))
            stages = root / ".cache" / "stages"
            app = stages / "application" / "K-APP"
            app.mkdir(parents=True)
            (app / "annotations.patch").write_text(ANNOTATIONS_PATCH.replace("src/main/java/p/A.java",
                                                                             "src/main/java/p/A.java"))
            (app / "initial_checker_errors.log").write_text("/w/src/main/java/p/A.java:22: error: [argument] x\n")
            (app / "coverage_audit.json").write_text(json.dumps({"evaluated": True, "covered": [{"member": "f"}]}))
            syn = stages / "synthesis" / "K-SYN" / "custom_quals_src" / "q"
            syn.mkdir(parents=True)
            (syn / "Raw.java").write_text("@interface Raw {}")
            (syn / "Escaped.java").write_text("@interface Escaped {}")
            (stages / "synthesis" / "K-SYN" / "coverage_targets.json").write_text(
                json.dumps({"version": 1, "targets": [{"m": 1}, {"m": 2}]}))
            rep = stages / "repair" / "K-REP"
            rep.mkdir(parents=True)
            (rep / "repair.patch").write_text(AuditRunTest().repair(22))
            db = root / "db.sqlite"
            conn = sqlite3.connect(db)
            conn.executescript("""
                CREATE TABLE evaluation_runs (run_id TEXT, benchmark_id TEXT, status TEXT, started_at TEXT, batch_id TEXT);
                CREATE TABLE step_trajectories (run_id TEXT, step_name TEXT, cas_key TEXT, success BOOLEAN,
                    step_number INT, attempt_number INT, created_at TEXT, step_id TEXT);
                CREATE TABLE v_evaluation_verdicts (run_id TEXT, verdict TEXT);
                CREATE TABLE discarded_attempts (run_id TEXT, stage TEXT, patch_path TEXT,
                    stage_attempt_number INT, internal_attempt_number INT, created_at TEXT,
                    patch_omitted_reason TEXT, step_id TEXT);
            """)
            conn.execute("INSERT INTO evaluation_runs VALUES ('r1','demo-b001','success','t','B')")
            for n, (name, key) in enumerate([("synthesis", "K-SYN"), ("application", "K-APP"), ("repair", "K-REP")]):
                conn.execute("INSERT INTO step_trajectories VALUES ('r1',?,?,1,?,1,'t',?)", (name, key, n, "r1-" + name))
            conn.execute("INSERT INTO v_evaluation_verdicts VALUES ('r1','full_success')")
            # a second run whose repair failed: the patch comes from the last discarded session
            conn.execute("INSERT INTO evaluation_runs VALUES ('r2','demo-b001','failed','u','B')")
            for n, (name, key, ok) in enumerate([("synthesis", "K-SYN", 1), ("application", "K-APP", 1),
                                                 ("repair", None, 0)]):
                conn.execute("INSERT INTO step_trajectories VALUES ('r2',?,?,?,?,1,'t',?)", (name, key, ok, n, "r2-" + name))
            session_patch = root / "session.patch"
            session_patch.write_text(AuditRunTest().repair(70))
            conn.execute("INSERT INTO discarded_attempts VALUES ('r2','repair',?,1,1,'t',NULL,'r2-repair')", (str(session_patch),))
            # a successful repair whose bundle lacks repair.patch: never the rejected session's patch
            conn.execute("INSERT INTO evaluation_runs VALUES ('r5','demo-b001','success','v','B')")
            for n, (name, key) in enumerate([("synthesis", "K-SYN"), ("application", "K-APP"),
                                             ("repair", "K-REP-EMPTY")]):
                conn.execute("INSERT INTO step_trajectories VALUES ('r5',?,?,1,?,1,'t',?)", (name, key, n, "r5-" + name))
            conn.execute("INSERT INTO v_evaluation_verdicts VALUES ('r5','full_success')")
            conn.execute("INSERT INTO discarded_attempts VALUES ('r5','repair',?,1,1,'t',NULL,'r5-repair')", (str(session_patch),))
            # failed repairs whose last session left no patch: an earlier session's patch is never used
            near_patch = root / "near.patch"
            near_patch.write_text(AuditRunTest().repair(22))
            for rid, reason in (("r6", "no file changes were detected in the worktree"),
                                ("r7", "agent failed to start; no edits were produced")):
                conn.execute("INSERT INTO evaluation_runs VALUES (?,'demo-b001','failed','w','B')", (rid,))
                for n, (name, key, ok) in enumerate([("synthesis", "K-SYN", 1), ("application", "K-APP", 1),
                                                     ("repair", None, 0)]):
                    conn.execute("INSERT INTO step_trajectories VALUES (?,?,?,?,?,1,'t',?)",
                                 (rid, name, key, ok, n, f"{rid}-{name}"))
                conn.execute("INSERT INTO discarded_attempts VALUES (?,'repair',?,1,1,'t',NULL,?)",
                             (rid, str(near_patch), f"{rid}-repair"))
                conn.execute("INSERT INTO discarded_attempts VALUES (?,'repair',NULL,1,2,'t',?,?)",
                             (rid, reason, f"{rid}-repair"))
            # a failed repair whose final stage attempt ended before any session: the earlier
            # attempt's session patch is never used
            conn.execute("INSERT INTO evaluation_runs VALUES ('r8','demo-b001','failed','x','B')")
            for n, (name, key, ok, att) in enumerate([("synthesis", "K-SYN", 1, 1), ("application", "K-APP", 1, 1),
                                                      ("repair", None, 0, 1), ("repair", None, 0, 2)]):
                conn.execute("INSERT INTO step_trajectories VALUES ('r8',?,?,?,?,?,'t',?)",
                             (name, key, ok, min(n, 2), att, f"r8-{name}-{att}"))
            conn.execute("INSERT INTO discarded_attempts VALUES ('r8','repair',?,1,1,'t',NULL,'r8-repair-1')",
                         (str(near_patch),))
            # an earlier run of the benchmark that the report did not select: not audited
            conn.execute("INSERT INTO evaluation_runs VALUES ('r0','demo-b001','failed','s','B')")
            for n, (name, key) in enumerate([("synthesis", "K-SYN"), ("application", "K-APP"), ("repair", "K-REP")]):
                conn.execute("INSERT INTO step_trajectories VALUES ('r0',?,?,1,?,1,'t',?)", (name, key, n, "r0-" + name))
            conn.commit()
            conn.close()
            report = root / "report.json"
            report.write_text(json.dumps({"runs": [{"run_id": "r1"}, {"run_id": "r2"}, {"run_id": "r5"},
                                                   {"run_id": "r6"}, {"run_id": "r7"}, {"run_id": "r8"},
                                                   {"run_id": None}]}))
            out = root / "audit.json"
            rc = aud.main(["--db", str(db), "--batch-ids", "B", "--manifest", str(manifest), "--idmap",
                           str(root / "idmap.json"), "--repo-root", str(root), "--report-json", str(report),
                           "--json-out", str(out)])
            self.assertEqual(rc, 0)
            res = json.loads(out.read_text())
            runs = {r["run_id"]: r for r in res["runs"]}
            self.assertEqual(set(runs), {"r1", "r2", "r5", "r6", "r7", "r8"})
            self.assertEqual(runs["r8"]["missing"], ["repair session patch"])
            self.assertEqual(runs["r5"]["missing"], ["repair.patch"])
            self.assertIsNone(runs["r5"]["hunk_attributed"])  # pending, not "not attributed"
            self.assertIsNone(runs["r5"]["patch_source"])
            self.assertEqual(runs["r6"]["patch_source"], "discarded_session_no_changes")
            self.assertFalse(runs["r6"]["edit_in_region"])    # the last session changed nothing
            self.assertFalse(runs["r6"]["hunk_attributed"])
            self.assertEqual(runs["r7"]["missing"], ["repair session patch"])
            self.assertIsNone(runs["r7"]["hunk_attributed"])
            self.assertEqual(res["summary"]["runs_with_missing_evidence"],
                             [{"run_id": "r5", "missing": ["repair.patch"]},
                              {"run_id": "r7", "missing": ["repair session patch"]},
                              {"run_id": "r8", "missing": ["repair session patch"]}])
            self.assertTrue(runs["r1"]["hunk_attributed"])
            self.assertEqual(runs["r1"]["benchmark"], "demo-escape")
            self.assertEqual(runs["r1"]["regions"], 1)  # the test file change is not a production region
            self.assertEqual(runs["r2"]["patch_source"], "discarded_session")
            self.assertFalse(runs["r2"]["hunk_attributed"])
            self.assertEqual(res["summary"]["base_rates_all_reaching_repair"]["hunk_attributed"], {"k": 1, "n": 3})
            self.assertEqual(res["summary"]["full_success"]["hunk_attributed"], {"k": 1, "n": 1})
            cov = res["covariates"]["demo-escape"]
            # p.OtherTest$Inner: nested class, declared in ATest.java (modified, not new)
            self.assertEqual((cov["prod_files"], cov["prod_lines"], cov["hunks"], cov["test_new"]), (1, 2, 1, False))
            self.assertEqual(cov["test_source"], "commit")
            self.assertEqual(cov["coverage_targets"], 2)
            self.assertEqual(cov["repo"], "demo")
            self.assertIsInstance(cov["parent_year"], int)


if __name__ == "__main__":
    unittest.main()
