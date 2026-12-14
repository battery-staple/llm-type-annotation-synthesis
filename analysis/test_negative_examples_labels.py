#!/usr/bin/env python3
"""Tests for analysis/negative_examples_labels.py.

Run from the repository root: python3 -m unittest analysis.test_negative_examples_labels
"""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from analysis import negative_examples_labels as lab


def rec(packet, p, findable=0.5, f=("yes", "yes", "yes", "yes"), loc="yes", **extra):
    out = {"packet": packet, "p_fit": p, "p_findable": findable, "F1": f[0], "F2": f[1], "F3": f[2], "F4": f[3],
           "localized_fix": loc, "best_discipline": "d", "defect_class": "c", "rationale": "r"}
    out.update(extra)
    return lab.validate(out, "test")


REGISTRY = '''# header comment
benchmarks:
  - id: "agrona-a"
    repo_url: "eval-repos/agrona"
    description: "desc a"
    expected_fit: "good"
    default_branch: "master"
  - id: "cmsx-b"
    repo_url: "eval-repos/cmsx"
    description: "desc b"
    default_branch: "master"
  - id: "roaring-c"
    repo_url: "eval-repos/RoaringBitmap"
    description: "desc c"
    expected_fit: "poor"
    default_branch: "master"

# --- families
families:
  - id: "fam-1"
    description: "x"
    source_benchmark: "agrona-a"
    benchmarks:
      - "agrona-a"
      - "roaring-c"
  - id: "fam-2"
    source_benchmark: "roaring-c"
    benchmarks:
      - "roaring-c"
      - "roaring-d"
  - id: "fam-3"
    benchmarks:
      - "solo-x"
'''


class RulesTest(unittest.TestCase):
    def test_label_boundaries(self):
        self.assertEqual([lab.label_of(p) for p in (0.65, 0.649, 0.35, 0.351)], ["high", "medium", "low", "medium"])

    def test_validate_rejects_bad_records(self):
        with self.assertRaises(ValueError):
            lab.validate({"packet": "P1", "p_fit": 1.2, "p_findable": 0.1, "F1": "yes", "F2": "yes", "F3": "yes",
                          "F4": "yes", "localized_fix": "yes"}, "t")
        with self.assertRaises(ValueError):
            lab.validate({"packet": "P1", "p_fit": 0.2, "p_findable": 0.1, "F1": "maybe", "F2": "yes", "F3": "yes",
                          "F4": "yes", "localized_fix": "yes"}, "t")
        ok = lab.validate({"packet": "P1", "p_fit": 1, "p_findable": 0, "F1": "YES", "F2": "No ", "F3": "unclear",
                           "F4": "yes", "localized_fix": "no"}, "t")
        self.assertEqual((ok["p_fit"], ok["F1"], ok["F2"]), (1.0, "yes", "no"))

    def test_validate_keeps_only_schema_keys(self):
        r = rec("P1", 0.5, notes="free text of a private repository", f4_sites=["A.java:3"])
        self.assertNotIn("notes", r)
        self.assertNotIn("f4_sites", r)
        self.assertEqual(r["rationale"], "r")

    def test_cap(self):
        self.assertEqual(lab.capped(rec("P", 0.9, f=("yes", "no", "yes", "yes"))), 0.35)
        self.assertEqual(lab.capped(rec("P", 0.9, f=("yes", "unclear", "yes", "yes"))), 0.9)

    def test_adjudication_triggers(self):
        self.assertFalse(lab.needs_adjudication(rec("P", 0.8), rec("P", 0.7)))
        self.assertTrue(lab.needs_adjudication(rec("P", 0.9), rec("P", 0.55)))          # > 0.30 apart
        self.assertTrue(lab.needs_adjudication(rec("P", 0.66), rec("P", 0.6)))          # label boundary
        self.assertTrue(lab.needs_adjudication(rec("P", 0.8), rec("P", 0.8, loc="no")))  # localized_fix
        self.assertFalse(lab.needs_adjudication(rec("P", 0.1, loc="no"), rec("P", 0.1, loc="unclear")))
        # the cap applies before comparing: 0.9 capped to 0.35 vs 0.3 -> both low, 0.05 apart
        self.assertFalse(lab.needs_adjudication(rec("P", 0.9, f=("no", "yes", "yes", "yes")), rec("P", 0.3)))

    def test_adjudication_boundary_is_exactly_030(self):
        # pairs exactly 0.30 apart with the same label are not "more than 0.30" apart, whatever the
        # floating-point rounding of their difference
        for a, b in ((1.0, 0.7), (0.99, 0.69), (0.33, 0.03), (0.34, 0.04), (0.95, 0.65), (0.3, 0.0)):
            self.assertFalse(lab.needs_adjudication(rec("P", a), rec("P", b)), (a, b))
        self.assertTrue(lab.needs_adjudication(rec("P", 1.0), rec("P", 0.69)))

    def test_aggregate_without_adjudication(self):
        a = rec("P", 0.8, findable=0.4, f=("yes", "yes", "unclear", "yes"))
        b = rec("P", 0.7, findable=0.6, f=("yes", "yes", "yes", "yes"))
        out = lab.aggregate(a, b, None)
        self.assertEqual((out["p_fit"], out["label"], out["p_findable"]), (0.75, "high", 0.5))
        self.assertEqual((out["F3"], out["localized_fix"], out["label_without_f3"]), ("unclear", "yes", "high"))
        self.assertFalse(out["adjudicated"])

    def test_aggregate_with_adjudication(self):
        a, b = rec("P", 0.9), rec("P", 0.2, f=("no", "yes", "yes", "yes"), loc="no")
        with self.assertRaises(LookupError):
            lab.aggregate(a, b, None)
        adj = rec("P", 0.7, f=("yes", "yes", "no", "yes"), loc="no")
        out = lab.aggregate(a, b, adj)
        self.assertEqual((out["p_fit"], out["label"]), (0.35, "low"))  # the adjudicator's F3 = no caps it
        self.assertEqual((out["localized_fix"], out["label_without_f3"], out["adjudicated"]), ("no", "high", True))

    def test_label_without_f3(self):
        out = lab.aggregate(rec("P", 0.2, f=("yes", "no", "yes", "yes")), rec("P", 0.2, f=("yes", "no", "yes", "yes")),
                            None)
        self.assertEqual(out["label_without_f3"], "low")
        out = lab.aggregate(rec("P", 0.5, f=("yes", "unclear", "yes", "yes")), rec("P", 0.5), None)
        self.assertEqual(out["label_without_f3"], "medium")


class ReliabilityTest(unittest.TestCase):
    def test_krippendorff(self):
        self.assertAlmostEqual(lab.krippendorff_alpha_ordinal([("low", "low"), ("high", "high"), ("medium", "medium")]),
                               1.0)
        self.assertIsNone(lab.krippendorff_alpha_ordinal([("low", "low"), ("low", "low")]))
        # Krippendorff (2011) style check: systematic disagreement gives alpha below zero
        self.assertLess(lab.krippendorff_alpha_ordinal([("low", "high"), ("high", "low")]), 0)
        # an ordinal near-miss is penalised less than a far miss
        near = lab.krippendorff_alpha_ordinal([("low", "low"), ("high", "high"), ("medium", "high"), ("low", "low")])
        far = lab.krippendorff_alpha_ordinal([("low", "low"), ("high", "high"), ("low", "high"), ("medium", "medium")])
        self.assertGreater(near, far)

    def test_krippendorff_known_value(self):
        # Two coders, nominal-equivalent case with two categories: alpha = 1 - (n-1) * D_o / D_e.
        # n_low = n_high = 7 pairable values (each pair contributes two), n = 14.
        pairs = [("low", "low")] * 3 + [("high", "high")] * 3 + [("low", "high")]
        alpha = lab.krippendorff_alpha_ordinal(pairs, order=("low", "high"))
        # nominal alpha for this table: 1 - (n-1) * o_lh*2 / (2 * n_low * n_high) = 1 - 13*2/98
        self.assertAlmostEqual(alpha, 1 - 13 * 2 / 98, places=6)

    def test_krippendorff_published_value(self):
        # Krippendorff (2011), "Computing Krippendorff's alpha-reliability", binary data, two observers,
        # ten units: alpha = 0.095. With two categories the ordinal metric equals the nominal one.
        obs_a = [0, 1, 0, 0, 0, 0, 0, 0, 1, 0]
        obs_b = [1, 1, 1, 0, 0, 1, 0, 0, 0, 0]
        name = {0: "low", 1: "high"}
        alpha = lab.krippendorff_alpha_ordinal([(name[x], name[y]) for x, y in zip(obs_a, obs_b)],
                                               order=("low", "high"))
        self.assertAlmostEqual(alpha, 0.095, places=3)

    def test_spearman_and_kappa(self):
        self.assertAlmostEqual(lab.spearman([1, 2, 3, 4], [10, 20, 30, 40]), 1.0)
        self.assertAlmostEqual(lab.spearman([1, 2, 3, 4], [4, 3, 2, 1]), -1.0)
        self.assertAlmostEqual(lab.spearman([1, 1, 2, 3], [1, 1, 2, 3]), 1.0)
        self.assertIsNone(lab.spearman([1, 2], [1, 2]))
        self.assertAlmostEqual(lab.cohen_kappa(["yes", "no", "yes", "no"], ["yes", "no", "yes", "no"]), 1.0)
        self.assertAlmostEqual(lab.cohen_kappa(["yes", "yes", "no", "no"], ["yes", "no", "yes", "no"]), 0.0)


class RegistryTest(unittest.TestCase):
    def test_split_round_trip_and_families(self):
        header, blocks, fams = lab.split_registry(REGISTRY)
        self.assertEqual(header + "".join(b for _, b in blocks) + fams, REGISTRY)
        self.assertEqual([i for i, _ in blocks], ["agrona-a", "cmsx-b", "roaring-c"])
        families = lab.parse_families(fams)
        self.assertEqual(families, {"fam-1": ["agrona-a", "roaring-c"], "fam-2": ["roaring-c", "roaring-d"],
                                    "fam-3": ["solo-x"]})
        cl = lab.clusters(families)
        self.assertEqual(cl["agrona-a"], cl["roaring-d"])          # merged through roaring-c
        self.assertEqual(cl["agrona-a"], "fam-1+fam-2")
        self.assertEqual(cl["solo-x"], "fam-3")

    def test_write_labels_idempotent(self):
        labels = {"agrona-a": {"label": "high", "p_fit": 0.8, "curation_stratum": "original", "localized_fix": "yes"},
                  "cmsx-b": {"label": "low", "p_fit": 0.1, "curation_stratum": "original", "localized_fix": "no"}}
        once = lab.write_labels_into_registry(REGISTRY, labels)
        twice = lab.write_labels_into_registry(once, labels)
        self.assertEqual(once, twice)
        self.assertIn('    expected_fit: "good"\n    expected_result: "high"\n    expected_fit_p: 0.8\n', once)
        self.assertIn('    description: "desc b"\n    expected_result: "low"\n', once)
        self.assertNotIn("expected_result", once.split('  - id: "roaring-c"')[1].split("families:")[0])
        self.assertTrue(once.endswith(REGISTRY[REGISTRY.index("\n# --- families"):]))
        # entries without a final label are left untouched, including a hand-set expected_result
        self.assertEqual(lab.write_labels_into_registry(once, {}), once)
        hand = REGISTRY.replace('    expected_fit: "poor"\n', '    expected_fit: "poor"\n    expected_result: "custom"\n')
        self.assertIn('expected_result: "custom"', lab.write_labels_into_registry(hand, labels))

    def test_add_candidates(self):
        manifest = ('# batch\nbenchmarks:\n  - id: "agrona-b101"\n    repo_url: "eval-repos/agrona"\n'
                    '    description: "desc a"\n  - id: "roaringbitmap-b104"\n    repo_url: "eval-repos/RoaringBitmap"\n'
                    '    description: "new one"\n    build:\n      tool: "gradle"\n')
        idmap = {"agrona-b101": {"id": "agrona-a", "kind": "original"},
                 "roaringbitmap-b104": {"id": "roaring-new", "kind": "candidate"}}
        out = lab.add_candidates(REGISTRY, manifest, idmap, ["agrona-a", "roaring-new"])
        _, blocks, fams = lab.split_registry(out)
        self.assertEqual([i for i, _ in blocks], ["agrona-a", "cmsx-b", "roaring-c", "roaring-new"])
        self.assertIn('  - id: "roaring-new"\n    repo_url: "eval-repos/RoaringBitmap"\n    description: "new one"\n'
                      '    build:\n      tool: "gradle"\n', out)
        self.assertNotIn("roaringbitmap-b104", out)
        self.assertEqual(lab.parse_families(fams), lab.parse_families(lab.split_registry(REGISTRY)[2]))
        self.assertLess(out.index("roaring-new"), out.index("# --- families"))
        self.assertEqual(lab.add_candidates(out, manifest, idmap, ["roaring-new"]), out)   # idempotent
        labelled = lab.write_labels_into_registry(out, {"roaring-new": {"label": "low", "p_fit": 0.2,
                                                                        "curation_stratum": "negative_near_miss",
                                                                        "localized_fix": "no"}})
        self.assertIn('    description: "new one"\n    expected_result: "low"\n', labelled)
        with self.assertRaises(SystemExit):
            lab.add_candidates(REGISTRY, manifest, idmap, ["unknown-id"])


class BuildTest(unittest.TestCase):
    def test_main_end_to_end(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            rd = tmp / "ratings"
            rd.mkdir()
            mapping = {"seed": 1, "packets": {"P001": {"id": "agrona-a", "opaque": "agrona-b101"},
                                              "P002": {"id": "cmsx-b", "opaque": "cmsx-b102"},
                                              "P003": {"id": "roaring-c", "opaque": "roaringbitmap-b103"}}}
            (tmp / "mapping.json").write_text(json.dumps(mapping))
            (tmp / "idmap.json").write_text(json.dumps({"agrona-b101": {"id": "agrona-a"},
                                                        "cmsx-b102": {"id": "cmsx-b"},
                                                        "roaringbitmap-b103": {"id": "roaring-c"}}))
            (tmp / "benchmarks.yaml").write_text(REGISTRY)
            cand = tmp / "cands"
            cand.mkdir()
            (cand / "r.json").write_text(json.dumps([{"proposed_id": "roaring-c", "stratum": "negative_near_miss"}]))
            (rd / "opus-1.json").write_text(json.dumps([rec("P001", 0.9), rec("P002", 0.2, loc="no"),
                                                        rec("P003", 0.9)]))
            (rd / "sonnet-1.json").write_text(json.dumps([rec("P001", 0.8), rec("P002", 0.1, loc="no"),
                                                          rec("P003", 0.2)]))
            args = ["--ratings-dir", str(rd), "--mapping", str(tmp / "mapping.json"), "--benchmarks",
                    str(tmp / "benchmarks.yaml"), "--idmap", str(tmp / "idmap.json"), "--candidates", str(cand),
                    "--out-dir", str(tmp / "out"), "--private-out", str(tmp / "private" / "cmsx.json")]
            self.assertEqual(lab.main(args), 0)
            pending = json.loads((tmp / "out" / "needs_adjudication.json").read_text())
            self.assertEqual(pending, [{"packet": "P003", "missing": ["adjudicator"]}])
            with self.assertRaises(SystemExit):  # --write-benchmarks needs --frame
                lab.main(args + ["--write-benchmarks"])
            (tmp / "frame0.json").write_text(json.dumps({b: {"in_frame": True, "reason": "ok"}
                                                         for b in ("agrona-a", "cmsx-b", "roaring-c")}))
            framed = args + ["--frame", str(tmp / "frame0.json")]
            with self.assertRaises(SystemExit):  # P003 is pending
                lab.main(framed + ["--write-benchmarks"])
            (rd / "adjudicator-1.json").write_text(json.dumps([rec("P003", 0.3, loc="no")]))
            self.assertEqual(lab.main(framed + ["--write-benchmarks"]), 0)
            labels = json.loads((tmp / "out" / "labels.json").read_text())
            self.assertEqual(labels["agrona-a"]["label"], "high")
            self.assertEqual(labels["agrona-a"]["repo"], "agrona")
            self.assertEqual(labels["agrona-a"]["old_expected_fit"], "good")
            self.assertEqual(labels["agrona-a"]["cluster"], "fam-1+fam-2")
            self.assertEqual(labels["roaring-c"]["curation_stratum"], "negative_near_miss")
            self.assertEqual(labels["roaring-c"]["label"], "low")
            self.assertTrue(labels["roaring-c"]["adjudicated"])
            self.assertEqual(labels["cmsx-b"]["cluster"], "cmsx-b")
            public = json.loads((tmp / "out" / "fit_ratings.json").read_text())
            self.assertNotIn("rationale", public["cmsx-b"]["opus"])
            self.assertIn("rationale", public["agrona-a"]["opus"])
            private = json.loads((tmp / "private" / "cmsx.json").read_text())
            self.assertEqual(private["cmsx-b"]["opus"]["rationale"], "r")
            rel = json.loads((tmp / "out" / "reliability.json").read_text())
            self.assertEqual(rel["n_pairs"], 3)
            self.assertIn('expected_result: "low"', (tmp / "benchmarks.yaml").read_text())
            # with a frame file, unrated benchmarks get an unlabelled entry and are not written to the registry
            (tmp / "frame.json").write_text(json.dumps({"agrona-a": {"in_frame": True, "reason": "ok"},
                                                        "unrated-z": {"in_frame": False, "reason": "excluded"}}))
            self.assertEqual(lab.main(args + ["--frame", str(tmp / "frame.json"), "--write-benchmarks"]), 0)
            labels = json.loads((tmp / "out" / "labels.json").read_text())
            self.assertIs(labels["agrona-a"]["in_frame"], True)
            self.assertEqual((labels["unrated-z"]["label"], labels["unrated-z"]["in_frame"]), (None, False))
            self.assertTrue(labels["unrated-z"]["unrated"])
            self.assertNotIn("None", (tmp / "benchmarks.yaml").read_text())
            # an in-frame benchmark without a final label blocks the pre-registration write
            (tmp / "frame.json").write_text(json.dumps({"agrona-a": {"in_frame": True, "reason": "ok"},
                                                        "unrated-z": {"in_frame": True, "reason": "ok"}}))
            with self.assertRaises(SystemExit):
                lab.main(args + ["--frame", str(tmp / "frame.json"), "--write-benchmarks"])

    def test_main_candidates_and_input_checks(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            rd = tmp / "ratings"
            rd.mkdir()
            mapping = {"seed": 1, "packets": {"P001": {"id": "agrona-a", "opaque": "agrona-b101"},
                                              "P004": {"id": "roaring-new", "opaque": "roaringbitmap-b104"}}}
            (tmp / "mapping.json").write_text(json.dumps(mapping))
            idmap = {"agrona-b101": {"id": "agrona-a", "kind": "original"},
                     "roaringbitmap-b104": {"id": "roaring-new", "kind": "candidate"}}
            (tmp / "idmap.json").write_text(json.dumps(idmap))
            (tmp / "benchmarks.yaml").write_text(REGISTRY)
            (tmp / "batch.yaml").write_text('benchmarks:\n  - id: "agrona-b101"\n    description: "desc a"\n'
                                            '  - id: "roaringbitmap-b104"\n    description: "new one"\n')
            (tmp / "cands").mkdir()
            (tmp / "cands" / "r.json").write_text(json.dumps([{"proposed_id": "roaring-new",
                                                               "stratum": "negative_near_miss"}]))
            (tmp / "frame.json").write_text(json.dumps({"agrona-a": {"in_frame": True, "reason": "ok"},
                                                        "roaring-new": {"in_frame": True, "reason": "ok"}}))
            (rd / "opus-01.json").write_text(json.dumps([rec("P001", 0.9), rec("P004", 0.1, loc="no")]))
            (rd / "sonnet-01.json").write_text(json.dumps([rec("P001", 0.8), rec("P004", 0.2, loc="no")]))
            args = ["--ratings-dir", str(rd), "--mapping", str(tmp / "mapping.json"), "--benchmarks",
                    str(tmp / "benchmarks.yaml"), "--idmap", str(tmp / "idmap.json"), "--candidates",
                    str(tmp / "cands"), "--out-dir", str(tmp / "out"), "--private-out", str(tmp / "p.json"),
                    "--frame", str(tmp / "frame.json"), "--write-benchmarks"]
            with self.assertRaises(SystemExit):   # the labelled candidate has no registry entry
                lab.main(args)
            self.assertEqual((tmp / "benchmarks.yaml").read_text(), REGISTRY)
            self.assertEqual(lab.main(args + ["--add-candidates-from", str(tmp / "batch.yaml")]), 0)
            text = (tmp / "benchmarks.yaml").read_text()
            self.assertIn('  - id: "roaring-new"\n    description: "new one"\n    expected_result: "low"\n', text)
            # unexpected rating files and unknown packet codes are errors, not silently ignored
            (rd / "opus_extra.json").write_text("[]")
            with self.assertRaises(ValueError):
                lab.main(args[:-1] + ["--out-dir", str(tmp / "out2")])
            (rd / "opus_extra.json").unlink()
            (rd / "sonnet-02.json").write_text(json.dumps([rec("P999", 0.5)]))
            with self.assertRaises(ValueError):
                lab.main(args[:-1] + ["--out-dir", str(tmp / "out2")])


if __name__ == "__main__":
    unittest.main()
