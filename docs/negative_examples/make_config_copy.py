#!/usr/bin/env python3
"""Make a config copy for a batch, restart, rerun, re-screen or replay (plan sections 6.3-6.5).

The copy is the screening config with only `manifest_file` changed and, with --no-cache, only
`cache.enabled: false` and `cache.stages_dir` changed as well (the section 6.5 configuration,
used for triage replays and re-screens). Copies live in the repository root, because relative
paths resolve from the config's directory. The script checks that no other line changed.

  make_config_copy.py --source project_config.negatives-batch.yaml \\
      --manifest benchmarks.negatives-batch-frame.yaml --out project_config.negatives-batch-frame.yaml
  make_config_copy.py --source project_config.negatives-batch.yaml --manifest benchmarks.negatives-flake.yaml \\
      --no-cache --stages-dir .cache/stages-flake --out project_config.negatives-flake.yaml
"""

from __future__ import annotations

import argparse
import re
from pathlib import Path
from typing import Optional, Sequence

MANIFEST_RE = re.compile(r'^(\s+manifest_file:\s*)"[^"]*"(.*)$', re.M)
CACHE_BLOCK_RE = re.compile(r'^cache:\n((?:[ \t]+.*\n|[ \t]*\n)*)', re.M)


def copy(text: str, manifest: str, no_cache: bool = False, stages_dir: Optional[str] = None) -> str:
    if len(MANIFEST_RE.findall(text)) != 1:
        raise SystemExit("expected exactly one manifest_file line")
    out = MANIFEST_RE.sub(lambda m: f'{m.group(1)}"{manifest}"{m.group(2)}', text)
    if no_cache:
        if not stages_dir:
            raise SystemExit("--no-cache needs --stages-dir, so replays never touch the study cache")
        block = CACHE_BLOCK_RE.search(out)
        if block is None:
            raise SystemExit("no top-level cache: block")
        body = block.group(1)
        if len(re.findall(r'^\s+enabled:', body, re.M)) != 1 or len(re.findall(r'^\s+stages_dir:', body, re.M)) != 1:
            raise SystemExit("the cache block must have exactly one enabled and one stages_dir line")
        body = re.sub(r'^(\s+enabled:\s*).*$', r'\1false', body, flags=re.M)
        body = re.sub(r'^(\s+stages_dir:\s*).*$', lambda m: f'{m.group(1)}"{stages_dir}"', body, flags=re.M)
        out = out[:block.start(1)] + body + out[block.end(1):]
    changed = [(a, b) for a, b in zip(text.split("\n"), out.split("\n")) if a != b]
    allowed = 1 + (2 if no_cache else 0)
    if len(text.split("\n")) != len(out.split("\n")) or len(changed) > allowed:
        raise SystemExit(f"unexpected changes: {changed}")
    return out


def main(argv: Optional[Sequence[str]] = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--source", required=True)
    ap.add_argument("--manifest", required=True, help="manifest path, relative to the source config's directory")
    ap.add_argument("--out", required=True)
    ap.add_argument("--no-cache", action="store_true")
    ap.add_argument("--stages-dir")
    args = ap.parse_args(argv)
    config_dir = Path(args.source).resolve().parent
    if Path(args.out).resolve().parent != config_dir:
        raise SystemExit("the copy must live next to the source config (relative paths)")
    if not (config_dir / args.manifest).is_file():   # the pipeline resolves it against the config's directory
        raise SystemExit(f"manifest {args.manifest} does not exist relative to {config_dir}")
    if args.stages_dir and not args.no_cache:
        raise SystemExit("--stages-dir is only used with --no-cache")
    out = copy(Path(args.source).read_text(encoding="utf-8"), args.manifest, args.no_cache, args.stages_dir)
    Path(args.out).write_text(out, encoding="utf-8")
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
