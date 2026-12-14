#!/usr/bin/env python3
"""Negative-examples study: mechanical audit of runs (plan section 8).

For every run of the study batches that reached repair, this computes:

* member-level coverage: the coverage gate found a diagnostic in a member the human
  fix modified (`coverage_audit.json` "covered" is non-empty). Under
  `coverage_gate: enforce` this holds by construction, so it is reported only as a
  base rate;
* hunk-level attribution: some change region of the human fix (`git diff -U0 C-1 C`,
  production files) has an initial checker error inside it (a pure insertion counts
  as the two lines on each side of its gap) AND the repair patch edits lines inside the
  same region +/- 3 lines. Human regions are in C-1 coordinates; checker errors and the
  repair patch are in annotated-baseline coordinates, so regions are mapped through
  `annotations.patch` first;
* descriptive counts: distinct checker errors (file, line, message; Gradle echoes each
  diagnostic, so duplicates are dropped), annotated lines, and annotated lines and
  qualifier uses outside the fix's vicinity (+/- 10 lines of a human region). The
  last is a line-based proxy for the F4 signal of plan section 8 (qualifier use outside
  the fix's members): it is true when some qualifier is used on at least 2 annotated
  lines outside the vicinity.

For runs whose repair failed, the repair patch is the last discarded repair session's
patch (`discarded_attempts.patch_path`). A last session that changed nothing counts as an
empty patch; any other session without a patch leaves the run's evidence missing.

Only the run the report selected for each benchmark is audited (`--report-json`, the
report's --json-out), so a benchmark that was rerun is counted once.

The pipeline's checker init script passes -Xmaxerrs 10000, so the error counts are
complete for any realistic run.

Stdlib only. Reads the DB read-only: run it only when no pipeline process runs.

  python3 -m analysis.negative_examples_audit --db data/pipeline.db --batch-ids B1,B2 \
      --manifest FRAME_MANIFEST.yaml --idmap docs/negative_examples/id_map.json \
      --report-json logs/negatives-2026-12-14/report.json \
      --repo-root . --json-out logs/negatives-2026-12-14/audit.json
"""

from __future__ import annotations

import argparse
import json
import re
import sqlite3
import subprocess
from dataclasses import dataclass, field
from pathlib import Path
from typing import Optional, Sequence

TOY_BENCHMARK = "synthetic-id-swap"
# git output must not depend on the user's config (prefixes, colour, external diff, renames,
# path quoting, diff algorithm).
GIT_CONFIG = ["-c", "core.quotepath=off", "-c", "diff.noprefix=false", "-c", "diff.mnemonicprefix=false",
              "-c", "diff.algorithm=myers", "-c", "diff.renames=false", "-c", "diff.interHunkContext=0",
              "-c", "diff.context=3", "-c", "diff.indentHeuristic=true", "-c", "diff.relative=false",
              "-c", "log.showSignature=false"]
DIFF_FLAGS = ["--no-color", "--no-ext-diff", "--no-textconv", "--no-renames", "--src-prefix=a/", "--dst-prefix=b/"]
DEFAULT_PRODUCTION_ROOTS = ["src/main"]
DEFAULT_TEST_ROOTS = ["src/test"]
DIAG_TOLERANCE_INSERTION = 2
EDIT_TOLERANCE = 3
VICINITY = 10

HUNK_RE = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
DIAG_RE = re.compile(r"^(.+?\.java):(\d+): error: (.*)$")
ANNOTATION_RE = re.compile(r"@([A-Z][A-Za-z0-9_]*)")


# --------------------------------------------------------------------------
# Unified diffs
# --------------------------------------------------------------------------

@dataclass
class Hunk:
    old_start: int
    old_len: int
    new_start: int
    new_len: int
    lines: list = field(default_factory=list)   # raw lines with their ' ', '+', '-' prefix


def parse_unified_diff(text: str) -> dict[str, list[Hunk]]:
    """Map repository-relative path (old side; new side for added files) -> hunks.

    Hunk bodies are consumed by the line counts in their @@ header, so content lines
    that happen to start with '--- ' or '+++ ' are never mistaken for file headers.
    """
    files: dict[str, list[Hunk]] = {}
    current: Optional[list[Hunk]] = None
    old_path: Optional[str] = None
    hunk: Optional[Hunk] = None
    rem_old = rem_new = 0
    # split("\n"), not splitlines(): source lines may contain form feeds and other separators
    for line in text.split("\n"):
        if line.endswith("\r"):
            line = line[:-1]
        if hunk is not None and (rem_old > 0 or rem_new > 0):
            if line.startswith("\\"):  # "\ No newline at end of file"
                continue
            tag = line[:1] or " "     # a blank context line whose leading space was stripped
            if tag in (" ", "-", "+"):
                if tag != "+":
                    rem_old -= 1
                if tag != "-":
                    rem_new -= 1
                hunk.lines.append(line if line else " ")
                continue
            hunk = None               # malformed hunk: fall through to header parsing
        if line.startswith("\\"):
            continue
        if line.startswith("diff --git "):
            current, old_path, hunk = None, None, None
        elif line.startswith("--- "):
            old_path, current, hunk = line[4:].split("\t")[0].strip(), None, None
        elif line.startswith("+++ ") and old_path is not None:
            new_path = line[4:].split("\t")[0].strip()
            path = old_path if old_path != "/dev/null" else new_path
            path = path.split("/", 1)[1] if "/" in path else path   # like `git apply -p1`
            current = files.setdefault(path, [])
        else:
            m = HUNK_RE.match(line)
            if m and current is not None:
                hunk = Hunk(int(m.group(1)), int(m.group(2) if m.group(2) is not None else 1),
                            int(m.group(3)), int(m.group(4) if m.group(4) is not None else 1))
                rem_old, rem_new = hunk.old_len, hunk.new_len
                current.append(hunk)
    return files


def changed_old_lines(h: Hunk) -> tuple[list[int], list[int]]:
    """(deleted or modified old lines, pure-insertion points) of one hunk, in old coordinates.

    '+' lines that follow '-' lines in the same change run replace them and add no
    insertion point. A pure insertion point is the old line before which lines are added.
    """
    deleted, inserted = [], []
    o = h.old_start if h.old_len > 0 else h.old_start + 1
    run_has_deletion = False
    for line in h.lines:
        tag = line[:1]
        if tag == " ":
            o += 1
            run_has_deletion = False
        elif tag == "-":
            deleted.append(o)
            o += 1
            run_has_deletion = True
        elif tag == "+" and not run_has_deletion and (not inserted or inserted[-1] != o):
            inserted.append(o)
    return deleted, inserted


def map_old_to_new(hunks: Sequence[Hunk], line: int, end: bool = False) -> int:
    """Map an old-side line number through a file's hunks to the new side.

    Inside a change run (consecutive '-' and '+' lines) with as many added as deleted lines,
    the i-th deleted line maps to the i-th added line. A run with a different count also
    inserts or drops lines (for example an annotation on a line of its own), so the pairing is
    unknown: a deleted line maps to the run's first added line, or with end=True (a region's
    upper bound) to its last, so the region covers the whole run.
    """
    delta = 0
    for h in sorted(hunks, key=lambda x: x.old_start):
        if h.old_len == 0:
            if line <= h.old_start:
                return line + delta
            delta += h.new_len
            continue
        if line < h.old_start:
            return line + delta
        if line < h.old_start + h.old_len:
            o, n, k, body = h.old_start, h.new_start, 0, h.lines
            while k < len(body):
                if body[k][:1] == " ":
                    if o == line:
                        return n
                    o, n, k = o + 1, n + 1, k + 1
                    continue
                j, dels, adds = k, 0, 0
                while j < len(body) and body[j][:1] in ("-", "+"):
                    dels += body[j][:1] == "-"
                    adds += body[j][:1] == "+"
                    j += 1
                if o <= line < o + dels:
                    if adds == 0:
                        return n
                    if adds == dels:
                        return n + (line - o)
                    return n + adds - 1 if end else n
                o, n, k = o + dels, n + adds, j
            return n
        delta += h.new_len - h.old_len
    return line + delta


@dataclass
class Region:
    path: str
    lo: int          # C-1 coordinates, tolerance included
    hi: int
    insertion_only: bool


def human_regions(diff_text: str) -> list[Region]:
    """Change regions of a `git diff -U0` (each hunk is one contiguous change)."""
    regions = []
    for path, hunks in parse_unified_diff(diff_text).items():
        for h in hunks:
            deleted, inserted = changed_old_lines(h)
            if deleted:
                points = deleted + inserted
                regions.append(Region(path, min(points), max(points), False))
            elif inserted:
                # the gap lies just above old line `inserted`: two lines above it, two below
                regions.append(Region(path, min(inserted) - DIAG_TOLERANCE_INSERTION,
                                      max(inserted) + DIAG_TOLERANCE_INSERTION - 1, True))
    return regions


def edited_lines(patch_text: str) -> dict[str, set[int]]:
    """Old-side lines a patch deletes or modifies, plus its insertion points, per file."""
    out: dict[str, set[int]] = {}
    for path, hunks in parse_unified_diff(patch_text).items():
        lines = out.setdefault(path, set())
        for h in hunks:
            deleted, inserted = changed_old_lines(h)
            lines.update(deleted)
            lines.update(inserted)
    return out


def distinct_errors(log_text: str) -> list[tuple[str, int, str]]:
    """Distinct (path, line, message) checker errors; Gradle echoes each diagnostic again."""
    seen: dict[tuple[str, int, str], None] = {}
    for raw in log_text.split("\n"):
        m = DIAG_RE.match(raw.strip())
        if m:
            seen.setdefault((m.group(1).replace("\\", "/"), int(m.group(2)), m.group(3).strip()), None)
    return list(seen)


def checker_errors(log_text: str, known_paths: Sequence[str]) -> dict[str, list[int]]:
    """Lines of distinct errors per repository-relative path (matched by path suffix)."""
    out: dict[str, list[int]] = {}
    ordered = sorted(known_paths, key=len, reverse=True)
    for diag_path, line, _ in distinct_errors(log_text):
        rel = next((p for p in ordered if diag_path == p or diag_path.endswith("/" + p)), None)
        if rel is not None:
            out.setdefault(rel, []).append(line)
    return out


# --------------------------------------------------------------------------
# Per-run audit
# --------------------------------------------------------------------------

@dataclass
class RunAudit:
    member_level: Optional[bool] = None
    regions: int = 0
    errors_total: int = 0
    errors_in_regions: int = 0
    diag_in_region: bool = False
    patch_source: Optional[str] = None       # "repair_bundle", "discarded_session" or None
    edit_in_region: Optional[bool] = None
    hunk_attributed: Optional[bool] = None
    annotated_lines: int = 0
    annotated_lines_outside_vicinity: int = 0
    qualifiers_outside_vicinity: dict = field(default_factory=dict)
    f4_empirical: Optional[bool] = None


def audit_run(human_diff: str, annotations_patch: str, checker_log: str, repair_patch: Optional[str],
              coverage_audit: Optional[dict], qualifier_names: Sequence[str], patch_source: Optional[str]
              ) -> RunAudit:
    a = RunAudit()
    if coverage_audit is not None and coverage_audit.get("evaluated"):
        a.member_level = bool(coverage_audit.get("covered"))
    regions = human_regions(human_diff)
    a.regions = len(regions)
    ann = parse_unified_diff(annotations_patch)
    paths = sorted({r.path for r in regions} | set(ann))
    errors = checker_errors(checker_log, paths)
    a.errors_total = len(distinct_errors(checker_log))
    mapped = []  # (region, lo', hi') in annotated-baseline coordinates
    for r in regions:
        hunks = ann.get(r.path, [])
        mapped.append((r, map_old_to_new(hunks, max(r.lo, 1)), map_old_to_new(hunks, max(r.hi, 1), end=True)))
    in_region = set()   # distinct errors, by their index in the path's list
    for r, lo, hi in mapped:
        for i, ln in enumerate(errors.get(r.path, [])):
            if lo <= ln <= hi:
                in_region.add((r.path, i))
    a.errors_in_regions = len(in_region)
    a.diag_in_region = bool(in_region)
    a.patch_source = patch_source
    if repair_patch is not None:
        edits = edited_lines(repair_patch)
        diag_regions = [(r, lo, hi) for r, lo, hi in mapped
                        if any(lo <= ln <= hi for ln in errors.get(r.path, []))]
        a.edit_in_region = any(lo - EDIT_TOLERANCE <= e <= hi + EDIT_TOLERANCE
                               for r, lo, hi in mapped for e in edits.get(r.path, ()))
        a.hunk_attributed = any(lo - EDIT_TOLERANCE <= e <= hi + EDIT_TOLERANCE
                                for r, lo, hi in diag_regions for e in edits.get(r.path, ()))
    # descriptive: annotation lines and qualifier uses outside the fix's vicinity (new-side lines)
    names = set(qualifier_names)
    outside_counts: dict[str, int] = {}
    for path, hunks in ann.items():
        vicinity = [(lo - VICINITY, hi + VICINITY) for r, lo, hi in mapped if r.path == path]
        for h in hunks:
            n = h.new_start
            for raw in h.lines:
                tag = raw[:1]
                if tag == "+":
                    used = set(ANNOTATION_RE.findall(raw[1:]))
                    if used:
                        a.annotated_lines += 1
                        if not any(lo <= n <= hi for lo, hi in vicinity):
                            a.annotated_lines_outside_vicinity += 1
                            for q in used & names:
                                outside_counts[q] = outside_counts.get(q, 0) + 1
                    n += 1
                elif tag == " ":
                    n += 1
    a.qualifiers_outside_vicinity = outside_counts
    if names:  # proxy for plan section 8's F4 signal (see the module docstring)
        a.f4_empirical = any(v >= 2 for v in outside_counts.values())
    return a


# --------------------------------------------------------------------------
# Inputs: DB, cache bundles, git
# --------------------------------------------------------------------------

def _read(path: Optional[Path]) -> Optional[str]:
    if path is None or not path.is_file():
        return None
    return path.read_text(encoding="utf-8", errors="replace")


def parse_manifest(text: str) -> dict[str, dict]:
    out = {}
    for block in re.split(r"\n(?=  - id: )", text):
        m = re.match(r'\s*- id: "([^"]+)"', block)
        if not m:
            continue

        def f(key: str) -> str:
            mm = re.search(r'^\s*' + key + r':\s*"?([^"\n]*)"?\s*$', block, re.M)
            return mm.group(1).strip() if mm else ""

        def roots(key: str) -> list[str]:
            mm = re.search(r'^\s*' + key + r':\s*\[([^\]]*)\]', block, re.M)
            return [x.strip().strip('"') for x in mm.group(1).split(",") if x.strip()] if mm else []

        out[m.group(1)] = {"repo_url": f("repo_url"), "commit": f("commit_hash"), "parent": f("parent_hash"),
                           "test_class": f("regression_test_class"), "test_patch": f("test_patch"),
                           "test_roots": roots("test_roots"), "production_roots": roots("production_roots")}
    return out


def _git_args(repo_root: Path, entry: dict) -> list[str]:
    mirror = repo_root / (entry["repo_url"] + ".git")
    return ["git", *GIT_CONFIG] + (["--git-dir", str(mirror)] if mirror.is_dir()
                                   else ["-C", str(repo_root / entry["repo_url"])])


def _under_roots(path: str, roots: Sequence[str]) -> bool:
    """SourceRoots.isUnderRoots: single-segment roots anchor at the repository root,
    multi-segment roots match at any depth."""
    for root in {r.strip().replace("\\", "/").strip("/") for r in roots} - {""}:
        if "/" in root:
            if re.search(r"(^|/)" + re.escape(root) + r"(/|$)", path):
                return True
        elif path == root or path.startswith(root + "/"):
            return True
    return False


def _is_test(entry: dict, p: str) -> bool:
    """SourceRoots.isTestPath: under a test root, or a *Test.java file name."""
    return _under_roots(p, entry.get("test_roots") or DEFAULT_TEST_ROOTS) or p.rsplit("/", 1)[-1].endswith("Test.java")


def _is_prod(entry: dict, p: str) -> bool:
    """A production Java file: under a production root and not a test path (test roots win)."""
    return (p.endswith(".java") and not _is_test(entry, p)
            and _under_roots(p, entry.get("production_roots") or DEFAULT_PRODUCTION_ROOTS))


def _git(git_args: list[str], *args: str) -> str:
    return subprocess.run(git_args + list(args), capture_output=True, text=True, encoding="utf-8",
                          errors="replace", check=True).stdout


def benchmark_covariates(repo_root: Path, entry: dict) -> dict:
    """Plan section 7.2 covariates of one benchmark, from its fix commit (C-1 -> C)."""
    git = _git_args(repo_root, entry)

    def run(*args: str) -> str:
        return _git(git, *args)

    fields = run("diff", *DIFF_FLAGS, "-z", "--numstat", entry["parent"], entry["commit"]).split("\0")
    prod_files, prod_lines = 0, 0
    for rec in fields:
        parts = rec.strip("\n").split("\t")
        if len(parts) != 3 or not parts[2]:
            continue
        added, deleted, path = parts
        if _is_prod(entry, path):
            prod_files += 1
            prod_lines += (int(added) if added.isdigit() else 0) + (int(deleted) if deleted.isdigit() else 0)
    status = run("diff", *DIFF_FLAGS, "-z", "--name-status", entry["parent"], entry["commit"]).split("\0")
    test_new, test_source = None, "unknown"
    if entry.get("test_patch"):
        test_source = "test_patch"  # the regression test is not part of the fix commit
    elif entry.get("test_class"):
        cls = entry["test_class"].split("$", 1)[0]  # a nested test class lives in its outer class's file
        simple = cls.rsplit(".", 1)[-1]
        changed = [(code, path) for code, path in zip(status[0::2], status[1::2])
                   if path.endswith(".java") and _is_test(entry, path)]
        hit = next(((c, p) for c, p in changed if p.endswith(cls.replace(".", "/") + ".java")), None)
        if hit is None:  # a test class declared in a file of another name
            pattern = re.compile(r"\bclass\s+" + re.escape(simple) + r"\b")
            hit = next(((c, p) for c, p in changed
                        if pattern.search(run("show", f"{entry['commit']}:{p}"))), None)
        if hit is not None:
            test_new, test_source = hit[0].startswith("A"), "commit"
    hunks = len(human_regions(human_diff(repo_root, entry)))
    parent_date = run("show", "-s", "--no-show-signature", "--format=%cI", entry["parent"]).strip() or None
    return {"prod_files": prod_files, "prod_lines": prod_lines, "hunks": hunks, "test_new": test_new,
            "test_source": test_source, "parent_date": parent_date, "parent_year": int(parent_date[:4]) if parent_date else None}


def human_diff(repo_root: Path, entry: dict) -> str:
    git_args = _git_args(repo_root, entry)
    names = [n for n in _git(git_args, "diff", *DIFF_FLAGS, "-z", "--name-only", entry["parent"],
                             entry["commit"]).split("\0") if n]
    prod = [p for p in names if _is_prod(entry, p)]
    if not prod:
        return ""
    return _git(git_args, "diff", *DIFF_FLAGS, "-U0", "--inter-hunk-context=0", entry["parent"], entry["commit"],
                "--", *[":(literal)" + p for p in prod])


NULLNESS_QUALIFIERS = ["MonotonicNonNull", "NonNull", "Nullable", "PolyNull"]


def synthesis_decision(synthesis_dir: Optional[Path]) -> dict:
    text = _read(synthesis_dir / "synthesis_decision.json") if synthesis_dir is not None else None
    try:
        decision = json.loads(text) if text else {}
    except ValueError:
        return {}
    return decision if isinstance(decision, dict) else {}


def qualifier_names(synthesis_dir: Optional[Path]) -> list[str]:
    """Qualifier names of the run's type discipline: the custom qualifier sources, or the
    Nullness qualifiers when synthesis chose the built-in Nullness checker. SynthesisStage
    always stages custom_quals_src/, which is empty for a built-in checker."""
    if synthesis_dir is None:
        return []
    src = synthesis_dir / "custom_quals_src"
    stems = sorted(p.stem for p in src.rglob("*.java")) if src.is_dir() else []
    if stems:
        return stems
    decision = synthesis_decision(synthesis_dir)
    if decision.get("checker_category") == "builtin_checker" and "nullness" in str(decision.get("processor", "")).lower():
        return NULLNESS_QUALIFIERS
    return []


def audited_success_runs(report_runs: Sequence[dict]) -> list[str]:
    """The full_success runs that get an LLM audit and a sub-type: the report's selected `pos` runs,
    without the toy benchmark (which main() does not audit either)."""
    return sorted(r["run_id"] for r in report_runs
                  if r.get("bucket") == "pos" and r.get("run_id") and r.get("benchmark") != TOY_BENCHMARK)


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--db", required=True)
    ap.add_argument("--batch-ids", required=True)
    ap.add_argument("--manifest", required=True, help="the batch manifest (opaque ids)")
    ap.add_argument("--idmap", required=True)
    ap.add_argument("--repo-root", default=".")
    ap.add_argument("--stages-dir", default=".cache/stages")
    ap.add_argument("--report-json", required=True,
                    help="the report's --json-out; only the run it selected per benchmark is audited")
    ap.add_argument("--json-out", required=True)
    args = ap.parse_args(argv)
    # The run the report selected per benchmark, in the matrix frame only (no out-of-frame runs and
    # no toy benchmark), so the base rates shown to auditors match the report's population.
    selected = {r["run_id"] for r in json.loads(Path(args.report_json).read_text(encoding="utf-8"))["runs"]
                if r.get("run_id") and r.get("bucket") not in ("out_of_frame", "not_run")
                and r.get("benchmark") != TOY_BENCHMARK}
    repo_root = Path(args.repo_root).resolve()
    stages = Path(args.stages_dir)
    if not stages.is_absolute():
        stages = repo_root / stages
    manifest = parse_manifest(Path(args.manifest).read_text(encoding="utf-8"))
    idmap = json.loads(Path(args.idmap).read_text(encoding="utf-8"))
    batch_ids = [b.strip() for b in args.batch_ids.split(",") if b.strip()]
    conn = sqlite3.connect(f"file:{Path(args.db).resolve()}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    try:
        ph = ",".join("?" for _ in batch_ids)
        runs = conn.execute(f"SELECT run_id, benchmark_id, status FROM evaluation_runs WHERE batch_id IN ({ph}) "
                            f"ORDER BY started_at, run_id", batch_ids).fetchall()
        rows, coverage_targets = [], {}
        for run in runs:
            rid = run["run_id"]
            if rid not in selected:
                continue
            steps = {s["step_name"]: s for s in conn.execute(
                "SELECT step_id, step_name, cas_key, success FROM step_trajectories WHERE run_id = ? "
                "ORDER BY step_number, attempt_number, created_at", (rid,))}
            if "synthesis" in steps and steps["synthesis"]["cas_key"]:
                cov_targets = _read(stages / "synthesis" / str(steps["synthesis"]["cas_key"]) / "coverage_targets.json")
                if cov_targets:
                    coverage_targets[rid] = len(json.loads(cov_targets).get("targets", []))
            if "repair" not in steps or "application" not in steps or not steps["application"]["success"]:
                continue
            verdict = conn.execute("SELECT verdict FROM v_evaluation_verdicts WHERE run_id = ?", (rid,)).fetchone()
            app_dir = stages / "application" / str(steps["application"]["cas_key"])
            syn_dir = stages / "synthesis" / str(steps["synthesis"]["cas_key"]) if "synthesis" in steps else None
            repair = steps["repair"]
            patch_text, source, patch_path = None, None, None
            missing = []
            if repair["success"]:
                # A successful repair's patch comes from its bundle only, never from a rejected session.
                patch_path = stages / "repair" / str(repair["cas_key"]) / "repair.patch" if repair["cas_key"] else None
                patch_text = _read(patch_path)
                source = "repair_bundle" if patch_text is not None else None
                if patch_text is None:
                    missing.append("repair.patch")
            else:
                # The last session of the final repair attempt, whether or not it left a patch: an
                # earlier session's (or attempt's) patch would describe a tree the run no longer had.
                last = conn.execute(
                    "SELECT patch_path, patch_omitted_reason FROM discarded_attempts WHERE run_id = ? "
                    "AND stage = 'repair' AND step_id = ? ORDER BY internal_attempt_number DESC, "
                    "created_at DESC LIMIT 1", (rid, repair["step_id"])).fetchone()
                if last is not None and last["patch_path"]:
                    patch_path = Path(last["patch_path"])
                    patch_text = _read(patch_path)
                    source = "discarded_session" if patch_text is not None else None
                elif last is not None and str(last["patch_omitted_reason"] or "").startswith("no file changes"):
                    patch_text, source = "", "discarded_session_no_changes"
                if patch_text is None:
                    missing.append("repair session patch")
            entry = manifest.get(run["benchmark_id"])
            if entry is None:
                raise SystemExit(f"run {rid}: benchmark {run['benchmark_id']} is not in --manifest")
            annotations = _read(app_dir / "annotations.patch")
            checker_log = _read(app_dir / "initial_checker_errors.log")
            missing += [name for name, text in (("annotations.patch", annotations),
                                                ("initial_checker_errors.log", checker_log)) if text is None]
            cov = _read(app_dir / "coverage_audit.json")
            a = audit_run(human_diff(repo_root, entry), annotations or "", checker_log or "", patch_text,
                          json.loads(cov) if cov else None, qualifier_names(syn_dir), source)
            if missing:
                # Missing evidence is not evidence against attribution: the sub-type stays pending.
                a.hunk_attributed = a.diag_in_region = a.edit_in_region = None
            rows.append({"run_id": rid, "opaque_id": run["benchmark_id"],
                         "benchmark": idmap.get(run["benchmark_id"], {}).get("id"), "status": run["status"],
                         "verdict": verdict[0] if verdict else None, "missing": missing,
                         # where the inputs live, for the LLM audit packets (plan section 8)
                         "paths": {"synthesis_dir": str(syn_dir) if syn_dir else None, "application_dir": str(app_dir),
                                   "repair_patch": str(patch_path) if patch_text is not None else None},
                         **a.__dict__})
    finally:
        conn.close()

    def rate(sel: list[dict], key: str) -> dict:
        vals = [r[key] for r in sel if r[key] is not None]
        return {"k": sum(bool(v) for v in vals), "n": len(vals)}

    success = [r for r in rows if r["verdict"] == "full_success"]
    summary = {
        "caveats": ["f4_empirical is a line-based proxy (qualifier used on >= 2 annotated lines more than "
                    f"{VICINITY} lines from every human change region), not a member-level check"],
        "runs_reaching_repair": len(rows),
        "runs_with_missing_evidence": [{"run_id": r["run_id"], "missing": r["missing"]} for r in rows if r["missing"]],
        "base_rates_all_reaching_repair": {k: rate(rows, k) for k in
                                           ("member_level", "diag_in_region", "edit_in_region", "hunk_attributed")},
        "full_success": {k: rate(success, k) for k in
                         ("member_level", "diag_in_region", "edit_in_region", "hunk_attributed", "f4_empirical")},
    }
    covariates = {}
    for opaque, entry in sorted(manifest.items()):
        orig = idmap.get(opaque, {}).get("id", opaque)
        covariates[orig] = {"opaque_id": opaque, "repo": opaque.rsplit("-b", 1)[0],
                            **benchmark_covariates(repo_root, entry)}
    for run in runs:
        if run["run_id"] in coverage_targets:
            orig = idmap.get(run["benchmark_id"], {}).get("id", run["benchmark_id"])
            if orig in covariates:
                covariates[orig]["coverage_targets"] = coverage_targets[run["run_id"]]
    Path(args.json_out).write_text(json.dumps({"summary": summary, "runs": rows, "covariates": covariates},
                                              indent=1), encoding="utf-8")
    print(json.dumps(summary, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
