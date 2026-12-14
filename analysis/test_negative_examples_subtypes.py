import json
import tempfile
import unittest
from pathlib import Path

from analysis import negative_examples_subtypes as st


def rec(auditor, a1="equivalent", a2="yes", a3="no", run_id="r1"):
    return {"run_id": run_id, "auditor": auditor, "A1": a1, "A2": a2, "A3": a3, "rationale": "x"}


class SubtypeTest(unittest.TestCase):
    def test_attributed_needs_all_three(self):
        both = [rec("opus"), rec("sonnet")]
        self.assertEqual(st.subtype(True, both)["subtype"], "attributed")
        self.assertEqual(st.subtype(False, both)["subtype"], "unattributed")
        with self.assertRaises(LookupError):  # missing evidence is pending, never "unattributed"
            st.subtype(None, both)
        self.assertEqual(st.subtype(True, [rec("opus"), rec("sonnet", a2="partial")])["subtype"], "unattributed")

    def test_equivalent_and_different_correct_agree(self):
        r = st.subtype(True, [rec("opus", a1="equivalent"), rec("sonnet", a1="different_correct")])
        self.assertEqual(r["subtype"], "attributed")
        self.assertEqual(r["A1"], "correct")
        self.assertFalse(r["tiebreak_used"])

    def test_precedence_leak_over_bypass_over_incorrect(self):
        self.assertEqual(st.subtype(True, [rec("opus", a1="bypass", a3="yes"),
                                           rec("sonnet", a1="bypass", a3="yes")])["subtype"], "leak")
        self.assertEqual(st.subtype(True, [rec("opus", a1="bypass"), rec("sonnet", a1="bypass")])["subtype"], "bypass")
        self.assertEqual(st.subtype(True, [rec("opus", a1="incorrect"),
                                           rec("sonnet", a1="incorrect")])["subtype"], "incorrect")

    def test_a1_split_needs_tiebreak(self):
        recs = [rec("opus", a1="equivalent"), rec("sonnet", a1="bypass")]
        with self.assertRaises(st.NeedsTiebreak):
            st.subtype(True, recs)
        self.assertEqual(st.subtype(True, recs + [rec("tiebreak", a1="bypass")])["subtype"], "bypass")
        self.assertEqual(st.subtype(True, recs + [rec("tiebreak", a1="different_correct")])["subtype"], "attributed")

    def test_a3_split_needs_tiebreak(self):
        recs = [rec("opus", a3="yes"), rec("sonnet", a3="no")]
        with self.assertRaises(st.NeedsTiebreak):
            st.subtype(True, recs)
        self.assertEqual(st.subtype(True, recs + [rec("tiebreak", a3="yes")])["subtype"], "leak")

    def test_tiebreak_never_supplies_a2(self):
        recs = [rec("opus", a2="yes"), rec("sonnet", a2="no"), rec("tiebreak", a2="yes")]
        r = st.subtype(True, recs)
        self.assertEqual(r["subtype"], "unattributed")
        self.assertFalse(r["both_A2_yes"])

    def test_duplicates_and_tiebreak_flag(self):
        with self.assertRaises(ValueError):
            st.subtype(True, [rec("opus", a1="bypass"), rec("opus"), rec("sonnet")])
        r = st.subtype(True, [rec("opus"), rec("sonnet"), rec("tiebreak", a1="bypass")])
        self.assertFalse(r["tiebreak_used"])  # primaries agreed; the tie-break record is ignored
        self.assertEqual(r["subtype"], "attributed")

    def test_bad_answers_rejected(self):
        with self.assertRaises(ValueError):
            st.subtype(True, [rec("opus", a1="maybe"), rec("sonnet")])
        with self.assertRaises(ValueError):
            st.subtype(True, [rec("haiku"), rec("sonnet")])

    def test_case_and_space_insensitive(self):
        r = st.subtype(True, [rec("opus", a1=" Equivalent "), rec("sonnet", a2="YES")])
        self.assertEqual(r["subtype"], "attributed")

    def test_runs_and_pending(self):
        mech = [{"run_id": "r1", "hunk_attributed": True}, {"run_id": "r2", "hunk_attributed": True},
                {"run_id": "r4", "hunk_attributed": None}]
        auditors = [rec("opus"), rec("sonnet"),
                    rec("opus", run_id="r2", a1="bypass"), rec("sonnet", run_id="r2", a1="equivalent"),
                    rec("opus", run_id="r3"), rec("sonnet", run_id="r3"),
                    rec("opus", run_id="r4"), rec("sonnet", run_id="r4")]
        out, pending = st.subtype_runs(mech, auditors, ["r1", "r2", "r3", "r4"])
        self.assertEqual(out["r1"]["subtype"], "attributed")
        # r3 has no audit row and r4 lacks evidence: both pending, never "unattributed"
        self.assertEqual({p["run_id"] for p in pending}, {"r2", "r3", "r4"})
        self.assertIn("tiebreak on A1", [p["needs"] for p in pending if p["run_id"] == "r2"][0])

    def test_a2_agreement(self):
        res = {"a": {"both_A2_yes": True, "hunk_attributed": True},
               "b": {"both_A2_yes": False, "hunk_attributed": True},
               "c": {"both_A2_yes": False, "hunk_attributed": None},
               "d": {"both_A2_yes": True, "hunk_attributed": False}}
        t = st.a2_agreement(res)
        self.assertEqual((t["both_yes_and_hunk"], t["not_both_yes_and_hunk"], t["not_both_yes_not_hunk"],
                          t["both_yes_not_hunk"]), (1, 1, 1, 1))
        self.assertEqual(t["agreement"], 0.5)
        self.assertIsNone(st.a2_agreement({})["agreement"])

    def test_cli_exit_codes(self):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            (d / "audit.json").write_text(json.dumps({"runs": [{"run_id": "r1", "hunk_attributed": True}]}))
            (d / "aud.json").write_text(json.dumps([rec("opus"), rec("sonnet")]))
            (d / "rep.json").write_text(json.dumps({"runs": [{"run_id": "r1", "bucket": "pos"},
                                                             {"run_id": "r9", "bucket": "neg_halted"}]}))
            import contextlib, io
            with contextlib.redirect_stdout(io.StringIO()):
                rc = st.main(["--audit-json", str(d / "audit.json"), "--auditors", str(d / "aud.json"),
                              "--report-json", str(d / "rep.json"), "--out", str(d / "o.json")])
            self.assertEqual(rc, 0)
            self.assertEqual(json.loads((d / "o.json").read_text())["subtypes"]["r1"]["subtype"], "attributed")
            (d / "aud.json").write_text(json.dumps([rec("opus")]))
            with contextlib.redirect_stdout(io.StringIO()):
                rc = st.main(["--audit-json", str(d / "audit.json"), "--auditors", str(d / "aud.json"),
                              "--report-json", str(d / "rep.json"), "--out", str(d / "o.json")])
            self.assertEqual(rc, 3)


if __name__ == "__main__":
    unittest.main()
