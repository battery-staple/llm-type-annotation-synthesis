#!/usr/bin/env python3
"""Negative-examples study: sub-type every full_success from the audit (plan sections 2.5 and 8).

One rule for both cells (TP on `high`, FP on `low`, and successes on `medium`), first match wins:

  1. leak        A3 = yes (a single-use tag encodes the answer)
  2. bypass      A1 = bypass (a band-aid that leaves the defective API wrong)
  3. incorrect   A1 = incorrect
  4. attributed  the mechanical hunk-level check holds, BOTH primary auditors answer A2 = yes,
                 and A1 = correct (equivalent or different-but-correct)
                 (called "typedriven" for FPs)
  5. unattributed otherwise

A1 classes: equivalent and different_correct are both "correct", so primary auditors who
give those two answers agree. A1 and A3 disagreements between the two primary auditors
are settled by the tie-break auditor. A2 is never settled by the tie-breaker: attribution
needs both primary auditors to say yes.

Auditor records (JSON array), one per run and auditor:
  {"run_id": "...", "auditor": "opus" | "sonnet" | "tiebreak",
   "A1": "equivalent" | "different_correct" | "bypass" | "incorrect",
   "A2": "yes" | "partial" | "no", "A3": "yes" | "no", "rationale": "..."}
Mechanical rows: the "runs" of analysis/negative_examples_audit.py output (run_id, hunk_attributed).
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Optional, Sequence

from analysis.negative_examples_audit import audited_success_runs

A1_VALUES = {"equivalent": "correct", "different_correct": "correct", "bypass": "bypass", "incorrect": "incorrect"}
A2_VALUES = {"yes", "partial", "no"}
A3_VALUES = {"yes", "no"}
PRIMARY = ("opus", "sonnet")
SUBTYPES = ("leak", "bypass", "incorrect", "attributed", "unattributed")


class NeedsTiebreak(LookupError):
    pass


def _validate(rec: dict) -> dict:
    out = {k: (str(v).strip().lower() if isinstance(v, str) else v) for k, v in rec.items()}
    if out.get("auditor") not in PRIMARY + ("tiebreak",):
        raise ValueError(f"{rec.get('run_id')}: unknown auditor {rec.get('auditor')!r}")
    if out.get("A1") not in A1_VALUES or out.get("A2") not in A2_VALUES or out.get("A3") not in A3_VALUES:
        raise ValueError(f"{rec.get('run_id')}/{out['auditor']}: bad answer in {rec}")
    return out


def _settle(question: str, a: dict, b: dict, tie: Optional[dict],
            classes: Optional[dict] = None) -> tuple[str, bool]:
    """The agreed answer, or the tie-breaker's; second item: whether the tie-break was used."""
    va, vb = a[question], b[question]
    if classes is not None:
        va, vb = classes[va], classes[vb]
    if va == vb:
        return va, False
    if tie is None:
        raise NeedsTiebreak(question)
    return (classes[tie[question]] if classes is not None else tie[question]), True


def subtype(hunk_attributed: Optional[bool], records: Sequence[dict]) -> dict:
    """Sub-type one full_success from its mechanical check and auditor records.

    hunk_attributed None means the audit lacked evidence for the run; that is never read as
    "not attributed" (it would lower FP-typedriven), so the run stays pending.
    """
    if hunk_attributed is None:
        raise LookupError("no mechanical evidence (audit row missing or incomplete)")
    by: dict = {}
    for r in map(_validate, records):
        if r["auditor"] in by:
            raise ValueError(f"{r.get('run_id')}: duplicate {r['auditor']} record")
        by[r["auditor"]] = r
    if not all(p in by for p in PRIMARY):
        raise LookupError(f"missing primary auditor: have {sorted(by)}")
    a, b, tie = by["opus"], by["sonnet"], by.get("tiebreak")
    a1, tie_a1 = _settle("A1", a, b, tie, A1_VALUES)
    a3, tie_a3 = _settle("A3", a, b, tie)
    both_a2_yes = a["A2"] == "yes" and b["A2"] == "yes"
    if a3 == "yes":
        kind = "leak"
    elif a1 == "bypass":
        kind = "bypass"
    elif a1 == "incorrect":
        kind = "incorrect"
    elif hunk_attributed and both_a2_yes and a1 == "correct":
        kind = "attributed"
    else:
        kind = "unattributed"
    return {"subtype": kind, "A1": a1, "A3": a3, "both_A2_yes": both_a2_yes,
            "hunk_attributed": hunk_attributed, "tiebreak_used": tie_a1 or tie_a3}


def subtype_runs(mechanical_rows: Sequence[dict], auditor_records: Sequence[dict],
                 run_ids: Sequence[str]) -> tuple[dict, list]:
    """Sub-types for the given runs; returns (results by run_id, runs still needing a tie-break or audit)."""
    mech = {r["run_id"]: r for r in mechanical_rows}
    recs: dict[str, list[dict]] = {}
    for r in auditor_records:
        recs.setdefault(r["run_id"], []).append(r)
    out, pending = {}, []
    for rid in run_ids:
        try:
            if rid not in mech:
                raise LookupError("no audit row for this run")
            out[rid] = subtype(mech[rid].get("hunk_attributed"), recs.get(rid, []))
        except NeedsTiebreak as e:
            pending.append({"run_id": rid, "needs": f"tiebreak on {e.args[0]}"})
        except LookupError as e:
            pending.append({"run_id": rid, "needs": str(e)})
    return out, pending


def a2_agreement(results: dict) -> dict:
    """How often both primary auditors' A2 = yes coincides with the hunk-level check (plan section 8).

    Auditors see the hunk-level evidence before answering A2, so the two are not independent; this
    table shows how far A2 merely repeats the mechanical check.
    """
    table = {"both_yes_and_hunk": 0, "both_yes_not_hunk": 0, "not_both_yes_and_hunk": 0,
             "not_both_yes_not_hunk": 0}
    for r in results.values():
        a2 = "both_yes" if r["both_A2_yes"] else "not_both_yes"
        hunk = "hunk" if r["hunk_attributed"] else "not_hunk"
        table[f"{a2}_and_{hunk}" if hunk == "hunk" else f"{a2}_{hunk}"] += 1
    n = sum(table.values())
    table["agreement"] = ((table["both_yes_and_hunk"] + table["not_both_yes_not_hunk"]) / n) if n else None
    return table


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--audit-json", required=True, help="output of negative_examples_audit.py")
    ap.add_argument("--auditors", required=True, help="JSON array of auditor records")
    ap.add_argument("--report-json", required=True, help="--json-out of negative_examples_report.py")
    ap.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    mech = json.loads(Path(args.audit_json).read_text(encoding="utf-8"))["runs"]
    auditors = json.loads(Path(args.auditors).read_text(encoding="utf-8"))
    report_runs = json.loads(Path(args.report_json).read_text(encoding="utf-8"))["runs"]
    success_ids = audited_success_runs(report_runs)   # the toy benchmark is never audited
    results, pending = subtype_runs(mech, auditors, success_ids)
    agreement = a2_agreement(results)
    Path(args.out).write_text(json.dumps({"subtypes": results, "pending": pending, "a2_vs_hunk": agreement},
                                         indent=1), encoding="utf-8")
    print(json.dumps({"subtyped": len(results), "pending": pending, "a2_vs_hunk": agreement}, indent=1))
    return 0 if not pending else 3


if __name__ == "__main__":
    raise SystemExit(main())
