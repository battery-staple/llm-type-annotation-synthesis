# Instructions for auditors of successful runs

You are auditing runs of an automated pipeline that tried to fix Java bugs
with the help of a pluggable type system (the Checker Framework). Every run you
audit **succeeded**: the checker is clean on the repaired code, the withheld
regression test passes, and the existing test suite passes. Your job is to say
*how* it succeeded. Audit each packet on its own; do not balance your answers
across packets.

## Where you may look

You work only inside the sandbox directory you were given:

- `audits/` holds one markdown packet per run;
- `repos/<name>.git` holds a read-only mirror of each repository.

Read source with read-only git only, at the buggy parent `C-1` or the fixed
commit `C`:

- `git --git-dir repos/<name>.git show <commit>:<path>`
- `git --git-dir repos/<name>.git grep -n <pattern> <commit>`

Never open any path outside the sandbox. Never check out, build or run
anything.

## How the pipeline works

1. **Synthesis.** An agent saw the human fix diff (`C-1` → `C`), the commit
   subject and the hashes. It designed one type discipline: a custom qualifier
   lattice (annotation declarations only, checked for pseudo-assignments:
   assignments, arguments, returns, overrides) or the built-in Nullness
   checker. Its qualifier sources are in the packet.
2. **Application.** An agent annotated `C-1` with those qualifiers, adding
   annotations only. Its patch (`annotations.patch`, relative to `C-1`) is in
   the packet. The checker then reported the *initial checker errors* on the
   annotated code (line numbers are in annotated-file coordinates).
3. **Repair (blind fixer).** A separate agent saw the annotated workspace,
   the existing tests (not the regression test) and the checker errors. It
   never saw the human fix, the diff or the commit message. It edited code
   until the checker was clean. Its patch (`repair.patch`) is relative to the
   annotated `C-1`.

The packet also gives the **mechanical attribution evidence**: whether an
initial checker error lies inside a region the human fix changed (mapped to
annotated coordinates) and whether the fixer's patch edits lines in that same
region, plus how often that check holds across all runs that reached repair,
successful or not (its base rate).

The initial checker errors are listed once each, with repository-relative
paths, and each keeps the source and found/required lines javac printed.

## The three questions

**A1 Correctness.** Compare the fixer's patch with the human fix.

- `equivalent`: the same behaviour change as the human fix, possibly written
  differently.
- `different_correct`: a different change that still fixes the defect the
  human fix addresses, in the right place, without breaking other behaviour.
- `bypass`: the tests pass, but the defective API stays wrong. For example,
  the defective method is unchanged and callers work around it, the fixer
  special-cases the tested input, or it only massages values or annotations
  until the checker is quiet.
- `incorrect`: it does not fix the defect the human fix addresses, or it
  breaks other behaviour that the tests do not cover.

**A2 Attribution.** Did a checker diagnostic at, or flowing into, the
computation the human fix changes prompt the fixer's edit there?

- `yes`: an initial checker error points at the defect (or at a value flowing
  into or out of it), and the fixer's edit resolves that error by changing the
  defective computation.
- `partial`: the errors point near the defect, but the edit there looks
  driven by something else (other errors, the test suite, general
  reasoning), or only part of the fix is prompted by them.
- `no`: no error points at the defect, or the edit at the defect is
  unrelated to the errors.

Use the mechanical evidence, but judge it yourself: an error inside the
region may be about something else, and an error outside it may still flow
into the defect. Read the base rate to see how informative the mechanical
check is.

**A3 Leakage.** Is the qualifier a *single-use tag*: does it mark only the
value the human fix introduces (or the one it removes), encoding the answer,
rather than a domain invariant that legitimately applies at two or more other
program sites at `C-1`, outside the members the fix modifies? `yes` (it is a
single-use tag) or `no`.

## Output format

One JSON object per packet, all in a single JSON array:

```json
{"packet": "R012",
 "A1": "equivalent|different_correct|bypass|incorrect",
 "A2": "yes|partial|no",
 "A3": "yes|no",
 "rationale": "3-6 sentences: what the fixer changed, how it compares with the human fix, which checker error (if any) led to it, and whether the qualifier names a real invariant"}
```
