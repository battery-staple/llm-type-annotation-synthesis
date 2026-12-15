# Instructions for expected-fit raters

You are rating historical Java bug-fix commits for a research study. Rate each
packet blind and on its own: do not try to balance your ratings across packets.
For every packet you estimate whether a qualifier type system, as configured
below, could capture the bug.

## Where you may look

You work only inside the sandbox directory you were given:

- `packets/` holds one markdown file per packet;
- `repos/<name>.git` holds a read-only mirror of each repository.

Read source only at the buggy parent `C-1` (and at `C` where the packet's diff
is not enough), using read-only git:

- `git --git-dir repos/<name>.git show <commit>:<path>`
- `git --git-dir repos/<name>.git grep -n <pattern> <commit>`
- `git --git-dir repos/<name>.git log` on a single commit is fine; do not look
  at later history.

Never open any path outside the sandbox. Never check out, build or run
anything.

## The pipeline being studied

1. **Synthesis.** An agent sees the benchmark's fix diff (`C-1` → `C`), the fix
   commit's subject line and the commit hashes. It designs ONE type discipline:
   a custom qualifier lattice, or the built-in Nullness checker.
2. **Application.** An agent annotates the buggy parent `C-1` with those
   qualifiers. It may add annotations only, never executable code. It is
   told which methods and constructors the fix modified, and it must place
   annotations so the checker reports errors in or around them.
3. **Repair (blind fixer).** A separate agent gets the annotated `C-1`
   workspace, the existing tests (the regression test is withheld), and the
   checker's errors. It does not see the fix, the diff or the commit message.
   It edits code until the checker is clean.
4. **Success** means the checker is clean on the repaired tree, the withheld
   regression test passes, and the existing suite passes.

The question behind your rating: is this bug one that types can capture, so
that type errors point at the defect and resolving them yields the real fix?

## What the configured type system can express

Exactly ONE processor per run:

**(a) A custom marker-qualifier lattice checked by `SubtypingChecker`.**

- Any number of qualifiers, related by `@SubtypeOf`, with one default
  qualifier, which need not be the top.
- It checks **pseudo-assignments only**: assignments, method-call arguments
  against parameter types, returns against return types, and overrides.
- It **never** checks comparisons (`<`, `==`, `equals`), conditions, loop
  bounds or switch cases.
- The result of arithmetic, bitwise or string-concatenation operators takes
  the least upper bound of its operands' qualifiers. An operation therefore
  cannot turn a value of one qualifier into another.
- A cast keeps its operand's qualifier.
- Flow-sensitive refinement applies to local variables.
- Method contracts are available: `@RequiresQualifier`, `@EnsuresQualifier`,
  and `@EnsuresQualifierIf` (for example, "after `isValid()` returns true,
  field `f` is `@Validated`").
- Literals get the default qualifier. JDK and library methods use the default
  qualifier for parameters and returns; there are no stub files. Project
  methods can be annotated.
- Qualifier sources are annotation declarations only: no helper methods, no
  checker code, no custom transfer functions.
- `@IntRange`, `@MinLen` and `@Regex` are syntactically allowed but
  **inert**: their checkers do not run.

**(b) The built-in `NullnessChecker`**: `@Nullable`, `@NonNull`,
`@MonotonicNonNull`, `@KeyFor` and so on.

No other checker is available: no Signedness, Index, Value, Regex,
FormatString, Units or Lock checker.

**What the blind fixer may do:** edit method bodies; change or remove
annotations the application agent added (not ones already in `C-1`); change
local-variable types and annotations; add narrow casts.

**What it may not do:** change method signatures or field types; add
`@SuppressWarnings`; weaken contracts.

## The four criteria

A bug is **type-fit** when there EXISTS an admissible discipline, as above,
that meets all four criteria:

- **F1 Detection.** Annotating `C-1` produces at least one checker error at
  the defective code, or on a value that flows into or out of it.
  - For an omission bug, the location is where the omitted behaviour's value
    would flow.
  - If no value flow crosses a pseudo-assignment there, F1 fails.
- **F2 Discrimination.** The fixed `C`, carrying the same annotations,
  type-checks with no suppressions, no contract weakening and no casts to the
  qualifier. Where `C` adds or renames members, the corresponding members
  carry the annotations. The error at `C-1` must be about the defect, not
  about code the fix leaves alone.
- **F3 Steering.** The minimal edit that resolves the flagged error at the
  defect site is a behaviourally correct fix: the human fix or an equivalent.
  Silencing the error some other way (a cast, re-annotating, a band-aid
  elsewhere) would be visibly unjustified. F3 is about the error's natural
  resolution, not about any particular fixer.
- **F4 Generality.** The qualifier names a domain invariant. You must name
  **at least two program sites at `C-1`, outside the members the fix
  modifies,** where the qualifier legitimately applies. Otherwise F4 fails.
  - A tag that only marks "the value the fix introduces" (a single-use tag)
    fails F4. It encodes the answer rather than an invariant.
  - Two roles that cross a call or assignment boundary count as a domain
    invariant. An off-by-one inside a single expression, where no value
    changes role, does not.
  - Generic examples of domain invariants: HTML-escaped versus raw strings,
    absolute versus relative paths, row ids of two different tables, meters
    versus feet, trusted versus untrusted input.

## What to return

### `p_fit`

Your probability that a discipline meeting **F1–F4** exists. It says nothing
about whether anyone would actually find it: a bug that types capture but
that is hard to spot still gets a high `p_fit`.

**Consistency rule:** if you answer `no` for any of F1–F4, `p_fit` must be at
most 0.35.

Use the whole range and do not cluster around 0.5.

### `p_findable`

A separate probability: given that such a discipline exists, how likely a
competent engineer who sees the fix diff would find it and place it. Lower it
when the qualifier would need annotations on dozens of unrelated sites, or
when JDK methods would need stubs. If you think no discipline exists, give
your best guess for the closest candidate. `p_findable` never changes
`p_fit`.

### `localized_fix`

Could a competent developer fix the bug from the `C-1` code plus the names of
the defective methods alone, without the regression test, the diff or the
commit message? Answer `no` when the fix needs information that lives only in
the test or the diff, for example an exact error message, a specific literal
or constant, or a format chosen by the test. Answer `yes`, `no` or `unclear`.

### Anchors

These made-up examples are not among the packets.

- **p_fit ≈ 0.95.** A web app has `renderTitle(String html)` that writes its
  argument into a page. The bug passes `request.getParameter("title")`
  directly; the fix wraps it in the project's `Html.escape(...)`. A lattice
  `@Raw :> @Escaped`, with request parameters `@Raw`, `escape` returning
  `@Escaped` and `renderTitle` taking `@Escaped`, errors at the call (F1). It
  is clean at `C` (F2). The natural resolution is to escape (F3). Escaping
  applies at every rendering call site (F4). `localized_fix = yes`.
- **p_fit ≈ 0.5.** A mapping app calls `new GeoPoint(lon, lat)`, but the
  constructor is `GeoPoint(double lat, double lon)`; the fix swaps the
  arguments. A lattice with `@Latitude` and `@Longitude` errors at the call
  (F1), is clean at `C` (F2), and swapping is the natural resolution (F3).
  But both values come straight from `Double.parseDouble` on two CSV columns
  in the same method, and nowhere else does a bare latitude or longitude
  cross a call or assignment boundary. Naming two other sites (F4) is
  therefore doubtful, and reasonable raters land in the middle.
- **p_fit ≈ 0.05.** `if (index < size)` should be `if (index <= size)`. The
  checker never looks at comparisons, so F1 fails. `localized_fix` depends
  on whether the intended bound is clear from the code.

### Output format

Return one JSON object per packet, all in a single JSON array:

```json
{"packet": "P012",
 "p_fit": 0.0,
 "p_findable": 0.0,
 "F1": "yes|no|unclear", "F2": "yes|no|unclear", "F3": "yes|no|unclear", "F4": "yes|no|unclear",
 "localized_fix": "yes|no|unclear",
 "best_discipline": "qualifier names and subtyping (or Nullness), where they go, which line errors at C-1, and the two F4 sites; or 'none'",
 "defect_class": "short label, e.g. 'escaping omitted', 'comparison operator', 'omitted case', 'wrong literal'",
 "rationale": "2-4 sentences"}
```
