#!/usr/bin/env python3
"""List v3 suite_failure runs whose only failing suite tests are tests the test patch touches.

Plan section 11, deviation 6. From 41af6f7 on, verification resets the worktree to C-1 plus the
annotation and repair patches before the pre-existing suite, and no longer excludes T_reg or the
patch's tests by name. A test method the fix commit *modified* (T_reg included, when it is an
existing method) then runs in its C-1 form, which can assert the buggy behaviour, so a correct
repair can fail it. Older pipeline versions ran the patched tests and excluded T_reg and the
patch-added tests by name.

A run qualifies when it is a suite_failure with T_reg passed, and every failing pre-existing-suite
test (test_executions of its last `pre_existing_suite` test run) is T_reg or a method whose
declaration span (its annotations included, so changed @CsvSource rows count) contains a line the
run's own test_patch.diff / test_support.diff adds or removes. The patches are read from the triage
stage bundle the run used (.cache/stages/triage/<cas_key>/), C-1 file contents from the benchmark
repo at parent_hash.

Not excused (listed for review instead): a failing method that is not found in its class's file
(inherited, generated, or a display name that is not a method name), and a method whose behaviour
changed only through a patched helper it calls.

Usage (read-only; only when no pipeline process runs):
  negative_examples_suite_patch_tests.py --db data/pipeline.db --batch <v3 batch id> \
      --benchmarks benchmarks.yaml --idmap docs/negative_examples/id_map.json \
      --cache .cache/stages --out logs/.../suite_patch_tests.json
Writes {"suite_failure_patch_tests_only": [run ids], "details": {...}}; the first key is the
report's --adjustments key, merged by hand with any other adjustments.
"""
from __future__ import annotations

import argparse
import json
import re
import sqlite3
import subprocess
import sys
from pathlib import Path
from typing import Callable, Optional

KEY = "suite_failure_patch_tests_only"
FAILED = ("FAILED", "ERROR", "failed", "error")

HUNK_RE = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
METHOD_RE = re.compile(
    r"^[ \t]*(?:@[\w$.]+(?:\([^()\n]*\))?[ \t]+)*(?:(?:public|protected|private|static|final|synchronized|abstract|default|native|strictfp)\s+)*"
    r"(?:<[^>]*>\s*)?[\w$.\[\]<>?, ]+?\s+([A-Za-z_$][\w$]*)\s*\([^;{}]*\)\s*(?:throws\s+[\w$., ]+)?\s*\{",
    re.MULTILINE)
CONTROL = {"if", "for", "while", "switch", "catch", "synchronized", "return", "new", "else", "try", "do"}


# --- unified diff -----------------------------------------------------------------------------

def parse_patch(text: str) -> dict[str, dict]:
    """{path: {"old_path", "new_path", "hunks": [(old_start, [lines])], "new_file", "deleted"}}.

    Keyed by the new path (the old path for a deletion). Lines keep their ' ', '+', '-' prefix.
    """
    files: dict[str, dict] = {}
    cur = None
    for line in text.splitlines():
        if line.startswith("diff --git "):
            cur = {"old_path": None, "new_path": None, "hunks": [], "new_file": False, "deleted": False}
            m = re.match(r"diff --git a/(.*) b/(.*)$", line)
            if m:
                cur["old_path"], cur["new_path"] = m.group(1), m.group(2)
                files[cur["new_path"]] = cur
            continue
        if cur is None:
            continue
        if line.startswith("new file mode"):
            cur["new_file"] = True
        elif line.startswith("deleted file mode"):
            cur["deleted"] = True
        elif line.startswith("--- "):
            cur["old_path"] = None if line[4:].strip() == "/dev/null" else line[4:].strip()[2:]
        elif line.startswith("+++ "):
            new = line[4:].strip()
            if new != "/dev/null":
                path = new[2:]
                if cur["new_path"] != path:
                    files.pop(cur["new_path"], None)
                    cur["new_path"] = path
                    files[path] = cur
        elif line.startswith("@@"):
            m = HUNK_RE.match(line)
            if m:
                cur["hunks"].append((int(m.group(1)), []))
        elif cur["hunks"] and line[:1] in (" ", "+", "-"):
            cur["hunks"][-1][1].append(line)
        elif cur["hunks"] and line == "":
            cur["hunks"][-1][1].append(" ")
    return files


def apply_file(old_text: str, entry: dict) -> tuple[str, set[int], set[int], set[int]]:
    """(new text, removed old lines, added new lines, insertion points); line numbers are 1-based.

    An insertion point p means lines were added between old lines p-1 and p.
    """
    old = old_text.splitlines()
    new: list[str] = []
    changed_old: set[int] = set()
    changed_new: set[int] = set()
    inserted: set[int] = set()
    pos = 1  # next old line to copy
    for start, lines in entry["hunks"]:
        start = max(start, 1) if lines and any(l[0] in " -" for l in lines) else start + 1
        while pos < start:
            new.append(old[pos - 1])
            pos += 1
        for l in lines:
            tag, body = l[0], l[1:]
            if tag in " -":
                have = old[pos - 1] if pos - 1 < len(old) else None
                if have is None or have.rstrip() != body.rstrip():
                    raise ValueError(f"patch does not apply at old line {pos}: expected {body!r}, found {have!r}")
            if tag == " ":
                new.append(old[pos - 1])
                pos += 1
            elif tag == "-":
                changed_old.add(pos)
                pos += 1
            else:
                new.append(body)
                changed_new.add(len(new))
                inserted.add(pos)
    while pos <= len(old):
        new.append(old[pos - 1])
        pos += 1
    return "\n".join(new) + ("\n" if new else ""), changed_old, changed_new, inserted


# --- Java method spans ----------------------------------------------------------------------

def _strip_literals(text: str) -> str:
    """Blank string/char literals and comments, keeping offsets and newlines."""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if text.startswith("//", i):
            j = text.find("\n", i)
            j = n if j < 0 else j
            for k in range(i, j):
                out[k] = " "
            i = j
        elif text.startswith("/*", i):
            j = text.find("*/", i + 2)
            j = n if j < 0 else j + 2
            for k in range(i, j):
                if out[k] != "\n":
                    out[k] = " "
            i = j
        elif text.startswith('"""', i):
            j = text.find('"""', i + 3)
            j = n if j < 0 else j + 3
            for k in range(i + 3, max(i + 3, j - 3)):
                if out[k] != "\n":
                    out[k] = " "
            i = j
        elif c in "\"'":
            j = i + 1
            while j < n and text[j] != c and text[j] != "\n":
                j += 2 if text[j] == "\\" else 1
            for k in range(i + 1, min(j, n)):
                out[k] = " "
            i = j + 1
        else:
            i += 1
    return "".join(out)


def method_spans(text: str) -> list[tuple[str, int, int]]:
    """[(name, first line, last line)] for every method/constructor with a body, 1-based, inclusive.

    The span starts at the first annotation of the declaration when only annotations (and blank or
    comment lines) separate it from the header, so a changed annotation argument (a @CsvSource row,
    say) counts as a change to that method.
    """
    clean = _strip_literals(text)
    line_of = [0] * (len(clean) + 1)
    ln = 1
    for i, ch in enumerate(clean):
        line_of[i] = ln
        if ch == "\n":
            ln += 1
    line_of[len(clean)] = ln
    lines = clean.split("\n")
    spans = []
    for m in METHOD_RE.finditer(clean):
        name = m.group(1)
        if name in CONTROL:
            continue
        brace = m.end() - 1
        depth, j = 0, brace
        while j < len(clean):
            if clean[j] == "{":
                depth += 1
            elif clean[j] == "}":
                depth -= 1
                if depth == 0:
                    break
            j += 1
        header_line = line_of[m.start() + len(m.group(0)) - len(m.group(0).lstrip())]
        start = header_line
        # walk up over the declaration's annotations (balanced parentheses, possibly multi-line)
        k = header_line - 1
        paren = 0
        candidate = header_line
        while k >= 1:
            s = lines[k - 1].strip()
            was_inside = paren > 0
            paren += s.count(")") - s.count("(")
            if paren > 0:
                k -= 1
                continue
            outside = s
            while True:  # drop balanced (...) groups: an annotation's arguments
                stripped = re.sub(r"\([^()]*\)", "", outside)
                if stripped == outside:
                    break
                outside = stripped
            # a single-line annotation has no braces or semicolon outside its arguments; the opener
            # of a multi-line one (`@CsvSource({`) closes the parentheses counted above
            if s.startswith("@") and (was_inside or not re.search(r"[{};]", outside)):
                candidate = k
                k -= 1
                continue
            if s == "":
                k -= 1
                continue
            break
        start = candidate
        spans.append((name, start, line_of[min(j, len(clean))]))
    return spans


def touched_methods(old_text: str, entry: dict) -> set[str]:
    """Names of methods whose span (old or new file) contains a changed line."""
    new_text, removed, added, inserted = apply_file(old_text, entry)
    names = set()
    for name, a, b in method_spans(old_text):
        # an insertion counts only strictly inside the span, not just above the declaration
        if any(a <= c <= b for c in removed) or any(a <= p - 1 and p <= b for p in inserted):
            names.add(name)
    for name, a, b in method_spans(new_text):
        if any(a <= c <= b for c in added):
            names.add(name)
    return names


def class_of_path(path: str) -> Optional[str]:
    """FQN for a Java file under a java/ source root (src/test/java/a/B.java -> a.B)."""
    if not path.endswith(".java"):
        return None
    parts = path[:-5].split("/")
    if "java" in parts:
        idx = len(parts) - 1 - parts[::-1].index("java")
        return ".".join(parts[idx + 1:])
    return None


PACKAGE_RE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)


def class_of_source(path: str, text: str) -> Optional[str]:
    """FQN from the file's package declaration and name; else from a java/ source root in the path."""
    if not path.endswith(".java"):
        return None
    m = PACKAGE_RE.search(_strip_literals(text)) if text else None
    stem = path.rsplit("/", 1)[-1][:-5]
    if m:
        return f"{m.group(1)}.{stem}"
    return class_of_path(path)


def method_name_of(test_method: str) -> Optional[str]:
    """JUnit report name -> Java method name ("shouldX(long, String)[1]" -> "shouldX")."""
    m = re.match(r"\s*([A-Za-z_$][\w$]*)", test_method or "")
    return m.group(1) if m else None


# --- per run --------------------------------------------------------------------------------

def touched_by_class(patch_texts: list[str], read_old: Callable[[str], Optional[str]]) -> dict[str, set[str]]:
    """{test class FQN: {method names}} for every Java file the patches change."""
    out: dict[str, set[str]] = {}
    for text in patch_texts:
        for path, entry in parse_patch(text).items():
            if not path.endswith(".java"):
                continue
            old = "" if entry["new_file"] else (read_old(entry["old_path"] or path) or "")
            new_text = apply_file(old, entry)[0]
            fqn = class_of_source(path, new_text or old)
            if fqn is None:
                continue
            out.setdefault(fqn, set()).update(touched_methods(old, entry))
    return out


def judge(failing: list[dict], touched: dict[str, set[str]], reg_class: str, reg_method: str) -> dict:
    """{"qualifies": bool, "excused": [...], "not_excused": [...]} for one run's failing suite tests."""
    excused, not_excused = [], []
    for t in failing:
        cls = t["test_class"]
        top = cls.split("$")[0]
        name = method_name_of(t["test_method"])
        tag = f"{cls}#{t['test_method']}"
        if name is not None and top == reg_class.split("$")[0] and name == method_name_of(reg_method):
            excused.append(tag + " (T_reg)")
        elif name is not None and name in touched.get(top, set()):
            excused.append(tag + " (patch-touched)")
        else:
            not_excused.append(tag)
    return {"qualifies": bool(failing) and not not_excused, "excused": excused, "not_excused": not_excused}


def _benchmarks(path: Path) -> dict[str, dict]:
    body = path.read_text().split("\nfamilies:")[0]
    out = {}
    for block in re.split(r"(?m)^  - id: ", body)[1:]:
        bid = block.split("\n", 1)[0].strip().strip('"')
        get = lambda k: (re.search(r"^\s+" + k + r':\s*"?([^"\n]*)"?', block, re.M) or [None, None])[1]
        out[bid] = {"repo": get("repo_url"), "parent": get("parent_hash"),
                    "reg_class": get("regression_test_class"), "reg_method": get("regression_test_method")}
    return out


def main(argv: Optional[list[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--db", required=True)
    ap.add_argument("--batch", required=True, action="append")
    ap.add_argument("--benchmarks", required=True)
    ap.add_argument("--idmap", required=True)
    ap.add_argument("--cache", required=True, help=".cache/stages")
    ap.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    conn = sqlite3.connect(f"file:{a.db}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    idmap = json.loads(Path(a.idmap).read_text())
    bench = _benchmarks(Path(a.benchmarks))
    marks = ",".join("?" * len(a.batch))
    runs = conn.execute(
        f"SELECT r.run_id, r.benchmark_id FROM evaluation_runs r JOIN v_evaluation_verdicts v ON v.run_id = r.run_id "
        f"WHERE r.batch_id IN ({marks}) AND r.status = 'success' AND v.verdict = 'suite_failure' "
        f"AND v.reg_test_passed = 1 ORDER BY r.started_at", a.batch).fetchall()
    qualifying, details = [], {}
    for run in runs:
        rid, opaque = run["run_id"], run["benchmark_id"]
        orig = idmap.get(opaque, {}).get("id", opaque)
        b = bench[orig]
        triage = conn.execute("SELECT cas_key FROM step_trajectories WHERE run_id = ? AND step_name = 'triage' "
                              "AND success = 1 ORDER BY step_number DESC LIMIT 1", (rid,)).fetchone()
        bundle = Path(a.cache) / "triage" / triage["cas_key"]
        patches = [p.read_text(errors="replace") for p in (bundle / "test_patch.diff", bundle / "test_support.diff")
                   if p.is_file()]
        if not patches:
            raise SystemExit(f"{rid}: no test patch in {bundle}")

        def read_old(path: str, repo=b["repo"], parent=b["parent"]) -> Optional[str]:
            r = subprocess.run(["git", "-C", repo, "show", f"{parent}:{path}"], capture_output=True, text=True)
            return r.stdout if r.returncode == 0 else None

        touched = touched_by_class(patches, read_old)
        tr = conn.execute("SELECT test_run_id FROM test_runs WHERE run_id = ? AND stage = 'verification' "
                          "AND suite_kind = 'pre_existing_suite' ORDER BY created_at DESC, rowid DESC LIMIT 1",
                          (rid,)).fetchone()
        failing = [dict(r) for r in conn.execute(
            f"SELECT test_class, test_method FROM test_executions WHERE test_run_id = ? "
            f"AND status IN ({','.join('?' * len(FAILED))})", (tr["test_run_id"], *FAILED))] if tr else []
        verdict = judge(failing, touched, b["reg_class"], b["reg_method"])
        details[rid] = {"benchmark": orig, "opaque_id": opaque, **verdict,
                        "touched": {k: sorted(v) for k, v in touched.items()}}
        if verdict["qualifies"]:
            qualifying.append(rid)
    Path(a.out).write_text(json.dumps({KEY: qualifying, "details": details}, indent=1, sort_keys=True))
    print(f"{len(runs)} suite_failure run(s) with T_reg passed; {len(qualifying)} qualify: {qualifying}")
    for rid, d in details.items():
        print(f"  {rid[:8]} {d['benchmark']}: qualifies={d['qualifies']} not_excused={d['not_excused'][:5]}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
