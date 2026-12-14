#!/usr/bin/env python3
"""Refresh the build blocks of an opaque-id manifest from benchmarks.yaml.

Usage: sync_manifest_build.py BENCHMARKS_YAML ID_MAP_JSON IN_MANIFEST OUT_MANIFEST

The study's manifests are never regenerated (that would reshuffle ids and
order). When the pipeline code moves to a version whose benchmarks.yaml
changes per-benchmark build settings (runtime_jdk, excluded_tests,
pre_checker_compile_tasks), this copies each entry's `build:` block from
benchmarks.yaml into the manifest block with the same original id, keeping
the opaque id, the description and the order. Every other field must already
match benchmarks.yaml; a mismatch in a bug-defining field (commit, parent,
regression test, test patch, repo) stops the script, because that would change
the benchmark itself rather than how it is built.
"""
import json
import re
import sys
from pathlib import Path

BUG_FIELDS = ('repo_url', 'commit_hash', 'parent_hash', 'regression_test_class',
              'regression_test_method', 'test_patch', 'test_support_patch')


def split_entries(text):
    """(preamble, [(id, block_text)]) for a `benchmarks:` list; families are dropped."""
    body = text.split('\nfamilies:')[0]
    parts = re.split(r'\n  - id: ', body)
    entries = []
    for block in parts[1:]:
        entry_id = block.split('\n', 1)[0].strip().strip('"')
        entries.append((entry_id, '  - id: ' + block.rstrip('\n') + '\n'))
    return parts[0] + '\n', entries


def build_block(block):
    """The `    build:` sub-block (header and its deeper-indented lines)."""
    lines = block.split('\n')
    start = next((i for i, l in enumerate(lines) if l == '    build:'), None)
    if start is None:
        return None
    end = start + 1
    while end < len(lines) and (lines[end].startswith('      ') or lines[end] == ''):
        end += 1
    while end > start + 1 and lines[end - 1] == '':
        end -= 1
    return '\n'.join(lines[start:end])


def scalar_fields(block):
    """Top-level `    key: value` fields of an entry."""
    out = {}
    for line in block.split('\n'):
        m = re.match(r'^    ([a-z_]+): (.+)$', line)
        if m:
            out[m.group(1)] = m.group(2).strip()
    return out


def main():
    bench_path, idmap_path, in_path, out_path = (Path(a) for a in sys.argv[1:5])
    idmap = json.loads(idmap_path.read_text())
    _, bench_entries = split_entries(bench_path.read_text())
    bench = dict(bench_entries)
    preamble, manifest_entries = split_entries(in_path.read_text())

    out_blocks, changes, errors = [], [], []
    for opaque, block in manifest_entries:
        orig = idmap.get(opaque, {}).get('id')
        if orig is None or orig not in bench:
            errors.append(f'{opaque}: no benchmarks.yaml entry (original id {orig!r})')
            continue
        source = bench[orig]
        mine, theirs = scalar_fields(block), scalar_fields(source)
        for field in BUG_FIELDS:
            if mine.get(field) != theirs.get(field):
                errors.append(f'{opaque} ({orig}): {field} differs: manifest {mine.get(field)!r}, '
                              f'benchmarks.yaml {theirs.get(field)!r}')
        old_build, new_build = build_block(block), build_block(source)
        if old_build is None or new_build is None:
            errors.append(f'{opaque} ({orig}): missing build block')
            continue
        if old_build != new_build:
            old_lines, new_lines = set(old_build.split('\n')), set(new_build.split('\n'))
            changes.append({
                'id': opaque,
                'original_id': orig,
                'removed': sorted(old_lines - new_lines),
                'added': sorted(new_lines - old_lines),
            })
            block = block.replace(old_build, new_build, 1)
        out_blocks.append(block)

    if errors:
        sys.exit('refusing to write:\n' + '\n'.join(errors))
    out_path.write_text(preamble + ''.join(out_blocks))
    json.dump({'source_manifest': str(in_path), 'benchmarks_yaml': str(bench_path),
               'entries': len(out_blocks), 'changed': changes}, sys.stdout, indent=1)
    print()


if __name__ == '__main__':
    main()
