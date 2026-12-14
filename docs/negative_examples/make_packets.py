#!/usr/bin/env python3
"""Build blind rating packets for the negative-examples study (plan section 3.2).

Usage:
  make_packets.py --repo-root REPO --manifest benchmarks.negatives-batch.yaml \
      --idmap docs/negative_examples/id_map.json --sandbox SANDBOX --mapping-out MAPPING.json \
      [--exclude ORIGINAL_ID ...]

Packets are built from the batch manifest itself, so every packet's description is
the fix commit's subject line, exactly as the pipeline sees it. Diffs are read from
the sandbox mirrors (SANDBOX/repos/<name>.git), which the caller creates with
`git clone --mirror`, so a packet that builds is one a rater can inspect.

Writes SANDBOX/packets/P###.md, one per benchmark, in an order shuffled with a fixed
seed, and MAPPING.json (packet code -> original id, opaque id), which must live
outside the sandbox. Packets carry no ids, strata, labels or pipeline output.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import random
import re
import subprocess
from pathlib import Path

SEED = 20261214
MAX_TEST_DIFF = 20000
# Output must not depend on the user's git config (prefixes, colour, external diff, renames,
# path quoting, diff algorithm).
GIT_CONFIG = ["-c", "core.quotepath=off", "-c", "diff.noprefix=false", "-c", "diff.mnemonicprefix=false",
              "-c", "diff.algorithm=myers", "-c", "diff.renames=false", "-c", "diff.interHunkContext=0",
              "-c", "diff.context=3", "-c", "diff.indentHeuristic=true", "-c", "diff.relative=false",
              "-c", "log.showSignature=false"]
DIFF_FLAGS = ["--no-color", "--no-ext-diff", "--no-textconv", "--no-renames", "--src-prefix=a/", "--dst-prefix=b/"]


def _scalar(raw: str) -> str:
    """A YAML scalar as the generated manifest writes it: double-quoted (JSON escapes), single-quoted or plain."""
    raw = raw.strip()
    if len(raw) >= 2 and raw[0] == raw[-1] == '"':
        try:
            return json.loads(raw)
        except ValueError:
            return raw[1:-1]
    if len(raw) >= 2 and raw[0] == raw[-1] == "'":
        return raw[1:-1].replace("''", "'")
    return raw


def parse_manifest(text: str) -> list[dict]:
    """Parse the generated batch manifest: one `  - id:` block per benchmark."""
    body = text.split("\nbenchmarks:\n", 1)[1]
    entries = []
    for block in re.split(r"\n(?=  - id: )", "\n" + body):
        block = block.strip("\n")
        if not block.startswith("  - id: "):
            continue

        def field(key: str) -> str:
            m = re.search(r'^\s*(?:- )?' + key + r':[ \t]*(.*)$', block, re.M)
            return _scalar(m.group(1)) if m else ""

        def list_field(key: str) -> list[str]:
            m = re.search(r'^\s*' + key + r':\s*\[([^\]]*)\]', block, re.M)
            return [x.strip().strip('"') for x in m.group(1).split(",") if x.strip()] if m else []

        entries.append({
            "opaque": field("id"), "repo_url": field("repo_url"), "commit": field("commit_hash"),
            "parent": field("parent_hash"), "test_class": field("regression_test_class"),
            "test_method": field("regression_test_method"), "description": field("description"),
            "test_patch": field("test_patch"), "test_roots": list_field("test_roots"),
        })
    return entries


def is_test_path(path: str, test_roots: list[str]) -> bool:
    if test_roots:
        return any(path == r or path.startswith(r.rstrip("/") + "/") for r in test_roots)
    return "/src/test/" in "/" + path


def git(mirror: Path, *args: str) -> str:
    return subprocess.run(["git", *GIT_CONFIG, "--git-dir", str(mirror), *args], capture_output=True, text=True,
                          check=True).stdout


def diff(mirror: Path, *args: str) -> str:
    return git(mirror, "diff", *DIFF_FLAGS, *args)


def packet(code: str, e: dict, mirror_name: str, mirror: Path, repo_root: Path) -> str:
    files = [f for f in diff(mirror, "-z", "--name-only", e["parent"], e["commit"]).split("\0") if f]
    tests = [f for f in files if is_test_path(f, e["test_roots"])]
    prod = [f for f in files if f not in tests and f.endswith(".java")]
    other = [f for f in files if f not in prod and f not in tests]
    prod_diff = diff(mirror, e["parent"], e["commit"], "--", *prod) if prod else ""
    if e["test_patch"] and (repo_root / e["test_patch"]).is_file():
        test_diff = (repo_root / e["test_patch"]).read_text(encoding="utf-8")
    else:  # no test_patch, or the manifest names a missing file: show the commit's own test changes
        test_diff = diff(mirror, e["parent"], e["commit"], "--", *tests) if tests else ""
    test_diff = test_diff.rstrip()
    truncated = len(test_diff) > MAX_TEST_DIFF
    return "\n".join([
        f"# Packet {code}",
        "",
        f"- Repository mirror: `repos/{mirror_name}.git`",
        f"- Buggy parent C-1: `{e['parent']}`",
        f"- Fixed commit C: `{e['commit']}`",
        f"- Regression test: `{e['test_class']}#{e['test_method']}`",
        f"- Fix commit subject: {e['description']}",
        f"- Other changed non-test files (not shown): {', '.join(other) if other else 'none'}",
        "",
        "## Production diff (C-1 -> C)",
        "",
        "```diff",
        prod_diff.rstrip(),
        "```",
        "",
        "## Test diff",
        "",
        "```diff",
        test_diff[:MAX_TEST_DIFF] + ("\n... (truncated)" if truncated else ""),
        "```",
        "",
    ])


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--repo-root", required=True)
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--idmap", required=True)
    ap.add_argument("--sandbox", required=True)
    ap.add_argument("--mapping-out", required=True)
    ap.add_argument("--exclude", nargs="*", default=[], help="original ids to leave out")
    args = ap.parse_args()
    repo_root = Path(args.repo_root).resolve()
    sandbox = Path(args.sandbox).resolve()
    mapping_out = Path(args.mapping_out).resolve()
    if sandbox in mapping_out.parents:
        raise SystemExit("the mapping must live outside the sandbox")
    idmap = json.loads(Path(args.idmap).read_text(encoding="utf-8"))
    entries = parse_manifest(Path(args.manifest).read_text(encoding="utf-8"))
    unknown = set(args.exclude) - {m["id"] for m in idmap.values()}
    if unknown:
        raise SystemExit(f"unknown --exclude ids: {sorted(unknown)}")
    entries = [e for e in entries if idmap[e["opaque"]]["id"] not in set(args.exclude)]
    entries.sort(key=lambda e: e["opaque"])
    order = list(range(len(entries)))
    random.Random(SEED).shuffle(order)
    out = sandbox / "packets"
    out.mkdir(parents=True, exist_ok=True)
    for stale in out.glob("P*.md"):  # a rater must never see a packet without a mapping entry
        stale.unlink()
    mapping, digests = {}, {}
    for n, idx in enumerate(order, 1):
        e = entries[idx]
        code = f"P{n:03d}"
        name = Path(e["repo_url"]).name
        text = packet(code, e, name, sandbox / "repos" / f"{name}.git", repo_root)
        (out / f"{code}.md").write_text(text, encoding="utf-8")
        mapping[code] = {"id": idmap[e["opaque"]]["id"], "opaque": e["opaque"]}
        digests[code] = hashlib.sha256(text.encode("utf-8")).hexdigest()
    mapping_out.write_text(json.dumps({"seed": SEED, "packets": mapping, "sha256": digests},
                                      indent=1, sort_keys=True), encoding="utf-8")
    print(f"{len(mapping)} packets written to {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
