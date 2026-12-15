#!/usr/bin/env python3
"""List v3 suite_failure runs whose only failing suite tests are test methods the test patch changes.

Plan section 11, deviation 6. From 41af6f7 on, verification resets the worktree to C-1 plus the
annotation and repair patches before the pre-existing suite, and no longer excludes T_reg or the
patch's tests by name. A test method the fix commit *modified* (T_reg included, when it is an
existing method) then runs in its C-1 form, which can assert the buggy behaviour, so a correct
repair can fail it. Older pipeline versions ran the patched tests and excluded T_reg and the
patch-added tests by name.

A run qualifies when it is a suite_failure with T_reg passed, and every failing pre-existing-suite
test (test_executions of the test run the verdict view uses) is a method that the run's own
test_patch.diff / test_support.diff changes: the method, keyed by its (nested) class and name,
has different text in C-1 and in C, ignoring comments and whitespace, with its annotations (a
changed @CsvSource row counts). T_reg is excused only by the same rule. The patches come from the
triage stage bundle the run used (.cache/stages/triage/<cas_key>/), C-1 file contents from the
benchmark repo at parent_hash.

Never excused (listed for review instead): a failing method not found in its own class's file
(inherited, generated), a display name that is not `name`, `name(...)` or `name(...)[i]`, an
overloaded name, and a method whose behaviour changed only through a patched helper it calls.
The details list every excused test with its failure message for a manual check before the list
is used: the rule excuses per method, so a patch that adds one assertion or @CsvSource row to a
test also excuses a failure of that test's unchanged rows. Known gaps (rare, not handled): a
one-word @DisplayName equal to a changed method's name; the same class FQN in two modules.

Usage (read-only; only when no pipeline process runs; exactly one v3 batch):
  negative_examples_suite_patch_tests.py --db data/pipeline.db --batch <v3 batch id> \
      --benchmarks benchmarks.yaml --idmap docs/negative_examples/id_map.json \
      --cache .cache/stages --out logs/.../suite_patch_tests.json
Writes {"suite_failure_patch_tests_only": [run ids], "batch": id, "details": {...}}; the first
key is the report's --adjustments key (the report accepts it only for batches labelled v3).
"""
from __future__ import annotations

import argparse
import json
import re
import sqlite3
import subprocess
import sys
from collections import Counter
from pathlib import Path
from typing import Callable, Optional

KEY = "suite_failure_patch_tests_only"
FAILED = ("FAILED", "ERROR")  # TelemetryProjector writes TestStatus.name

HUNK_RE = re.compile(r"^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@")
METHOD_RE = re.compile(
    r"^[ \t]*(?:@[\w$.]+(?:\([^()\n]*\))?[ \t]+)*"
    r"(?:(?:public|protected|private|static|final|synchronized|abstract|default|native|strictfp)\s+)*"
    r"(?:<[^>]*>\s*)?[\w$.\[\]<>?, ]+?\s+([A-Za-z_$][\w$]*)\s*\([^;{}]*\)\s*(?:throws\s+[\w$., ]+)?\s*\{",
    re.MULTILINE)
CLASS_RE = re.compile(r"\b(?:class|interface|enum|record)\s+([A-Za-z_$][\w$]*)[^;{]*\{")
CONTROL = {"if", "for", "while", "switch", "catch", "synchronized", "return", "new", "else", "try", "do"}
ANNOTATION_LINE_RE = re.compile(r"^(?:@[\w$.]+\s*)+(?:\(.*)?$")
PACKAGE_RE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)
DISPLAY_RE = re.compile(r"^([A-Za-z_$][\w$]*)(?:\([^()]*\))?(?:\[[^\]]*\])?$")


# --- unified diff -----------------------------------------------------------------------------

def _lines(text: str) -> list[str]:
    """Split on \\n only (not form feed or other separators splitlines() knows); drop a CR."""
    out = text.split("\n")
    if out and out[-1] == "":
        out.pop()
    return [l[:-1] if l.endswith("\r") else l for l in out]


def parse_patch(text: str) -> dict[str, dict]:
    """{path: {"old_path", "new_path", "hunks": [(old_start, [lines])], "new_file", "deleted"}}.

    Keyed by the new path (the old path for a deletion). Hunk bodies are read by the line counts in
    the hunk header, so a content line that starts with `--- ` or `+++ ` is not taken for a header.
    """
    files: dict[str, dict] = {}
    cur = None
    old_left = new_left = 0
    for line in _lines(text):
        if old_left > 0 or new_left > 0:
            tag = line[:1] if line else " "
            if tag == "\\":
                continue  # "\ No newline at end of file"
            if tag not in " +-":
                raise ValueError(f"malformed hunk line {line!r}")
            cur["hunks"][-1][1].append(tag + line[1:])
            if tag in " -":
                old_left -= 1
            if tag in " +":
                new_left -= 1
            continue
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
                old_left = int(m.group(2)) if m.group(2) is not None else 1
                new_left = int(m.group(4)) if m.group(4) is not None else 1
    return files


def apply_file(old_text: str, entry: dict) -> str:
    """The new file text; raises ValueError when a context or removed line does not match."""
    old = _lines(old_text)
    new: list[str] = []
    pos = 1  # next old line to copy
    for start, lines in entry["hunks"]:
        has_old = any(l[0] in " -" for l in lines)
        start = start if has_old else start + 1  # "-N,0": insert after old line N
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
                    new.append(have)
                pos += 1
            else:
                new.append(body)
    new.extend(old[pos - 1:])
    return "\n".join(new) + ("\n" if new else "")


# --- Java source --------------------------------------------------------------------------------

def _scan(text: str, keep_strings: bool) -> str:
    """Blank comments (and, unless keep_strings, string/char literal contents); offsets and newlines kept."""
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
            if not keep_strings:
                for k in range(i + 3, max(i + 3, j - 3)):
                    if out[k] != "\n":
                        out[k] = " "
            i = j
        elif c in "\"'":
            j = i + 1
            while j < n and text[j] != c and text[j] != "\n":
                j += 2 if text[j] == "\\" else 1
            if not keep_strings:
                for k in range(i + 1, min(j, n)):
                    out[k] = " "
            i = j + 1
        else:
            i += 1
    return "".join(out)


def _matching_brace(clean: str, open_at: int) -> int:
    depth = 0
    for j in range(open_at, len(clean)):
        if clean[j] == "{":
            depth += 1
        elif clean[j] == "}":
            depth -= 1
            if depth == 0:
                return j
    return len(clean) - 1


def _annotation_start(lines: list[str], header_line: int) -> int:
    """First line of the annotations directly above a declaration header (1-based)."""
    k, paren, candidate = header_line - 1, 0, header_line
    while k >= 1:
        s = lines[k - 1].strip()
        paren += s.count(")") - s.count("(")
        if paren > 0:  # inside a multi-line annotation argument list
            k -= 1
            continue
        if s == "":
            k -= 1
            continue
        outside = s
        while True:  # drop balanced (...) groups: annotation arguments
            stripped = re.sub(r"\([^()]*\)", "", outside)
            if stripped == outside:
                break
            outside = stripped
        if ANNOTATION_LINE_RE.match(outside):
            candidate = k
            k -= 1
            continue
        break
    return candidate


def methods(text: str) -> dict[tuple[str, str], list[str]]:
    """{(class path, method name): [normalized declaration text, ...]} for methods with a body.

    The class path is the chain of named classes from the top-level one, joined by `$`
    (Outer$Inner), as in JUnit report class names. A method declared inside another method's body
    (an anonymous or local class) is not listed: its text is part of the enclosing method. The
    text runs from the declaration's first annotation to its closing brace, with comments removed
    and whitespace outside string literals dropped.
    """
    clean = _scan(text, keep_strings=False)
    no_comments = _scan(text, keep_strings=True)
    starts = [0]
    for i, ch in enumerate(clean):
        if ch == "\n":
            starts.append(i + 1)
    line_of = lambda off: next(i for i in range(len(starts) - 1, -1, -1) if starts[i] <= off) + 1
    lines = clean.split("\n")
    classes = []  # (name, body start, body end)
    for m in CLASS_RE.finditer(clean):
        brace = m.end() - 1
        classes.append((m.group(1), brace, _matching_brace(clean, brace)))
    found = []
    for m in METHOD_RE.finditer(clean):
        name = m.group(1)
        if name in CONTROL:
            continue
        brace = m.end() - 1
        end = _matching_brace(clean, brace)
        header = m.start() + len(m.group(0)) - len(m.group(0).lstrip())
        found.append((name, header, brace, end))
    out: dict[tuple[str, str], list[str]] = {}
    for name, header, brace, end in found:
        if any(b < header and header < e for _n, _h, b, e in found if b != brace):
            continue  # inside another method's body
        owners = [c for c in classes if c[1] < header < c[2]]
        if not owners:
            continue
        owners.sort(key=lambda c: c[1])
        path = "$".join(c[0] for c in owners)
        first = _annotation_start(lines, line_of(header))
        body = no_comments[starts[first - 1]:end + 1]
        out.setdefault((path, name), []).append(_normalize(body))
    return out


TOKEN_RE = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|\'(?:\\.|[^\'\\\n])*\'|\s+')


def _normalize(code: str) -> str:
    """Drop whitespace outside string and char literals (comments are already blanked)."""
    return TOKEN_RE.sub(lambda m: "" if m.group(0).isspace() else m.group(0), code)


def _declaration_count(clean: str, name: str) -> int:
    """Occurrences of `name(...) {` (optionally with throws) in comment/string-blanked text."""
    return len(re.findall(r"(?<![\w$])" + re.escape(name)
                          + r"\s*\((?:[^;{}()]|\([^;{}()]*\))*\)\s*(?:throws[^;{}]*)?\{", clean))


def changed_methods(old_text: str, new_text: str) -> set[tuple[str, str]]:
    """(class path, name) of methods added, removed, or whose text differs.

    Leaves out, in the safe direction (a failing test is then not excused):
    - a name declared more than once on either side (overloads, or the same name in a nested
      class; counted in the file text as well, in case the pattern missed a header): the report
      name cannot say which declaration ran, so a changed helper overload must not excuse a test;
    - a method found on one side only whose name still appears as a call or declaration on the other
      side, so a declaration the pattern misses after a reflow is not taken for an added method.
    """
    a, b = methods(old_text), methods(new_text)
    old_clean, new_clean = _scan(old_text, keep_strings=False), _scan(new_text, keep_strings=False)
    out = set()
    for k in set(a) | set(b):
        if len(a.get(k, [])) > 1 or len(b.get(k, [])) > 1:
            continue
        # declarations METHOD_RE missed (e.g. a header after `}` on the same line) would hide an
        # overload: count declaration-like `name(...) {` in the text itself
        if (_declaration_count(old_clean, k[1]) > len(a.get(k, []))
                or _declaration_count(new_clean, k[1]) > len(b.get(k, []))):
            continue
        if Counter(a.get(k, [])) == Counter(b.get(k, [])):
            continue
        if not a.get(k) or not b.get(k):
            other = old_clean if not a.get(k) else new_clean
            if re.search(r"(?<![\w$])" + re.escape(k[1]) + r"\s*\(", other):
                continue
        out.add(k)
    return out


def class_of_path(path: str) -> Optional[str]:
    """FQN for a Java file under a java/ source root (src/test/java/a/B.java -> a.B)."""
    if not path.endswith(".java"):
        return None
    parts = path[:-5].split("/")
    if "java" in parts:
        idx = len(parts) - 1 - parts[::-1].index("java")
        return ".".join(parts[idx + 1:])
    return None


def package_of(path: str, text: str) -> Optional[str]:
    """The package from the file's declaration, else from a java/ source root in the path."""
    m = PACKAGE_RE.search(_scan(text, keep_strings=False)) if text else None
    if m:
        return m.group(1)
    fqn = class_of_path(path)
    if fqn is None:
        return None
    return fqn.rsplit(".", 1)[0] if "." in fqn else ""


def method_name_of(test_method: str) -> Optional[str]:
    """JUnit report name -> Java method name: `name`, `name(long, String)`, `name(...)[1]`; else None."""
    m = DISPLAY_RE.match((test_method or "").strip())
    return m.group(1) if m else None


# --- per run --------------------------------------------------------------------------------

def touched_tests(patch_texts: list[str], read_old: Callable[[str], Optional[str]]) -> set[tuple[str, str]]:
    """{(fully qualified class path, method name)} for every method the patches change."""
    out: set[tuple[str, str]] = set()
    for text in patch_texts:
        for path, entry in parse_patch(text).items():
            if not path.endswith(".java"):
                continue
            old = "" if entry["new_file"] else (read_old(entry["old_path"] or path) or "")
            new = "" if entry["deleted"] else apply_file(old, entry)
            pkg = package_of(path, new or old)
            if pkg is None:
                continue
            for cls, name in changed_methods(old, new):
                out.add((f"{pkg}.{cls}" if pkg else cls, name))
    return out


def judge(failing: list[dict], touched: set[tuple[str, str]]) -> dict:
    """{"qualifies": bool, "excused": [...], "not_excused": [...]} for one run's failing suite tests."""
    excused, not_excused = [], []
    for t in failing:
        name = method_name_of(t["test_method"])
        entry = {"test": f"{t['test_class']}#{t['test_method']}",
                 "failure": (t.get("failure_message") or "")[:300]}
        (excused if name is not None and (t["test_class"], name) in touched else not_excused).append(entry)
    return {"qualifies": bool(failing) and not not_excused, "excused": excused, "not_excused": not_excused}


def main(argv: Optional[list[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--db", required=True)
    ap.add_argument("--batch", required=True, help="the v3 batch id (exactly one)")
    ap.add_argument("--benchmarks", required=True)
    ap.add_argument("--idmap", required=True)
    ap.add_argument("--cache", required=True, help=".cache/stages")
    ap.add_argument("--out", required=True)
    a = ap.parse_args(argv)
    conn = sqlite3.connect(f"file:{a.db}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    idmap = json.loads(Path(a.idmap).read_text())
    body = Path(a.benchmarks).read_text().split("\nfamilies:")[0]
    bench = {}
    for block in re.split(r"(?m)^  - id: ", body)[1:]:
        bid = block.split("\n", 1)[0].strip().strip('"')
        get = lambda k, block=block: (re.search(r"^\s+" + k + r':\s*"?([^"\n]*)"?', block, re.M) or [None, None])[1]
        bench[bid] = {"repo": get("repo_url"), "parent": get("parent_hash")}
    runs = conn.execute(
        "SELECT r.run_id, r.benchmark_id FROM evaluation_runs r JOIN v_evaluation_verdicts v ON v.run_id = r.run_id "
        "WHERE r.batch_id = ? AND r.status = 'success' AND v.verdict = 'suite_failure' "
        "AND v.reg_test_passed = 1 ORDER BY r.started_at", (a.batch,)).fetchall()
    qualifying, details = [], {}
    for run in runs:
        rid, opaque = run["run_id"], run["benchmark_id"]
        orig = idmap.get(opaque, {}).get("id", opaque)
        b = bench[orig]
        triage = conn.execute("SELECT cas_key FROM step_trajectories WHERE run_id = ? AND step_name = 'triage' "
                              "AND success = 1 ORDER BY step_number DESC LIMIT 1", (rid,)).fetchone()
        bundle = Path(a.cache) / "triage" / triage["cas_key"]
        patches = [p.read_bytes().decode("utf-8", "replace")
                   for p in (bundle / "test_patch.diff", bundle / "test_support.diff") if p.is_file()]
        if not patches:
            raise SystemExit(f"{rid}: no test patch in {bundle}")

        def read_old(path: str, repo=b["repo"], parent=b["parent"]) -> Optional[str]:
            r = subprocess.run(["git", "-C", repo, "show", f"{parent}:{path}"], capture_output=True)
            return r.stdout.decode("utf-8", "replace") if r.returncode == 0 else None

        touched = touched_tests(patches, read_old)
        # the same test run the verdict view's latest_suite_run uses
        tr = conn.execute("SELECT test_run_id FROM test_runs WHERE run_id = ? AND stage = 'verification' "
                          "AND suite_kind = 'pre_existing_suite' "
                          "ORDER BY attempt_number DESC, created_at DESC, test_run_id DESC LIMIT 1",
                          (rid,)).fetchone()
        failing = [dict(r) for r in conn.execute(
            "SELECT test_class, test_method, failure_message FROM test_executions WHERE test_run_id = ? "
            "AND status IN (?, ?) AND is_regression_test = 0",  # as the view's unit CTE
            (tr["test_run_id"], *FAILED))] if tr else []
        verdict = judge(failing, touched)
        details[rid] = {"benchmark": orig, "opaque_id": opaque, **verdict,
                        "touched": sorted(f"{c}#{n}" for c, n in touched)}
        if verdict["qualifies"]:
            qualifying.append(rid)
    Path(a.out).write_text(json.dumps({KEY: qualifying, "batch": a.batch, "details": details},
                                      indent=1, sort_keys=True))
    print(f"{len(runs)} suite_failure run(s) with T_reg passed; {len(qualifying)} qualify: {qualifying}")
    for rid, d in details.items():
        print(f"  {rid[:8]} {d['benchmark']}: qualifies={d['qualifies']} "
              f"excused={[e['test'] for e in d['excused']][:5]} not_excused={[e['test'] for e in d['not_excused']][:5]}")
    print("Check each excused test's failure message in the output before using the list.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
