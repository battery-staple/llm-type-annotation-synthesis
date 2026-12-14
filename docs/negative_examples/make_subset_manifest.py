#!/usr/bin/env python3
"""Derive a subset manifest from the screening manifest by deleting whole entry blocks.

Plan section 6.3: the batch manifest, and every restart, rerun or replay manifest, is
made by deleting blocks from benchmarks.negatives-batch.yaml, never by regenerating it.
Regenerating would renumber the opaque ids, which are part of the stage cache keys.

Usage (ids may be opaque ids or original ids from id_map.json):
  make_subset_manifest.py --source benchmarks.negatives-batch.yaml --idmap docs/negative_examples/id_map.json \
      --out OUT.yaml (--drop ID ... | --keep ID ...)

The script asserts that every retained block is byte-identical to its source block,
that the ids are a subset of id_map.json, and that the order is unchanged.
"""

from __future__ import annotations

import argparse
import json
import re
from pathlib import Path

BLOCK_START = re.compile(r'^  - id: "([^"]+)"\s*$', re.M)
ANY_ID_LINE = re.compile(r'^\s*-\s+id:', re.M)


def split_blocks(text: str) -> tuple[str, list[tuple[str, str]]]:
    """Return (header, [(opaque_id, block_text)]); header + all blocks == text."""
    starts = [m.start() for m in BLOCK_START.finditer(text)]
    if not starts:
        raise SystemExit("no benchmark blocks found")
    if len(ANY_ID_LINE.findall(text)) != len(starts):
        # an id line in another form (a comment, other quoting or indentation) would be merged
        # into the previous block and dropped or kept with it
        raise SystemExit("an id line is not of the form '  - id: \"...\"'")
    header = text[: starts[0]]
    blocks = []
    for i, s in enumerate(starts):
        e = starts[i + 1] if i + 1 < len(starts) else len(text)
        block = text[s:e]
        blocks.append((BLOCK_START.match(block).group(1), block))
    if header + "".join(b for _, b in blocks) != text:
        raise SystemExit("block split does not reproduce the source")
    if "\nfamilies:" in text:
        raise SystemExit("unexpected families section in the batch manifest")
    return header, blocks


def resolve(ids: list[str], idmap: dict) -> set[str]:
    by_original = {v["id"]: k for k, v in idmap.items()}
    out = set()
    for i in ids:
        if i in idmap:
            out.add(i)
        elif i in by_original:
            out.add(by_original[i])
        else:
            raise SystemExit(f"unknown id: {i}")
    return out


def subset(text: str, idmap: dict, drop: set[str] | None = None, keep: set[str] | None = None) -> str:
    header, blocks = split_blocks(text)
    source_ids = [i for i, _ in blocks]
    if len(set(source_ids)) != len(source_ids):
        raise SystemExit("duplicate ids in the source manifest")
    if not set(source_ids) <= set(idmap):
        raise SystemExit(f"ids missing from id_map: {sorted(set(source_ids) - set(idmap))}")
    named = set(keep) if keep is not None else set(drop or set())
    missing = named - set(source_ids)
    if missing:
        raise SystemExit(f"ids not in the source manifest: {sorted(missing)}")
    selected = set(keep) if keep is not None else set(source_ids) - (drop or set())
    kept = [(i, b) for i, b in blocks if i in selected]
    out = header + "".join(b for _, b in kept)
    # Self-check on the result: identical blocks, same relative order.
    _, out_blocks = split_blocks(out)
    source = dict(blocks)
    if not all(source[i] == b for i, b in out_blocks):
        raise SystemExit("a retained block changed")
    order = [source_ids.index(i) for i, _ in out_blocks]
    if order != sorted(order) or [i for i, _ in out_blocks] != [i for i, _ in kept]:
        raise SystemExit("order changed")
    return out


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n", 1)[0])
    ap.add_argument("--source", required=True)
    ap.add_argument("--idmap", required=True)
    ap.add_argument("--out", required=True)
    group = ap.add_mutually_exclusive_group(required=True)
    group.add_argument("--drop", nargs="+")
    group.add_argument("--keep", nargs="+")
    args = ap.parse_args(argv)
    idmap = json.loads(Path(args.idmap).read_text(encoding="utf-8"))
    text = Path(args.source).read_text(encoding="utf-8")
    out = subset(text, idmap,
                 drop=resolve(args.drop, idmap) if args.drop else None,
                 keep=resolve(args.keep, idmap) if args.keep else None)
    Path(args.out).write_text(out, encoding="utf-8")
    print(f"{len(split_blocks(out)[1])} of {len(split_blocks(text)[1])} entries written to {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
