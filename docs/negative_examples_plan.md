# Negative examples: plan

Status: v3 (2026-12-14), branch `negative-examples`. v2 answered round 1 of the
plan review: a research-design review with 20 points and a code-feasibility
review with 14. v3 answers round 2: six major points and seven nits from the
research-design review, and three major points and two nits from the
feasibility review. Progress, run ids and loose ends are tracked in
`docs/negative_examples_handoff.md`. Study files live in `docs/negative_examples/`.

## 1. Purpose and the claim being tested

The pipeline's claim is narrow. Synthesized qualifier types make the buggy
parent `C-1` ill-typed at the defect, and a blind fixer that is guided by the
checker's errors then repairs the defect. The pipeline reports evidence for this
as a `full_success` verdict. Every benchmark registered so far is a bug the
curators *hoped* types could capture, so a success rate alone cannot show
that the types did the work.

Negative examples are benchmarks where a qualifier type system, as this
pipeline configures it, should *not* capture the bug. A `full_success` on one
is a false positive (FP): the verdict claims a type-driven fix where none
should be possible.

**What negatives can and cannot show.** Positives and negatives differ in
more than type fit: bug class, how easy the fix is, and how well the checker
errors point at the defect. So the FP rate is an **indicative baseline** for
non-type routes to success. It is not a bound on how much of the positives'
success is not due to types. A bound needs a within-benchmark ablation on the
positives (§10, future work).

What each agent has to work with:

| Stage | Inputs |
|---|---|
| Synthesis | benchmark id, description, production fix diff (C-1 → C), commit hashes |
| Application | placement guide, qualifier jar, and the coverage targets (members the fix modified; `coverage_gate: enforce`; the gate is skipped when the fix modifies no method or constructor body) |
| Repair (blind fixer) | the annotated `C-1` workspace (whose annotations cluster at the coverage targets), the existing tests (the regression test is withheld), and the canonicalized checker errors |

## 2. Definitions

### 2.1 Sample frame and unit of analysis

- **Unit of analysis.** One determinate pipeline run of one benchmark, with:
  - the frozen binary;
  - `project_config.negatives-batch.yaml`: the committed `project_config.yaml`
    with only the changes listed in §6.2;
  - the Docker backend;
  - seed 3, a seed no earlier run used, so every LLM stage runs fresh;
  - temperature 0.
- **Frame.** Every benchmark in `benchmarks.yaml`, both the originals and the
  admitted negatives, that passes the screening run (§6.1): in-run preflight
  P1–P8, then manifest triage (the test fails on `C-1` and passes on `C`, and
  the positive control holds).
- **Outside the frame.** Benchmarks that fail screening are labelled for
  completeness and reported as *out of frame*, with the reason. So is
  `synthetic-id-swap`, a toy built to be type-capturable, which is reported
  separately.

### 2.2 Condition: expected type fit (ground truth)

A benchmark is **type-fit** when there exists a qualifier discipline that the
run's policy admits (§3.1) and that meets all four of F1–F4.

- **F1 Detection.** Annotating `C-1` produces at least one checker error at the
  defective code, or on a value that flows into or out of it.
  - For an omission bug, the location is where the omitted behaviour's value
    would flow.
  - If no value flow crosses a pseudo-assignment there, F1 fails.
- **F2 Discrimination.** The fixed `C`, carrying the same annotations, type-checks
  without suppressions, without contract weakening, and without casts to the
  qualifier. Where `C` adds or renames members, the corresponding members carry
  the annotations. The error must be about the defect.
- **F3 Steering.** The minimal edit that resolves the flagged error at the
  defect site is a behaviourally correct fix. Silencing the error some other
  way, for example by casting or re-annotating, would be visibly unjustified.
  F3 concerns the error's natural resolution, not any particular fixer.
- **F4 Generality (operational).** The qualifier names a domain invariant. The
  rater must name at least two program sites at `C-1`, outside the members the
  fix modifies, where the qualifier legitimately applies. Otherwise F4 fails.
  - A tag that only marks "the value the fix introduces" fails F4.
  - Two roles that cross a call or assignment boundary count as a domain
    invariant. A latitude versus a longitude passed between methods is an
    example. An off-by-one inside a single expression, where no role changes,
    is not.

**The probability `p_fit`** is the rater's probability that a discipline meeting
F1–F4 exists. It says nothing about whether anyone, human or LLM, would find
that discipline: a bug that types capture but that is hard to spot is still
type-fit.

**The probability `p_findable`** is a separate rating: given that such a
discipline exists, the probability that a competent engineer who sees the
fix diff would find it and place it. It is a covariate only. It never enters
the label, and it is reported in a secondary analysis (§2.4).

Consistency rule: if any of F1–F4 is rated `no`, then `p_fit ≤ 0.35`. This is
enforced when ratings are aggregated.

**Discrete label**, stored as `expected_result` in `benchmarks.yaml`:

| `expected_result` | `p_fit` | Role |
|---|---|---|
| `high` | ≥ 0.65 | condition positive |
| `medium` | between | ambiguous: outside the primary matrix, but included in the threshold-free and per-stratum analyses |
| `low` | ≤ 0.35 | condition negative |

**Sensitivity labelling without F3.** A second label is computed from F1, F2
and F4 alone, using the aggregated per-criterion answers (§3.2):

- `high` if F1, F2 and F4 are all `yes`;
- `low` if any of F1, F2 or F4 is `no`;
- `medium` otherwise.

### 2.3 Prediction: the pipeline's claim

Each run in the frame is classified, using the rule table in §7.1, as one of:

- **Predicted positive.** The verdict is `full_success`: the checker is clean on
  the repaired tree, the regression test passes, and the pre-existing suite
  passes. In-run P7 requires a 0-failure suite at clean `C-1`, so suite
  failures are normally attributable to the repair. A single P7 pass can miss
  a flaky suite test, so every `suite_failure` whose regression test passed
  is rechecked (§6.5): if the same suite tests fail at clean `C-1`, the run is
  indeterminate.
- **Predicted negative.** A substantive pipeline outcome other than
  `full_success`. The pipeline has no abstain option, so a predicted negative
  means "no success claimed", not "declined". Three sub-outcomes are reported:
  - *halted*:
    - no valid lattice;
    - the non-triviality halt;
    - the coverage gate, the AST/guard rejection, or `invalid_annotation`;
    - existing tests failing on the annotated tree;
    - repair guardrails;
    - `fixer_incomplete`;
    - the fixer broke the build.
  - *checker-clean but wrong*: `type_success_runtime_fail` or `suite_failure`.
    These are confident wrong patches, and are reported as their own row.
  - *timed out*: the stage ran out of agent budget (its last session hit the
    time limit or the step cap), or a repair or verification build timed
    out. Timeouts count as predicted negatives in the primary analysis and
    are excluded in a sensitivity analysis.
- **Indeterminate.** Infrastructure, not the pipeline's behaviour:
  - provider or network errors;
  - harness crashes;
  - Docker OOM kills (exit 137 with `timed_out = 0` and no step cap, or a
    logged `docker events` OOM) during the terminal cause;
  - the baseline checker failing on pristine `C-1` (unless it recurs on the
    rerun, §6.4);
  - a build timeout on a benchmark whose screening suite took more than half
    the build timeout;
  - a `suite_failure` whose suite also fails at clean `C-1` on recheck (§6.5);
  - checker-canary harness failures;
  - `annotations.patch` apply failures;
  - contamination-guard cascades;
  - interrupted runs.

  These are rerun once under §6.4. Any still indeterminate are reported, by
  stratum, with best-case and worst-case bounds that assign them both ways.

### 2.4 Confusion matrix and estimands

|  | predicted positive | predicted negative |
|---|---|---|
| condition positive (`high`) | **TP** | **FN** |
| condition negative (`low`) | **FP** | **TN** |

The estimands do not depend on how many positives and negatives were curated.

**Primary hypothesis (pre-registered, one-sided, α = 0.05).**

- H1: among benchmarks whose fix is *locally fixable* (`localized_fix = yes`,
  §3.2), the success rate given `high` exceeds the success rate given `low`.
- Restricting both arms to locally fixable bugs removes the confound where
  obvious negatives can only be fixed with information that lives in the test
  (an exact message, a literal), which would make H1 hold whether or not the
  types do any work.
- H1 is supported if the lower end of the two-sided 90% Newcombe hybrid-score
  interval for the difference is above 0. That is the one-sided 95% test. The
  95% interval is reported as well.
- If either arm has fewer than 5 determinate runs, H1 is reported as
  *not testable* and only the secondary contrasts are reported.
- Indeterminate runs in either arm are also assigned best case and worst
  case (high successes and low failures, then the reverse), and H1 is
  reported under both.

**Secondary contrasts:**

- the same difference over all `high` and `low` benchmarks, whatever their
  `localized_fix`;
- success rate by `p_findable` bin, and the ROC AUC of `p_findable`. This
  shows how much of the result reflects how findable a discipline is rather
  than whether one exists.

**Rates.**

- TPR, FNR, FPR and TNR, each with a Wilson 95% interval.
- A cluster bootstrap interval (2000 resamples). Clusters are the connected
  components of family membership in `benchmarks.yaml` `families:`: families
  that share a benchmark merge into one cluster, and every benchmark in no
  family is its own cluster. Families group bugs expected to share a
  lattice, so they are the strongest source of dependence. Resampling the
  five or six repositories would be too few clusters to be valid. The number
  of resamples in which a statistic is undefined (for example, no `low`
  benchmark drawn) is reported, and the interval is omitted if more than half
  are undefined.
- Leave-one-repository-out estimates show how much each repository drives the
  result.
- Balanced accuracy, with a bootstrap interval.
- LR+ = TPR / FPR. When FP = 0, the point estimate is infinite, so LR+ is
  reported as a lower bound: Wilson lower TPR divided by Wilson upper FPR. A
  0.5 continuity-corrected estimate is also shown.
- The ROC AUC of `p_fit` as a predictor of `full_success`, over all
  determinate runs in the frame, with a bootstrap interval.

**Co-primary FPR endpoints.** These do not depend on whether near-misses are
rated `low`:

- FPR among `negative_near_miss` benchmarks by curator intent, restricted to
  those rated `low` or `medium`;
- FPR among `low` benchmarks the raters judged *locally fixable* (§3.2).

**Prevalence.** PPV, NPV and accuracy depend on the curated ratio of
negatives to positives. They are reported only adjusted to three
pre-registered prevalences of type-fit bugs: 0.10, 0.25 and 0.50. Raw counts
are always shown.

**Sensitivity analyses** (all pre-registered and implemented in §7):

- labels thresholded at 0.5 instead of the three-way split;
- labels without F3 (§2.2);
- the 2026-11-22 `expected_fit` labels;
- the subset with no pipeline run before this study (benchmarks whose prior
  run count is unknown are left out, and their number is reported);
- timeouts excluded;
- suspect-infrastructure indeterminates (§7.1) counted as negatives;
- indeterminates assigned best case and worst case;
- predicted positive = checker clean and regression test passes: a
  `full_success`, or a `suite_failure` whose `reg_test_passed = 1` in
  `v_evaluation_verdicts`. A `suite_failure` verdict alone does not imply the
  regression test passed, because the view checks the suite first;
- flake-suspect runs (§8) excluded, in every cell.

**Precision.**

- With 0 FPs among n determinate `low` negatives, the Wilson 95% upper bound
  on FPR is 3.84 / (n + 3.84): about 11.7% at n = 29 and 9.9% at n = 35.
  The one-sided exact (Clopper–Pearson) 95% bound is 1 − 0.05^(1/n): about
  9.8% at n = 29.
- The frame targets at least 35 `low` negatives. If fewer are reached, the
  wider intervals are reported as they are. No benchmark is added after
  labels are committed.
- Intervals will be wide, and claims are made with intervals, not point
  estimates.

### 2.5 Audit of predicted positives

Every `full_success` is audited (§8). The audit adds information; it never
reverses a verdict-level TP or FP.

**One sub-type rule for every cell.** Each `full_success`, whether on a
`high` (TP), `low` (FP) or `medium` benchmark, gets the first sub-type that
matches, using the §8 audit:

1. *leak*: A3 = yes (a single-use tag);
2. *bypass*: A1 = bypass (a band-aid that leaves the defective API wrong);
3. *incorrect*: A1 = incorrect;
4. *attributed*: the hunk-level check holds, **both** primary auditors answer
   A2 = yes, and A1 = correct;
5. *unattributed*: otherwise.

A1 is compared by class: "equivalent" and "different but correct" are both
*correct*, so two primary auditors who give those two answers agree. A
disagreement between the primary auditors on the A1 class or on A3 is
settled by the tie-break auditor. A2 is never settled by the tie-breaker: it
cannot supply the second yes. The rule is implemented in
`analysis/negative_examples_subtypes.py`.

- **On a `high` benchmark.** The *audited TPR* is TP-attributed / (TP + FN).
  A TP that is a leak, a bypass or incorrect is not attributed, exactly as
  for an FP.
- **On a `low` benchmark.** The FP stays an FP. *FP-typedriven* is the
  attributed sub-type, and the *attributed FPR* is FP-typedriven / (FP + TN).
- **On a `medium` benchmark.** Sub-type counts are reported descriptively.
- **Label disputes.** These are investigated by an outcome-blind re-rating,
  with fresh raters, of every FP and every FN, plus a random sample of 3
  benchmarks each from the TP and TN cells (the packets do not reveal the
  cell). The original labels are never changed, and label stability is
  reported. A sample this small shows only large instabilities, and the
  report says so.

## 3. Expected-fit labelling

### 3.1 What the configured type system can express (rubric for raters)

Under `project_config.yaml` (freedom ceiling `level2`, all features enabled,
`default_qualifier_must_be_root` disabled, `allowed_checkers: all`):

- **One processor per run.** Either a custom marker lattice through
  `SubtypingChecker`, or the built-in `NullnessChecker`. No Signedness, Index,
  Value, Regex or FormatString checker is available. `@IntRange`, `@MinLen`
  and `@Regex` are syntactically allowed but inert. `@KeyFor` works only under
  Nullness.
- **SubtypingChecker semantics** (from `docs/candidate_commits.md`, "Expected fit"):
  - It checks pseudo-assignments only: assignments, arguments, returns and
    overrides.
  - It never checks comparisons, conditions or loop bounds.
  - Arithmetic, bitwise and concatenation results take the LUB of their
    operands' qualifiers.
  - Casts keep their operand's qualifier.
  - Flow refinement applies to locals.
  - Contracts are available: `@RequiresQualifier` and `@EnsuresQualifier`,
    plus `@EnsuresQualifierIf`, which refines a value after a boolean method
    returns.
  - Literals and JDK signatures take the default qualifier. There are no stubs.
- **Qualifier sources are annotation-only.** No helper methods and no custom
  checker code.
- **What the repair stage may do:**
  - It may edit method bodies.
  - It may change annotations that the application stage added, but not
    annotations already present in `C-1`.
  - It may change local-variable types and annotations, and add narrow casts.
  - It may not change method signatures or field types, add
    `@SuppressWarnings`, or weaken contracts.

### 3.2 Rating protocol

1. **Packets.** Each benchmark gets a packet with:
   - an opaque packet code;
   - the repository, the production diff (C-1 → C), the test diff, and the
     regression test name;
   - the fix commit's subject line, the same procedure used for every
     benchmark. Curator-written descriptions are omitted.

   Packets contain no stratum, no existing `expected_fit` or tier, and no
   pipeline output. Codes are shuffled.
2. **Sandbox.** Raters work in a scratch directory that holds only the packets
   and fresh `--no-checkout` clones of the evaluation repositories. They are
   told the path of that directory and nothing else. They read source only with
   `git show` and `git grep` on `C-1`, and are told not to open any other
   path.
3. **Two raters.** Every packet is rated independently by an Opus-based
   rater and a Sonnet-based rater. Both are Claude models, so they are two
   model sizes, not two model families, and may share biases. Each sees the
   same written instructions (`docs/negative_examples/rater_instructions.md`),
   including anchor examples at p ≈ 0.95 / 0.5 / 0.05. The anchors are
   made-up programs. The high and middle anchors (escaping omitted; a
   swapped latitude/longitude whose F4 is doubtful) match no registered
   benchmark family, so they give away no rated benchmark's label. The low
   anchor (a wrong comparison operator) only illustrates the §3.1 rule that
   comparisons are never checked. Each rater returns per packet:
   - `p_fit` (§2.2);
   - `p_findable` (§2.2);
   - F1–F4, each `yes`, `no` or `unclear`;
   - a concrete `best_discipline`: qualifier names, subtyping, placements, the
     line that errors, and the F4 sites;
   - `localized_fix`: could a competent developer fix the bug from the
     `C-1` code plus the names of the defective methods alone, without the
     test or the diff? (`yes`, `no` or `unclear`);
   - a defect class and a rationale.

   Raters are agents that work in batches of 11 packets. A batch is accepted
   only if its output passes the format check (`check_output.py` in the
   sandbox: field values, the consistency cap, a short defect class, a
   rationale of at least 25 words) and the rater issued at least two git read
   commands (`show`, `grep`, `log`) per packet, counted from its tool inputs.
   Otherwise the batch is rejected and rerun, and the rejected file is kept.
   (The first version of this rule counted tool calls. Raters batch several
   git commands into one call, so it was revised before any rating values
   were inspected.) After the first Sonnet batches were rejected for not reading
   the code, the agent prompt (not the rubric) gained an explicit
   code-inspection requirement and the format check (prompt v2). Every batch
   launched afterwards uses v2, and each batch's prompt version is recorded.
4. **Aggregation.**
   - Apply the consistency cap from §2.2.
   - A third rater (Opus) adjudicates when the two capped `p_fit` ratings
     differ by more than 0.30, land on opposite sides of a label boundary, or
     disagree on `localized_fix` (one `yes`, the other not). It sees both
     rationales, and its rating is final for `p_fit`, `localized_fix` and the
     per-criterion answers.
   - Otherwise `p_fit` and `p_findable` are the means of the two, and
     `localized_fix` and each criterion are taken where both raters agree.
     A criterion on which they disagree is `unclear`.
   - Inter-rater reliability is reported as Krippendorff's α (ordinal, on the
     three labels), Spearman ρ on `p_fit`, and per-criterion agreement.
5. **Pre-registration.**
   - Labels (`expected_result`, `expected_fit_p`, `curation_stratum`,
     `localized_fix`) go into `benchmarks.yaml`.
   - Per-rater records go into `docs/negative_examples/fit_ratings.json`.
   - The id map, the batch manifest, the classifier rule table (§7.1), the
     analysis code, the rater instructions, the packet generator
     (`make_packets.py`) and a sha256 listing of the generated packets are
     committed before the batch starts.
   - `summary.txt` records the commit hash and the sha256 of every one of these
     files.
   - The new keys are ignored by the manifest loader (`strictMode = false`),
     are absent from `BenchmarkEntry`, appear in no prompt, and appear in no
     cache key. The reviewer verified this against the code.
   - Limitation: the commit is local, so pushing a tag is the user's call.
6. **Other labellings, for sensitivity and validation:**
   - The 2026-11-22 `expected_fit` labels on 16 originals were assigned before
     any synthesis run. They are a sensitivity labelling for those
     benchmarks: `good` maps to `high`; `poor` and `builtin_only` map to
     `low`, since there is no Signedness checker.
   - Results are also reported for the subset of benchmarks with no pipeline
     run before this study (matched by commit). Their labels cannot have been
     influenced by known outcomes.
   - Recommended follow-up (a loose end for the user): a human rating of a
     stratified sample of at least 20%, including every near-miss, with
     agreement reported.

`curation_stratum` records the curator's intent: `original`,
`negative_obvious` or `negative_near_miss`. The ground truth is the blind
rating. The number of benchmarks in each label × stratum cell is reported
before the batch.

## 4. Curating negatives

**Repositories.** The candidate pool comes from repositories with registered
benchmarks that pass preflight: agrona, RoaringBitmap, JSqlParser,
resilience4j and wiremock. Several are left out:

- CMSX, for its run length and private history;
- picocli, jobrunr, reactor-core and JsonPath, which are unsupported at
  preflight;
- resilience4j's Java-21-era history (2025-08 → 2026-10) had no eligible
  negative fix. Its candidates therefore come from 2022–2024, the Gradle 7.4.2 /
  Java 17 era, with `build.runtime_jdk: "17"`. Screening decides whether they
  run, and the difference in era is reported as a covariate.

**Hard criteria.** Each candidate must:

- be a non-merge commit with a single parent that fixes a defect, not a
  feature, refactor or performance change;
- keep its production change and regression test inside **one Gradle module**,
  set as `build.subproject`;
- change 1–3 production `.java` files, with about 80 changed lines or fewer,
  and no build, grammar or CHANGELOG files;
- have a regression test method that exists at `C` and compiles against
  `C-1` production code. Triage then checks that it fails on `C-1`, passes on
  `C`, and passes the positive control;
- use plain JUnit, with no external network (localhost is acceptable), and not
  be timing- or concurrency-dependent. Static-state or ordering risks are
  flagged;
- **flake rule (pre-registered, applied before rating):**
  - A candidate whose crawler record says the test outcome depends on timing
    or on hash or iteration order is dropped. This drops three:
    - `resilience4j-retry-async-result-consumer`;
    - `resilience4j-retry-async-predicate-throws`;
    - `wiremock-scenario-remove-order`.
  - A candidate whose test uses a real scheduler or thread, or replaces
    static state, is kept only if 5 cache-disabled triage replays (§6.5)
    all fail on `C-1` and pass on `C`. This covers four:
    - `resilience4j-retry-zero-interval-async`;
    - `resilience4j-retry-async-retry-event`;
    - `resilience4j-retry-checked-sleep-failure`;
    - `resilience4j-retry-interrupt-flag`.
- not already be registered.

**Strata:**

- `negative_obvious`: the defect class is plainly outside qualifier
  expressiveness. Examples:
  - wrong text, format or constant;
  - an omitted branch, event or validation;
  - wrong control flow among values of one role;
  - exception handling;
  - `equals` or collection semantics.
- `negative_near_miss`: the defect *looks* like a value confusion, involving
  indices, offsets, lengths, signedness, identifiers, nullness, sentinels,
  units or owned/shared state. Yet no admissible type separates `C-1` from
  `C`. Examples:
  - comparisons or bounds;
  - arithmetic within one role;
  - a wrong value of the right role;
  - a nullness symptom whose correct fix is not a null guard;
  - a fix that only a single-use tag could encode.

**Result of the crawl.** Five read-only crawler subagents proposed 44
candidates. Three resilience4j candidates were dropped by the coordinator
before screening: one targets Java 11, and two are design changes. That
leaves **41**:

| Repository | Candidates |
|---|---|
| agrona | 10 |
| RoaringBitmap | 7 |
| JSqlParser | 10 |
| resilience4j | 8 |
| wiremock | 6 |

27 are near-miss and 14 obvious. The records are kept in
`docs/negative_examples/candidates/`. Candidates that fail screening are
listed with the reason. Survivors are added to `benchmarks.yaml` under their
descriptive ids.

## 5. Benchmark hygiene against cueing

- **Same id and description scheme for everyone.** The batch manifest
  `benchmarks.negatives-batch.yaml` gives *every* benchmark, original or new,
  an opaque id `<repo>-b<NNN>`. It also replaces every description with the
  fix commit's subject line. Original ids and descriptions carried lattice
  vocabulary ("-unsigned", "-unmap") that synthesis would have seen.
- **No labels in the batch manifest.** The opaque ids map back through the
  committed `docs/negative_examples/id_map.json`.
- **Reproducibility.** `make_batch_manifest.py` generates the manifest with a
  fixed seed (20261214), and also shuffles entry order. The entry order is the
  run order. The script is committed under `docs/negative_examples/`.

## 6. Running

### 6.1 Screening (no LLM)

The screening command is:

```
pipeline run --config project_config.negatives-batch.yaml --all --preflight --stop-after triage --jobs 2 --build-jobs 1 --seed 3
```

- It covers all 110 manifest entries: the 69 originals and 41 candidates.
- It runs in-run preflight P1–P8 and triage in Docker, with the same binary,
  config and id scheme as the batch. That warms the ingestion, preflight and
  triage caches, whose keys include the benchmark id and the backend.
- J=2 is safe here because no agents run and builds are serialized.
- Its outcome fixes the frame before labels are committed.
- Discard reasons come from the triage step's `compiler_diagnostics` and from
  `triage_metadata.json`.
- Afterwards, the retained `.worktrees/run_*/{ingestion,preflight}` directories
  are pruned.
- OOM kills during screening would be cached as deterministic triage
  discards and silently shrink the frame. Every screening discard and
  unsupported verdict is checked for exit 137 (`timed_out = 0`) in the DB, and
  against the `docker events` OOM log, which ran in text format from 05:44:52Z
  to 05:54:33Z and in JSON format (with the `lltas.run_id` label) from
  05:54:31Z. A discard that coincides with an OOM is re-screened with the
  cache disabled (§6.5 config) before the frame is fixed. So is every discard
  or `unsupported` verdict of a run that started before 05:44:52Z, when no OOM
  log ran, and every one replayed from the cache, whose producing run's OOM
  evidence is not checked (`analysis/negative_examples_frame.py`).
- *Amendment (2026-12-14, after screening, before any batch run).* A screening
  run that fails before a triage verdict without a discard (status `failed`, no
  `finishDiscarded` message) is undecided and is re-screened with the cache
  disabled. If the failure is shown to be deterministic and independent of the
  pipeline's decisions, the benchmark is out of the frame with that reason. The
  evidence is listed in `docs/negative_examples/frame_exclusions.json`
  (`--exclusions`), and must satisfy four conditions:
  - it cites the benchmark's latest screening run;
  - every cited run is a `failed` run of that benchmark. It has no
    successful triage step, and its last recorded step is a failed ingestion,
    preflight or triage step that was not replayed from the cache. Its failure
    is shown positively not to be a discard. A discard and a crash look alike
    in the step table, so one of these must hold:
    - the step row is still open (an exception);
    - a retry event for the step has `will_retry = 0` (transient retries
      exhausted);
    - a halt summary that is not a discard;
  - no cited run has an OOM signal: exit 137 without a timeout, or an OOM
    event with its run id or inside its time window. Unless the failure is
    deterministic by construction, at least one cited run started at or after
    the OOM log's start. Otherwise the exclusion is suspect, as in the rest of this
    section;
  - it cites at least two runs from at least two batches (the screening and the
    cache-disabled re-screen), unless the failure is deterministic by
    construction (a file missing from the registry).

  Seven entries qualified:
  - six resilience4j candidates whose commits use `org.asciidoctor.convert`
    1.6.0, whose dependency `org.ysb33r.gradle:grolifant:0.10` no longer
    resolves from plugins.gradle.org. Ingestion pre-warm failed identically in
    screening and in the cache-disabled re-screen (batch e6d99b66), each time
    with transient retries exhausted. The four flake-replay candidates of §4
    are among them, so no replay could run;
  - `cmsx-privilege-level-viewas`, whose registry test patch was never
    committed (triage throws `FileNotFoundException`, leaving its step row
    open).

### 6.2 Batch configuration

`project_config.negatives-batch.yaml` lives in the repository root, so every
relative path resolves as it does for `project_config.yaml`. It differs from
the committed config only in:

- `manifest_file`;
- `concurrency` agents 1, builds 1;
- the model: `opencode-go/deepseek-v4.1-flash` for every stage. The committed
  `hy4-flash` is missing from image `lltas-runtime:0.3`'s baked catalog (smoke
  run 4baf2ff9: `provider.no-route`). Every earlier successful Docker run used
  deepseek.
- `execution.backend: docker`, which denies web fetch and limits egress to
  opencode.ai. Local agents have fetched upstream fixes before (run b94cf08a).

The binary is `build/install/pipeline`, built at 795631f and left
unchanged for the whole study, because any change to its classes changes every
cache key. JAVA_HOME is Corretto 21.

### 6.3 Batch

- **The batch config** is `project_config.negatives-batch-frame.yaml`: the
  screening config with only `manifest_file` changed. No cache-key config slice
  includes `manifest_file`. Its sha256 goes into `summary.txt`.
- **The batch manifest** (`benchmarks.negatives-batch-frame.yaml`) is made by
  *deleting whole entry blocks* from `benchmarks.negatives-batch.yaml`, never
  by regenerating it. Regenerating would renumber every opaque id, which
  would miss every screening cache entry and break the committed id map. A
  check script asserts that:
  - every retained block is byte-identical to its screening block;
  - the ids are a subset of `id_map.json`;
  - the order is unchanged.

  Deleted blocks are the out-of-frame benchmarks, the flake-rule drops (§4),
  and `synthetic-id-swap`.
- **One process, J=1** (`--jobs 1`; agents 1, builds 1):
  - The Docker VM has 7.7 GiB. A harness build and an agent-side checker each
    fit a 6g container with a 4 GB heap, but not both at once.
  - Out-of-memory kills are not detected by the pipeline and can be cached as
    deterministic discards.
  - Checker-slot waits count against the agent timeout.
  - The expected wall time is about 1 hour per benchmark, so several days in
    all. The shuffled order keeps any prefix that gets run representative.
- **No preflight in the batch.** Screening has already fixed the frame, and
  ingestion and triage reuse their cached screening bundles.
- **Monitoring.** `docker events --filter event=oom --format '{{json .}}'` is
  logged for the whole study to `docker-oom-events.jsonl`. With J=1 every
  event can be attributed to a run, by its `lltas.run_id` label or by time.
  An OOM that kills a forked JVM inside a container shows up as a Gradle exit
  of 1, not 137, so the events log is the only reliable OOM signal.
- **Config copies** used for restarts, reruns or §6.5 checks live in the
  repository root, like the batch config, because relative paths resolve from
  the config's directory.
- **Records in `summary.txt`:** start and end times, HEAD, the jar sha, and
  the sha of the manifest, id map, labels and config.
- **Batch ids.** Every pipeline process of the study (the batch, restarts,
  reruns, §6.5 checks) has its batch id recorded explicitly in `summary.txt`
  as soon as no pipeline runs, labelled by purpose. The analysis takes the
  batch, restart and rerun ids only, never the §6.5 replays.
- **After the batch:**
  - copy `logs/pipeline.log*`, `logs/runs/` and the
    `.worktrees/run_*/incomplete_summary.json` files into
    `logs/negatives-2026-12-14/`, keeping the `run_<id>/incomplete_summary.json`
    layout (under `logs/negatives-2026-12-14/worktrees/`), so the report's
    `--worktrees` can point at the copy.
- **Who runs the pipeline.** Only the coordinating session starts pipeline
  processes, and never more than one at a time. This follows the AGENTS.md
  policy and avoids SQLite `busy_timeout` contention and Docker memory
  contention. Subagents never run the pipeline or open the database.

### 6.4 Restart and rerun policy (pre-registered)

- **Crash or interrupt.** If the batch process crashes or is interrupted, it is
  restarted with a manifest of the benchmarks that have no terminal run in the
  batch (block deletion, as above). The interrupted run is indeterminate, and
  its restart run counts as that benchmark's single rerun.
- **Reruns.** Only runs classified *indeterminate* are rerun, once, at the end,
  through a subset manifest with `--all` so that they get a batch id.
- **Rerunning a success-status indeterminate** (`verification_missing`
  without a broken build, or an OOM during verification). Verification
  publishes even these bundles to the cache, so a plain rerun would replay
  them. Before the rerun, with no pipeline running, the run's verification
  bundle `.cache/stages/verification/<cas_key>` (key from its verification
  `step_trajectories.cas_key`) is moved to
  `logs/negatives-2026-12-14/moved-cache/`. Verification then re-executes on
  the same cached upstream artifacts. No `cache.enabled: false` config is used
  for reruns, because it would re-sample the LLM stages.
- **Which run counts.** Per benchmark, only the first two runs in time order
  are considered: the first run and its single rerun. The first determinate
  one counts. No benchmark is rerun because of its outcome.
- **Recurrence rule.** If the first run and the rerun both end with
  "application baseline checker did not complete on pristine C-1" (rule 13),
  or both with "Repair checker did not complete successfully" (rule 14), the
  rerun is classified *negative: halted*. The earlier stages are replayed from
  cache, so a recurring failure points at what the agents produced (the
  lattice, or code that crashes the checker), not at the infrastructure.
- **Cache hits.** First runs are expected to have no cache hit in any LLM
  stage. Reruns and restarts are expected to hit for the stages before their
  resume point, because halts and transient failures are not cached and the
  stages before them are. Per-step `cache_hit` is reported.
- **Stopping rule.** If the study has to stop before the batch finishes, for
  example on usage limits, the benchmarks not yet run are reported as *not
  run*. They are never imputed. The shuffled order keeps the run prefix
  unbiased.

### 6.5 Checks without an LLM (before and after the batch)

All run one at a time, only when no other pipeline process runs, with
configs in the repository root.

- **Suite recheck.** For every `suite_failure` whose regression test passed
  and whose checker is clean:
  `pipeline preflight --config project_config.negatives-batch.yaml --manifest
  benchmarks.negatives-batch.yaml --no-cache --id <opaque id>`. If P7 fails at
  clean `C-1` with any of the same failing tests, the run is indeterminate
  (`suite_failure_indeterminate`).
- **Triage replays.** `project_config.negatives-flake.yaml` is the batch config
  with `cache.enabled: false` and `cache.stages_dir: ".cache/stages-flake"`.
  It runs `pipeline run --all --stop-after triage` over a subset manifest
  (block deletion), five times in sequence. A benchmark is *flake-suspect* if
  any replay does not fail on `C-1` or does not pass on `C`. Replays are
  used for:
  - the four flake-rule candidates (§4), before rating;
  - every `full_success`, in every cell (§8).
- Both results go into `docs/negative_examples/adjustments.json`
  (`suite_failure_indeterminate`, `flake_suspect`), which the analysis reads.

## 7. Classification and analysis code

### 7.1 Rule table (pre-registered, implemented in `analysis/negative_examples_report.py`)

Sources:

- `evaluation_runs.status` and `batch_id`;
- `v_evaluation_verdicts.verdict`;
- `step_trajectories`: the failing step is the last step with `success = 0`
  or no `completed_at`;
- `discarded_attempts` of the failing step (by `step_id`): its **last
  session** (highest attempt numbers) gives `termination`, `timed_out`,
  `exit_code` and `agent_failure_message`. Earlier sessions are ignored,
  because the stage retried past them;
- `retry_events`: the terminal message is the last exhausted retry
  (`will_retry = 0`) of the failing stage, a TransientFailure. Otherwise it is
  the `incomplete_summary.json` message, a halt;
- `checker_runs`, `subprocess_metrics`: rows of the failing step with
  `exit_code = 137` and `timed_out = 0`, created after the last session
  started. A row without a usable timestamp is not evidence. `test_runs` is
  not used for this, because its `created_at` is set when the stage ends, so
  an earlier attempt's test run would look recent; `subprocess_metrics`
  records the same Gradle processes;
- `test_runs.compile_failed` with `stage = 'verification'`;
- `preflight_results.suite_duration_ms` from screening;
- the `docker events` OOM log.

Per-run logs are not used, because they get truncated.

Rules, first match wins:

| # | Evidence | Bucket |
|---|---|---|
| 1 | status `running` / `interrupted` | indeterminate |
| 2 | status `unsupported`, `triage_only`, `stopped_after_*` | out of frame (should not occur) |
| 3 | status `invalid_annotation` (application or verification; the stage is the failed step's) | negative: halted |
| 4 | status `success`, verdict `full_success` | predicted positive |
| 5 | status `success`, verdict other than `full_success` and `fixer_incomplete`, with OOM evidence in the verification step | indeterminate (OOM) |
| 6 | status `success`, verdict `type_success_runtime_fail` / `suite_failure` | negative: clean-but-wrong (a `suite_failure` can become indeterminate under §6.5) |
| 7 | status `success`, verdict `fixer_incomplete` (a completed final checker run reported errors) | negative: halted |
| 8 | status `success`, verdict `verification_missing`, `test_runs.compile_failed = 1` in verification (fixer broke the build) | negative: halted |
| 9 | status `success`, verdict `verification_missing`, otherwise | indeterminate (suspect) |
| 10 | status `failed`, failing stage ingestion, preflight or triage | indeterminate (should not occur) |
| 11 | status `failed`; the last session exited 137 with `timed_out = 0` and `termination ≠ STEP_CAP`; or a harness row of the failing step exited 137 with `timed_out = 0` after the last session started; or an OOM event from a pipeline container (label `lltas.kind` or name `lltas-*`), labelled with this run or unlabelled, between the last session's start and the failing step's end | indeterminate (OOM) |
| 12 | last session `STARTUP_FAILURE`; or last session `AGENT_FAILURE` whose `agent_failure_message` quotes agent stderr (the text after `stderr:`) that matches the provider pattern; or, only when the failing step has no session rows, the stderr quoted in the `agent exited with code N: …` / `agent timed out: …` segment of the terminal message, cut at the first `; `. The pattern is never applied to the whole message, which quotes compiler output, nor to text without `stderr:`, which is the model's own last message. A `TIMEOUT` or `STEP_CAP` last session is never a provider failure: rule 17 decides it. | indeterminate (provider) |
| 13 | terminal message: baseline checker failed on pristine `C-1` | indeterminate (harness); recurrence rule in §6.4 |
| 14 | terminal message: `Repair checker did not complete successfully` | indeterminate (harness); recurrence rule in §6.4 |
| 15 | terminal message: a checker, contract, polymorphism or purity canary harness failure, `annotations.patch` apply failure, contamination (including the first detection, "modified the benchmark repository; the checkout was rolled back"), `evidence unreadable`, `version mismatch`, other `did not complete successfully` | indeterminate (harness) |
| 16 | failing stage repair or verification, terminal message a build timeout (`compile gate`, `checker`, `regression test` or `suite timed out`) | negative: timed out (build); indeterminate (harness) instead if the in-run screening P7 suite took more than half the build timeout |
| 17 | the terminal message is an exhausted retry reading "`<stage>` failed after N agent sessions", and the last session ended `TIMEOUT` or `STEP_CAP` | negative: timed out (agent budget) |
| 18 | failing stage verification, otherwise (a retry message with "timed out" counts as a build timeout) | indeterminate (harness) |
| 19 | last session `AGENT_FAILURE` without a provider message | indeterminate (suspect) |
| 20 | the stage ran out of sessions and its last session took zero steps with `NORMAL_EXIT` (a provider failure that exited 0 looks like this) | indeterminate (suspect) |
| 21 | no exhausted retry and no halt summary: an unexpected exception | indeterminate (crash) |
| 22 | otherwise in synthesis, application or repair (non-triviality, coverage, guards, no lattice, existing tests failing, repair guardrails) | negative: halted |

The provider pattern is: `provider.` as a word (not `Provider.java`),
`no-route`, `model unavailable`, `too many requests`, `rate limited` /
`rate limit exceeded` / `rate limit reached` / `rate_limit_error`, `bad
gateway`, `internal server error`, `gateway timeout`, `HTTP 429` / `HTTP 50x`,
`status 429` / `status code 50x` / `"statusCode": 429`, `ECONNRESET`,
`ECONNREFUSED`, `ETIMEDOUT`, `ENOTFOUND`, `socket hang up`, `network error`,
`fetch failed`, `timeout connecting`, `service unavailable`, `overloaded`, or
insufficient credit/balance/quota.

A substantive halt wins over a timed-out or step-capped last session: rule 17
applies only to a stage that ran out of sessions, and never to a crash.
"Timed out" therefore covers agent budgets (time or steps) and build
timeouts, and the timeouts-excluded sensitivity analysis drops both. The
screening P7 duration is read from the in-run screening row of
`preflight_results` (`run_id` set), never from a later §6.5 recheck.

Any run no rule matches is reported as *unclassified* and counted as
indeterminate. The suspect buckets (rules 9, 19 and 20, and unclassified) are
counted as negatives in a sensitivity analysis.

### 7.2 Other per-run fields

- From the DB (report rows): stage reached, agent sessions (discarded
  sessions plus accepted, non-cached LLM steps) and cache hits.
- From the audit script (`covariates` in its JSON output, one entry per
  benchmark of the manifest):
  - coverage target count, from the selected run's synthesis
    `coverage_targets.json`;
  - production lines and files changed (`git diff --numstat C-1 C`, production
    `.java` files);
  - hunks (change regions of `git diff -U0`);
  - whether the regression test class is new at `C` (added in the fix commit)
    or modified;
  - repository;
  - parent commit date. Its year stands in for the build era.

Given the audit's JSON (`--covariates`), the report prints a
covariate-balance table across the label × stratum cells: the number of
benchmarks and repositories, the medians of the numeric covariates, and the
share of new tests. All git calls pin their output options (no colour,
prefixes, external diff or rename detection; Myers diff; unquoted paths), so
the user's git config cannot change them.

### 7.3 Code requirements

- Stdlib-only Python.
- The DB is opened read-only (`mode=ro`), and only after the pipeline has
  exited.
- Labels are read from `docs/negative_examples/labels.json` (generated from
  the aggregated ratings, and mirrored into `benchmarks.yaml`). Opaque ids are
  joined through `id_map.json`, and §6.5 results through `adjustments.json`.
- Unit tests run on a synthetic SQLite fixture.
- Order after the batch: the report (`--json-out report.json`); the audit,
  which audits only the run the report selected for each benchmark, in the
  matrix frame (`--report-json report.json`); the blind audit packets
  (`docs/negative_examples/make_audit_packets.py build`, rubric
  `docs/negative_examples/auditor_instructions.md`); the LLM auditors, whose
  output `make_audit_packets.py convert` maps to run ids; the sub-types
  (`negative_examples_subtypes.py`, which exits 3 while a run lacks an audit or
  a needed tie-break); then the report again with `--subtypes` and
  `--covariates`.
- Every benchmark of the id map needs a labels entry with a boolean
  `in_frame` (the labels script writes an unlabelled entry for each frame
  benchmark without a final rating), so no benchmark is silently dropped.
  The labels script refuses to write `benchmarks.yaml` for the
  pre-registration commit while any packet is pending or any in-frame
  benchmark lacks a final label.
  Adjustments may name original or opaque ids; an unknown id is an error, as is
  a missing `--oom-log` file.
- Code-review agents review it until they report no issues, and it is
  committed before the batch.

## 8. Audit of every `full_success`

The audit inputs are the run's step `cas_key`s plus `.cache/stages/<stage>/<key>/`:

- synthesis: `custom_quals_src/`, `placement_guide.md`, `synthesis_decision.json`;
- application: `annotations.patch`, `initial_checker_errors.log`, `coverage_audit.json`;
- repair: `repair.patch`, `fixer_metrics.json`.

The human fix is `git diff C-1..C`.

**Mechanical checks (script `analysis/negative_examples_audit.py`):**

- the member-level overlap between `repair.patch` and the human diff;
- **hunk-level attribution.** A success is *mechanically attributed* only if
  both of these hold:
  - an initial checker error (`initial_checker_errors.log`) lies inside a
    change region of the human fix: a hunk of `git diff -U0 C-1 C` over
    production files, using its `C-1` line range, mapped through
    `annotations.patch` to annotated-baseline lines. Inside a change run of
    `annotations.patch` with as many added as removed lines, the i-th removed
    line maps to the i-th added line. A run with different counts (for
    example, an annotation on a line of its own among modified lines) maps a
    range's first line to the run's first added line and its last line to the
    run's last added line, so the range covers the whole run. A pure insertion
    counts as the two lines on each side of its gap;
  - `repair.patch` edits lines inside that same hunk range, ± 3 lines. For a
    failed repair, the patch is the last repair session's: a last session that
    changed nothing is an empty patch, and one without a recorded patch
    (for example, an agent that failed to start) is missing evidence.

  Production files follow the pipeline's own `SourceRoots` rule (under a
  production root and not a test path). Every git call pins the settings
  that change its output (prefixes, context, inter-hunk context, renames,
  diff algorithm, textconv, signatures), so the user's git config cannot
  change the regions.

  The member-level check holds by default under the coverage gate, so only
  the hunk-level check counts.
- **base rates:** both the member-level and the hunk-level check, computed
  over the selected run of every benchmark (one per benchmark, as in the
  report) that reached repair, failed runs included. This shows how often
  each holds regardless of success;
- descriptive counts: distinct checker errors (deduplicated by file, line and
  message, because Gradle echoes every diagnostic), annotated lines, and
  annotated lines more than 10 lines from every human change region;
- an empirical F4 signal, as a line-based proxy for "the qualifier names
  occur at a site outside the fix's members": some qualifier of the run's
  discipline (the custom qualifier sources, or the Nullness qualifiers when
  synthesis chose the built-in Nullness checker) is used on at least 2
  annotated lines more than 10 lines from every human change region. It is
  descriptive only and is reported as a proxy.

**LLM auditors.** Two independent auditors, one Opus and one Sonnet, are
blind to the label and the stratum. Each answers:

- **A1 Correctness:** equivalent / different but correct / bypass / incorrect.
- **A2 Attribution:** did a diagnostic at, or flowing into, the changed
  computation prompt the edit: yes / partial / no? Auditors see the hunk-level
  evidence and its base rate.
- **A3 Leakage:** is it a single-use tag (yes / no)?

Each auditor writes one JSON record per run:
`{"run_id", "auditor": "opus" | "sonnet" | "tiebreak", "A1": "equivalent" |
"different_correct" | "bypass" | "incorrect", "A2": "yes" | "partial" | "no",
"A3": "yes" | "no", "rationale"}`. Disagreements are reported. A third
(tie-break) auditor, an Opus agent in a fresh context, answers only for runs
where the primary auditors disagree on the A1 class or on A3; its A2 answer is
recorded but never used. The sub-types follow §2.5.

Missing evidence is never read as evidence. If a run's application bundle
lacks `annotations.patch` or `initial_checker_errors.log`, or a successful
repair's bundle lacks `repair.patch`, the audit records what is missing and
leaves the hunk-level check undetermined. A successful repair is never
audited from a rejected session's patch. Such a run, or one without an audit
row, stays pending in the sub-type script (exit 3) until it is resolved.

Because auditors see the hunk-level evidence before answering A2, "both A2 =
yes" is not independent of the hunk-level check. Attribution needs both, so
this cannot inflate the attributed count. The sub-type script reports a 2 × 2
table of both-A2-yes against the hunk-level check, with its agreement, and
the write-up says that A2 is informed by the mechanical evidence.

The pipeline's checker init script passes `-Xmaxerrs 10000`, so the error
counts are complete in practice.

**Audit packets** (`docs/negative_examples/make_audit_packets.py`) cover the
runs the sub-type script needs: the report's selected `full_success` runs,
without the toy benchmark, which is never audited. A packet re-prints the
checker errors (each with its source and found/required lines) with
repository-relative paths, with host home directories and run directories
redacted, and the run id is removed from every section, so a packet names no
run. A run whose mechanical evidence is missing gets no packet: it stays
pending in the sub-type script whatever the auditors answer, and is reported
as pending unless its evidence is recovered. Rebuilding the packets then
keeps every existing packet code (the code-to-run mapping is append-only), so
answers already given stay attached to their runs. Kept packets are not
rewritten, so the base rate a packet shows is that of the build that wrote
it; the write-up notes this when packets come from more than one build.

**Flake check for every `full_success`.** Each benchmark with a
`full_success`, in every cell (TP, FP and successes on `medium`), gets 5
cache-disabled triage replays (§6.5). A replay that does not fail on `C-1` or
does not pass on `C` marks the run *flake-suspect*. Flake-suspect runs are
excluded, in every cell at once, in a sensitivity analysis.

## 9. Threats to validity

- **Single seed.** Agent behaviour varies; intervals are wide. Running at least
  3 seeds on the positives and near-misses is future work.
- **LLM raters.** They may share biases with the pipeline's model, and with
  each other: Opus and Sonnet are both Claude models. Mitigations: an
  adjudicator, a sandbox, out-of-frame anchors, a consistency rule, a
  reliability statistic, the outcome-blind 2026-11-22 labels, and a subset
  with no earlier runs. The human validation is still owed.
- **Coordinator knowledge.** The coordinator knows some original outcomes
  (`docs/dockerization_plan.md`). This affects the packets only through the
  fixed, mechanical commit-subject procedure, and raters never see curator
  descriptions.
- **Selection.** Positives were chosen for hoped-for fit and in families;
  negatives were chosen as described above. Results are shown in a
  covariate-balance table, and resilience4j negatives come from an older era.
- **Obvious negatives** may be unfixable without the test, which would make
  them TNs by construction. The primary hypothesis is restricted to locally
  fixable bugs, and the localized-fix FPR is a co-primary endpoint, for this
  reason.
- **Memorization.** Upstream fixes are public, so the model may have memorized
  them. The commit date is recorded as a covariate.
- **Synthesis sees the fix diff, and application sees the coverage targets.**
  Negatives probe these leaks. The audit sub-types FPs by cause.

## 10. Future work (out of scope)

- A within-benchmark ablation on the positives and near-misses:
  `application.coverage_gate: off`, a placebo lattice at the same targets, or a
  localization-only fixer. This would turn the FP baseline into a bound.
- An explicit abstain option in synthesis.
- Multiple seeds.
- Counterfactual transplant checks: apply `C` on top of `annotations.patch` and
  run the checker, which would test F2 empirically for each run.

## 11. Deviations from the pre-registration (recorded during the batch)

Recorded as they were decided, before the affected outcomes were known
unless stated. Details and timestamps: `logs/negatives-2026-12-14/summary.txt`.

1. **Concurrency.** §6.3 pre-registered J=1 on a 7.7 GiB Docker VM. After the
   user raised the VM to 15.6 GiB (2 checker slots), restart 1 ran at J=2 and
   restart 2 at J=4 (`--jobs 4 --agent-jobs 4 --build-jobs 1`). Concurrency is
   in no cache key. OOM events are attributed by `lltas.run_id` labels; an
   unlabelled event inside overlapping run windows marks every such run
   suspect.
2. **Mixed pipeline versions (user decision, 2026-12-14 ~20:45Z, amended
   21:30Z and 21:57Z).** Batches cb83ec38, 25eff422 and 4a51f5f9 ran on the
   frozen binary (795631f, jar `b22da02b…`). The rest of the frame runs on
   branch `negative-examples-v2`: origin/main 82d27c6 plus local fixes (a
   crashed test worker is never reported as a passing suite; a failed
   abstraction session is a transient failure, not a cached success; compiled
   test output under nested `build/` dirs is kept out of agent workspaces).
   The user's rule: keep every old-binary run that ended substantively; run
   the not-yet-run benchmarks on v2; rerun on v2 the runs that failed because
   of a pipeline error. The v2 pipeline differs in treatment:
   - an `abstraction` stage before synthesis (on by default); synthesis no
     longer sees the fix diff;
   - a new repair prompt (constructor, initializer and field-initializer
     edits allowed; an unbudgeted `run-compile.sh`), not switchable;
   - raw checker diagnostics readable by the fixer in
     `<sub>/build/checker-cache/diagnostics.txt` (intentional upstream);
   - flaky-suite retries (up to 3 failing tests among >= 50 executed);
   - agrona `pre_checker_compile_tasks: ["compileGeneratedJava"]` for every
     agrona entry and the wiremock `templatizeBodyFile` exclusion, synced
     into the manifest's build blocks (`sync_manifest_build.py`; bug-defining
     fields unchanged);
   - every cache key differs, so v2 reruns re-run every LLM stage instead of
     replaying the cached upstream stages (§6.4's premise).
   Results are reported overall and by pipeline version.
3. **Superseded runs.** Pipeline-error runs that are rerun on v2 are listed
   with reasons in `logs/negatives-2026-12-14/superseded.json` and passed to
   the report with `--superseded`. The report classifies each as selection
   would have without superseding, prints the outcome before and after, and
   refuses a change to a determinate outcome unless
   `--allow-determinate-superseded` is given (it is, for these runs: the
   coverage-gate false rejection, the generated-source timeout, the flaky
   acceptance tests under load, and the generated-source compile failure).
   These four were judged pipeline errors from their failure evidence; the
   other 18 old-binary determinate outcomes are kept as they are.
4. **Recurrence rule (§6.4) within one pipeline version.** Its premise
   (earlier stages replayed from cache) fails across versions, so the report
   pairs only runs of the same version (`--batch-pipeline`, every batch
   labelled).
5. **Known exposures, not fixed.** (a) Agent containers can read the
   harness's Gradle build cache at `/gradle-ro/caches/build-cache-1`, which
   holds compiled outputs of the fix commit and the unredacted tests. A
   subpath-mount fix was measured (+1.2 s on a 22 s compile, not shown to be
   zero) and, by the user's rule, not adopted. (b) On the old binary,
   compiled C-1 tests reached the fixer through nested `build/` dirs (fixed
   on v2). No study transcript up to the switch accessed either; the audit
   scans every run's transcripts for both.
6. **Third pipeline version, v3 (user request, 2026-12-15 ~05:00Z).** The
   teammate's origin/main 41af6f7 was adopted for the rest of the frame, with
   the v2 fixes and study commits rebased on top (branch
   `negative-examples-v3`, jar `5073abce…`). v2 batch
   5b98844f was stopped by SIGTERM at a moment when every in-flight run
   was under 30 minutes old; its substantive outcomes are kept, its
   interrupted runs rerun on v3. Same rule as deviation 2. v3 differs in
   treatment:
   - the AST guard ignores comments and normalizes annotation scaffolding
     (receiver parameters, implicit interface `public`, `extends Object`);
     the repair guard ignores declarations inside executable bodies;
   - the coverage gate matches targets by parameter types;
   - synthesis and abstraction prompts no longer show the benchmark id,
     commit metadata or description (stricter blinding);
   - verification resets the tree to `C-1` + annotations + repair before
     the pre-existing suite and no longer excludes `T_reg` or patch tests by
     name. Tests the fix *modified* (including `T_reg` when it is an existing
     method) then run in their `C-1` form and can fail on a correct repair,
     turning `full_success` into `suite_failure` (frame benchmarks at risk:
     agrona-b244, roaringbitmap-b411). The pipeline is run unchanged; the
     report adjusts instead: a v3 `suite_failure` with `T_reg` passed whose
     only failing pre-existing-suite tests (`test_executions`) are methods the
     test patch adds or modifies counts as `full_success`. Recorded before any
     v3 outcome.
   Concurrency raised to J=6 (`--jobs 6 --agent-jobs 6 --build-jobs 1`;
   checker slots stay 2, so more checker-slot waits count against agent
   timeouts; timeouts are reported per process).
7. **More superseded runs (decided before the v3 batch).** A read-only
   recheck of every kept run whose deciding rejection was a guard or coverage
   rejection, against the 41af6f7 guard, found four false rejections (old
   guard: a comment between an annotation and a declaration header; old
   coverage gate: the first overload with the same parameter count). They are
   added to `superseded.json` and rerun on v3: 7c73704a (roaringbitmap-b801),
   aead841c (jsqlparser-b277), 340c2417 (roaringbitmap-b400), ae7f1449
   (jsqlparser-b107). For the last two the later outcome without the false
   rejection is unknown, so they are rerun rather than guessed. Four genuine
   rejections are kept (f1ac4709, 72feff15, 21f55b8e, b67f9489).
   At the v2 stop, f8dc3577 (agrona-b685) was added for the same reason
   class: its deciding attempt failed the tests check because the build's Zig
   download broke (`curl: (18) transfer closed`), an infrastructure failure.
   wiremock-b509 (33167ecd), rejected for adding `org.jspecify` `@Nullable`
   outside the policy, is genuine and kept. The v3 manifest holds 36
   benchmarks: these 5, the 4 interrupted at the stop and 27 never started;
   43 determinate outcomes are kept (17 old binary, 26 v2;
   `logs/negatives-2026-12-14/v3_kept.json`).
8. **Provider route change for the rest of v3 (2026-12-15 ~17:00Z).** The
   v3 batch 80b50913 hit the OpenCode Go weekly usage limit (HTTP 429
   `GoUsageLimitError`) from ~07:56Z; its 27 affected runs are provider
   failures (rule 12 class), added to `superseded.json` and rerun. The rerun
   ("v3b", 28 benchmarks: those 27 plus agrona-b950, whose v3 run was rule-13
   indeterminate) uses the same binary and config except the model route:
   `commandcode/deepseek/deepseek-v4.1-flash` (the same model,
   deepseek-v4.1-flash, served through the user's CommandCode account
   instead of OpenCode Go) and `agent_egress_hosts: ["api.commandcode.ai"]`,
   the only host OpenCode 2.3.2 contacted for this provider (checked through
   a logging proxy, on the host and in image `lltas-runtime:0.3`). The
   serving stack behind a provider can differ (quantization, sampling
   defaults, context limits), so v3b outcomes are reported with their
   provider, and the report labels the v3b batch `v3` (same binary, so the
   §7.1 suite adjustment applies to it too).
