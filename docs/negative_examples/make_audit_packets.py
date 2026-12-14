#!/usr/bin/env python3
"""Build blind audit packets for every full_success (plan section 8), and convert auditor output.

Build:
  make_audit_packets.py build --report-json report.json --audit-json audit.json \
      --manifest FRAME_MANIFEST.yaml --repo-root . --sandbox AUDIT_ENV \
      --mapping-out MAPPING.json

Writes AUDIT_ENV/audits/R###.md (shuffled with a fixed seed) and MAPPING.json (packet code -> run
id, with each packet's sha256), which must live outside the sandbox. The mapping is append-only: a
rebuild keeps every existing code and packet (it refuses if one changed or its run is no longer
eligible) and numbers only newly eligible runs. A packet carries the human fix, the synthesized
qualifiers, the annotations, the initial checker errors, the fixer's patch and the mechanical
attribution evidence with its base rate. It carries no label, stratum, cell, benchmark id or run id:
checker errors are re-printed with repository-relative paths, and any remaining run id or home
directory is redacted. Packets cover the runs the sub-type script needs (the report's selected
full_success runs, without the toy benchmark).

Convert (one auditor's output to the records negative_examples_subtypes.py reads):
  make_audit_packets.py convert --mapping MAPPING.json --auditor opus|sonnet|tiebreak \
      --in AUDITOR_OUTPUT.json --out RECORDS.json
"""

from __future__ import annotations

import argparse
import hashlib
import json
import random
import re
import sys
from pathlib import Path
from typing import Optional

sys.path.insert(0, str(Path(__file__).resolve().parent))
sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
from make_packets import parse_manifest  # noqa: E402
from analysis.negative_examples_audit import (audited_success_runs, human_diff,  # noqa: E402
                                              parse_manifest as audit_manifest, synthesis_decision)

SEED = 20261215
MAX_SECTION = 30000
QUALIFIER_SUFFIX = ".java"
MAX_CONTINUATION = 8
DIAG_START = re.compile(r"^(\S.*?\.java):(\d+): (error|warning): ")
# Gradle and javac summary lines that end a diagnostic's continuation lines
NOISE = re.compile(r"^(> |\d+ (errors?|warnings?)$|FAILURE|BUILD |\* |Note: |warning: |error: |\[)")
WORKTREE_PREFIX = re.compile(r"^.*?/\.worktrees/run_[^/\s]+/[^/\s]+/")
HOME_DIR = re.compile(r"/(?:Users|home)/[^/\s]+")
RUN_DIR = re.compile(r"run_[0-9a-fA-F-]{8,}")


def _clip(text: Optional[str], limit: int = MAX_SECTION) -> str:
    if not text:
        return "(none)"
    text = text.rstrip()
    return text if len(text) <= limit else text[:limit] + "\n... (truncated)"


def _read(path: Optional[str]) -> Optional[str]:
    if not path:
        return None
    p = Path(path)
    return p.read_text(encoding="utf-8", errors="replace") if p.is_file() else None


def qualifier_sources(synthesis_dir: Optional[str]) -> str:
    if not synthesis_dir:
        return "(no synthesis bundle)"
    root = Path(synthesis_dir) / "custom_quals_src"
    files = sorted(root.rglob("*" + QUALIFIER_SUFFIX)) if root.is_dir() else []
    if not files:
        decision = synthesis_decision(Path(synthesis_dir))
        if decision.get("checker_category") == "builtin_checker":
            return f"No custom qualifiers: the built-in checker {decision.get('processor')}."
        return "(no qualifier sources in the synthesis bundle)"
    return "\n\n".join(f"// {f.relative_to(root)}\n{f.read_text(encoding='utf-8', errors='replace').rstrip()}"
                       for f in files)


def checker_error_section(log_text: Optional[str]) -> str:
    """The distinct checker errors of the log, each with its source and found/required lines, with
    repository-relative paths and host paths redacted. Gradle echoes every diagnostic again: blocks
    are de-duplicated on their first line (path, line and message, as the audit counts them), and the
    longest block of each is kept."""
    if log_text is None:
        return "(the initial checker log is missing)"
    lines = log_text.split("\n")
    blocks: dict[str, list[str]] = {}   # first line -> longest block
    i = 0
    while i < len(lines):
        m = DIAG_START.match(lines[i].strip())
        if not m or m.group(3) != "error":
            i += 1
            continue
        first = lines[i].strip()
        block = [WORKTREE_PREFIX.sub("", m.group(1)) + first[len(m.group(1)):]]
        j = i + 1
        while (j < len(lines) and len(block) <= MAX_CONTINUATION and lines[j].strip()
               and not DIAG_START.match(lines[j].strip()) and not NOISE.match(lines[j])):
            block.append(lines[j].rstrip())
            j += 1
        if len(block) > len(blocks.get(block[0], [])):
            blocks[block[0]] = block
        i = j
    if not blocks:
        return "(no checker errors in the log)"
    text = f"{len(blocks)} distinct error(s)\n\n" + "\n\n".join("\n".join(b) for b in blocks.values())
    # host paths can only come from the checker log; other sections are repository content
    return HOME_DIR.sub("~", RUN_DIR.sub("run_<redacted>", text))


def redact(text: str, run_id: str) -> str:
    """The run id never appears in a packet, in any section."""
    return text.replace(run_id, "<run>") if run_id else text


def packet(code: str, entry: dict, row: dict, base_rate: dict, repo_root: Path, diff_entry: dict) -> str:
    """diff_entry: the audit's manifest entry (with production and test roots), so the human fix
    shown here is the one the hunk-level check used."""
    paths = row.get("paths") or {}
    app = paths.get("application_dir")
    k, n = base_rate.get("k", 0), base_rate.get("n", 0)
    if row.get("missing") or row.get("hunk_attributed") is None:
        # build() never gets here: such runs get no packet (plan section 8).
        evidence = (f"- Hunk-level check: **unknown** (evidence missing: "
                    f"{', '.join(row.get('missing') or ['repair patch'])}).")
    else:
        evidence = (f"- Hunk-level check: **{'holds' if row['hunk_attributed'] else 'does not hold'}** "
                    f"(an initial checker error inside a human change region: {row.get('diag_in_region')}; "
                    f"the fixer's patch edits that region: {row.get('edit_in_region')}).")
    return redact("\n".join([
        f"# Audit packet {code}",
        "",
        f"- Repository mirror: `repos/{Path(entry['repo_url']).name}.git`",
        f"- Buggy parent C-1: `{entry['parent']}`",
        f"- Fixed commit C: `{entry['commit']}`",
        f"- Regression test: `{entry['test_class']}#{entry['test_method']}`",
        f"- Fix commit subject: {entry['description']}",
        "",
        "## Human fix (production diff, C-1 -> C)",
        "", "```diff", _clip(human_diff(repo_root, diff_entry)), "```", "",
        "## Type discipline designed by synthesis (qualifier sources)",
        "", "```java", _clip(qualifier_sources(paths.get("synthesis_dir"))), "```", "",
        "## Annotations added to C-1 (annotations.patch, relative to C-1)",
        "", "```diff", _clip(_read(app and str(Path(app) / "annotations.patch"))), "```", "",
        "## Initial checker errors (annotated C-1; annotated-file line numbers)",
        "", "```", _clip(checker_error_section(_read(app and str(Path(app) / "initial_checker_errors.log"))),
                         15000), "```", "",
        "## Fixer's patch (repair.patch, relative to annotated C-1)",
        "", "```diff", _clip(_read(paths.get("repair_patch"))), "```", "",
        "## Mechanical attribution evidence",
        "",
        evidence,
        f"- Base rate: the hunk-level check holds for {k} of {n} runs that reached repair, successful or not.",
        "",
    ]), row.get("run_id", ""))


def build(args: argparse.Namespace) -> int:
    report = json.loads(Path(args.report_json).read_text(encoding="utf-8"))
    audit = json.loads(Path(args.audit_json).read_text(encoding="utf-8"))
    sandbox, mapping_out = Path(args.sandbox).resolve(), Path(args.mapping_out).resolve()
    if sandbox in mapping_out.parents:
        raise SystemExit("the mapping must live outside the sandbox")
    manifest_text = Path(args.manifest).read_text(encoding="utf-8")
    manifest = {e["opaque"]: e for e in parse_manifest(manifest_text)}
    diff_entries = audit_manifest(manifest_text)
    rows = {r["run_id"]: r for r in audit["runs"]}
    base_rate = audit["summary"]["base_rates_all_reaching_repair"]["hunk_attributed"]
    runs = audited_success_runs(report["runs"])
    missing = [r for r in runs if r not in rows]
    if missing:
        raise SystemExit(f"full_success runs missing from the audit: {missing}")
    # A run whose mechanical evidence is missing stays pending in the sub-type script whatever the
    # auditors say, so it gets no packet until its evidence is recovered (plan section 8).
    no_evidence = [r for r in runs if rows[r].get("missing") or rows[r].get("hunk_attributed") is None]
    for rid in no_evidence:
        print(f"no packet for {rid}: evidence missing ({', '.join(rows[rid].get('missing') or ['repair patch'])})")
    runs = [r for r in runs if r not in no_evidence]
    out = sandbox / "audits"
    out.mkdir(parents=True, exist_ok=True)
    # The mapping is append-only: auditor answers refer to packet codes, so a rebuild (for example
    # after a run's evidence is recovered) keeps every existing code and packet unchanged and gives
    # new codes only to newly eligible runs.
    mapping, digests = {}, {}
    if mapping_out.exists():
        old = json.loads(mapping_out.read_text(encoding="utf-8"))
        mapping, digests = dict(old["packets"]), dict(old["sha256"])
        gone = sorted(rid for rid in mapping.values() if rid not in runs)
        if gone:
            raise SystemExit(f"runs with packets are no longer eligible: {gone}; refusing to rebuild")
        for code in sorted(mapping):
            f = out / f"{code}.md"
            if not f.is_file() or hashlib.sha256(f.read_bytes()).hexdigest() != digests[code]:
                raise SystemExit(f"packet {code} is missing or changed since the mapping was written")
        for stray in out.glob("R*.md"):   # left by a rebuild that crashed before writing the mapping
            if stray.stem not in mapping:
                stray.unlink()
    else:
        for stale in out.glob("R*.md"):
            stale.unlink()
    new_runs = [r for r in runs if r not in set(mapping.values())]
    first = max((int(c[1:]) for c in mapping), default=0) + 1
    order = list(range(len(new_runs)))
    random.Random(SEED + first - 1).shuffle(order)
    for n, idx in enumerate(order, first):
        rid = new_runs[idx]
        code = f"R{n:03d}"
        row = rows[rid]
        text = packet(code, manifest[row["opaque_id"]], row, base_rate, Path(args.repo_root).resolve(),
                      diff_entries[row["opaque_id"]])
        (out / f"{code}.md").write_text(text, encoding="utf-8")
        mapping[code] = rid
        digests[code] = hashlib.sha256((out / f"{code}.md").read_bytes()).hexdigest()
    mapping_out.write_text(json.dumps({"seed": SEED, "packets": mapping, "sha256": digests}, indent=1,
                                      sort_keys=True), encoding="utf-8")
    print(f"{len(new_runs)} new audit packets written to {out} ({len(mapping)} in all)")
    return 0


def convert(args: argparse.Namespace) -> int:
    mapping = json.loads(Path(args.mapping).read_text(encoding="utf-8"))["packets"]
    recs = json.loads(Path(getattr(args, "in")).read_text(encoding="utf-8"))
    out = []
    for r in recs:
        code = r.get("packet")
        if code not in mapping:
            raise SystemExit(f"unknown audit packet {code!r}")
        out.append({"run_id": mapping[code], "auditor": args.auditor, "A1": r.get("A1"), "A2": r.get("A2"),
                    "A3": r.get("A3"), "rationale": r.get("rationale"), "packet": code})
    Path(args.out).write_text(json.dumps(out, indent=1), encoding="utf-8")
    print(f"{len(out)} records")
    return 0


def main(argv: Optional[list] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    sub = ap.add_subparsers(dest="cmd", required=True)
    b = sub.add_parser("build")
    for flag in ("--report-json", "--audit-json", "--manifest", "--sandbox", "--mapping-out"):
        b.add_argument(flag, required=True)
    b.add_argument("--repo-root", default=".")
    c = sub.add_parser("convert")
    c.add_argument("--mapping", required=True)
    c.add_argument("--auditor", required=True, choices=("opus", "sonnet", "tiebreak"))
    c.add_argument("--in", required=True)
    c.add_argument("--out", required=True)
    args = ap.parse_args(argv)
    return build(args) if args.cmd == "build" else convert(args)


if __name__ == "__main__":
    raise SystemExit(main())
