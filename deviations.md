# Implementation Deviations

This file records places where the implementation intentionally differs from
`docs/implementation_plan.md`, plus internal API additions that were required to
make the specified behavior work. Design-level choices (for example, deferring
the crawler) are not listed unless the code had to interpret the plan.

## Toolchain and environment

1. **Kotlin 2.0.21 instead of 1.9.22; JDK 21 toolchain instead of a JDK 17
   toolchain.** The execution container only provides JDK 21. Target repositories
   are still compiled at their own Java level (`sourceCompatibility` /
   `targetCompatibility`, 17 for the synthetic benchmark). The README's "Kotlin
   1.9+ / 2.0" allowance is respected.
2. **Checker Framework is installed at `vendor/checker-framework-3.42.0`.**
   `/opt` is not writable in the container. `project_config.yaml` points
   `environment.checker_framework_home` at this checkout; version 3.42.0 is the
   version pinned by the plan.
3. **The installed CLI binary is named `pipeline`, not `llm-type-annotation-synthesis`.**
   The Gradle `application` block sets `applicationName = "pipeline"` to match the
   plan's command examples.

## Required fixes to plan snippets

4. **`CasKey` no longer has a secondary `String` constructor.** Because `CasKey`
   wraps `Sha256` (whose underlying JVM type is `String`), the plan's secondary
   constructor clashes with the primary constructor at the JVM signature level.
   `CasKey.fromHex(hex)` replaces it.
5. **SQLite DDL is split and executed statement-by-statement.** SQLite JDBC's
   `Statement.execute` runs only the first statement in a multi-statement string,
   so the plan's single `execute(Schema.DDL)` call silently created only the first
   table.
6. **Unified diffs preserve stdout exactly.** The Git helper originally trimmed
   command output, which removed the final newline and made `git apply` report
   `corrupt patch`. Patch-producing Git calls now use a raw-stdout helper.
7. **Verification passes the custom qualifier JAR to regression/suite test runs.**
   The plan says the annotated tree must compile with the qualifier JAR available;
   verification therefore supplies `lattice.customQualsJar` to both test
   invocations, not only to the checker pass.
8. **`checker.init.gradle` adds the custom qualifier JAR and checker-qual JAR to
   normal compile/test classpaths.** The plan explicitly requires normal
   compilation and tests to resolve qualifier imports while keeping the processor
   off `compileJava`/`test`. The init script mutates `compileClasspath`,
   `test.compileClasspath`, `test.runtimeClasspath`, and `Test.classpath` after
   evaluation; only the dedicated `checkerPass` task attaches the processor.

## Added internal APIs (behavior-preserving)

9. **Per-attempt step context.** `RunContext` has `stepId`, `stepNumber`,
   `attemptNumber`, and `stageName`. Child telemetry rows have foreign keys to
   `step_trajectories`, so the orchestrator must create the step row and give the
   stage its `step_id` before the stage writes checker/test/agent rows.
10. **CAS bundle staging handles and restore hooks.** `StageResult.Success` and
    `StageResult.Discard` carry an optional `bundleDir`, and `PipelineStage` has
    `restoreCached(bundleDir, manifest)`. The plan's `cas.restore<O>()` signature
    cannot reconstruct typed outputs without per-stage deserialization logic.
11. **`DatabasePort` additions.** `finishRun`, `readVerdict`, and `updateCommit`
    are needed to finalize `evaluation_runs`, read the canonical verdict view, and
    write ingestion/triage commit status. Stages still never open SQLite directly.
12. **`StageHaltException`.** Used for deterministic non-retryable halts that are
    not `Discard`s (for example, a vacuous 0-error application or a patch that
    does not apply to its declared baseline). The sealed `StageResult` type is
    unchanged.
13. **Deterministic triage discards are published to CAS with `success=false`.**
    The plan requires deterministic discards to be permanently cached. The
    orchestrator treats such a bundle as a cache hit and returns a discard without
    re-running triage.

## Agent isolation and process control

14. **Agent workspaces live outside the project repository.**
    OpenCode resolves its tool working directory to the enclosing Git root. A
    workspace under `.scratch/` inside the repository therefore allowed agents to
    write into the project root, breaking blindness and per-stage validation.
    The default scratch root is `${java.io.tmpdir}/pipeline-scratch`, overridable
    with `PIPELINE_SCRATCH_DIR`; each stage still gets an isolated sanitized
    export. This is a deliberate departure from the plan's `.scratch/<stage>_<run>`
    location and is required for correctness.
15. **OpenCode is invoked with `--standalone` and child stdin is closed.** The
    shared background OpenCode service serialized/hung pipeline agents and leaked
    the main session's working directory. `--standalone` gives each pipeline
    invocation a private server; closing stdin prevents non-interactive runs from
    waiting for EOF. The runner also uses a per-run OpenCode DB seeded from the
    global DB; `--standalone` alone does not isolate provider credentials.
16. **Seed/temperature are passed through environment variables.** The installed
    OpenCode CLI has no seed/temperature flags. They are still part of every CAS
    key. The CLI does not read them, so generation is **not actually seeded**;
    runs must be treated as non-deterministic despite deterministic cache keys.
    Step caps are enforced by counting `step_start` events and terminating the
    whole process tree.
17. **Network isolation is best-effort, not enforced.** `unshare -n` is not
    permitted in this container, so `repair.internet_access=false` sets
    `PIPELINE_AGENT_NO_NETWORK=1` in **synthesis only**; application and repair
    do not set it, and the CLI has no known consumer. It is not a sandbox
    boundary. The blindness canary test asserts filesystem isolation and
    documents this limitation.

## Synthesis / repair specifics

18. **Synthesis requires exactly one root, one default, and one bottom qualifier.**
    The Checker Framework aborts with "Multiple bottoms found" when two or more
    sibling qualifiers have no unique bottom, and crashes on zero or multiple
    defaults. `QualifierValidator.validateTypeUseLattice` enforces all three
    counts under the effective policy, and the synthesis prompt requires a
    dedicated bottom marker for multi-child hierarchies. The earlier design
    sketch's `@IdBottom` was illustrative, not a required name.
19. **Repair checker-budget accounting.** The stage itself enforces
    `agent.max_checker_invocations` on harness-run checker passes. The
    agent-facing `run-checker.sh` also maintains a counter, but an agent could
    bypass it; the stage's own counter is authoritative.
20. **Strict mode is exactly lenient plus the four compiler flags**, as specified;
    no extended AST vectors are enabled. Synthesis-side canaries are separate
    from `guardrails.mode`: every custom hierarchy runs the checker canary, and
    a contract canary runs whenever a `contract` feature is enabled, asserting
    `contracts.precondition`, `contracts.postcondition`, and
    `contracts.conditional.postcondition`.

## Runtime configuration

21. **Agent step budgets are raised to 100/200/300 (synthesis/application/repair)
    in the live `project_config.yaml`.** The plan's defaults (25/20/50) were
    consumed by exploration before edits on this harness; the budgets remain
    configuration values and the plan's defaults are unchanged in code.
22. **Default model is `opencode-go/deepseek-v4.1-flash` in
    `project_config.yaml`.** An earlier apparent outage (`provider.no-route`)
    was caused by the runner's blank isolated OpenCode DB: the OpenCode Go
    account and credential rows live in the global DB, so a blank DB had no
    provider route. The runner now seeds its per-run DB from the global schema
    and auth rows; the model is a configuration value and every stage can
    override it independently.
23. **The synthetic benchmark uses the provided submodule.** The live
    `benchmarks.yaml` from the repository is authoritative
    (`C = 4d49e20…`, `C-1 = 56aa665…`). Triage derives `test_patch.diff` from
    `git diff C-1..C` limited to the benchmark's configured test roots
    (`:(glob)**/src/test/**` for the synthetic entry) because the manifest does
    not pin a patch file.
24. **CMSX has a curated benchmark entry, `cmsx-assignment-extension`.**
    It pins the extension-acceptance fix (`C = be6f19da…`, `C-1 = 7ee122ff…`)
    with regression test
    `cms.controller.persistence.AssignmentControllerImplTest#getSubmissionStatus_assignmentGraded_pastDue_hasExtension_accept`,
    `production_roots: ["src"]`, `test_roots: ["test", "regression/src"]`, and
    Java compatibility 21. The submodule checkout initially carried a
    host-relative `gitdir`; the container path was corrected to the mounted
    host gitdir (`.../worktrees/happy-meadow/modules/eval-repos/cmsx`).

## Bug fixes to the implementation itself

25. **Patch capture diffs against HEAD, not `--cached`.** `Git.stagedDiff`
    and `Git.changedPaths` ran `git add -N -A` followed by `git diff --cached`,
    which is blind to unstaged modifications of tracked files — exactly what
    agent edits mirrored into a worktree look like. The repair stage therefore
    saw "no file changes" every turn and published a 0-byte `repair.patch`,
    halting verification with `No valid patches in input` even though the fixer
    agent had correctly repaired the bug (final checker: 0 errors). Both
    helpers now diff against `HEAD` after the intent-to-add staging, capturing
    staged changes, unstaged tracked modifications, and new files alike.
    `PatchManagerTest` covers all four cases. Verification additionally skips
    (rather than halts on) legitimately empty patches.
26. **Added the missing `sanitizeCheckerLogPaths(worktree, text)` helper.**
    `RepairStage` called it, but no definition existed, so `compileKotlin`
    failed (the second error, a `.take` overload ambiguity, was a cascade of
    the unresolved reference). The helper redacts the worktree's absolute path
    from checker logs shown to the blind repair agent and is applied to both
    the initial and intermediate diagnostics.
27. **Verification now uses its own fresh worktree.** `VerificationStage`
    previously ignored the `verification/` worktree materialized by the
    orchestrator and reset `ctx.worktreeDir` (the ingestion worktree) instead.
    `VerificationInput` now carries an explicit `worktreeDir`; the stage resets
    and cleans that tree and fails closed if either command fails.
28. **Repair cache keys include the annotation patch.** The key was computed
    from `HEAD^{tree}` before `commitAnnotatedBaseline`, so it always described
    clean C-1 and could reuse a stale `repair.patch` across different
    annotation sets. `RepairInput` now carries `annotationsPatch`, whose bytes
    are hashed into the key.
29. **Agent startup failures halt instead of being retried nine times.** A
    nonzero CLI exit with zero completed steps (bad model ID, auth failure,
    missing executable) is now a `StageHaltException` carrying CLI stderr,
    rather than a `TransientFailure` that retried the identical input. CLI
    stderr is also included in synthesis/application/repair failure messages.
30. **Annotated-baseline commit failures are fatal.** `commitAnnotatedBaseline`
    used to warn and continue with clean C-1 as `HEAD`, which made every
    annotation look like an attacker edit to the repair guards.
31. **Telemetry foreign-key order fixed.** `checker_runs` are projected before
    `compilation_events`, whose `checker_run_id` references them.
32. **Run finalization survives cancellation.** `finishRun` now runs under
    `NonCancellable`, so a cancelled coroutine does not leave the run marked
    `running` forever.
33. **Agent subprocesses get `PWD` set to their stage workspace.** Java's
    `ProcessBuilder` changes the OS working directory but leaves the inherited
    `PWD` environment variable pointing at the parent pipeline checkout. The
    OpenCode CLI resolves its workspace from `PWD`, so agents wrote
    `placement_guide.md`, `custom_quals_src/`, and edits into the pipeline
    repository instead of the isolated stage export. This produced the
    recurring "placement_guide.md is missing" and "No file changes were
    detected" failures. Both the agent runner and the generic process runner
    now set `PWD` explicitly. A regression test asserts it.

## Known gaps not yet fixed

34. **RESOLVED — Repair's four-turn cap is now configurable.** The former
    hard-coded `MAX_AGENT_TURNS` MVP choice is now `repair.retry_turns` (default
    `4`), independent of `agent.steps.repair` (a per-invocation step budget).
    The effective bound remains
    `min(repair.retry_turns, agent.max_checker_invocations)`.
35. **`guardrails.mode: "disabled"` is accepted but inert.** Every stage runs
    the AST/filesystem guards regardless, so a disabled-vs-enabled ablation
    currently measures nothing.
36. **`verify-benchmark` delegates to `run` rather than offering a dedicated
    triage-only check.** Triage-only execution is available through
    `run --stop-after triage`, which finalizes the run as
    `stopped_after_triage` (an `evaluation_runs.status` value outside the
    plan's `running`/`success`/`failed`/`interrupted` set), records no verdict,
    and leaves the triage bundle in the CAS for reuse. `verify-benchmark`
    remains a thin alias for `run`.
37. **Benchmark contamination is detected, not sandboxed.** Agents are not
    OS-isolated and can reach the benchmark checkout by absolute path; a live
    synthesis run did modify the synthetic submodule. `run` now refuses to
    start on a dirty benchmark tree, and each agent stage rolls back and halts
    if it detects a post-invocation change. Prompts also forbid subagents and
    writes outside the stage workspace. A real filesystem sandbox remains
    future work.
38. **The isolated OpenCode DB is seeded from the global DB.** A blank
    `OPENCODE_DB` has no `account`, `account_state`, or `credential` rows, so
    `opencode-go/*` fails with `provider.no-route`. `OpenCodeDb` creates a
    per-run DB from the global schema and copies only auth, migration, and
    catalog rows (never chat history). If the global DB is unavailable, the
    runner falls back to the shared DB and logs a warning.
39. **Regression-test telemetry is identified explicitly.** JUnit XML reports
    display names, not Java method names, so `is_regression_test` was zero for
    every verification row and `v_evaluation_verdicts` reported
    `verification_missing` even when the stage returned `FULL_SUCCESS`. The
    filtered regression run is now marked explicitly, and the suite filter
    excludes the display name observed in that run.

## Configuration portability

40. **The `project:` section is removed; benchmark identity comes from the
    resolved `benchmarks.yaml` entry.** This ensures the dirty-tree check and
    agent-contamination guard watch the selected benchmark repository rather
    than a single hardcoded repository, fixing incorrect checks when running a
    different benchmark. Relative `repo_url` values are now resolved against
    the manifest's directory instead of the process working directory.
41. **`build:` and Java source/target compatibility moved into each benchmark
    entry**, with code defaults identical to the previous values.
42. **Machine-specific paths are environment-driven.** Blank
    `environment.java_home` and `gradle_user_home` inherit `JAVA_HOME` and
    `GRADLE_USER_HOME`; blank `checker_framework_home` uses `CHECKERFRAMEWORK`
    or defaults to `vendor/checker-framework-3.42.0`.
43. **Configuration paths and provenance follow the selected config file.**
    Relative paths resolve against the `--config` file's directory, and
    `config_yaml`/`config_snapshot` read that file. The unused `logging:`
    section and `sample.seed` key were removed, and `paths.database` replaces
    the hardcoded `data/pipeline.db`.
44. **`.env` is loaded automatically before configuration parsing.** A file
    next to `--config` (or the file named by `PIPELINE_ENV_FILE`) supplies
    values only for keys absent from the process environment, and those values
    are forwarded to child Gradle/OpenCode processes. The file is parsed
    literally, not sourced, so shell expansion does not apply.

## CMSX benchmark support

45. **Benchmark entries declare `production_roots` / `test_roots`** (defaulting
    to the legacy `src/main` / `src/test`). `RunContext` carries the resolved
    roots, and triage patch discovery/auditing, the synthesis
    production-diff filter, sanitized workspace export and test read-only
    handling, prompt wording, and the application/repair filesystem and AST
    guards all follow them. Single-segment roots are repository-root anchored
    (`^src/`, `^test/`), so a bare `src` does not classify `regression/src` or
    `cmsx-ui/src` as production and a bare `test` does not match CMSX
    production helpers under `src/.../api/test/`. Multi-segment roots still
    match as trailing segments at any depth, preserving legacy multi-module
    `module/src/test` layouts. Test roots win on overlap (the fail-closed
    direction), and the legacy `*Test.java` filename signal is retained
    unchanged as a fallback. CMSX lists `regression/src` as a test root so the
    `:regression` subproject's test utilities are also read-only.
46. **JavaParser is 3.28.2 and the guards parse at `JAVA_21`.** The plan pins
    3.26.1 / Java 17, which cannot parse record patterns
    (`instanceof Some(var x)`) used across CMSX. 3.28.2 parses them at
    `JAVA_21`; the curated CMSX files parse, and all existing guard tests
    pass unchanged on the new version.
47. **Gradle tasks are project-qualified (`:compileJava`, `:cleanTest`,
    `:test`).** An empty `subproject` previously emitted an unqualified task
    name, which Gradle expands across every subproject. On CMSX a filtered
    `test --tests ...` therefore also ran `:regression:test`, found no matching
    tests, and exited non-zero even though the root regression test passed.
    Root project tasks are now explicit; `TestRunResult.success` also requires
    a zero exit code rather than merely the presence of JUnit XML. Test-patch
    discovery uses the same anchoring as path classification instead of a
    broad `**/<root>/**` glob.
48. **The unused `build.single_test_cmd` manifest key is removed.** It was
    never executed (only hashed into the triage cache key) and described a
    command the pipeline did not run. The README now documents the actual
    regression invocation.
49. **The synthesis production-diff filter fails closed.** A diff block whose
    paths cannot be parsed is dropped instead of retained, and test detection
    uses the full `isTestPath` signal (including the `*Test.java` fallback)
    rather than directory roots alone. Git's C-quoted paths in `diff --git`
    headers are parsed without splitting on embedded spaces.
50. **Deterministic stages do not include sample identity in cache keys.**
    `CacheKeys.compute` previously mixed `sample_seed`/`sample_temperature`
    into every stage's key, so ingestion, triage, and verification produced a
    separate bundle per seed even though their typed outputs do not depend on
    it. (`isDeterministic` means seed-independent, not bit-for-bit
    reproducible: these stages still run Git, Gradle, and tests, so a bundle
    may contain run-scoped metadata such as JUnit timings.)
    `PipelineStage.isDeterministic` now controls this: ingestion, manifest
    triage, and verification omit sample identity, so their bundles are shared
    across seeds (ingestion still re-materializes the per-run worktree from the
    cached commit hashes). Synthesis, application, repair, and the deferred
    automated triage keep it, because their LLM output is sample-dependent.
    Deterministic keys hash the whole `BuildSection` (tool, wrapper,
    subproject, and all task names) instead of only the task a stage appears
    to use; verification also hashes the custom-quals JAR and the project
    checker settings consumed by the test init script. Previously a bundle
    could be reused under a different build or checker configuration.
    Deterministic bundles also record `sample_index=0` /
    `sample_temperature=0.0` in their manifest, since a shared bundle is not
    owned by any one sample; per-run provenance remains in the `runs` and
    `steps` tables. This changes deterministic-stage cache keys, so existing
     deterministic bundles become misses once (LLM-stage keys are unchanged).
51. **The dedicated checker post-pass includes the project's compiled output and depends on `compileJava`.** The `checkerPass` task recompiles `main.allJava` with only the Checker Framework processor on its annotation-processor path. Sources that call classes generated by the project's own processors therefore failed to compile before the checker ever ran. CMSX is the motivating case: seven AutoValue classes reference their generated `AutoValue_*` subclasses, so the checker pass reported `package AutoValue_… does not exist` and the stage discarded a valid annotated tree. The init script now adds `sourceSets.main.output` to the task classpath and declares `dependsOn compileJava`, so generated classes (AutoValue, static JPA weaving) resolve while the checker still analyzes the source ASTs. The same change is mirrored in the repair agent's generated `run-checker.sh` init script. Processors whose generated *members* only exist in bytecode (Lombok, MapStruct) remain rejected; `main.output` fixes generated types, not generated members.
52. **Verification distinguishes missing evidence from failed tests.** A
     nonzero Gradle test task with a parseable report of assertion failures is
     substantive runtime/suite evidence; compile failures, timeouts, skipped-
     only reports, and unexplained nonzero exits remain `verification_missing`.
     Full-suite failures use `suite_failure` because the MVP does not compare
     against a clean pre-repair suite baseline. Existing databases migrate the
     test-run evidence columns and rebuild `v_evaluation_verdicts` on open; the
     old `regression_introduced` stored label remains readable as
     `suite_failure`.

## Crawler lifecycle and operational telemetry

53. **Crawler scheduling and the downstream limit are separate controls.** The
    crawler lists the configured commit depth (default 20), ingests/triages all
    non-root commits, and uses a bounded `jobs` scheduler (default 1) for whole
    per-commit runners. `limit` controls how many verified samples proceed past
    the hard downstream gate; it does not cap scanning or triage. Thus a sample
    rejected by that gate finishes with lifecycle status `triage_only`, records
    no verdict, and retains its triage CAS bundle. In
    `v_evaluation_verdicts`, `outcome_kind='triage_only'` distinguishes this
    from evaluation failure; its verdict is NULL. The viewer/offline metrics
    report expose the outcome as not evaluated, not as a failed evaluation.
54. **Crawler, agent, and build concurrency have separate controls.**
     `triage.jobs` / `--jobs` (default 1) bounds concurrent whole per-commit
     crawler runners. Nested, independent semaphores bound agent/LLM calls via
     `concurrency.agents` / `--agent-jobs` (default 8) and Gradle compile,
     test, and Checker invocations via `concurrency.builds` / `--build-jobs`
     (default 2). The nested limits do not replace the whole-pipeline bound.
     This scheduler is not a guarantee of deterministic behavior or production
     readiness for 1,000-commit crawls; output/transcript caps, daemon policy,
     and resource piloting remain operational limits.
55. **Run worktree/scratch retention follows lifecycle outcome.** Successful
    and `triage_only` runs remove their run worktrees and scratch data. Failures,
    discards, and `--stop-after` runs are retained for debugging. Per-run
    appenders are capped at 64 active run IDs and use a finite child timeout;
    excess concurrent run IDs may lack a per-run log, so the rolling JSON log
    (including `run_id`) is authoritative. Startup housekeeping prunes run logs
    after 14 days or above 2,000 files, orphaned CAS staging directories,
    stale OpenCode seed databases/sidecars, and stale per-invocation temporary
    databases.
56. **Database, retry, and subprocess telemetry have dedicated tables and
     summaries.**
     `db_operation_metrics` records database operation duration, success,
     affected rows, and errors; `v_db_operation_summary` groups calls, failures,
     and latency by operation. `retry_events` captures attempts, retry decision,
     delay, and error details; `v_retry_summary` groups attempts/retries by
     stage and error class. `subprocess_metrics` records subprocess stage, kind,
     duration, exit code, timeout status, and success; `v_subprocess_summary`
     summarizes these outcomes and timings. The viewer exposes subprocess
     summaries, and `analysis/evaluate_metrics.py` includes an offline
     subprocess section; all table/view summaries are also queryable in SQLite.
57. **Checker selection is an explicit synthesis decision, not a silent
    Nullness fallback.** The agent must write `synthesis_decision.json`; the
    decision is validated against `synthesis.allowed_checkers`, and invalid
    decisions or qualifier hierarchies are retried up to
    `synthesis.retry_sessions` attempts before the stage fails.
    `synthesis.builtin_checker` configures the selected built-in
    processor and is included in the synthesis cache key, alongside the
    effective policy fingerprint. The built-in catalog also includes
    `ValueChecker`; its `@IntRange`/`@MinLen` qualifiers (like `@Regex` and
    `@KeyFor`) remain visible only when the corresponding feature is enabled.
    Synthesis metadata records the accepted decision, the `policy_fingerprint`,
    and `fallback_occurred: false`. `synthesis_runs` adds nullable
    `decision_source`, `decision_rationale`, and `fallback_occurred` telemetry
    columns, with a migration for legacy databases.

## Freedom policy (Levels 0–4)

58. **`synthesis.feature_levels` is validated structurally and semantically.**
    The plan exposes a single `synthesis.freedom_level`; the implementation adds
    a per-feature threshold map layered on that ceiling. `ProjectConfig.load`
    inspects kaml's node tree before decoding, so a non-map block, a non-scalar
    value, or a duplicate YAML key is rejected with a targeted
    `synthesis.feature_levels ...` message. After decoding, unknown ids get an
    edit-distance "did you mean" suggestion, invalid level strings are rejected
    with the four valid wire values (`level0`, `level1`, `level2`, `disabled`),
    and `disabled` is refused for required features. `EffectiveFreedomPolicy`
    rechecks the required-feature rule. Ceiling ranks live in an explicit map,
    and `FeatureLevel.rank` values are explicit, so no behavior depends on enum
    ordinals. `disabled` is also the only per-feature value not available as a
    ceiling.
59. **Levels 1 and 2 are implemented, and AST allowlists are policy-derived.**
    The plan deferred flow-sensitive contracts and dependent qualifiers; the
    implementation enables them as capabilities whose rank must be at most the
    ceiling, while restrictions apply while the ceiling is at or below their
    rank. `@RequiresQualifier`, `@EnsuresQualifier`, and `@EnsuresQualifierIf`
    are contract features; `@IntRange`/`@MinLen` (`ValueChecker`), `@Regex`
    (`RegexChecker`), and `@KeyFor` (`NullnessChecker`) are dependent features.
    Earlier drafts named the first two dependent annotations `@Range` and
    `@Pattern`; those names are not used in the implementation. `AstGuard`
    builds its framework-annotation allowlist from enabled features' `nameHints`
    and resolves added annotations to fully qualified names before accepting
    them — there is no blanket `org.checkerframework.*` allowance for added
    annotations, and callers that omit the policy get a fail-closed `level0`
    allowlist. Contract declarations are restricted to methods and constructors;
    annotation arguments must be literal or class constants, and executable
    expressions are rejected. `BuiltinCheckerCatalog.visibleQualifierNames`
    keeps prompts, guards, and cache keys in agreement. The resolved levels form
    a fingerprint used as `policy_fingerprint` in synthesis and `freedom_policy`
    in application/repair keys. Prompts no longer print the bare freedom-level
    name: per-feature overrides can make it a misleading summary, so capabilities
    and restrictions are listed separately and lifted restrictions are stated
    positively with `relaxedRuleText`. Validator feedback no longer claims a
    "Level 0" requirement while a restriction is enforced at another ceiling.
    The full catalog, examples, and validation errors are documented in
    `docs/freedom_levels.md`.
60. **Repair diagnostics withhold contract and bound literals.** The blind fixer
    receives checker output in which worktree paths are replaced with `.` and
    `@IntRange`/`@MinLen` bounds, `@Regex` patterns, and `@KeyFor` map names are
    replaced with `<bound redacted>` or `<contract redacted>`. Severity, file,
    line, and checker category are preserved; the raw log remains in artifacts
    and telemetry. This is a deliberate departure from handing the fixer the
    full compiler diagnostic.

The historical `docs/critique_report.md` and
`docs/additional_future_improvements.md` are not updated to reflect these
features; they describe an earlier draft and remain historical context.

## Build integration for third-party repositories (Dockerization plan, Phase 0)

61. **The qualifier jar is compiled with `--release 8`.** `JavacRunner` runs in
    the pipeline's JVM and previously wrote that JVM's class-file version (65 on
    JDK 21), which a JDK 17 toolchain rejects ("bad class file ... wrong version
    65.0", JSqlParser). Version 52 is readable by every JDK in the envelope and
    does not depend on a configured Java level, which may be a default. The
    synthesis prompt requires Java 8 qualifier sources and names the same
    `javac --release 8 -proc:none` command.
62. **Module projects keep `module-info.java`.** Excluding the descriptor from
    the main source set did not avoid module mode (javac found it through
    `-sourcepath`) and stripped it from the project's own compile. Every
    `JavaCompile` task except `checkerPass` whose sources contain a descriptor
    now gets `--add-reads <module>=ALL-UNNAMED[,<automatic harness modules>]`,
    `--add-modules` for harness jars with an `Automatic-Module-Name`
    (checker-qual), and `-Xlint:-exports`. The last one is needed because a
    qualifier on an exported API makes javac warn that the qualifier's module is
    not exported, which `-Xlint:all -Werror` builds fail on; the warning exists
    only because of the harness jars. `checkerPass` alone compiles in classpath
    mode, without the descriptor and with an empty source path. A harness jar
    that is an explicit module is rejected. Synthesis rejects qualifier packages
    that the project declares at C-1 (a split package stays unreadable).
63. **checker-qual is on the main compile classpath.** Without it, javac warns
    "Cannot find annotation method 'value()' in type 'SubtypeOf'" (fatal under
    `-Werror`, Agrona), and a `package-info.java` importing checker-qual
    defaulting annotations does not compile.
64. **`checkerPass` gets the checker's compiler configuration, not the
    project's.** It is a `JavaCompile` task, so `withType(JavaCompile)` blocks
    configured it with the project's `-Werror`, `-Xlint`, Error Prone plugin,
    and similar flags. A `doFirst` action now keeps only an allowlist of flags
    that decide whether sources compile (`--release`, `--add-exports`,
    `--add-modules`, `--limit-modules`, `--enable-preview`, `-encoding`, boot
    class path options, `-parameters`), drops every other flag together with its
    value, removes argument providers other than the harness's own (Error Prone
    adds `-Xplugin:ErrorProne` through one), disables Error Prone when its
    extension is present, and restores the processor path and fork options.
    This deviates from the plan's "set `compilerArgs` to exactly the checker
    flags": Agrona passes `--release` through `compilerArgs`, and projects using
    JDK-internal APIs need their `--add-exports`. Unknown flags are dropped,
    because a missing flag fails visibly while an unknown kept flag could change
    the diagnostics silently. The checker's own flags come from a
    `CommandLineArgumentProvider`, because projects may assign an immutable list
    to `compilerArgs` (RoaringBitmap assigns a Kotlin `listOf`), on which the
    old `addAll` threw while the task was created.
65. **The application agent gets a compile-only helper.** `run-compile.sh` runs
    the compile and `compileTestJava` tasks through the harness init script with
    the harness environment, so qualifier imports resolve as in the harness
    compile. It never runs the checker: seeing checker errors would let the
    agent steer placements toward or away from errors, which is what
    `prompt.tell_non_triviality_error` measures. The prompt no longer asks the
    agent to set up a classpath, and it states the non-triviality requirement
    only when that flag is true (previously it always did, so the flag had no
    effect). The stage does feed back the declaration-validity defects described
    in deviation 105; those are annotation-shape failures, not the
    non-triviality signal, and the feedback contains no aggregate error count.
66. **Agent workspaces are one-commit Git repositories without project history,
    and they never contain agent instruction files.** After the sanitized
    export, application and repair workspaces get a synthetic one-commit `.git`,
    so build scripts that call `git` during configuration (JSqlParser's
    `git describe`) work in agent helpers; this was planned for Phase 2 but is
    needed on the host. `AGENTS.md`, `CLAUDE.md`, `opencode.json(c)`,
    `.opencode/`, and `.claude/` are excluded from every export at any depth;
    RoaringBitmap, caffeine, and wiremock ship such files, and OpenCode reads
    them as instructions.
67. **Build-stage cache keys hash `checker.init.gradle`.** The template is a
    resource, so `StageCodeFingerprint` did not see template-only changes.
    Application, repair, and verification keys now include its hash; synthesis
    and triage, which do not use it, are unaffected.

## Build-integration preflight (Dockerization plan, Phase 0.5)

68. **Preflight is an optional pipeline stage between ingestion and triage.**
    It is off by default, so a run has the original six stages and step
    numbers; `pipeline run --preflight` or `preflight.enabled: true` adds it
    (the plan has it always on). `pipeline preflight` always runs it. It runs
    checks P1-P7 at clean C-1 in its own worktree, with no LLM call, and stops
    at the first failure. An unsupported repository is a successful,
    cacheable preflight whose report says `unsupported`; the run ends with
    lifecycle status `unsupported`, the outcome is stored in
    `preflight_results`, and `v_evaluation_verdicts` gives it outcome kind
    `unsupported` and no verdict, so it is excluded from evaluation metrics.
    With preflight, the step numbers after ingestion shift by one (triage is
    step 3); without it they are unchanged.
69. **P7 runs the full test suite**, which the plan did not have. Application
    and verification both run the full suite under the build timeout, so a
    suite that cannot finish (`suite_timeout`) or already fails at C-1
    (`suite_fails_at_baseline`) means no run on that repository can reach a
    verdict. `preflight.suite_check: false` or `pipeline preflight
    --skip-suite` skips it.
70. **The source level comes from the build.** P1 reads the compile task's
    `release`, then a `--release` in its `compilerArgs` (Agrona), then its
    `sourceCompatibility`; P2 then reads the class-file version of the
    compiled classes, which also covers builds where a plugin sets the level
    at execution time (RoaringBitmap). Preflight's own checker runs use that
    level. A `benchmarks.yaml` value that disagrees is reported in the report,
    not used; the later stages still use the configured value until the
    section 7.5 change feeds the probe value into `checkerPass`.
71. **Preflight never downloads a toolchain and never uses the build cache.**
    Every preflight Gradle call passes
    `-Porg.gradle.java.installations.auto-download=false`, so a missing JDK is
    `jdk_unavailable` on the host as in Docker, and `--no-build-cache`.
    `cleanTest` removes a test task's outputs but not Gradle's build cache, so
    in a project that enables the cache (JSqlParser, resilience4j) the test
    task was restored `FROM-CACHE`: JSqlParser's 7,550-test suite "ran" in 1 s,
    which makes P7's timeout check meaningless and ties the result to this
    machine's cache. The later stages pass neither flag and keep the project's
    cache setting: repaired code has new inputs, so verification misses the
    cache anyway, and up-to-date checks already skip repeated unchanged
    builds within one worktree.
72. **Cache key: the build configuration, not the sources.** The key hashes
    every committed file except Java sources under the production and test
    roots (Java files in `buildSrc` and in included builds, found by their own
    settings file, count as build logic), plus the P6 test class source, the
    init script, the probe templates, and the configuration that affects
    builds. Outcomes that depend on the sources, such as a checker crash on new
    syntax or a newly failing test, are rechecked by the later stages.
73. **Reason codes added to the plan's list**: `gradle_runtime_unsupported`,
    `init_script_failure`, `checker_jdk_unsupported`, `checker_misreport`,
    `suite_timeout`, and `suite_fails_at_baseline`. The codes were fixed, and
    `expected_preflight` predictions recorded, in a commit before the first
    preflight run.
74. **CAS directory artifacts validate by digest.** `CasEngine.validateArtifacts`
    treated only `custom_quals_src` as a directory, so any other registered
    directory (preflight's logs) made its bundle fail validation and never hit.
75. **CAS staging directories carry their owner's PID.** Startup cleanup
    deleted every `.staging-*` directory, so starting a second pipeline process
    destroyed a bundle another process was still writing (it wiped an
    in-progress preflight). Only directories of dead owners are removed now;
    directories with the old naming are removed after six hours.
76. **The checker flag sanitizer runs directly before the compile action.** A
    project `doFirst` runs at execution time and can append `-proc:none`,
    which silently disabled the checker because the sanitizer ran first. After
    the task graph is ready, the init script inserts the sanitizer behind every
    `doFirst`, before the first action that is not a `doFirst`/`doLast`
    closure; if none exists, it runs first as before.
77. **Project argument providers pass through the allowlist** instead of being
    dropped whole. Error Prone's `-Xplugin:ErrorProne` is still dropped, while
    an `--add-exports` a project supplies through a provider is kept, so
    sources that compile normally also compile in `checkerPass`.
78. **The init script registers its per-project setup with
    `gradle.beforeProject`, not `allprojects`.** An init-script `allprojects`
    block, even an empty one, breaks `buildSrc` convention plugins that use
    type-safe version-catalog accessors ("Extension of type 'LibrariesForLibs'
    does not exist"); wiremock failed P3 on it, and the pre-Phase-0 template
    had the same problem.
79. **Gradle fixture tests.** `src/fixtureTest` runs the real init script with
    Gradle TestKit on generated offline projects, one per build condition that
    broke the harness (module descriptors, `-Werror`, inherited and late
    compiler flags, argument providers, immutable `compilerArgs`, the agent's
    compile helper). Every checker assertion requires planted errors to be
    reported, so a checker that silently did not run fails the test. The suite
    runs under `./gradlew check`, not `./gradlew test`.

## Builds in a container (Dockerization plan, Phase 1)

80. **Build containers mount each harness file at its own path instead of a
    copied `.harness/` directory.** The plan copies the init script, qualifier
    jar, and `checker-qual.jar` into a per-run directory before each build. The
    harness files already live at fixed host paths outside the worktree (the
    init script next to it, the qualifier jar in its CAS bundle, the Checker
    Framework under `vendor/`), so each is bind-mounted read-only at that path:
    the same isolation, with no copying and no path rewriting in the
    environment. The mounts are derived from the invocation itself (every
    `--init-script` argument, `CHECKERFRAMEWORK_HOME`, `CUSTOM_QUAL_JAR_PATH`,
    `CF_EXTRA_CLASSPATH`), plus the worktree (writable) and the Git
    directories its `.git` file points to and their alternates (read-only).
    Both backends therefore use the vendored Checker Framework; the image gets
    its own copy in Phase 2, when agents need `/harness`.
81. **Preflight's P1 probe gets one writable directory.** The probe init
    script writes its report from inside Gradle, to `.preflight-harness/`
    next to the worktree, which the plan did not cover. `GradleTaskRunner.runTasks`
    takes `writableDirs`, and only that call passes one. It runs only the
    repository's own C-1 build scripts.
82. **Docker-mode cache-key fields are added in Phase 1, not Phase 3.**
    Without them a Docker run would be served the bundles of local runs, and
    the parity comparison would compare a run with itself. `execution_backend`,
    `image_id`, and `runtime_jdk` enter the shared `runtime_environment` map only
    when the backend is `docker`, so every local key, and every existing bundle,
    is unchanged. As the plan says, this covers every stage, synthesis
    included, although Phase 1 synthesis still runs on the host.
83. **`runtime_jdk` is a `build:` field, and only Docker mode reads it.**
    `build:` is shared by `benchmarks.yaml` and `repos.yaml` entries and already
    reaches the build runner. The default is `"21"`. The local backend keeps
    using `environment.java_home` or the inherited `JAVA_HOME`, because the host
    has no JDK registry to select from. jobrunr sets `"25"` (its Micronaut
    build plugin needs Gradle itself on JDK 25), so its preflight result is
    expected to differ between backends. A `runtime_jdk` the image lacks fails
    when the runners are created, before any run starts.
84. **Every Docker-mode Gradle invocation uses only the image's JDKs.** It
    passes `-Porg.gradle.java.installations.auto-detect=false`,
    `auto-download=false`, and `paths=` listing the image's JDKs. On the host only
    preflight disables downloads; the other stages are unchanged. The image's
    JDK list, JDK root, Gradle home, and user home come from its labels, which
    startup reads, so the code does not hard-code the image layout.
85. **`ExecutionHandle` exists and builds use it; agents keep their own
    process handling until Phase 2.** A build timeout now runs `docker rm -f`
    on the container before killing the `docker` client. `AgentRunner` moves
    onto the handle in Phase 2, when the agent runs in a container and the
    handle matters.
86. **Per-container limits, the owner label, and shutdown cleanup arrive
    early.** Every build container gets `--memory` (`execution.build_memory`)
    and `--cpus`, the label `lltas.owner_pid`, and a shutdown hook removes the
    process's containers. Startup refuses a `build_memory` larger than the
    Docker VM and warns when `concurrency.builds` times it exceeds the VM. The
    dead-owner reconciliation, agent limits, and Linux `--user` remain Phase 3.
87. **The image has JDKs 8, 11, 17, 21, and 25, not 26.** The Phase 0.5
    preflight rows need 8 (reactor-core tests), 17 (JSqlParser), 21, and 25
    (reactor-core compile, jobrunr's Gradle runtime); 11 matches a JDK the host
    already had. caffeine, the only repository that needs 26, is disabled.
    Base images are pinned by multi-arch digest.
88. **The container's clock and locale are fixed**: UTC and `C.UTF-8`.
    Host runs use the machine's time zone. Tests that depend on the zone (the
    cmsx DTSTAMP test that already fails at C-1 on some commits) may behave
    differently, and parity runs list such differences rather than copying the
    host's zone into the container.
89. **`--backend local|docker`** on `run`, `preflight`, and `init` overrides
    `execution.backend` for one command, for parity runs. The resolved image ID
    is written to `execution.image_id` in the run's configuration, so the
    `evaluation_runs` config snapshot names the exact image; a configured
    `image_id` that does not match the image refuses to start.
90. **The image carries the tools build scripts shell out to**: git, curl,
    and the common archive formats (xz, bzip2, zstd, zip). Agrona's build
    bootstraps a Zig toolchain from a `.tar.xz` on Linux; without `xz` its P2
    failed in the container while passing on the host, which has `xz` from
    Homebrew. The list is about what any build may assume of a developer
    machine, not about one repository.
91. **A container that never started is an error, not a result.** `docker
    run` exits 125 for daemon and client errors (image removed, mount source
    missing, daemon gone). The Docker backend throws
    `ExecutionInfrastructureException` for those, so the run fails instead of
    being recorded as a failed build. In the first Phase 1 preflight batch,
    rebuilding the image tag mid-batch let Docker Desktop delete the image the
    batch was pinned to, and six repositories were recorded as `unknown`
    before this check existed (those `preflight_results` rows carry image ID
    `sha256:b950885a…`).
92. **A TLS connection cut mid-handshake is a network failure.** Preflight
    retries network failures, but its patterns did not include
    `SSLHandshakeException` ("Remote host terminated the handshake"), so a
    reset while the Gradle wrapper downloaded its distribution was recorded as
    P1 `unknown` (jobrunr, first Docker run on the new image). Those messages
    and "Connection reset" are now transient.
93. **A task that fails before `checkerPass` runs is
    `checker_prerequisite_failed`**, a new reason code, now in the plan's §7.3 list. P5
    used to report any build where `checkerPass` never ran as
    `checker_silent`, which hid jobrunr's real failure (`:core:npmInstall`,
    reached through `main.output`). The message names the failed task.
94. **Local parity runs used Corretto 21.0.13.1, not the image's Temurin
    21.0.13.** The Phase 1 exit criterion pins the host `JAVA_HOME` to the
    image's JDK 21. The host has no Temurin 21, and the two builds are the same
    OpenJDK release, so the runs used the host's Corretto. No parity difference
    traced to the JDK vendor.

## Agents in a container (Dockerization plan, Phase 2)

95. **OpenCode comes from its GitHub release binary, pinned by version and
    per-architecture SHA-256.** The npm package `opencode-ai` stops at 1.19.6;
    2.x (the host's 2.3.2, from Homebrew) is published as release tarballs by
    `anomalyco/opencode`. The image installs the glibc build for arm64 or
    amd64, checks the digest from the release's `SHA256SUMS`, and labels the
    version `lltas.opencode`. Docker-mode `run` refuses to start when the
    host's `opencode --version` differs, because each session's database is
    seeded from the host's global one (schema, migrations, credentials).
96. **The model catalog is baked into the image.** A spike behind a logging
    proxy showed OpenCode contacting only `models.opencode.ai` (the catalog,
    `experimental/v2.0/api.json`, fetched at every start) and `opencode.ai`
    (the `opencode-go` provider); tool sessions downloaded nothing else (no LSP
    servers or packages; `opencode-pty` is unpacked from the binary). The
    image fetches the catalog once at build time and sets
    `OPENCODE_MODELS_PATH` and `OPENCODE_DISABLE_MODELS_FETCH=true`, so the
    egress allowlist is the provider alone and every session of an image sees
    the same catalog. Host runs still fetch it live. Rebuilding the image can
    change the catalog; the image ID, recorded with every run, identifies it.
97. **One egress proxy per pipeline process, on a shared internal network.**
    The plan (§3.11) had one proxy shared across runs and processes. Startup
    creates the `--internal` network `lltas-agents` if missing and starts
    `lltas-egress-<pid>` from the runtime image (tinyproxy), labelled with the
    owner PID, so the shutdown hook removes it with the process's other
    containers and two processes never share or reconfigure one proxy. The
    proxy allows HTTPS `CONNECT` on port 443 to the exact names in the new
    setting `execution.agent_egress_hosts` (default `opencode.ai`) and denies
    everything else. Agent containers get `HTTPS_PROXY` only: OpenCode needs
    no plain HTTP, and without an HTTP proxy setting plain HTTP has no route.
98. **The agent network follows `repair.internet_access` instead of a new
    `execution.agent_network` setting.** `false` (the default) is the proxied
    internal network; `true` is the default bridge, with a warning. One
    setting, already in the synthesis cache key, avoids two that could
    disagree. There is no `none` mode: an agent with no route to the LLM
    cannot work, and the host-side relay that would allow it (§6 fallback) was
    not needed, since OpenCode honors `HTTPS_PROXY`.
99. **Project config is disabled by environment, and the permission config
    is a root-owned file.** OpenCode reads `opencode.json`, `.opencode/`,
    `AGENTS.md`, and `CLAUDE.md` from the workspace. The export already drops
    them (Phase 0); agent containers also set
    `OPENCODE_DISABLE_PROJECT_CONFIG=true`, which covers files an agent writes
    for a later session (synthesis reuses its workspace across retries). The
    value must be `true`: `1` is ignored, which `opencode debug config`
    showed. A control run with a planted `AGENTS.md` followed it without the
    flag and ignored it with the flag. `OPENCODE_DISABLE_CLAUDE_CODE=true` stops
    reading `~/.claude`. The deny rules for `webfetch` and `websearch` live in
    `/etc/lltas/opencode.json`, set as `OPENCODE_CONFIG`. A root-owned
    `OPENCODE_CONFIG_DIR` does not work, because OpenCode writes `service.json`
    into its config directory. That file is merged after the agent-writable
    `~/.config/opencode`, and the last matching rule wins: in a live check
    with an `allow` planted there, the agent's `webfetch` call and a JS
    `fetch` through the `execute` tool were both refused with "Permission
    denied: webfetch".
100. **In a container the prompt goes on stdin.** Linux limits one `execve`
    argument to 128 KiB (`MAX_ARG_STRLEN`), and repair prompts carry up to
    60,000 characters of checker errors plus 30,000 of feedback, more in
    bytes. macOS has no per-argument limit, which is why the host path never
    hit it. `opencode run` without a message reads stdin (checked with a
    175 KB prompt: 25,038 input tokens). Host sessions still pass the prompt
    as an argument.
101. **Agent-side Gradle runs offline from the shared Gradle home.** The
    `lltas-gradle-home` volume is mounted read-only at `/gradle-ro`, with
    `GRADLE_RO_DEP_CACHE=/gradle-ro/caches` and a container-local
    `GRADLE_USER_HOME`. The helpers copy the build's wrapper distribution out
    of the read-only home on first use, without its zip (the wrapper writes
    lock files next to it, so a read-only distribution fails), and pass
    `--offline` plus the image's toolchain arguments. They export `JAVA_HOME`
    for the benchmark's `runtime_jdk`, as the harness does. On the host the
    helpers are byte-for-byte unchanged.
102. **Agents use the vendored Checker Framework, mounted at
    `/opt/checker-framework`**, not a copy installed in the image, so the
    agent's checker and the harness's use the same jars. The qualifier jars
    stay in the workspace's `.agent-libs/`, so the prompts did not change.
    The init script is mounted from `.pipeline-init/` beside the workspace at
    `/harness`, and the checker-invocation counter from
    `.checker-invocations/` at `/state/checker-invocations`. Both are the
    same host directories as before, so the budget is still shared across a
    stage's sessions.
103. **A blank `environment.checker_framework_home` is refused in Docker
    mode.** The containment canary found that `File("")` resolves to the
    working directory, so a blank value mounted the project root, `data/`
    included, at `/opt/checker-framework`. `ProjectConfig.load` always fills
    the field, so no run was affected; agent-container startup now refuses a
    value that is not a directory.
104. **The runtime image tag is now `lltas-runtime:0.2`.** It adds OpenCode,
    ripgrep (OpenCode's search tools), tinyproxy, the model catalog, and the
    agent config. The new image ID changes every Docker-mode cache key, so no
    Phase 1 Docker bundle is reused by a run whose agents ran in containers.
105. **Application must hand off a declaration-admissible tree or terminate.**
    After the application checker pass, the stage classifies the Checker's own
    diagnostics by message key into two tiers. The malformed tier contains
    failures no body edit can resolve: flow-expression grammar
    (`flowexpr.parse.*`, `expression.unparsable*`, `expression.parameter.name*`),
    override and method-reference contradictions (`override*`,
    `owning.override.*`, `methodref.param`/`.return`/`.receiver`/`.receiver.bound`,
    `contracts.*.override`/`.methodref`), declaration consistency
    (`declaration.inconsistent.with.*`, `inconsistent.constructor.type`,
    `superclass.annotated`/`.notannotated`, `monotonic`, `inherit`,
    `polymorphism`, `lsp.type.information`), annotation placement and arguments
    (`annotations.*`, `conflicting.*`, `invalid.polymorphic.qualifier*`,
    `invalid.method.annotation`, `nullness.on.*`, `field.invariant.*`,
    `guardsatisfied.*`, `too.few.annotations`, `too.many.values.given*`, and the
    pinned built-in keys), and `contracts.conditional.postcondition.returntype`.
    The declaration-owned satisfiability tier contains newly added contracts
    whose truth only a declaration edit can change (`contracts.postcondition`,
    `contracts.conditional.postcondition`, `contracts.exceptional.postcondition`,
    `ensuresvarargs.*`). Both tiers are fed back to the application agent with
    the offending `file:line` and Checker message, and cause another attempt.
    On exhaustion the run ends with `evaluation_runs.status='invalid_annotation'`
    (a terminal outcome with a NULL verdict, like `triage_only`/`unsupported`)
    rather than entering repair. With
    `repair.declaration_annotations: application_added`, an exhausted
    declaration-owned tier is instead handed to repair, which may remove or
    rewrite annotations application added but never annotations present in C-1.
    `contracts.precondition`, `flowexpr.parameter.not.final`, `assignment`,
    `return`, and `argument` stay repair-owned; the classifier is not a
    statement about correctness. The stage also runs the checker once on
    pristine C-1, stores that log and a normalized baseline as artifacts, and
    subtracts the baseline as a multiset keyed by `file + category + message`,
    not by line number, so line shifts from added imports do not create phantom
    defects. Checker paths are normalized to worktree-relative form for that
    comparison. The key table is pinned to Checker Framework 3.42.0 and a unit
    test asserts every key still exists in the vendored `messages.properties`.
    Verification re-applies both predicates to the final tree, so a cached or
    restored patch produced before this gate cannot be reported as a repair
    failure. Application also receives a `run-checker.sh` self-check helper; a
    small AST lint rejects only non-Checker-detectable contract contradictions
    (a contract naming the lattice bottom, or two contracts for the same target
    with different qualifiers).
106. **Application rejects placements that never reach the defect flow.**
    A placement can be checker-clean and still encode the wrong API. In
    `cmsx-00b0d381` the synthesis idea (two ordering disciplines) was right,
    but application annotated the grading-page flow and explicitly skipped
    `TransactionHandler.getGradeables`, where the fix lives; repair then spent
    four sessions on type plumbing while the runtime tests kept failing. The
    synthesis stage now derives, from the production diff only, the methods
    whose bodies the fix commit *modified* (pure additions and deletions are
    excluded, so annotating a comparator the fix deletes does not count), and
    writes them to `coverage_targets.json`. Application sees the list and must
    place a qualifier on at least one target; `application.coverage_gate`
    selects `enforce` (default), `warn`, or `off`. The accepted attempt writes
    `coverage_audit.json`. Repair never receives the targets, so fixer
    blindness is unchanged.
107. **An override-contract error is a declaration error, not a repair
    target.** `override.param`, `override.return`, and `override.receiver`
    were missing from the declaration-admissibility classifier even though the
    comment described exactly that case. A placement that puts a child
    qualifier on an override's parameter (for example
    `compare(@CanonicalOrder Group, @CanonicalOrder Group)` when the
    supertype's parameter defaults to the root) therefore reached repair, whose
    only legal edit — the parameter annotation — is frozen by the signature
    guard. The keys are now pinned, and `CLASSIFIER_REV` moved to
    `checker-3.42.0-v2` so bundles admitted under v1 are not reused. Baseline
    subtraction keeps a repository's pre-existing override defects out of the
    gate.
108. **Verification artifacts and telemetry no longer hide failures.**
    `snapshotXml` copied only the largest JUnit XML, so a full-suite run could
    report `suite_failed=1` while the bundled `suite_results.xml` contained a
    passing class. All reports from an invocation are now merged into one
    `<testsuites>` document, and `verification_summary.json` names the failing
    tests (`regression_failed_tests`, `suite_failed_tests`,
    `suite_excluded_test_failures`). Patch-test matching normalizes JUnit's
    `method()`/`method(args)[n]` display names, so a benchmark-added test is
    no longer counted as a pre-existing suite failure. Guardrail events record
    the violation's real category and file path instead of a hardcoded
    `EXECUTABLE_EDIT`/null, and repair checker rows carry the invocation time
    instead of the stage's final telemetry-flush timestamp.

## Hardening (Dockerization plan, Phase 3)

109. **Host cleanup never follows symbolic links.** `FileOps.deleteRecursively`,
    `RuntimeCleanup.deleteTree`, the CAS staging cleanup, and Kotlin's own
    `File.deleteRecursively` all descended into links to directories. An agent
    can create a link to any path; inside its container it names container
    paths, but the host deletes the workspace afterwards, and there the same
    link names the host's files, so cleanup would have deleted, for example, the
    user's home directory contents. The plan's containment design (mounts and
    network) did not cover this. All of them now use one implementation that
    removes links without following them. The host also removes every link from
    an agent's workspace and session directory when its container exits, before
    it reads the session database or stages files there; workspace exports
    contain no links, so any link is the agent's.
110. **The same function deletes read-only trees.** The repair export makes the
    test tree read-only, directories included, and cleanup tried to delete the
    children before the directory was writable. Directories are now opened up on
    the way down. This was a Phase 2 known gap, on both backends.
111. **`run-checker.sh` works in agent containers again.** Since d6016ec the
    helper filters its output through `python3
    ../.pipeline-init/redact-checker-output.py`. The image had no `python3`, and
    a container has nothing beside its workspace, so the agent saw only
    `python3: command not found`. Most agents then put a `python3` of their own
    on `PATH`, usually one that passes everything through, and so saw
    unredacted contract and bound literals. Docker runs between d6016ec
    (2026-11-29) and this change are affected. The image now has `python3`; the
    container helper calls `/usr/bin/python3 -I /harness/...`, which `PATH` and
    `PYTHONPATH` do not reach; and the command is a required field of
    `AgentLayout`, so a new layout cannot inherit the host's. An integration test
    runs the real helper in a real agent container with such a stand-in on
    `PATH`. The host helper is unchanged.
112. **Agents may run the checker by hand, and it is recorded.** The plan's
    Phase 2 known gap asked whether the application agent may run `checkerPass`
    itself. Since item 105 it has `run-checker.sh`, with a budget and redacted
    output; running Gradle directly has neither. Decided 2026-12-03: allow it,
    because any block inside the container can be copied around, and record it.
    The new table `agent_checker_use` has one row per application and repair
    session with the number of helper runs and by-hand runs, counted from the
    session's shell commands (a lower bound: a command run from a script or in a
    loop is undercounted). It covers both backends and failed attempts, and
    `analysis/evaluate_metrics.py` summarizes it. A stage restored from the cache
    adds no rows; the run that produced the bundle has them.
113. **Agent memory: a warning and shared checker slots, not fewer agents.**
    Startup warns when `concurrency.agents` x `execution.agent_memory` exceeds
    the Docker host's memory, and does not lower the number of agents or refuse
    to start, because the limits are caps and the one large consumer is the
    checker. `run-checker.sh` takes one of N slots before a run, N being how many
    `agent_memory` limits fit the host (at least one). A slot is a `flock` on a
    file in the volume `lltas-agent-locks`, which agent containers mount
    read-only, so the limit holds across pipeline processes, an agent cannot
    delete a lock file, and a lock ends with its container. The run is counted
    against the budget after the slot is taken. Waiting counts against the
    session timeout. By-hand checker runs (item 112) take no slot; their
    container's `--memory` still bounds them. `run-compile.sh` needs none.
114. **Containers name their owner by PID, start time, and scope.** The plan's
    label was the PID alone. A reused PID would keep an orphan alive, and on a
    Docker daemon shared with another machine or PID namespace, a live run's PID
    looks dead, so cleanup would remove its containers. `lltas.owner_start` and
    `lltas.owner_scope` (a hash of the machine's identity and PID namespace)
    settle both; containers of another scope are never touched, including those
    from versions without the label. `lltas.run_id` is taken from the logging
    context that every stage runs in; the egress proxy and standalone preflight
    have none.
115. **Ctrl+C stops the threads that wait for containers.** The shutdown hook
    already removed the process's containers, but other threads keep running
    while hooks do: a killed build returned exit code 137 or 130, which a stage
    could record and cache as a failed build, and a retry could start a new
    container after the cleanup. Now the hook first marks the backend as
    closing. From then on no container starts, and a thread that waits for one
    stops instead of getting its exit code. The cleanup repeats until two
    listings in a row are empty, because a `docker run` that was cut off can
    leave a container that appears late.
116. **Linux: the host user, a generated passwd entry, and a Gradle volume per
    user.** With `--user uid:gid`, a uid without a passwd entry makes older JDKs
    set `user.home` to `?`, and builds write into a directory of that name, so a
    generated `/etc/passwd` and `/etc/group` are mounted read-only. The plan had
    startup change the ownership of the one `lltas-gradle-home` volume; two
    users of one machine would take it from each other, so on Linux the volume is
    `lltas-gradle-home-<uid>`. The image's Gradle home and home directory are
    world-writable with the sticky bit, which a new volume inherits; a volume
    the container user cannot write to is handed over once with `chown`. Rootless
    Docker, `userns-remap`, Docker Desktop for Linux, and a pipeline running as
    root are refused, because agents would run as root in their containers.
117. **Host agents no longer read `~/.claude`.** They get
    `OPENCODE_DISABLE_CLAUDE_CODE=true`, as agents in containers do, so the
    user's own Claude Code skills and `CLAUDE.md` are not part of an experiment.
    Checked by capturing OpenCode's request to a local stand-in model: both
    appear in it without the variable and neither with it. Local runs from
    before this change could contain them.
118. **The step cap is reported, not inferred.** `AgentRunResult.stepCapped` is
    set when the runner kills a session at its cap. Triage inferred it from exit
    code 130, which a container removed by `docker rm -f` does not return (137).
119. **The runtime image tag is now `lltas-runtime:0.3`.** It adds `python3` and
    the directory modes of item 116. On the machine that built 0.2 the model
    catalog layer came from the build cache, so both images have the same
    catalog. The new image ID changes every Docker-mode cache key.
120. **Three tests that failed on some machines pass.** Two
    `GitWorktreeLifecycleTest` cases compared paths through macOS's `/var` link,
    and `OpenCodeDbTest` expected an `account_state` row that not every OpenCode
    login creates. They now compare real paths and the host's own database.
129. **The application prompt no longer tells the agent to write the placement
    guide.** Since `06cd867` the contract and dependent qualifier rules said
    "In `placement_guide.md`, record ...", and the application prompt rendered
    the same synthesis wording. Application agents then searched for that file,
    did not find it, and wrote one at the workspace root, which the filesystem
    guard rejects, so the whole session was discarded. Eight Docker runs from
    2026-11-30 to 2026-12-08 lost at least one session this way, and it ended
    the `agrona-bounds-check` rerun. Application now renders each feature's
    `applicationRuleText`, which says to apply what the placement policy gives,
    and the template says the policy is not a workspace file. The synthesis
    prompt is unchanged. The application template changes, so do application
    cache keys.
130. **A contract may name the lattice bottom qualifier.** The AST contract
    lint of item 105 rejected any contract on the bottom, on the view that only
    a dedicated bottom marker can be the bottom and no real value has that
    type. But synthesis is told that in a lattice with a single child, the child
    is the bottom, and there it is the only refined qualifier. In 60 cached
    synthesis bundles, 4 of the 5 single-child lattices had guides recording
    contracts on that child: application rejected them (the 2026-12-07
    `agrona-bounds-check` rerun failed this way) or the agent dropped the
    contracts.
    The lint now checks only for incomparable contracts on one target.
    Application stages that run `AstGuard` accept placements they used to reject.
131. **A repaired tree must build its test classes.** Repair counted a tree as
    repaired when the checker pass reported zero errors, but `checkerPass`
    compiles only main sources. In the 2026-12-07 `agrona-readline-unsigned`
    rerun (`6032e1f0`), repair replaced `Arrays.fill(keys, null)` in
    `Object2IntHashMap` and `Object2IntCounterMap` with an `int` loop. Agrona
    generates the `Object2Long*` classes from those files by replacing `int`
    with `long`, so `compileGeneratedJava` failed, verification ran no tests,
    and the run ended `verification_missing`. Each repair turn whose edits
    pass the guardrails now runs `build.test_compile_task` (`testClasses` by
    default) before the checker. A failure is fed back to the agent with the
    compiler errors, the session is saved as a `compile` discarded attempt, and
    the checker is not run on that tree. If the final tree still fails,
    repair is not converged, `fixer_metrics.json` records
    `final_tree_compiles: false`, and `repair_compile_errors.log` keeps the
    errors. Verdicts are unchanged: such a run still ends
    `verification_missing`, and `verification_summary.json` now records
    `regression_compile_failed` and `suite_compile_failed`. The gate task is
    part of the repair cache key, so repair bundles cached before the gate are
    not reused.
132. **A discarded repair session is saved once.** When a session's checker
    pass failed in the loop and that was the last session, repair saved it in
    the loop and again after the loop, as two directories under the same
    `attempt-N` (`cmsx-authorized-user-admin-check`, `0fe849af`, attempt 2).
    The post-loop failure paths now save the last session only if the loop
    has not already saved it.
133. **Agents get the checker errors, not Gradle's preamble.** Repair put the
    first 60,000 characters of the initial checker log in its prompt, and the
    first 30,000 characters of each later checker run in its feedback.
    Application fed back the first 8,000 characters of a failed compile or
    test run. In a build container Gradle 9 opens with a deprecation stack
    trace for each `-P` toolchain property, about 76,000 characters on Agrona,
    so 7 of the 47 cached initial logs, all from Agrona Docker runs, gave
    repair a prompt with no checker error at all; those agents saw errors
    only by running the checker themselves. Checker output is now cut by `GradleOutputExcerpt`: every
    diagnostic once, errors before warnings, whole diagnostics up to the
    budget, and a note of how many were left out. A failed build without
    diagnostics is shown from its first failed task or failure summary,
    without stack frames. The repair and application cache keys change.
134. **The Gradle build cache is enabled for harness builds, and verification
    can reuse the repair checker's evidence.** Stages run in fresh worktrees,
    so project-local incremental state never survives between stages; with the
    cache on, identical compile inputs (same C-1 sources across
    ingestion/triage, same annotated tree across application/repair/
    verification) restore FROM-CACHE from the shared Gradle home instead of
    recompiling. `GradleBuildRunner` adds `--build-cache` to every invocation
    unless the caller already chose a cache flag (preflight's
    `--no-build-cache` still wins, so preflight checks always really run).
    Cacheability is per-task: `checkerPass` is `cacheIf=false` +
    `upToDateWhen=false` in `checker.init.gradle` (diagnostics are harvested
    from stdout; a restored pass would look clean), and Test tasks are
    `cacheIf=false` + `upToDateWhen=false` via the new
    `buildcache-guard.init.gradle` init script attached to every test
    invocation, so test execution is never restored either. Agent helpers
    (`run-checker.sh`, `run-compile.sh`) also pass `--build-cache`, so agent
    compiles populate the same cache the harness later hits. Separately,
    `VerificationStage` skips its final checker run when the repair result
    carries fresh final-checker evidence (`finalCheckerOnFinalTree`, identity
    tuple, structured diagnostics — legacy bundles default to no evidence and
    always run live) and the support patch is empty and the test patch touches
    test roots only; it then synthesizes the same `verification_final`
    telemetry row from the carried evidence so verdict views and cache-hit
    backfill behave exactly as with a live run. The declaration-validity gate
    runs on the carried diagnostics unchanged. The verification cache key now
    includes the evidence tuple. Explicit compile steps that look redundant
    (triage's C-1 compile, application's compile) are kept: they classify
    build-broken vs test-compilation failures, and with the cache on they are
    cheap when their inputs were already built.
