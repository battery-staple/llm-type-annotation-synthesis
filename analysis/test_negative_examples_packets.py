#!/usr/bin/env python3
"""Tests for docs/negative_examples/make_audit_packets.py and make_subset_manifest.py.

Run from the repository root: python3 -m unittest analysis.test_negative_examples_packets
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "docs" / "negative_examples"))
import make_audit_packets as map_  # noqa: E402
import make_config_copy as mcc  # noqa: E402
import make_subset_manifest as msm  # noqa: E402

RUN = "5d6534ff-3e6f-4ec2-962f-30b70a2b1d47"
WT = f"/Users/someone/proj/.worktrees/run_{RUN}/application"
LOG = "\n".join([
    "> Task :compileJava",
    f"{WT}/src/main/java/p/A.java:22: error: [argument] incompatible types in argument.",
    "    render(s);",
    "           ^",
    "  found   : @Raw String",
    "  required: @Escaped String",
    f"{WT}/src/main/java/p/A.java:30: warning: [cast.unsafe] not shown",
    "1 error",
    "FAILURE: Build failed with an exception.",
    "* What went wrong:",
    f"{WT}/src/main/java/p/A.java:22: error: [argument] incompatible types in argument.",
    "    render(s);",
    "           ^",
    "  found   : @Raw String",
    "  required: @Escaped String",
    "",
])


class AuditPacketTest(unittest.TestCase):
    def test_checker_errors_are_relative_and_deduplicated(self):
        out = map_.checker_error_section(LOG)
        self.assertTrue(out.startswith("1 distinct error(s)"))
        self.assertIn("src/main/java/p/A.java:22: error: [argument]", out)
        self.assertIn("  required: @Escaped String", out)
        self.assertNotIn("Users", out)
        self.assertNotIn(RUN, out)
        self.assertNotIn("warning", out)
        self.assertNotIn("FAILURE", out)
        self.assertEqual(map_.checker_error_section(None), "(the initial checker log is missing)")
        self.assertEqual(map_.checker_error_section("BUILD SUCCESSFUL"), "(no checker errors in the log)")

    def test_bare_echo_is_not_a_second_error(self):
        first = f"{WT}/src/main/java/p/A.java:22: error: [argument] incompatible types in argument."
        out = map_.checker_error_section("\n".join([first, "1 error", first, "    render(s);", "           ^"]))
        self.assertTrue(out.startswith("1 distinct error(s)"))
        self.assertIn("    render(s);", out)                        # the longest block is kept

    def test_redaction(self):
        log = f"/home/me/w/.worktrees/run_{RUN}/application/A.java:1: error: x\n  in run_0123abcd-ff of /Users/someone/z"
        out = map_.checker_error_section(log)
        for leaked in ("someone", "/home/me", RUN, "0123abcd"):
            self.assertNotIn(leaked, out)
        # outside the checker section only the run id is removed: code may name /home/... paths
        self.assertEqual(map_.redact(f'String p = "/home/x"; // {RUN}', RUN), 'String p = "/home/x"; // <run>')

    def test_unknown_evidence_text(self):
        entry = {"repo_url": "eval-repos/demo", "parent": "p", "commit": "c", "test_class": "T", "test_method": "m",
                 "description": "d"}
        with mock.patch.object(map_, "human_diff", return_value=""):
            text = map_.packet("R001", entry, {"run_id": RUN, "missing": ["repair.patch"], "hunk_attributed": None},
                               {"k": 1, "n": 2}, Path("."), {})
        self.assertIn("**unknown** (evidence missing: repair.patch)", text)

    def _repo(self, root: Path):
        repo = root / "eval-repos" / "demo"
        (repo / "src/main/java/p").mkdir(parents=True)

        def git(*a):
            return subprocess.run(["git", "-C", str(repo), *a], capture_output=True, text=True, check=True).stdout
        git("init", "-q")
        git("config", "user.email", "t@example.invalid")
        git("config", "user.name", "t")
        (repo / "src/main/java/p/A.java").write_text("class A {\n  int x;\n}\n")
        git("add", "-A")
        git("commit", "-qm", "c-1")
        parent = git("rev-parse", "HEAD").strip()
        (repo / "src/main/java/p/A.java").write_text("class A {\n  long x;\n}\n")
        git("commit", "-qam", "fix")
        return parent, git("rev-parse", "HEAD").strip()

    def test_build_skips_toy_and_marks_missing_evidence(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            parent, commit = self._repo(root)
            manifest = root / "m.yaml"
            manifest.write_text(
                "# batch\nbenchmarks:\n"
                f'  - id: "demo-b001"\n    repo_url: "eval-repos/demo"\n    commit_hash: "{commit}"\n'
                f'    parent_hash: "{parent}"\n    regression_test_class: "p.ATest"\n'
                f'    regression_test_method: "t"\n    description: "fix: widen x"\n')
            app = root / "app"
            app.mkdir()
            (app / "annotations.patch").write_text("--- a/src/main/java/p/A.java\n+++ b/src/main/java/p/A.java\n")
            (app / "initial_checker_errors.log").write_text(LOG)
            syn = root / "syn"
            (syn / "custom_quals_src").mkdir(parents=True)
            (syn / "synthesis_decision.json").write_text(json.dumps(
                {"checker_category": "builtin_checker", "processor": "org.checkerframework.checker.nullness.NullnessChecker"}))
            report = root / "report.json"
            report.write_text(json.dumps({"runs": [
                {"run_id": RUN, "bucket": "pos", "benchmark": "demo-widen"},
                {"run_id": "r-missing", "bucket": "pos", "benchmark": "demo-other2"},
                {"run_id": "toy-run", "bucket": "pos", "benchmark": "synthetic-id-swap"},
                {"run_id": "r-neg", "bucket": "neg_wrong", "benchmark": "demo-other"}]}))
            audit = root / "audit.json"
            audit.write_text(json.dumps({
                "summary": {"base_rates_all_reaching_repair": {"hunk_attributed": {"k": 3, "n": 9}}},
                "runs": [{"run_id": RUN, "opaque_id": "demo-b001", "missing": [],
                          "hunk_attributed": False, "diag_in_region": True, "edit_in_region": False,
                          "paths": {"synthesis_dir": str(syn), "application_dir": str(app), "repair_patch": None}},
                         {"run_id": "r-missing", "opaque_id": "demo-b001", "missing": ["repair.patch"],
                          "hunk_attributed": None, "diag_in_region": None, "edit_in_region": None,
                          "paths": {"synthesis_dir": str(syn), "application_dir": str(app), "repair_patch": None}}]}))
            sandbox, mapping = root / "sandbox", root / "mapping.json"
            rc = map_.main(["build", "--report-json", str(report), "--audit-json", str(audit), "--manifest",
                            str(manifest), "--repo-root", str(root), "--sandbox", str(sandbox),
                            "--mapping-out", str(mapping)])
            self.assertEqual(rc, 0)
            # no packet for the toy, nor for the run whose evidence is missing (it stays pending)
            self.assertEqual(json.loads(mapping.read_text())["packets"], {"R001": RUN})
            text = (sandbox / "audits" / "R001.md").read_text()
            self.assertIn("Hunk-level check: **does not hold** (an initial checker error inside a human change "
                          "region: True; the fixer's patch edits that region: False)", text)
            self.assertIn("built-in checker org.checkerframework.checker.nullness.NullnessChecker", text)
            self.assertIn("-  int x;", text)                    # the human fix
            self.assertNotIn(RUN, text)
            self.assertNotIn("someone", text)
            self.assertNotIn(str(root), text)
            with self.assertRaises(SystemExit):                 # the mapping must stay outside the sandbox
                map_.main(["build", "--report-json", str(report), "--audit-json", str(audit), "--manifest",
                           str(manifest), "--repo-root", str(root), "--sandbox", str(sandbox),
                           "--mapping-out", str(sandbox / "m.json")])
            # rebuild after the second run's evidence is recovered: existing codes and packets are kept
            first_packet = (sandbox / "audits" / "R001.md").read_bytes()
            data = json.loads(audit.read_text())
            data["runs"][1].update({"missing": [], "hunk_attributed": True, "diag_in_region": True,
                                    "edit_in_region": True})
            data["summary"]["base_rates_all_reaching_repair"]["hunk_attributed"] = {"k": 4, "n": 9}
            audit.write_text(json.dumps(data))
            build = ["build", "--report-json", str(report), "--audit-json", str(audit), "--manifest",
                     str(manifest), "--repo-root", str(root), "--sandbox", str(sandbox), "--mapping-out", str(mapping)]
            self.assertEqual(map_.main(build), 0)
            self.assertEqual(json.loads(mapping.read_text())["packets"], {"R001": RUN, "R002": "r-missing"})
            self.assertEqual((sandbox / "audits" / "R001.md").read_bytes(), first_packet)
            # a changed packet, or a run that lost its eligibility, stops the rebuild
            (sandbox / "audits" / "R002.md").write_text("edited")
            with self.assertRaises(SystemExit):
                map_.main(build)
            data["runs"] = data["runs"][:1]
            report.write_text(json.dumps({"runs": [{"run_id": RUN, "bucket": "pos", "benchmark": "demo-widen"}]}))
            (sandbox / "audits" / "R002.md").unlink()
            with self.assertRaises(SystemExit):
                map_.main(build)


SOURCE = '''# header
benchmarks:
  - id: "a-b1"
    repo_url: "x"
  - id: "a-b2"
    repo_url: "y"
  - id: "a-b3"
    repo_url: "z"
'''
IDMAP = {"a-b1": {"id": "orig-1"}, "a-b2": {"id": "orig-2"}, "a-b3": {"id": "orig-3"}}


class SubsetManifestTest(unittest.TestCase):
    def test_drop_and_keep(self):
        out = msm.subset(SOURCE, IDMAP, drop=msm.resolve(["orig-2"], IDMAP))
        self.assertEqual(out, SOURCE.replace('  - id: "a-b2"\n    repo_url: "y"\n', ""))
        self.assertEqual(msm.subset(SOURCE, IDMAP, keep={"a-b3", "a-b1"}),
                         SOURCE.replace('  - id: "a-b2"\n    repo_url: "y"\n', ""))

    def test_errors(self):
        with self.assertRaises(SystemExit):
            msm.resolve(["nope"], IDMAP)
        with self.assertRaises(SystemExit):     # a valid id that is not in this source
            msm.subset(SOURCE.replace('  - id: "a-b3"\n    repo_url: "z"\n', ""), IDMAP, drop={"a-b3"})
        with self.assertRaises(SystemExit):     # an id line in another form would merge two blocks
            msm.subset(SOURCE.replace('  - id: "a-b2"', '  - id: "a-b2"  # note'), IDMAP, drop={"a-b1"})
        with self.assertRaises(SystemExit):
            msm.subset(SOURCE, {"a-b1": {"id": "o"}}, drop={"a-b1"})   # source ids missing from id_map

    def test_main(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp / "s.yaml").write_text(SOURCE)
            (tmp / "idmap.json").write_text(json.dumps(IDMAP))
            self.assertEqual(msm.main(["--source", str(tmp / "s.yaml"), "--idmap", str(tmp / "idmap.json"),
                                       "--out", str(tmp / "o.yaml"), "--drop", "a-b1"]), 0)
            self.assertNotIn("a-b1", (tmp / "o.yaml").read_text())


CONFIG = """# study config
triage:
  manifest_file: "benchmarks.negatives-batch.yaml"
  jobs: 1
cache:
  stages_dir: ".cache/stages"
  enabled: true

other:
  enabled: true
"""


class ConfigCopyTest(unittest.TestCase):
    def test_manifest_only(self):
        out = mcc.copy(CONFIG, "benchmarks.negatives-batch-frame.yaml")
        self.assertEqual(out, CONFIG.replace("benchmarks.negatives-batch.yaml", "benchmarks.negatives-batch-frame.yaml"))

    def test_no_cache_changes_only_the_cache_block(self):
        out = mcc.copy(CONFIG, "m.yaml", no_cache=True, stages_dir=".cache/stages-flake")
        self.assertIn('cache:\n  stages_dir: ".cache/stages-flake"\n  enabled: false\n', out)
        self.assertIn("other:\n  enabled: true\n", out)     # another block's enabled is untouched
        with self.assertRaises(SystemExit):
            mcc.copy(CONFIG, "m.yaml", no_cache=True)          # replays must not share the study cache
        with self.assertRaises(SystemExit):
            mcc.copy(CONFIG.replace("triage:\n", "triage:\n  manifest_file: \"x\"\n"), "m.yaml")

    def test_main_checks_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            (tmp / "c.yaml").write_text(CONFIG)
            (tmp / "m.yaml").write_text("benchmarks:\n")
            (tmp / "sub").mkdir()
            with self.assertRaises(SystemExit):
                mcc.main(["--source", str(tmp / "c.yaml"), "--manifest", str(tmp / "m.yaml"),
                          "--out", str(tmp / "sub" / "o.yaml")])
            with self.assertRaises(SystemExit):
                mcc.main(["--source", str(tmp / "c.yaml"), "--manifest", "missing.yaml", "--out", str(tmp / "o.yaml")])
            with self.assertRaises(SystemExit):     # --stages-dir without --no-cache would be ignored
                mcc.main(["--source", str(tmp / "c.yaml"), "--manifest", "m.yaml", "--stages-dir", "x",
                          "--out", str(tmp / "o.yaml")])
            # the manifest is resolved against the config's directory, not the current one
            self.assertEqual(mcc.main(["--source", str(tmp / "c.yaml"), "--manifest", "m.yaml",
                                       "--out", str(tmp / "o.yaml")]), 0)
            self.assertIn('manifest_file: "m.yaml"', (tmp / "o.yaml").read_text())


if __name__ == "__main__":
    unittest.main()
