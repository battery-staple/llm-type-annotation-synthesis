#!/usr/bin/env python3
"""Negative-examples study: aggregate blind fit ratings into labels (plan sections 2.2 and 3.2).

Inputs:
  --ratings-dir  files named opus-*.json, sonnet-*.json and adjudicator-*.json, each a JSON
                 array of per-packet records as specified in rater_instructions.md
  --mapping      packet_mapping.json from make_packets.py (packet code -> original id)
  --benchmarks   benchmarks.yaml (families, old expected_fit)
  --idmap        docs/negative_examples/id_map.json
  --candidates   docs/negative_examples/candidates (curator strata of the new candidates)
  --frame        frame.json: {original id: {"in_frame": bool, "reason": str}} (optional)
  --prior-runs   prior_runs.json: {original id: count} (optional)

Outputs (--out-dir): labels.json, fit_ratings.json, reliability.json, and
needs_adjudication.json, which lists packets still waiting for an adjudicator record.
Free text (best_discipline, defect_class, rationale) of private repositories (cmsx) goes to
--private-out instead of fit_ratings.json.

With --write-benchmarks, the label keys are written into benchmarks.yaml (idempotent; entries
without a final label are left untouched). With --add-candidates-from BATCH_MANIFEST as well,
every in-frame candidate missing from benchmarks.yaml is first added under its original id,
copied block for block from the batch manifest. Writing refuses while any labelled in-frame
benchmark has no entry in benchmarks.yaml.
"""

from __future__ import annotations

import argparse
import json
import math
import re
from collections import Counter
from pathlib import Path
from typing import Optional, Sequence

HIGH, LOW = 0.65, 0.35
CAP = 0.35
DISAGREE = 0.30
CRITERIA = ("F1", "F2", "F3", "F4")
TRI = ("yes", "no", "unclear")
PRIVATE_REPOS = {"cmsx"}
FREE_TEXT = ("best_discipline", "defect_class", "rationale")
LABEL_KEYS = ("expected_result", "expected_fit_p", "curation_stratum", "localized_fix")
# The rater output schema (rater_instructions.md, "Output format"). Other keys are dropped, so
# no stray free text of a private repository reaches the public fit_ratings.json.
RECORD_KEYS = ("packet", "p_fit", "p_findable") + CRITERIA + ("localized_fix",) + FREE_TEXT
RATING_KINDS = ("opus", "sonnet", "adjudicator")
CANDIDATES_HEADER = "  # --- Negative-examples study candidates (docs/negative_examples_plan.md) ---\n"


# --------------------------------------------------------------------------
# Per-record rules
# --------------------------------------------------------------------------

def label_of(p: float) -> str:
    return "high" if p >= HIGH else "low" if p <= LOW else "medium"


def validate(rec: dict, source: str) -> dict:
    out = {k: rec[k] for k in RECORD_KEYS if k in rec}
    for key in ("p_fit", "p_findable"):
        v = out.get(key)
        if not isinstance(v, (int, float)) or not 0.0 <= float(v) <= 1.0:
            raise ValueError(f"{source} {rec.get('packet')}: {key} must be a number in [0, 1], got {v!r}")
        out[key] = float(v)
    for key in CRITERIA + ("localized_fix",):
        v = str(out.get(key, "")).strip().lower()
        if v not in TRI:
            raise ValueError(f"{source} {rec.get('packet')}: {key} must be yes/no/unclear, got {out.get(key)!r}")
        out[key] = v
    return out


def capped(rec: dict) -> float:
    """Consistency rule: any criterion rated 'no' caps p_fit at 0.35."""
    return min(rec["p_fit"], CAP) if any(rec[c] == "no" for c in CRITERIA) else rec["p_fit"]


def needs_adjudication(a: dict, b: dict) -> bool:
    pa, pb = capped(a), capped(b)
    loc = {a["localized_fix"], b["localized_fix"]}
    # rounded: 1.0 - 0.7 is 0.30000000000000004 in floating point, which is not "more than 0.30"
    return round(abs(pa - pb), 9) > DISAGREE or label_of(pa) != label_of(pb) or ("yes" in loc and len(loc) > 1)


def _agree(x: str, y: str) -> str:
    return x if x == y else "unclear"


def aggregate(a: dict, b: dict, adj: Optional[dict]) -> dict:
    """Combine two primary ratings (and an adjudication when required) into the final record."""
    p_findable = (a["p_findable"] + b["p_findable"]) / 2
    if needs_adjudication(a, b):
        if adj is None:
            raise LookupError("adjudication required")
        criteria = {c: adj[c] for c in CRITERIA}
        p_fit = capped(adj)
        localized = adj["localized_fix"]
        adjudicated = True
    else:
        criteria = {c: _agree(a[c], b[c]) for c in CRITERIA}
        p_fit = (capped(a) + capped(b)) / 2
        localized = _agree(a["localized_fix"], b["localized_fix"])
        adjudicated = False
    f124 = [criteria[c] for c in ("F1", "F2", "F4")]
    no_f3 = "low" if "no" in f124 else "high" if all(v == "yes" for v in f124) else "medium"
    return {"p_fit": round(p_fit, 4), "label": label_of(p_fit), "p_findable": round(p_findable, 4),
            "localized_fix": localized, "label_without_f3": no_f3, "adjudicated": adjudicated, **criteria}


# --------------------------------------------------------------------------
# Reliability
# --------------------------------------------------------------------------

def krippendorff_alpha_ordinal(pairs: Sequence[tuple[str, str]], order: Sequence[str] = ("low", "medium", "high")
                               ) -> Optional[float]:
    """Krippendorff's alpha, ordinal metric, two coders, no missing values."""
    if not pairs:
        return None
    idx = {v: i for i, v in enumerate(order)}
    k = len(order)
    o = [[0.0] * k for _ in range(k)]           # coincidence matrix
    for x, y in pairs:
        i, j = idx[x], idx[y]
        o[i][j] += 1
        o[j][i] += 1
    n_c = [sum(row) for row in o]
    n = sum(n_c)
    if n <= 1:
        return None

    def delta2(c: int, d: int) -> float:
        lo, hi = min(c, d), max(c, d)
        return (sum(n_c[lo:hi + 1]) - (n_c[c] + n_c[d]) / 2) ** 2

    d_o = sum(o[c][d] * delta2(c, d) for c in range(k) for d in range(k))
    d_e = sum(n_c[c] * n_c[d] * delta2(c, d) for c in range(k) for d in range(k)) / (n - 1)
    if d_e == 0:
        return None
    return 1 - d_o / d_e


def _ranks(xs: Sequence[float]) -> list[float]:
    order = sorted(range(len(xs)), key=lambda i: xs[i])
    ranks = [0.0] * len(xs)
    i = 0
    while i < len(order):
        j = i
        while j + 1 < len(order) and xs[order[j + 1]] == xs[order[i]]:
            j += 1
        for t in range(i, j + 1):
            ranks[order[t]] = (i + j) / 2 + 1
        i = j + 1
    return ranks


def spearman(xs: Sequence[float], ys: Sequence[float]) -> Optional[float]:
    if len(xs) < 3:
        return None
    rx, ry = _ranks(xs), _ranks(ys)
    mx, my = sum(rx) / len(rx), sum(ry) / len(ry)
    sxy = sum((a - mx) * (b - my) for a, b in zip(rx, ry))
    sx = math.sqrt(sum((a - mx) ** 2 for a in rx))
    sy = math.sqrt(sum((b - my) ** 2 for b in ry))
    return sxy / (sx * sy) if sx and sy else None


def cohen_kappa(a: Sequence[str], b: Sequence[str]) -> Optional[float]:
    if not a:
        return None
    n = len(a)
    po = sum(x == y for x, y in zip(a, b)) / n
    ca, cb = Counter(a), Counter(b)
    pe = sum(ca[c] * cb[c] for c in set(ca) | set(cb)) / (n * n)
    return (po - pe) / (1 - pe) if pe < 1 else None


# --------------------------------------------------------------------------
# benchmarks.yaml
# --------------------------------------------------------------------------

def split_registry(text: str) -> tuple[str, list[tuple[str, str]], str]:
    """(header, [(id, block)], families_section); header + blocks + families == text."""
    fam_at = text.find("\nfamilies:")
    body, families = (text[:fam_at + 1], text[fam_at + 1:]) if fam_at >= 0 else (text, "")
    starts = [m.start() for m in re.finditer(r'^  - id: "([^"]+)"', body, re.M)]
    header = body[: starts[0]] if starts else body
    blocks = []
    for i, s in enumerate(starts):
        e = starts[i + 1] if i + 1 < len(starts) else len(body)
        block = body[s:e]
        blocks.append((re.match(r'  - id: "([^"]+)"', block).group(1), block))
    return header, blocks, families


def _scalar(block: str, key: str) -> Optional[str]:
    m = re.search(r'^    ' + key + r':\s*"?([^"\n]*)"?\s*$', block, re.M)
    return m.group(1).strip() if m else None


def parse_families(families_text: str) -> dict[str, list[str]]:
    fams: dict[str, list[str]] = {}
    current = None
    in_members = False
    for line in families_text.splitlines():
        m = re.match(r'^  - id: "([^"]+)"', line)
        if m:
            current, in_members = m.group(1), False
            fams[current] = []
            continue
        if re.match(r"^    benchmarks:\s*$", line):
            in_members = True
            continue
        m = re.match(r'^      - "([^"]+)"', line)
        if m and current and in_members:
            fams[current].append(m.group(1))
        elif re.match(r"^    \S", line):
            in_members = False
    return fams


def clusters(families: dict[str, list[str]]) -> dict[str, str]:
    """Connected components of family membership: benchmark -> cluster id."""
    parent: dict[str, str] = {}

    def find(x: str) -> str:
        while parent.setdefault(x, x) != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    for fam, members in families.items():
        node = "family:" + fam
        find(node)
        for m in members:
            parent[find(m)] = find(node)
    comps: dict[str, list[str]] = {}
    for fam in families:
        comps.setdefault(find("family:" + fam), []).append(fam)
    name = {root: "+".join(sorted(fams)) for root, fams in comps.items()}
    return {m: name[find(m)] for members in families.values() for m in members}


def write_labels_into_registry(text: str, labels: dict[str, dict]) -> str:
    """Set the four label keys on every labelled entry (idempotent). Entries without a final
    label, and all other text, are left untouched."""
    header, blocks, families = split_registry(text)
    out = []
    for bid, block in blocks:
        lab = labels.get(bid)
        if lab is not None and lab.get("label") is not None:
            lines = [ln for ln in block.split("\n") if not re.match(r"^    (" + "|".join(LABEL_KEYS) + r"):", ln)]
            block = "\n".join(lines)
            new = [f'    expected_result: "{lab["label"]}"', f'    expected_fit_p: {lab["p_fit"]}',
                   f'    curation_stratum: "{lab["curation_stratum"]}"',
                   f'    localized_fix: "{lab["localized_fix"]}"']
            lines = block.split("\n")
            anchor = next((i for i, ln in enumerate(lines) if ln.startswith("    expected_fit:")), None)
            if anchor is None:
                anchor = next(i for i, ln in enumerate(lines) if ln.startswith("    description:"))
            lines[anchor + 1:anchor + 1] = new
            block = "\n".join(lines)
        out.append(block)
    return header + "".join(out) + families


def add_candidates(registry_text: str, manifest_text: str, idmap: dict, original_ids: Sequence[str]) -> str:
    """Add the given candidates to the registry under their original ids, copying each block of the
    batch manifest verbatim apart from its id line. Ids already in the registry are skipped."""
    _, reg_blocks, _ = split_registry(registry_text)
    present = {bid for bid, _ in reg_blocks}
    by_original = {m["id"]: opaque for opaque, m in idmap.items()}
    _, man_blocks, _ = split_registry(manifest_text)
    manifest = dict(man_blocks)
    new = []
    for orig in original_ids:
        if orig in present:
            continue
        opaque = by_original.get(orig)
        if opaque is None or opaque not in manifest:
            raise SystemExit(f"candidate {orig} is not in the batch manifest")
        block = manifest[opaque].rstrip("\n") + "\n"
        new.append(block.replace(f'  - id: "{opaque}"', f'  - id: "{orig}"', 1))
    if not new:
        return registry_text
    # Insert after the last entry: before the families section and the comment and blank lines that
    # head it (column-0 comments only; commented-out entries are indented and stay above).
    fam = registry_text.find("\nfamilies:")
    at = fam + 1 if fam >= 0 else len(registry_text)
    while at > 0:
        prev_start = registry_text.rfind("\n", 0, at - 1) + 1
        prev = registry_text[prev_start:at - 1]
        if prev.strip() and not prev.startswith("#"):
            break
        at = prev_start
    # later additions go after the candidates already added, still before the families comment
    section = "" if CANDIDATES_HEADER in registry_text else CANDIDATES_HEADER
    return registry_text[:at] + section + "".join(new) + registry_text[at:]


# --------------------------------------------------------------------------
# Main
# --------------------------------------------------------------------------

def load_ratings(ratings_dir: Path) -> dict[str, dict[str, dict]]:
    out: dict[str, dict[str, dict]] = {k: {} for k in RATING_KINDS}
    for path in sorted(ratings_dir.glob("*.json")):
        m = re.fullmatch(r"(" + "|".join(RATING_KINDS) + r")-\d+\.json", path.name)
        if not m:
            raise ValueError(f"unexpected file in the ratings directory: {path.name} "
                             f"(expected {'/'.join(RATING_KINDS)}-NN.json)")
        kind = m.group(1)
        for rec in json.loads(path.read_text(encoding="utf-8")):
            code = rec["packet"]
            if code in out[kind]:
                raise ValueError(f"duplicate {kind} rating for {code} in {path.name}")
            out[kind][code] = validate(rec, path.name)
    return out


def build(ratings: dict, mapping: dict, registry_text: str, idmap: dict, strata: dict[str, str],
          frame: dict, prior_runs: dict) -> tuple[dict, dict, dict, list, dict]:
    header, blocks, families_text = split_registry(registry_text)
    old_fit = {bid: _scalar(b, "expected_fit") for bid, b in blocks}
    cluster_of = clusters(parse_families(families_text))
    repo_of = {m["id"]: opaque.rsplit("-b", 1)[0] for opaque, m in idmap.items()}
    labels, public, private, pending = {}, {}, {}, []
    unknown = sorted({c for recs in ratings.values() for c in recs} - set(mapping["packets"]))
    if unknown:
        raise ValueError(f"ratings for packet codes not in the mapping: {unknown}")
    for code, entry in sorted(mapping["packets"].items()):
        bid = entry["id"]
        a, b = ratings["opus"].get(code), ratings["sonnet"].get(code)
        if a is None or b is None:
            pending.append({"packet": code, "missing": [k for k, r in (("opus", a), ("sonnet", b)) if r is None]})
            continue
        try:
            agg = aggregate(a, b, ratings["adjudicator"].get(code))
        except LookupError:
            pending.append({"packet": code, "missing": ["adjudicator"]})
            continue
        repo = repo_of.get(bid, bid.split("-")[0])
        f = frame.get(bid, {})
        labels[bid] = {**agg, "packet": code, "repo": repo, "curation_stratum": strata.get(bid, "original"),
                       "cluster": cluster_of.get(bid, bid), "old_expected_fit": old_fit.get(bid),
                       "prior_runs": prior_runs.get(bid), "in_frame": f.get("in_frame"),
                       "frame_reason": f.get("reason")}
        records = {k: dict(r) for k, r in (("opus", a), ("sonnet", b), ("adjudicator", ratings["adjudicator"].get(code)))
                   if r is not None}
        if repo in PRIVATE_REPOS:
            private[bid] = {k: {t: r.get(t) for t in FREE_TEXT} for k, r in records.items()}
            for r in records.values():
                for t in FREE_TEXT:
                    r.pop(t, None)
        public[bid] = records
    pairs = [(ratings["opus"][c], ratings["sonnet"][c]) for c in sorted(mapping["packets"])
             if c in ratings["opus"] and c in ratings["sonnet"]]
    reliability = {
        "n_pairs": len(pairs),
        "krippendorff_alpha_ordinal_labels": krippendorff_alpha_ordinal(
            [(label_of(capped(x)), label_of(capped(y))) for x, y in pairs]),
        "spearman_p_fit": spearman([capped(x) for x, _ in pairs], [capped(y) for _, y in pairs]),
        "spearman_p_findable": spearman([x["p_findable"] for x, _ in pairs], [y["p_findable"] for _, y in pairs]),
        "per_criterion": {c: {"agreement": (sum(x[c] == y[c] for x, y in pairs) / len(pairs)) if pairs else None,
                              "cohen_kappa": cohen_kappa([x[c] for x, _ in pairs], [y[c] for _, y in pairs])}
                          for c in CRITERIA + ("localized_fix",)},
        "adjudicated": sum(1 for v in labels.values() if v["adjudicated"]),
        "label_counts": dict(Counter(v["label"] for v in labels.values())),
        "label_by_stratum": {s: dict(Counter(v["label"] for v in labels.values() if v["curation_stratum"] == s))
                             for s in sorted({v["curation_stratum"] for v in labels.values()})},
    }
    # Benchmarks in the frame file without a final rating (excluded from rating, or pending) get an
    # unlabelled entry, so the report sees in_frame for every benchmark and never drops one.
    for bid, f in sorted(frame.items()):
        if bid not in labels:
            labels[bid] = {"label": None, "p_fit": None, "unrated": True,
                           "repo": repo_of.get(bid, bid.split("-")[0]),
                           "curation_stratum": strata.get(bid, "original"), "cluster": cluster_of.get(bid, bid),
                           "old_expected_fit": old_fit.get(bid), "prior_runs": prior_runs.get(bid),
                           "in_frame": f.get("in_frame"), "frame_reason": f.get("reason")}
    return labels, public, private, pending, reliability


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--ratings-dir", required=True)
    ap.add_argument("--mapping", required=True)
    ap.add_argument("--benchmarks", default="benchmarks.yaml")
    ap.add_argument("--idmap", default="docs/negative_examples/id_map.json")
    ap.add_argument("--candidates", default="docs/negative_examples/candidates")
    ap.add_argument("--frame")
    ap.add_argument("--prior-runs")
    ap.add_argument("--out-dir", default="docs/negative_examples")
    ap.add_argument("--private-out", default="docs/private/negative_examples/cmsx_fit_text.json")
    ap.add_argument("--write-benchmarks", action="store_true")
    ap.add_argument("--add-candidates-from", metavar="BATCH_MANIFEST",
                    help="with --write-benchmarks: add in-frame candidates missing from benchmarks.yaml")
    args = ap.parse_args(argv)
    if args.add_candidates_from and not args.write_benchmarks:
        raise SystemExit("--add-candidates-from requires --write-benchmarks")
    if args.write_benchmarks and not args.frame:
        # Without the frame, an in-frame benchmark lacking a final label could not be detected.
        raise SystemExit("--write-benchmarks requires --frame")
    ratings = load_ratings(Path(args.ratings_dir))
    mapping = json.loads(Path(args.mapping).read_text(encoding="utf-8"))
    registry = Path(args.benchmarks).read_text(encoding="utf-8")
    idmap = json.loads(Path(args.idmap).read_text(encoding="utf-8"))
    strata = {}
    for path in sorted(Path(args.candidates).glob("*.json")):
        for c in json.loads(path.read_text(encoding="utf-8")):
            strata[c["proposed_id"]] = c["stratum"]
    frame = json.loads(Path(args.frame).read_text(encoding="utf-8")) if args.frame else {}
    prior = json.loads(Path(args.prior_runs).read_text(encoding="utf-8")) if args.prior_runs else {}
    labels, public, private, pending, reliability = build(ratings, mapping, registry, idmap, strata, frame, prior)
    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    (out / "labels.json").write_text(json.dumps(labels, indent=1, sort_keys=True), encoding="utf-8")
    (out / "fit_ratings.json").write_text(json.dumps(public, indent=1, sort_keys=True), encoding="utf-8")
    (out / "reliability.json").write_text(json.dumps(reliability, indent=1, sort_keys=True), encoding="utf-8")
    (out / "needs_adjudication.json").write_text(json.dumps(pending, indent=1), encoding="utf-8")
    if private:
        Path(args.private_out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.private_out).write_text(json.dumps(private, indent=1, sort_keys=True), encoding="utf-8")
    unrated_in_frame = sorted(b for b, v in labels.items() if v.get("unrated") and v.get("in_frame"))
    if args.write_benchmarks:
        # The labels are committed with benchmarks.yaml before the batch (plan section 3.2): an in-frame
        # benchmark without a final label would silently drop out of H1 and the confusion matrix.
        if pending:
            raise SystemExit(f"{len(pending)} packets are not final; not writing benchmarks.yaml")
        if unrated_in_frame:
            raise SystemExit(f"{len(unrated_in_frame)} in-frame benchmark(s) have no final label: "
                             f"{unrated_in_frame[:10]}; not writing benchmarks.yaml")
        text = registry
        if args.add_candidates_from:
            candidates = {m["id"] for m in idmap.values() if m.get("kind") == "candidate"}
            survivors = sorted(b for b, v in labels.items() if v.get("in_frame") is True and b in candidates)
            text = add_candidates(text, Path(args.add_candidates_from).read_text(encoding="utf-8"), idmap, survivors)
        _, blocks, _ = split_registry(text)
        absent = sorted(set(b for b, v in labels.items() if v.get("label") is not None and v.get("in_frame"))
                        - {bid for bid, _ in blocks})
        if absent:
            raise SystemExit(f"{len(absent)} labelled in-frame benchmark(s) have no entry in {args.benchmarks}: "
                             f"{absent[:10]}; pass --add-candidates-from BATCH_MANIFEST")
        Path(args.benchmarks).write_text(write_labels_into_registry(text, labels), encoding="utf-8")
    print(json.dumps({"labelled": sum(1 for v in labels.values() if v.get("label") is not None),
                      "unrated_frame_entries": sum(1 for v in labels.values() if v.get("unrated")),
                      "pending": len(pending), **reliability}, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
