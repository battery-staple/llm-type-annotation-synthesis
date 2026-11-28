# Ingestion Worktree / Gradle Settings Fix Plan (`cmsx-0602abad`)

> **Status:** planning document only. It proposes changes; it is not an implementation and does not alter runtime behavior.
>
> **Date:** 2026-11-24
>
> **Scope:** the two ingestion-time failures of benchmark `cmsx-0602abad` (CMSX commit `0602abad862a29e1233a0b2b2695fe8d8d2b64d1`, parent `6f147fe8b04ab059c6c22c897424ba4785397e19`) and the general ingestion invariants they violated.
>
> **Verification note:** code facts and DB/log facts below were re-checked against the working tree at the planning date. The tree carries uncommitted edits and is being edited concurrently (several cited files — including `PipelineOrchestrator.kt`, `Domain.kt`, `SQLiteDatabaseManager.kt`, `ApplicationStage.kt`, `RepairStage.kt`, `Ports.kt` and `StageSupport.kt` — differ from `HEAD`), so **all line numbers are approximate snapshots from that verification**; where a number has drifted, the named function/symbol is authoritative. Git behavior claims (`info/exclude` redirection, porcelain output under a rewritten `gitdir` pointer) were confirmed with disposable mirror-clone experiments. In §1.3 most rows were re-derived at verification time; the rows still labelled *prior observation* depend on a specific target-wrapper version or, for one row, a result that could not be re-derived from current artifacts.

---

## 0. Decision summary

| Track | Problem | Recommendation | Primary files |
| --- | --- | --- | --- |
| **A** | Gradle discovers the harness's `settings.gradle.kts` from a worktree nested inside the harness build tree and rejects the worktree as "not part of the build". | Write a **pipeline-owned stub `settings.gradle` into worktrees that use a Gradle wrapper but have no settings file**, hide it from `git add -N -A .` by appending an idempotent `/settings.gradle` pattern to the **common** git dir's `info/exclude` (located with `git rev-parse --git-path info/exclude`), **and re-establish it at the last responsible moment — at the top of `GradleBuildRunner.runGradle` — because `git clean -fdx` in application/repair/verification deletes the ignored stub before their builds**. Do not change the default worktree location; do not rely on `-c`/`-u` flags. | `src/main/kotlin/pipeline/util/Git.kt`, `src/main/kotlin/pipeline/runners/BuildRunner.kt`, `src/main/kotlin/pipeline/stages/IngestionStage.kt`, `src/main/kotlin/pipeline/PipelineOrchestrator.kt`, `src/main/kotlin/pipeline/Main.kt` |
| **B** | A deterministic Gradle configuration error matched the `TRANSIENT_PATTERNS` keyword heuristic, so the orchestrator retried three times and the commit row stayed `triage_status='pending'`. | Add an **explicit, ordered failure classifier** returning the class *and the matched signature*: deterministic configuration/source signatures win over any keyword match; only narrow, bounded network signatures and `timedOut` are transient. Do **not** persist `build_broken_unpatched` metadata for a harness/configuration error. | `src/main/kotlin/pipeline/stages/IngestionStage.kt`, `src/main/kotlin/pipeline/db/SQLiteDatabaseManager.kt`, `src/test/kotlin/pipeline/stages/IngestionStageClassificationTest.kt` |
| **C** | Failed runs leave worktree registrations behind; pre-fix retries then failed with "missing but already registered worktree", and a transient-retry exhaustion throws before cleanup runs at all. | Keep the existing idempotent `addWorktree`/`removeWorktree` logic, add **run-scoped cleanup in a `finally` around `withRunHandling`** that removes registrations without deleting retained worktree files, refactor the existing unregistration loop into one helper, log the rare `--force` fallback and swallowed triage-sandbox removal failures, and make targeted prune the single path-based mechanism. Triage sandboxes are stage-owned and cleaned **per `verify()` invocation** (`TriageVerifier.kt:~251-255`, with the c1-materialization exception noted in §5.3), so they are excluded from the run helper. No blanket `git worktree prune`. | `src/main/kotlin/pipeline/PipelineOrchestrator.kt`, `src/main/kotlin/pipeline/util/Git.kt`, `src/test/kotlin/pipeline/util/GitWorktreeLifecycleTest.kt` |

The tracks are independent in code but must land in order **A → C → B**. Rationale (expanded in §9): **A** removes the cause; **C** must be in place before **B** because B adds a new deterministic-discard path that would otherwise leak registrations, and C is a prerequisite for any later worktree-root relocation; **B** is the safety net that prevents a residual deterministic configuration error from being retried or mislabelled.

---

## 1. Evidence and reproduced failure

### 1.1 Benchmark identity, database state, and log evidence

| Fact | Verified source |
| --- | --- |
| `cmsx-0602abad` is a **crawler-generated** benchmark id (`BenchmarkId.of(repoName, commit, alias)` — the second parameter is named `commit`, not `commitHash`; `src/main/kotlin/pipeline/stages/Domain.kt:~66-67`), not a `benchmarks.yaml` row. It is absent from `benchmarks.yaml`; the CMSX repo target lives in `repos.yaml` (`id: "cmsx"`, `default_branch: master`, Java 21). | `repos.yaml`, `benchmarks.yaml`, `src/main/kotlin/pipeline/Main.kt:211-220` |
| Target commit metadata: `0602abad862a29e1233a0b2b2695fe8d8d2b64d1 6f147fe8b04ab059c6c22c897424ba4785397e19 2024-11-04T08:00:26-05:00 Remove annoying deprecated score methods.` | `git -C eval-repos/cmsx show -s --format='%H %P %cI %s' 0602abad` |
| At that commit `build.gradle` and `gradlew` exist, **`settings.gradle` does not** (`git cat-file -e …:settings.gradle` fails). | CMSX object store |
| CMSX's wrapper at that commit is **Gradle 8.10.2** (`gradle/wrapper/gradle-wrapper.properties` in the target tree). | CMSX object store |
| `settings.gradle` was introduced on **2025-02-10** in `8f92af36634e4da831c0f6d2421effc1e67e50be` ("Make regression a different module …") with content `include ':regression'`. Its absence is valid for a single-project build. | `git -C eval-repos/cmsx log --oneline --all -- settings.gradle`, `git show 8f92af366:settings.gradle` |
| Both failed runs are in `data/pipeline.db` with `benchmark_id='cmsx-0602abad'`, `status='failed'`, `cas_cache_key=NULL`: `20ee5822-3288-44a7-8eb3-39ec03824183` (stored `2026-11-24T01:55:44.655084Z`, shown truncated as `2026-11-24T01:55:44Z`) and `7611e50d-012d-484a-bb91-433d53f0639a` (stored `2026-11-24T04:34:15.108791Z`, shown truncated as `2026-11-24T04:34:15Z`). | `data/pipeline.db`, `evaluation_runs` |
| Each run has three `step_trajectories` rows (`step_number=1`, `step_name='ingestion'`, `success=0`) and three `retry_events` (`max_attempts=3`, `will_retry=1,1,0`, delays `2000/4000/0` ms). **The two runs have different CAS keys:** `20ee5822` → `68b4cc111318c525d8fbb773ca161c26f45e20cfad467a92c42d80002c916bc9`; `7611e50d` → `01de4e9678d90a012b7ac2e62d942bd18f113cbde459d9f6b41d3f3be63243db`. | `data/pipeline.db`, `step_trajectories.cas_key` (the retry flags/delays come from `retry_events`, which has **no** CAS-key column) |
| The commit row is still `triage_status='pending'`, `discard_reason=NULL`, `compiler_error_log=NULL`. | `data/pipeline.db`, `commits` |
| The exact Gradle failure is in the rolling log `logs/pipeline-2026-11-23.0.log.gz` (471 **matching lines** of `not part of the build defined`; `grep -F -o` finds 942 actual occurrences because each matching line contains the string twice), e.g. `Project directory '…/.worktrees/run_7611e50d-…/ingestion' is not part of the build defined by settings file '…/settings.gradle.kts'. If this is an unrelated build, it must have its own settings file.` with `org.gradle.api.InvalidUserDataException` at `AbstractProjectSpec.selectProject`. It is **not** in either per-run log (`0` matches for both strings in `logs/runs/20ee5822-…log` and `logs/runs/7611e50d-…log`). | gz log, `logs/runs/<id>.log` (`grep -F -c`) |
| The warning `Ingestion: pre-warm failed with network/transient signature; retryable` appears **3×** in the `7611e50d` per-run log but only **1×** in `20ee5822` (attempts 2–3 of the older run failed at `git worktree add`, before pre-warm). | `logs/runs/<id>.log` |
| Run `20ee5822` attempts 2 and 3 failed earlier: `fatal: '…/ingestion' is a missing but already registered worktree; use 'add -f' to override, or 'prune' or 'remove' to clear` (`git worktree add`, exit 128). | `data/pipeline.db`, `step_trajectories.compiler_diagnostics` |
| Run `7611e50d` reached pre-warm on all three attempts. Its stored `compiler_diagnostics` for attempt 1 is **2,028 characters** and contains the full `* What went wrong:` block, `InvalidUserDataException`, both settings-discovery sentences, and `AbstractProjectSpec.selectProject`; **none** of the `TRANSIENT_PATTERNS` keywords appear in that stored text. | `data/pipeline.db`, `step_trajectories.compiler_diagnostics` for `7611e50d` attempt 1 |
| The keyword that flips this failure to transient is **recoverable**, contrary to the earlier "unrecoverable" claim: run `e639ffbb-5ce2-43cd-8033-fd2b8f56c108` (`cmsx-8f92af36`, same settings-discovery error, same rolling log) stored `Transient pre-warm failure: Timed out waiting for finished message from client socket connection from /127.0.0.1:63445 to /127.0.0.1:63759. Discarding connection.` as attempt-1 `compiler_diagnostics` (2,028 chars), immediately above the deterministic Gradle block; the identical text appears as a `stack_trace` at `logs/pipeline-2026-11-23.0.log.gz:25497`. It contains both `timed out` and `connection`, so the broad keyword path is directly observed, not merely hypothesised. For the two runs under repair the matched token is still absent from their own truncated persisted copies. | `data/pipeline.db`, `step_trajectories` for `e639ffbb`; `zgrep -n 'Timed out waiting for finished message' logs/pipeline-2026-11-23.0.log.gz` |
| The key fork between the runs is explained by commits landed in between, notably `e610b0d` ("Make pipeline retry limits configurable", `2026-11-24T03:32:00Z`), which changed many classes under `src/main/kotlin/pipeline/` (including stages and `StageSupport.kt`) and therefore the global `stage_code` digest (§2.2), in addition to `251a6f5`. | `git log`, `git show --stat e610b0d`, `git show --stat 251a6f5` |

### 1.2 Root-cause chain

1. `PipelineOrchestrator.initRunContext` sets `worktreeBase = File(".worktrees/run_$runId")` and `baseCtx.worktreeDir = worktreeBase.resolve("ingestion")` — both **inside the harness Gradle build tree** (`src/main/kotlin/pipeline/PipelineOrchestrator.kt:242,294`).
2. `IngestionStage.execute` materializes that directory with `Git.addWorktree(mirror, ctx.worktreeDir, input.parentHash.hash)` (`IngestionStage.kt:81`), then pre-warms with `BuildMetrics(ctx, buildRunner).compile("pre-warm", ctx.worktreeDir)` (`IngestionStage.kt:114`).
3. `GradleBuildRunner.compile` (`BuildRunner.kt:39-58`) invokes `build.wrapperExecutable` with `:compileJava …` and cwd = worktree via `runGradle` (`230-237`). Gradle searches upward for a settings file, finds `<harness>/settings.gradle.kts`, and rejects the worktree before settings evaluation completes.
4. `prewarm.output` contains the deterministic `InvalidUserDataException`, but `isTransientOutput` (`IngestionStage.kt:253-256`, keyword list at `240-251`) is a substring scan over the entire `--stacktrace` output. It returned `true`. **Observed mechanism:** another run of the same failure shape in the same rolling log (`e639ffbb-…`) carries an incidental Gradle client-socket line — `Timed out waiting for finished message from client socket connection from /127.0.0.1:63445 to /127.0.0.1:63759. Discarding connection.` — directly above the settings-discovery error; it is stored verbatim in that run's attempt-1 `compiler_diagnostics` and at `logs/pipeline-2026-11-23.0.log.gz:25497` (§1.1). Both `timed out` and `connection` are `TRANSIENT_PATTERNS` entries, so an incidental socket aside can flip a deterministic error. For the two runs under repair the matched token is still absent from their own truncated persisted copies (`IngestionStage.kt:127,132,148` use `.take(2000)`; `BuildMetrics.kt` caps `errorMessage`), but calling the token *unrecoverable* is no longer accurate: both it and the deterministic signature are recoverable from other runs in the same artifacts. Track B fixes the precedence, narrows the keyword path, and records the matched signature going forward.
5. The orchestrator's retry loop (`PipelineOrchestrator.kt:485-632`) retries the deterministic failure three times, emits `retry_events`, and finally **throws** `outcome.error` at `626`. `withRunHandling` catches `Throwable` and **rethrows** at `229-233`, so `cleanupCompletedRun` at `143`/`179` is never reached and `finishDiscarded` is never called; `commits.triage_status` stays `pending` (§5.1).
6. In the older run, each attempt re-called `addWorktree` at the same path after a failed pre-warm; at that time `Git.addWorktree` deleted the directory without unregistering it, producing the "missing but already registered worktree" error. Commit `251a6f5` added the primary fix for that shape (§1.1); the remaining lifecycle gaps are in §5.

### 1.3 Verified environment facts relevant to the design options

The wrapper at the repository root is Gradle **9.8.0** (`gradle/wrapper/gradle-wrapper.properties:3`); there is no `harness/` directory, so "harness wrapper" in this document means the root wrapper. Probes were run in disposable directories nested under the harness root and removed afterwards; no source file was modified.

| Probe | Result | Status |
| --- | --- | --- |
| Nested worktree with `build.gradle` + `gradlew`, no settings file, invoked with the root wrapper (Gradle 9.8.0) | Reproduces `not part of the build defined by settings file '…/settings.gradle.kts'`. | Re-verified |
| Same tree isolated under a directory with no ancestor settings file | `./gradlew compileJava --offline --no-daemon --console=plain` succeeds with CMSX's wrapper 8.10.2. | Re-verified at verification time from a detached worktree of parent `6f147fe8…` under a temp dir with no ancestor settings file (the earlier `0602abad` observation still stands) |
| Add a one-line `settings.gradle` (`rootProject.name = "probe"`) **inside** the nested worktree | Build succeeds with Gradle 9.8.0 and CMSX's 8.10.2; rootDir stays the worktree, so `:compileJava` resolves against its `build.gradle`. | Re-verified |
| `./gradlew -c …` / `--settings-file` on the root wrapper (9.8.0) | Option not present (`./gradlew --help` has no `-c`/`--settings-file`/`-u`). | Re-verified |
| `./gradlew -c …` on CMSX 8.10.2 | Option exists but is marked `[deprecated]`; `-u` is not an option. | Prior observation (wrapper not re-probed in this review) |
| CMSX 8.10.2 with `-c ../stub-settings.gradle` (settings file **outside** the worktree) | Reportedly fails with `Task 'compileJava' not found in root project 'probe'` because the settings file's directory becomes rootDir. | Prior observation; could not be re-derived from current artifacts — do not treat as a re-verified fact |
| `-Dorg.gradle.settings.file=<stub path>` on both wrappers | Ignored; the ancestor settings file is still selected. | Prior observation |
| `--no-search-parents` / `-u` on both wrappers | Not a Gradle CLI option. | Re-verified for 9.8.0; prior observation for 8.10.2 |

**Consequence:** the only version-independent, root-dir-preserving fix is a real settings file inside the worktree. Relocating worktrees outside the harness build tree is valid *defense in depth* but not a substitute (§3.2(a)).

---

## 2. Design constraints and invariants

Every fix must preserve the following; they are the acceptance boundaries for all three tracks.

1. **CAS keys never contain absolute worktree paths.** `IngestionStage.computeCacheKey` (`IngestionStage.kt:41-62`) keys on normalized repo identity (`repoIdentity`, `228-238`), commit, parent, build config (`buildConfigSlice`, `StageSupport.kt:35-42`), timeout, retry budget, Java compatibility, and benchmark id; `includeSampleIdentity = !isDeterministic` is `false`. Do not add a `File` or any path-valued field to a cache-key map: `Hashing.encode` encodes absolute paths.
2. **Fingerprint reality (corrected).** `StageCodeFingerprint.forStage` (`CasEngine.kt:238`) uses a stage-relevant slice limited to `pipeline/stages/<Stage>*`, `pipeline/validators/`, `pipeline/runners/`, `pipeline/cas/` (`262-268`). **However**, `computeAll` first hashes *every* `pipeline/**/*.class` into a global `__all__` digest (`240-259`) and folds that digest into *every* stage key (`268`). Therefore edits confined to `util/Git.kt`, `PipelineOrchestrator.kt`, `ProjectConfig.kt`, or `Main.kt` do not change the stage-relevant slice but **still fork every stage's key**; the Track A edit to `runners/BuildRunner.kt` additionally lies inside the stage-relevant slice (`pipeline/runners/`), so it forks both the per-stage slices and the global digest. Practical rule: all three tracks trigger a one-time, global bundle invalidation; existing `.cache/stages` bundles must not be assumed reusable across the change, and §7.3 must verify that no stale bundle is reused. No further "widening" of the fingerprint is needed for this fix. **If a new build flag or config field is ever added, it must be added to `buildConfigSlice` (`StageSupport.kt:35-42`) and `CacheKeySampleIdentityTest.kt:228` must fork on it.** This plan adds no such field.
3. **`restoredCached` must remain path-free.** `IngestionStage.restoreCached` (`193-213`) stores only commit/parent in `worktree_info.json`; `PipelineOrchestrator.restoreIngestionWorktree` (`666-672`, `Git.addWorktree` at `670`) re-materializes the worktree from those hashes.
4. **All worktree consumers must behave identically:** ingestion (`IngestionStage.kt:81`), application/repair/verification (`PipelineOrchestrator.materializeC1`, called at `336,344,365`, defined at `674-679` with `Git.addWorktree` at `678`), CAS-hit ingestion (`restoreIngestionWorktree`, `666-672` with `Git.addWorktree` at `670`), and `InitCommand` pre-warm (`Main.kt:120-127`, a **second ingestion entry point** with a benchmark-scoped, non-UUID path `.worktrees/init/<benchmarkId>`). A helper placed only in `IngestionStage` would leave the other three broken; creating it in `Git.addWorktree` covers initial materialization, but `git clean -fdx` (`ApplicationStage.kt:535`, `RepairStage.kt:567`, `VerificationStage.kt:95`) then deletes the ignored stub before downstream builds. The invariant therefore requires a second, idempotent call at the last responsible moment in `GradleBuildRunner.runGradle` (`BuildRunner.kt:230-237`), which covers every Gradle invocation of all four consumers (including `InitCommand` and the triage sandboxes) without threading a `BuildSection` into the stage reset helpers.
5. **No worktree-generated file may leak into patches.** `Git.stagedDiff`/`Git.changedPaths` run `git add -N -A .` (`Git.kt:235-238,257-264`); `PatchManager.changedPaths` (`src/main/kotlin/pipeline/cas/PatchManager.kt:31`) and `ApplicationStage` (`212-213`) feed that list to `FilesystemGuard`/`AstGuard`. A path matching `settings.gradle` trips `FilesystemGuard` rule 3 → `GuardrailViolationCategory.BUILD_TAMPERING` (`src/main/kotlin/pipeline/validators/FilesystemGuard.kt:~33-38,~101-108`, with the violation at `~104`), **not** the generic `FILE_ADDITION` rule (`~186-190`). The stub must therefore be ignored by Git before any diff is computed (§3.3).
6. **Checker init script compatibility.** `GradleBuildRunner.renderInitScript` (`BuildRunner.kt:225-228`) writes a fixed filename `.pipeline-init` to `worktreeDir.parentFile` and passes an absolute `--init-script` path (`124,177-178`); checker logs also use `worktreeDir.parentFile` (`129`). Any relocated root must keep **per-run** parent directories so concurrent runs do not collide. `allprojects {}` in `src/main/resources/templates/checker.init.gradle` continues to apply to the root project; `:task` qualification is root-name-independent.
7. **`BuildRunner` task invocation shape is stable.** `:compileJava`, `:test`, `:checkerPass`, `--init-script`, `--console=plain`, `--stacktrace`, `--no-watch-fs` must not change (`BuildRunner.kt:45-49,72,124-125`). `GradleBuildRunnerTest` currently pins `:cleanTest`, `:test`, `:compileJava`, `--tests`, and `--init-script` (`GradleBuildRunnerTest.kt:37-128`) — the console/stacktrace/watch flags are code facts, not currently asserted; the new test in §6.1 will pin them. No settings-related CLI flag may be added.
8. **Scratchdir and viewer constraints.** `PIPELINE_SCRATCH_DIR` is the **parent** of the agent cwd: `initRunContext` reads it as `scratchRoot`, creates `scratchBase = scratchRoot.resolve("run_$runId")` (`PipelineOrchestrator.kt:~247-250`), and sets `agentWorkspaceDir = scratchBase` (`~295`). The env dir itself must **not** contain `.git` worktrees. `analysis/viewer.py:897-900` hard-codes `.worktrees/run_<id>/<step>` for source fallback, and `FileOps.DEFAULT_EXCLUDED_DIRS` includes `.worktrees` (`Support.kt:154-158`); any relocation must update both.
9. **Deterministic priority.** `TRANSIENT_PATTERNS`' `"connection"` / `"timed out"` substrings (`IngestionStage.kt:243,245`) can match the incidental Gradle client-socket line observed in §1.1. Explicit deterministic signatures must take priority over any keyword match (including an explicit, narrow socket-timeout signature), and a bounded scan must be used.
10. **Retry-exhaustion leak path.** `stageOrDiscard` throws at `PipelineOrchestrator.kt:626`; `withRunHandling` rethrows at `229-233`; therefore any `finally` must surround `withRunHandling` itself, not merely the later `cleanupCompletedRun` call (§5.3).
11. **Retention is intentional.** Successful and `triage_only` runs remove worktrees; failures, discards, and `--stop-after` runs retain them for debugging (`deviations.md:348-355`, `PipelineOrchestrator.kt:189-190`). Cleanup must be run-scoped and targeted; no blanket `git worktree prune`. Forensic artifacts written under `worktreeBase` — `incomplete_summary.json` (`incompleteResult`, `PipelineOrchestrator.kt:~700`), `.pipeline-init` (`BuildRunner.kt:~227`) and `.pipeline-logs` (`BuildRunner.kt:~129`) — are **removed with `worktreeBase` on successful/`triage_only` outcomes** (`cleanupCompletedRun`, `PipelineOrchestrator.kt:~213`) and survive only for retained (failure/discard/halt/`--stop-after`) outcomes.

---

## 3. Track A — Gradle settings isolation

### 3.1 Problem statement

`IngestionStage` builds inside the harness's Gradle build tree. CMSX `0602abad` has no settings file, so Gradle climbs to `<harness>/settings.gradle.kts` and fails during settings evaluation, before any source compilation. This is a harness layout bug, not a property of the target commit; the same tree compiles when isolated and fails identically when nested (§1.3). It affects every commit with a Gradle wrapper but no settings file — CMSX history from 2024-11-04 to 2025-02-10 and potentially other repos.

### 3.2 Design options and explicit tradeoffs

#### (a) Relocate worktrees outside the harness build tree

Change `worktreeBase` (`PipelineOrchestrator.kt:242`) to a configurable root outside the project (e.g. a new `paths.worktree_root` in `project_config.yaml:33-35`), while keeping the `<root>/run_<id>/<step>` shape.

*Correctness:* a directory with no ancestor settings file makes Gradle stop at the worktree and use default single-project settings. Not hermetic: a scratch root inside another Gradle build reproduces the error, and symlinked paths are not addressed. **It cannot be placed under `PIPELINE_SCRATCH_DIR`**: that env dir is the parent of the agent cwd (`scratchBase = scratchRoot.resolve("run_$runId")` is the cwd) and must not contain `.git` worktrees (§2.8).
*Paths / CAS / cache keys:* absolute paths are not in the key (§2.1), so keys are stable. But path derivations must be rebased: `incompleteResult` (`PipelineOrchestrator.kt:700-721`), `renderInitScript` and checker logs (`BuildRunner.kt:129,226`), `cleanupCompletedRun` deletion (`213,216`), `analysis/viewer.py:900`, and `FileOps.DEFAULT_EXCLUDED_DIRS` (`Support.kt:154-158`). Keep per-run parents so fixed `.pipeline-init`/`.pipeline-logs` names do not collide (§2.6).
*Worktree consumers:* all four read `ctx.worktreeDir`/`worktreeBase`, but `InitCommand` (`Main.kt:120`) and `incompleteResult` use their own paths and must be updated separately.
*Checker/init script:* unaffected if the new parent is writable and run-scoped.
*Tradeoff:* larger blast radius, changes operator-visible layout and inspection tooling, and is insufficient alone. Recommend as **opt-in defense in depth only**, default unchanged, in a later change.

#### (b) Explicit per-worktree settings file via Gradle flags

Pass `-c/--settings-file` or `-u/--no-search-parents` from `GradleBuildRunner` (`BuildRunner.kt:45-49,121-126`).

*Correctness:* not viable. `-u` does not exist in Gradle 8.10.2 or 9.8.0; `-c` exists only in 8.10.2 (deprecated) and is absent in 9.8.0. When present, a settings file outside the worktree becomes the rootDir (§1.3, *prior observation*), and `-Dorg.gradle.settings.file` is ignored. A "flag-only" fix therefore breaks the harness build or is ineffective depending on the target wrapper.
*Paths / CAS / cache keys:* a new build flag would have to enter `buildConfigSlice` (`StageSupport.kt:35-42`) and fork `CacheKeySampleIdentityTest.kt:228` to keep keys honest. Another cost.
*Worktree consumers / init script:* every `GradleBuildRunner` path would change; `--init-script` is orthogonal but argument-order tests change.
*Tradeoff:* rejected. Version-fragile with no benefit over (c).

#### (c) Write a stub settings file into worktrees that lack one (recommended)

After `git worktree add`, if the worktree uses a Gradle wrapper but has neither `settings.gradle` nor `settings.gradle.kts`, write a minimal single-project settings file into the worktree and make Git ignore it via the **common** git dir's `info/exclude`.

*Correctness:* verified with both Gradle versions — ancestor search stops at the worktree, rootDir stays the worktree, `:compileJava` resolves against its `build.gradle`. Repos with a real settings file (including CMSX after `8f92af3`, with `include ':regression'`) are left byte-for-byte untouched.
*Hide-from-Git mechanism (corrected):* a linked worktree's `--git-dir` is `<common>/.git/worktrees/<name>`, but Git redirects `info/exclude` to the common git dir. Controlled experiment: writing `/settings.gradle` into the private dir leaves `?? settings.gradle`, `check-ignore` reports NOT IGNORED, and `git add -N -A .` produces `A settings.gradle`; writing the same pattern into the path returned by `git rev-parse --git-path info/exclude` (the common dir) makes `status` clean and `git add -N -A .` emit no change. **Therefore the helper must use `git rev-parse --git-path info/exclude`, not `File(gitDir, "info/exclude")`.** **Ignored ≠ durable:** the same controlled experiment confirms `git reset --hard` keeps the stub but `git clean -fdxn` reports `Would remove settings.gradle` and `git clean -fdx` deletes it while the worktree stays registered. Because application/repair/verification run `git clean -fdx` before their Gradle builds (`ApplicationStage.kt:535`, `RepairStage.kt:567`, `VerificationStage.kt:95`), a creation-time-only helper is **not sufficient**; §3.3 re-establishes the stub at build time. The pattern is shared by all worktrees of the mirror, but ignore rules affect only *untracked* files: a tracked `settings.gradle` in any other worktree remains visible, and the stub is created only where no settings file exists. `git config --worktree core.excludesFile` is not a drop-in (requires `extensions.worktreeConfig`).
*Paths / CAS / cache keys:* no path enters the key; the stub is not part of any CAS bundle (only commit/parent are). §2.2 still applies globally: this change forks every stage key once.
*Worktree consumers:* creation inside `Git.addWorktree` (`Git.kt:~191-209`) covers ingestion, `materializeC1`, `restoreIngestionWorktree`, `InitCommand`, and the triage sandboxes (`TriageVerifier.kt:~58` and `:~168`) at materialization. **Caveat:** the wrapper name is threaded only through the first four call sites; the two triage calls use the default `"gradlew"`. With the current all-`./gradlew` configs that is harmless, but "all consumers behave identically" for a non-`gradlew` wrapper is true only because re-establishment in `GradleBuildRunner.runGradle` covers every Gradle invocation again after any stage clean (including sandboxes). The creation wrapper name must be passed in from `BuildSection.wrapperExecutable` because `Git.kt` has no `BuildSection` (see §3.3).
*Checker/init script:* unaffected (§2.6).
*Tradeoff:* one ignored, untracked file in affected worktrees; it must be excluded from diffs (proven above) and optionally from agent workspaces (§3.4). The stub must be written only when no real settings file exists; a mistaken overwrite of `include ':regression'` would silently change test fan-out. Covered by §6.1 tests.

### 3.3 Recommended design (concrete)

Implement (c) as the functional fix at **two** call sites — creation in `Git.addWorktree` and re-establishment in `GradleBuildRunner.runGradle` — because the stub is git-ignored and `git clean -fdx` removes it before downstream builds. Optionally add (a) behind a config flag later. Do not implement (b).

**New helper (as a member of `object Git` in `Git.kt`, so the unqualified `run`/`requireOk` below resolve; alternatively a function in `pipeline/util/GradleWorktree.kt` called from both `Git.addWorktree` and `GradleBuildRunner.runGradle`):**

```kotlin
private val SETTINGS_NAMES = listOf("settings.gradle", "settings.gradle.kts")

/**
 * Gradle walks up from the worktree looking for a settings file. Inside the
 * harness build that finds the harness settings and fails at settings
 * evaluation. A stub inside the worktree terminates the search without
 * changing rootDir. It is pipeline-owned, git-ignored, and never patched.
 * [wrapperName] is derived from BuildSection.wrapperExecutable by callers.
 */
internal fun ensureGradleSettingsIsolation(worktree: File, wrapperName: String = "gradlew") {
    val wrapper = File(worktree, wrapperName)
    if (!wrapper.isFile) return                            // non-Gradle target: no-op
    if (SETTINGS_NAMES.any { File(worktree, it).exists() }) return // real settings: never touch

    val stub = File(worktree, "settings.gradle")
    stub.writeText(
        "// Pipeline-owned settings isolation stub; do not edit or commit.\n" +
        "rootProject.name = '${worktree.name}'\n"
    )
    // git redirects info/exclude to the common git dir for linked worktrees.
    // --git-path returns <common>/.git/info/exclude, which is what `git add -N -A`
    // actually consults. The pattern is idempotent and affects untracked files only.
    val exclude = requireOk(
        run(worktree, "rev-parse", "--path-format=absolute", "--git-path", "info/exclude"),
        "git rev-parse --git-path info/exclude"
    ).let(::File)
    exclude.parentFile?.mkdirs()
    val line = "/settings.gradle"
    if (exclude.isFile && exclude.readLines().any { it.trim() == line }) return
    exclude.appendText("\n$line\n")
}
```

**Call sites, ordering, and failure semantics.**

1. *Creation:* inside the same `withWorktreeFileLock` block as `git worktree add`, immediately after `requireOk(result, …)` succeeds (`Git.kt:191-209`), so every materialization caller gets it. The helper runs *after* a successful registration, so it must **not throw**: wrap it in `runCatching { … }.onFailure { log.warn(it) { … } }`. Throwing there would leave a fully registered worktree — the opposite of "no partially-created worktree is left behind".
2. *Re-establishment (required):* at the top of `GradleBuildRunner.runGradle` (`BuildRunner.kt:230-237`), before `Processes.run`, again under `runCatching` + warn. This runs for `compile`, `runTests`, and `runChecker` alike, i.e. after every `git clean -fdx` and immediately before the Gradle invocation that needs the stub:

```kotlin
private suspend fun runGradle(worktreeDir: File, args: List<String>, env: Map<String, String>) =
    concurrency.withPermit { withContext(Dispatchers.IO) {
        runCatching {
            Git.ensureGradleSettingsIsolation(worktreeDir, File(build.wrapperExecutable).name)
        }.onFailure { logger.warn(it) { "Cannot ensure Gradle settings isolation for $worktreeDir" } }
        Processes.run(args, worktreeDir, environment = env, timeoutSeconds = maxOf(60L, config.agent.timeoutMs / 1000L))
    } }
```

`GradleBuildRunner` currently has no logger, so add `private val logger = KotlinLogging.logger {}` alongside its existing fields for the warning above. The helper is a no-op when a real `settings.gradle(.kts)` exists, when the wrapper is absent, or when the ignored stub is already present; the idempotent `info/exclude` append never duplicates the pattern. A missing stub in either call is safely detected by Track B on the next pre-warm. A debug log naming the worktree and the reason is recommended in both paths.

**Wrapper detection.** `GradleBuildRunner` uses `build.wrapperExecutable` (`BuildRunner.kt:~46,~69,~122`; the top-level `BuildSection` in `src/main/kotlin/pipeline/config/ProjectConfig.kt:~168`), which may be `./gradlew` or a subproject-relative path. Add an optional `gradleWrapper: String = "gradlew"` parameter to `Git.addWorktree` and derive the name only at call sites where a build/source is actually in scope:

* `IngestionStage.execute` (`IngestionStage.kt:~81`): `File(ctx.build.wrapperExecutable).name` — `RunContext.build` is in scope; `IngestionInput` has no `build` field.
* `PipelineOrchestrator.materializeC1` (`Git.addWorktree` at `~678`): `File(entry.build.wrapperExecutable).name` — `BenchmarkEntry.build` is in scope (`Domain.kt:~374`).
* `PipelineOrchestrator.restoreIngestionWorktree` (`Git.addWorktree` at `~670`): **neither `ctx`, `entry`, nor a `build` property is in scope** (`PipelineOrchestrator`'s constructor is at `~50-70`), and `IngestionInput` has no `build`; therefore `File(ctx.build.wrapperExecutable).name` and `File(build.wrapperExecutable).name` do **not** compile here. Add a `build: BuildSection` parameter to the helper and pass `baseCtx.build` from its call site in `stageOrDiscard` (`PipelineOrchestrator.kt:~451`), where that value is in scope.
* `InitCommand` (`Main.kt:~122`): `File(entry.build.wrapperExecutable).name`.
* `TriageVerifier` calls `Git.addWorktree` for `c1Sandbox` (`~58`) and `cSandbox` (`~168`) without this argument, so sandboxes use the default `"gradlew"` at creation; only the `runGradle` re-establishment covers them when the wrapper is named differently.

`Git.kt` has no access to `BuildSection`, so this cross-layer limitation is handled by parameter passing rather than a hard-coded `gradlew` check. **Additionally**, because the stub is git-ignored and `git clean -fdx` deletes ignored files, the same idempotent helper must be called at the last responsible moment inside `GradleBuildRunner.runGradle` (`BuildRunner.kt:~230-237`), where `build.wrapperExecutable` is already in scope; see §3.3. A wrapper path that is not a file relative to the worktree root — including a subproject-relative path such as `sub/gradlew`, whose basename is `gradlew` and for which `File(worktree, "gradlew")` does not exist — is a **documented no-op at both call sites** (§8); no stub is synthesized in the subproject directory. All current configs use `./gradlew`, so the basename resolves at the worktree root and this limitation is dormant.

**`PipelineOrchestrator` is changed by Track A** (it has no `build` property of its own): `materializeC1` passes `File(entry.build.wrapperExecutable).name` at its `Git.addWorktree` call (`~678`), and `restoreIngestionWorktree` gains a `build: BuildSection` parameter so it can pass `File(build.wrapperExecutable).name` at `~670`, with `baseCtx.build` supplied from `stageOrDiscard` (`~451`). No Track-A helper logic lives in `PipelineOrchestrator`. `GradleBuildRunner` changes by (1) an `import mu.KotlinLogging` plus a `private val logger = KotlinLogging.logger {}` field — needed by the `logger.warn` in the sketch above and absent from the class today (`BuildRunner.kt:~1-37`) — and (2) one guarded helper call in `runGradle`; **no new CLI flags**, so §2.7 invariants and `GradleBuildRunnerTest` argument pins are unaffected.

**Optional defense-in-depth (a):** add `paths.worktree_root` (default `.worktrees`) to `project_config.yaml:33-35` / `ProjectConfig`, use it at `PipelineOrchestrator.kt:242,700-721`, and update `InitCommand` (`Main.kt:120`) and `analysis/viewer.py:900` together. Never put this path in a cache key (§2.1). Keep agent workspaces at `247-250`.

### 3.4 Interaction effects of Track A

* **With Track B:** once A works, this settings signature should disappear from pre-warm. B remains necessary as a safety net (a different ancestor layout, a malformed target settings file) and must classify it deterministically, not retry it.
* **With Track C:** the stub lives inside the worktree and is removed with it; `pruneStaleWorktreeEntry` (`Git.kt:79-92`) only scans the mirror's admin dirs and is unaffected. Track C's registration-only cleanup retains the stub on disk for failed runs, where it remains git-ignored.
* **With CAS:** no bundle schema or key-slice change; the global one-time `stage_code` fork of §2.2 applies. Compare keys *within* the fixed build, not against the two failed-run keys.
* **With agent stages:** the stub is already hidden from Git patches. `FileOps.mirrorTreeInto` walks the filesystem (`Support.kt:247-264`), so on any path where the stub is present it would be copied into agent workspaces (stage resets often remove it first, but `GradleBuildRunner` can re-create it before a later mirror). Add the sentinel to **both** `ApplicationStage.MIRROR_EXCLUDES` (`ApplicationStage.kt:511`) and `RepairStage.MIRROR_EXCLUDES` (`RepairStage.kt:510`) via one shared constant, rather than only the application set. Tradeoff: those sets are name-based, so adding `settings.gradle` hides real settings files from agent workspaces too; agents only edit source, so this is acceptable, and the tradeoff is documented rather than hidden. Do not exclude `gradle.properties` or `build.gradle`.

---

## 4. Track B — deterministic failure classification

### 4.1 Problem statement

`isTransientOutput` (`IngestionStage.kt:253-256`) is `TRANSIENT_PATTERNS.any { it in output.lowercase() }` (`240-251`) over the entire untruncated Gradle output, including `--stacktrace` frames. An incidental `Timed out waiting for finished message from client socket connection from /127.0.0.1:… Discarding connection.` line (observed in `e639ffbb`, §1.1) matches both `connection` and `timed out` and can flip a deterministic settings error into `TransientFailure`, causing three full attempts, `retry_events`, and a commit row stuck at `pending`. The current default is "unknown → `Discard`" (`125-150`); the defect is that the positive transient test is too broad, has no precedence rule for explicit deterministic signatures, and does not record which token matched. No `SocketTimeoutException` or literal `Connection timed out` string appears in the logs; the rule below names the observed daemon message, not an invented signature.

### 4.2 Options and tradeoffs

| Option | Pros | Cons | Verdict |
| --- | --- | --- | --- |
| B1: remove the matching keyword(s) from `TRANSIENT_PATTERNS` | Tiny diff | Whack-a-mole; loses genuine network detection when a stack frame contains the keyword. | Reject |
| B2: classify on `exitCode`/`timedOut` only | Simple, no string matching | Gradle exits 1 for both dependency-download failures and configuration errors. | Reject |
| B3: ordered classifier with explicit deterministic signatures first, narrow network signatures second, deterministic default; bounded scan; return and persist the matched signature | Correct precedence, preserves genuine retries, auditable | Moderate code + tests; needs a small result type and a DB-visible reason string. | **Recommend** |
| B4: push classification into `GradleBuildRunner` and add a field to `BuildResult` | Keeps parsing next to the process | Changes a `ports` interface and every fake runner; `BuildResult` (`Ports.kt:102`) is a runtime result, not a cache-key input, so adding a field there does **not** itself require a `buildConfigSlice` change — that claimed rationale is dropped. Larger blast radius than warranted. | Defer / non-goal |

### 4.3 Recommended design

Add an internal classifier next to `IngestionStage.isTransientOutput` (make it `internal` for direct unit testing) returning **both** the class and the winning marker so the "record the matched signature" requirement is satisfied without duplicating match logic:

```kotlin
internal enum class PrewarmFailureClass {
    DETERMINISTIC_BUILD_CONFIG,   // settings discovery / Gradle configuration error
    DETERMINISTIC_COMPILE,        // target source/tree does not compile
    TRANSIENT_NETWORK,            // dependency resolution / download / host / timeout
}

internal data class PrewarmFailure(val kind: PrewarmFailureClass, val signature: String)

internal fun classifyPrewarmFailure(result: BuildResult, output: String = result.output): PrewarmFailure
```

**Evaluation order (first match wins, bounded to the first 8 KiB of `output`):**

1. `result.timedOut` → `TRANSIENT_NETWORK`, signature `"timedOut"` (keep first; `IngestionStage.kt:126-128`).
2. Explicit deterministic **configuration** markers → `DETERMINISTIC_BUILD_CONFIG`:
   - `is not part of the build defined by settings file`
   - `must have its own settings file`
   - `Settings file '…' does not exist`, `Could not create service of type`
   - `org.gradle.api.InvalidUserDataException` **only when paired with** one of the settings-discovery strings above (the bare exception is Gradle's generic user-input error — bad task names, invalid `--tests` filters — and must not discard a valid commit).
3. Explicit deterministic **compile** markers (`error: cannot find symbol`, `Compilation failed`, `compileJava FAILED`, `unsupported class file major version`) → `DETERMINISTIC_COMPILE`.
4. Narrow **network** markers (`Could not resolve all files for configuration`, `Could not download`, `Could not get resource`, `Connection refused`, `Connection reset`, `UnknownHostException`, `Network is unreachable`, `Read timed out`, `temporary failure`) → `TRANSIENT_NETWORK`. Add the **actually observed** Gradle client-socket timeout as an explicit signature: `Timed out waiting for finished message from client socket connection` (§1.1; also matched by its trailing `Discarding connection.`). Preserve genuine network/timeout retries: this class still retries whenever no rule-2/3 marker is present. Retain the old `TRANSIENT_PATTERNS` list as a demoted fallback behind rules 2–3 with `connection` **removed** from the fallback entirely — the plan's earlier "do not match bare `connection` on its own" is made unambiguous by deleting it, while the specific socket signature above stays.
5. Otherwise → deterministic (`DETERMINISTIC_COMPILE`, fail closed).

Key rule: **any deterministic marker in the bounded prefix overrides every network keyword**, including when both appear. This is what prevents a stack-trace keyword from flipping the verdict, and it resolves the `"connection"` substring hazard of §2.9.

**Decision table and DB effects**

| Class | `StageResult` | `commits` row | Orchestrator effect |
| --- | --- | --- | --- |
| `DETERMINISTIC_BUILD_CONFIG` | `Discard(BUILD_BROKEN_UNPATCHED)` with `details` prefixed `[class=DETERMINISTIC_BUILD_CONFIG signature="…"]` and the text `Gradle configuration failure`. **No `updateCommit` discard-metadata write** — a harness/configuration error is not a property of the commit. | Remains `pending` (no false poison), `discard_reason=NULL`; the signature is visible in `step_trajectories.compiler_diagnostics` and the log. | One step row, no `retry_events`; `finishDiscarded` (`PipelineOrchestrator.kt:384-387`) marks the run `failed`. |
| `DETERMINISTIC_COMPILE` | `Discard(BUILD_BROKEN_UNPATCHED)` (identical to current `IngestionStage.kt:137-149`) | `triage_status='discarded_build_broken'`, `discard_reason='build_broken_unpatched'`, `compiler_error_log=output.take(8000)`. | One step row, no `retry_events`, `finishDiscarded`. |
| `TRANSIENT_NETWORK` | `TransientFailure` (`126-135`) | Row remains `pending` from `103-110`; no discard metadata written. | Up to `config.stage.attempts` `step_trajectories` + `retry_events`; on exhaustion `stageOrDiscard` throws (`626`) and `withRunHandling` rethrows (`229-233`). Track C's `finally` still cleans registrations. |

**Clearing stale metadata.** `SQLiteDatabaseManager.updateCommit` clears `discard_reason`/`compiler_error_log` **only** when `triageStatus == "verified"` (`src/main/kotlin/pipeline/db/SQLiteDatabaseManager.kt:~418-463`, condition at `~429`). Because each fresh ingestion writes `pending` (`IngestionStage.kt:103-110`), a commit once discarded as `build_broken_unpatched` can stay poisoned across retries. Change the condition at `429` to clear for `triageStatus in {"pending", "verified"}`; this is a one-line code change with **no schema migration**, and it makes every ingestion start remove stale discard metadata. Combined with not writing metadata for config errors, this closes the "permanently poisoned row with no clearing path" defect. `DiscardReason.BUILD_BROKEN_UNPATCHED.dbTriageStatus` is `null` (`Domain.kt:149,153`) and the code hard-codes `"discarded_build_broken"` (`IngestionStage.kt:141`); keep that literal (changing the enum would alter existing row semantics) and add a brief comment.

**Auditing the matched signature.** Prefix both `details` and `compilerDiagnostics` with `[class=<CLASS> signature="<marker>"]` (e.g. `[class=TRANSIENT_NETWORK signature="Read timed out"]`). The `signature` value comes directly from `PrewarmFailure.signature`, so no matching logic is duplicated. This changes no CAS key. An optional `failure_class` column on `step_trajectories` is a schema migration and remains out of scope; the string prefix is sufficient.

**Cached-discard side effects.** `stageOrDiscard`'s cached-discard branch (`PipelineOrchestrator.kt:427-444`) records a step row but **skips the stage's DB side effects** (e.g. `commits.triage_status` would stay `pending` on a cache hit). Ingestion currently publishes **no** discard bundle (`IngestionStage.kt:146-149` passes no `artifactsManifest`/`bundleDir`), so this branch cannot fire for ingestion today. Decision: **do not publish ingestion discard bundles** in this fix; add a regression test asserting that. If discard publication is later enabled, `stageOrDiscard:427-444` must first replay the stage's `updateCommit` side effects.

### 4.4 Files / functions to change

* `src/main/kotlin/pipeline/stages/IngestionStage.kt`: add `classifyPrewarmFailure` / `PrewarmFailure`; rewrite the `if (!prewarm.success)` block (`125-150`) as a `when`; keep `isTransientOutput` as a thin deprecated wrapper if any test still calls it.
* `src/main/kotlin/pipeline/db/SQLiteDatabaseManager.kt`: widen the metadata-clearing condition in `updateCommit` (`~418-463`, condition at `~429`).
* `src/main/kotlin/pipeline/stages/Domain.kt`: optionally colocate the enum with `StageResult` (`297-317`) / `DiscardReason` (`149-160`) if shared; otherwise keep it in `IngestionStage.kt`.
* `src/test/kotlin/pipeline/stages/IngestionStageClassificationTest.kt` (new): fixtures in §6.1.
* `src/test/kotlin/pipeline/db/IngestionDiscardPersistenceTest.kt` (new): DB effects in the table above.

### 4.5 Interaction effects of Track B

* **With Track A:** A should make the settings signature unreachable; B's settings branch fires only for residual configuration errors and must not be relied on as the fix.
* **With Track C:** every deterministic discard calls `finishDiscarded`, which sets `discarded=true`; `cleanupCompletedRun` returns early for such outcomes (`PipelineOrchestrator.kt:189`), so C is a prerequisite for "no leaked worktrees after failed runs".
* **With CAS:** no ingestion discard bundle is published; transient failures are never cached. The global one-time key fork of §2.2 applies to all stages.
* **With genuine network retries:** preserved by rule 1 (`timedOut`) and rule 4; §6.1 pins a `Read timed out` fixture that must produce `will_retry=1,1,0`.

---

## 5. Track C — worktree lifecycle on failed runs

### 5.1 Problem statement

`Git.addWorktree` is idempotent for stale registrations (`Git.kt:100-108,191-209`) and `Git.removeWorktree` unregisters even when the directory is gone (`211-223`); commit `251a6f5` added those fixes after run `20ee5822`. Three gaps remain:

1. **Terminal cleanup is success-only.** `cleanupCompletedRun` returns early for `haltMessage != null || discarded || stoppedAfter != null` and for `VERIFICATION_MISSING` (`PipelineOrchestrator.kt:~189-190`). Discarded, halted, and `--stop-after` runs keep **only the worktrees they actually materialized** (e.g. a `--stop-after ingestion` run registers one run worktree, plus triage sandboxes if triage ran): the four-name loop at `~197-212` attempts all four paths but does not create registrations for stages that never ran.
2. **Throw path skips cleanup entirely.** `stageOrDiscard` throws on the last transient attempt (`626`); `withRunHandling` rethrows (`229-233`), so `cleanupCompletedRun` at `143`/`179` is never reached. This is the exact shape of run `7611e50d`. Wrapping only the `cleanupCompletedRun` call in `runCatching` does **nothing** for this path.
3. **Force usage is silent.** The `--force` fallback (`Git.kt:200-205`) is safe by construction (only when the destination is missing *and* registered at that exact path) but emits no signal.

The "ingestion430" incident shape is already covered at Git level (`GitWorktreeLifecycleTest.kt:82-106`): an admin dir renamed to `ingestion430` whose `gitdir` still points at the deleted destination. `pruneStaleWorktreeEntry` (`Git.kt:79-92`) finds it by scanning admin dirs and comparing resolved `gitdir` targets, independently of the admin dir name.

### 5.2 Options and tradeoffs

| Option | Pros | Cons | Verdict |
| --- | --- | --- | --- |
| C1: rely on the current `addWorktree` cleanup only | No change | Leaves registrations after discard/halt/stop/exhausted-retry; conflicts with "no leaked worktrees after failed runs". | Reject |
| C2: blanket `git worktree prune` at run start | Simple | `git worktree prune` removes registrations whose worktree directory is gone — including **another concurrent run's stale-but-live registration** on a shared mirror (`triage.jobs` bounds concurrent runners; default 1, no upper bound configured); violates isolation. | Reject |
| C3: run-scoped `finally` cleanup around `withRunHandling` + registration-only unregistration + single targeted prune + observable force | Bounded to this run's four paths; preserves retention; closes the throw path | Needs careful placement so cleanup never masks the original verdict; needs a new registration-only primitive. | **Recommend** |

### 5.3 Recommended design

1. **Wrap `withRunHandling` itself in `try/finally`.** In `runSingleSample` (`130-145`) and `runSingleSampleCrawler` (`147-181`):

```kotlin
// Shared mirror resolver; the existing resolution at PipelineOrchestrator.kt:192-195
// is folded into this helper so cleanup and the finally arm agree.
private fun resolveRunMirror(entry: BenchmarkEntry, resolvedMirror: File? = null): File? =
    resolvedMirror ?: run {
        val name = File(entry.repoUrl).name.removeSuffix(".git")
        Git.mirrorPath(config.paths.evalRepos(), name).takeIf { it.exists() }
    }

val (runId, worktreeBase, baseCtx) = initRunContext(entry, sampleSeed /* , batchId */)
try {
    val outcome = withRunHandling(runId) { /* existing body, unchanged */ }
    cleanupCompletedRun(outcome, entry, worktreeBase /* , mirror */)
    return outcome
} finally {
    // Runs on success, discard, halt, --stop-after, AND on the rethrow from
    // withRunHandling after transient-retry exhaustion. Never throws.
    // runSingleSampleCrawler passes its `mirror` parameter here; runSingleSample
    // passes nothing and uses the resolver above. There is no mirrorFor(entry)
    // function in the codebase — do not invent one.
    unregisterRetainedRunWorktrees(runId, worktreeBase, resolveRunMirror(entry /* , mirror */))
}
```

`unregisterRetainedRunWorktrees` is idempotent (the underlying `unregisterWorktree` returns `null` when nothing is registered), so the success path that already unregisters in `cleanupCompletedRun` is a harmless no-op here. It must swallow its own errors with `runCatching` + `logger.warn` and must never change the returned `PipelineRunOutcome` or replace the rethrown exception.

2. **Preserve worktree files for retained runs.** `Git.removeWorktree` (`Git.kt:211-223`) deletes the worktree directory; using it in the `finally` would violate the retention policy (§2.11). Add `Git.unregisterWorktreeOnly(repo, destination)`: verify a registered admin entry whose `gitdir` resolves to `destination/.git`, remove that admin entry (reusing `pruneStaleWorktreeEntry`, `Git.kt:79-92`), and delete the `destination/.git` pointer so the directory becomes a plain checkout. All other files, `incomplete_summary.json` (`PipelineOrchestrator.kt:700-721`), and parent-level `.pipeline-init`/`.pipeline-logs` stay intact. Success paths continue to use `Git.removeWorktree` for each materialized run worktree plus `RuntimeCleanup.deleteTree(worktreeBase)` (`PipelineOrchestrator.kt:~213`) exactly as today; the **separate** delete at `~216` removes the agent scratch directory (`scratchRoot.resolve("run_<id>")`), not a worktree. No global prune.

3. **Refactor, do not duplicate, the existing loop.** Extract the four-name registration loop currently at `PipelineOrchestrator.kt:196-212` into one helper (e.g. `forRunWorktrees(worktreeBase) { worktree -> … }`), replacing the inline mirror resolution at `192-195` with `resolveRunMirror` from item 1, and call it from both `cleanupCompletedRun` (success path, plus tree deletion) and `unregisterRetainedRunWorktrees` (retained paths). Do **not** add a second copy of the loop under a new name.

4. **One targeted prune mechanism.** Keep `pruneStaleWorktreeEntry` (`Git.kt:79-92`) as the only path-based fallback: it scans admin dirs and compares resolved `gitdir` targets, which already covers the renamed-admin / intact-pointer "ingestion430" shape. **Drop the proposed porcelain-based "second pass"**: controlled experiment shows that when a `gitdir` pointer is rewritten to a different location, `git worktree list --porcelain` reports *that* location (`worktree …/elsewhere`, marked `prunable …`) and therefore cannot be matched against `destination`; when the pointer is intact and only the admin dir is renamed, the existing scan already finds it. Explicit expected outcome for a genuinely redirected pointer: **leave the entry registered, log a warning naming both paths, and never delete an entry that points elsewhere** (deleting it could remove another run's worktree). **Implementation site for that warning:** `pruneStaleWorktreeEntry` (`Git.kt:~79-92`) is the only **production** code that reads each admin entry's `gitdir` target (the test helper `adminEntryFor` in `GitWorktreeLifecycleTest.kt:~137-140` also reads it directly), so add `import mu.KotlinLogging` and a `private val logger = KotlinLogging.logger {}` field to `object Git` (none exists today, `Git.kt:~1-19`) and emit a `logger.warn` there for any admin entry whose resolved `gitdir` target is not the requested destination, naming both the resolved target and the expected `destination`; leave such an entry registered. **Lock scope:** `pruneStaleWorktreeEntry` takes no lock itself; it runs under `withWorktreeFileLock` (`Git.kt:~49-62`) only when reached from `addWorktree` (via `unregisterWorktree`) or `removeWorktree`, and the lifecycle test calls it directly without a lock. The proposed `unregisterWorktreeOnly` (§5.3 item 2) must acquire that lock itself if it reuses this helper. The warning is observability only — a concurrent run's legitimate worktree may also warn, which is acceptable because nothing is deleted. Do not add a porcelain pass to production code (`git worktree list --porcelain` is used only as the test assertion below). Add a test for this outcome at Git level. Optionally have `pruneStaleWorktreeEntry` return a count for observability; no behavior change.

5. **Make force observable.** When the fallback at `Git.kt:200-205` fires, emit `logger.warn` including the destination path so recurring leaks are spotted. The cross-process lock `withWorktreeFileLock` (`Git.kt:49-62`, keyed on the common git dir, with `GitWorktreeLockTest.kt` as regression) stays unchanged.

6. **Triage sandboxes are stage-owned and intentionally excluded from the run helper.** `TriageVerifier.verify()` registers `triage_<runId>/c1` (`TriageVerifier.kt:~58`) and `triage_<runId>/c` (`~168`, both under `worktreeBase`) and unregisters both in a `finally` (`~251-255`) that belongs to the `try` opened at `~66` **inside a single `verify()` invocation** — not to the orchestrator's retry loop (`PipelineOrchestrator.kt:~485-632`), and not around halt/`--stop-after`. Transient-retry exhaustion throws from `stageOrDiscard` (`~626`) *after* the last `verify()` returned, so this per-attempt `finally` has already run. Halt and `--stop-after` are orchestrator concepts and do not appear in `TriageVerifier`. **Exception:** the `c1Sandbox` `Git.addWorktree` at `~58` is outside that `try`; a failure there is caught at `~59-64` and returns a discard without executing the `finally`, so a partially registered sandbox would not be seen by the run helper. To make cleanup observable rather than assumed, change the two silent `runCatching { Git.removeWorktree(...) }` calls at `TriageVerifier.kt:~252-253` to `onFailure { log.warn(it) { … } }` — the logger field is **`log`** (`TriageVerifier.kt:~29`), not `logger`. A genuine removal failure is otherwise swallowed; the next `Git.addWorktree` at the same path self-heals via `Git.addWorktree` (`Git.kt:~196`). The `ingestion430` admin-dir shape is already covered by `pruneStaleWorktreeEntry` (`Git.kt:~79-92`, test at `GitWorktreeLifecycleTest.kt:~82-106`).

### 5.4 Files / functions to change

* `src/main/kotlin/pipeline/PipelineOrchestrator.kt`: `runSingleSample` (`130-145`), `runSingleSampleCrawler` (`147-181`), `cleanupCompletedRun` (`183-218`), new `resolveRunMirror`, extracted loop helper, new `unregisterRetainedRunWorktrees`, `finishDiscarded` (`384-387`) call sites (no direct change expected).
* `src/main/kotlin/pipeline/util/Git.kt`: new `unregisterWorktreeOnly`, `pruneStaleWorktreeEntry` (`79-92`), `addWorktree` (`191-209`), optional `unregisterWorktree` (`100-108`); add `import mu.KotlinLogging` plus a `private val logger = KotlinLogging.logger {}` field (none today) for the redirected-`gitdir` warning emitted from `pruneStaleWorktreeEntry` (§5.3 point 4).
* `src/main/kotlin/pipeline/stages/TriageVerifier.kt`: log the swallowed sandbox-removal failures at `~252-253` with `log.warn` (item 6); no registration-path change.
* `src/test/kotlin/pipeline/util/GitWorktreeLifecycleTest.kt`: extend existing tests (§6.2).
* `src/test/kotlin/pipeline/PipelineOrchestratorWorktreeCleanupTest.kt` (new): orchestrator-level throw-path test (§6.2).
* `src/test/kotlin/pipeline/util/GitWorktreeLockTest.kt`: keep as-is; run as regression.

### 5.5 Interaction effects of Track C

* **With Track A:** the stub lives inside the worktree and remains git-ignored on retained runs; no change to prune logic. If option (a) is ever adopted, C's path list must be rebased, which is why C lands before any relocation.
* **With Track B:** B's new deterministic discard increases the number of retained runs; C makes their registrations clean while keeping files.
* **With CAS:** cleanup is orthogonal; bundles, keys, and retained summaries are outside CAS.

---

## 6. Test plan

### 6.1 Unit tests

| New/extended file | Tests to add | Key fixtures |
| --- | --- | --- |
| `src/test/kotlin/pipeline/stages/IngestionStageClassificationTest.kt` (new) | `settings error is DETERMINISTIC_BUILD_CONFIG`; `"must have its own settings file" is DETERMINISTIC_BUILD_CONFIG`; bare `InvalidUserDataException` is **not** treated as config error; `compile error stays DETERMINISTIC_COMPILE`; `network signatures stay TRANSIENT_NETWORK`; **`observed client-socket timeout without a config marker is TRANSIENT_NETWORK`**; **`observed client-socket timeout plus a settings marker is DETERMINISTIC_BUILD_CONFIG`**; `timedOut wins without a keyword`; `deterministic marker outranks a stray "connection" keyword`; `unknown output is deterministic`; `signature string is returned and prefixed into details`. | Verbatim `* What went wrong:` block from `logs/pipeline-2026-11-23.0.log.gz` (raw Kotlin string, `<harness>` placeholder); verbatim first line of `e639ffbb` attempt 1 from `step_trajectories`/gz line 25497 (`Timed out waiting for finished message from client socket connection from /127.0.0.1:… Discarding connection.`) and the same line prefixed to the settings block; `Could not resolve all files for configuration ':compileClasspath'`; `Read timed out`; `Connection refused`; `error: cannot find symbol`. Fake `BuildRunner` pattern: `BuildMetricsTest.kt:37-49` (`private class Runner : BuildRunner` with `var compileResult`) or `ApplicationDiscardedAttemptTest.kt:91-94` (`FailingCompileBuildRunner`). **`GradleBuildRunnerTest.kt:94-128` is a fake `gradlew` bash script, not a fake `BuildRunner`.** |
| `src/test/kotlin/pipeline/stages/IngestionSettingsIsolationTest.kt` (new) | `stub is created only when the configured wrapper exists and no settings file exists`; `existing settings.gradle / settings.gradle.kts are byte-for-byte untouched`; `stub is hidden from Git.changedPaths and Git.stagedDiff`; `non-Gradle worktree is untouched`; `exclude append is idempotent`; `helper invoked twice does not duplicate the pattern`; `failure to create stub does not leave a registered-but-throwing worktree`; **`git clean -fdx deletes the ignored stub, and calling the helper again re-creates it and leaves Git.changedPaths empty`**. | Temp git repo + mirror fixture copied from `GitWorktreeLifecycleTest.mirrorWithCommit` (`GitWorktreeLifecycleTest.kt:15-29`), with wrapper, `build.gradle`, one Java file committed. Assert `Git.changedPaths(worktree).isEmpty()` (`Git.kt:257-264`). Use a wrapper name other than `gradlew` in one case to cover `BuildSection.wrapperExecutable`. |
| `src/test/kotlin/pipeline/cas/CacheKeySampleIdentityTest.kt` (extend) | `ingestion key identical for two worktreeDir values and with/without a settings stub`; existing `ingestion key ignores sample identity` (`CacheKeySampleIdentityTest.kt:173-181`) stays green. | `context()` is at `CacheKeySampleIdentityTest.kt:~64-82` (the adjacent `~84-104` is `noopRunner`, not part of `context()`); it has **no** `worktreeDir` parameter, so use `context(...).copy(worktreeDir = File(tmpA))` rather than inventing a parameter. Do not add a config-slice field. |
| `src/test/kotlin/pipeline/runners/GradleBuildRunnerTest.kt` (extend) | `no settings-related CLI flag is added`; `init script path remains absolute and outside the worktree`; pin `--console=plain`, `--stacktrace`, `--no-watch-fs`, `:checkerPass` (currently unpinned); **`after git clean -fdx removes the stub, compile / runTests / runChecker each re-create it before invoking the wrapper`** (this is the blocker test). | Use `FakeGradle.args(dir)` as in `37-85` for the argument assertions; assert `-c`, `-u`, `--settings-file`, `--no-search-parents` absent. **The re-creation (blocker) test needs a real Git repo fixture, not `tempDir()`/`FakeGradle.install()`**: that helper (`GradleBuildRunnerTest.kt:29-32,226-230`) installs a fake `gradlew` into a plain `Files.createTempDirectory`, which has no `.git`, so `git clean -fdx` and `git check-ignore -q settings.gradle` fail there. Build a Git repo fixture instead — `git init` plus a commit of `build.gradle`/wrapper/one Java file (or mirror-clone the `GitWorktreeLifecycleTest.mirrorWithCommit` fixture, `GitWorktreeLifecycleTest.kt:15-29`) — install `FakeGradle` into that worktree, and have the fake wrapper assert `settings.gradle` exists and is ignored (`git check-ignore -q settings.gradle`) in its cwd; then delete the stub with `git clean -fdx` and invoke `compile`/`runTests`/`runChecker` again, asserting each re-creates the stub before invoking the wrapper. |
| `src/test/kotlin/pipeline/db/IngestionDiscardPersistenceTest.kt` (new) | `compile discard writes triage_status/discard_reason/compiler_error_log`; `config error leaves pending and writes no discard metadata`; `transient failure leaves pending and records retry_events`; `a pending update clears stale discard metadata`. | Temp SQLite via existing DB test helpers; assert fields exactly as §4.3. |
| `src/test/kotlin/pipeline/IngestionRetryTest.kt` (new) | `transient pre-warm retries exactly stage.attempts times with will_retry=1,1,0`; `config error yields exactly one attempt and no retry_events`. | Fake `BuildRunner` (`BuildMetricsTest.kt:37-49`) plus a real mirror and a `RunContext`; the DB-stub pattern is `CacheKeySampleIdentityTest.noopDatabase` at `~325-342` (not `context()` at `~64-82`); for orchestrator-level retry assertions add a fake `PipelineStage` and a fake `DatabasePort` — a fake runner alone is insufficient at that level. |

```bash
cd "/Users/rohengiralt/Documents/Code/School/CS 6158/llm-type-annotation-synthesis"
./gradlew test --tests 'pipeline.stages.IngestionStageClassificationTest' \
               --tests 'pipeline.stages.IngestionSettingsIsolationTest' \
               --tests 'pipeline.cas.CacheKeySampleIdentityTest' \
               --tests 'pipeline.runners.GradleBuildRunnerTest' \
               --tests 'pipeline.db.IngestionDiscardPersistenceTest' \
               --tests 'pipeline.IngestionRetryTest'
```

### 6.2 Worktree lifecycle tests

Extend `src/test/kotlin/pipeline/util/GitWorktreeLifecycleTest.kt`:

* Keep all existing tests, especially `stale registration with a mismatched admin directory name does not block re-add` (`82-106`, the `ingestion430` shape) and `targeted prune removes only the admin entry for the stale destination` (`109-135`).
* Add `re-add after a failed stage attempt is idempotent`: `addWorktree`, simulate a failed pre-warm by throwing, call `addWorktree` at the same path again, assert one registration and correct `HEAD`.
* Add `unregisterWorktreeOnly clears registration but keeps files`: assert the worktree directory and a sentinel file remain while `registeredPaths` loses the path.
* Add `prune leaves an entry whose gitdir pointer was rewritten elsewhere`: expected outcome is that the entry remains, is reported `prunable` by porcelain, no unrelated admin dir is deleted, and a warning naming both the resolved target and the expected destination is logged by `pruneStaleWorktreeEntry` (§5.3 point 4).
* Add `no prunable entries remain after a simulated failed run`: `git worktree list --porcelain` contains no `prunable` lines for this run's four **destination paths with intact `gitdir` pointers** (extend `registeredPaths`, `31-35`, or add a helper). Do not assert zero `prunable` lines globally: the deliberately redirected-pointer entry of §5.3 point 4 is intentionally left registered and reported `prunable` under its redirected path; the companion test above pins that exception.

New `src/test/kotlin/pipeline/PipelineOrchestratorWorktreeCleanupTest.kt`:

* `transient-retry exhaustion cleanup`: fake `PipelineStage<IngestionInput, IngestionWorktree>` returns `TransientFailure` on every attempt (runner-free), `config.stage.attempts=3`; assert the orchestrator throws, `finishRun(failed)` was called, and **the worktrees the run actually materialized** are unregistered while their files remain (ingestion alone registers one run worktree in this path; the four-name loop merely attempts all four — §5.1). This is the `7611e50d` path that a Git-level test cannot cover.
* `discard cleanup`: fake stage returns `Discard`; assert `discarded=true` outcome, registrations cleared, `incomplete_summary.json` retained.

```bash
./gradlew test --tests 'pipeline.util.GitWorktreeLifecycleTest' \
               --tests 'pipeline.util.GitWorktreeLockTest' \
               --tests 'pipeline.util.RuntimeCleanupTest' \
               --tests 'pipeline.PipelineOrchestratorWorktreeCleanupTest'
```

### 6.3 Integration / hermetic reproduction tests

New `src/test/kotlin/pipeline/integration/IngestionSettingsReproductionTest.kt`:

1. **Deterministic settings-shape regression for `0602abad` (default-on).** If the pinned CMSX checkout/mirror (`eval-repos/cmsx` or `eval-repos/cmsx.git`) is present, mirror-clone it and materialize **`0602abad` itself** with `Git.addWorktree`; assert from the real object store that `settings.gradle`/`settings.gradle.kts` are absent and `build.gradle`/`gradlew` are present for both `0602abad` and its parent `6f147fe8`. Then place the tree under a parent with a `settings.gradle.kts`. **Producing the `before` state:** once Track A lands, `Git.addWorktree` writes the ignored stub at materialization, so a freshly materialized tree can no longer show the pre-fix failure. Remove the stub explicitly with `git -C <worktree> clean -fdx` (the same mechanism step 2 uses) for the **before** invocation, then re-create it via `Git.addWorktree`/`ensureGradleSettingsIsolation` for the **after** invocation. Invoke the **wrapper directly** as `./gradlew --offline compileJava --console=plain --no-daemon` (the `BuildRunner.compile` method has no `--offline` parameter — commit to direct wrapper invocation for this assertion). Assert failure with `not part of the build defined by settings file` **before** `ensureGradleSettingsIsolation` (stub removed) and `exitCode == 0` **after** (stub present). Check in `src/test/resources/fixtures/cmsx-0602abad-settings/README.md` with the exact commit/parent hashes, the `git ls-tree`/`git cat-file` commands, and the verbatim error string; the test must compare the real tree entries against this fixture so a future submodule-pointer change is caught rather than silently skipped.
2. **Hermetic fallback (always runs).** Synthetic temp Git repo whose single commit contains `build.gradle` (`plugins { id 'java' }`), a wrapper copied from the harness distribution, one Java source, and **no settings file**; mirror-clone, nest under a parent containing `settings.gradle.kts`, and repeat the before/after wrapper assertion with `--offline`. Additionally run `git clean -fdx` in the nested worktree, assert the stub is gone, and assert `Git.ensureGradleSettingsIsolation` restores it and the wrapper compiles again. The re-creation guarantee through the real `GradleBuildRunner` entry points (`compile`/`runTests`/`runChecker`) is pinned separately by `GradleBuildRunnerTest` (`compile, runTests and runChecker re-create the stub after git clean`, §6.1), which is why this hermetic test invokes the wrapper directly. No network and no CMSX checkout required.
3. **Transient network signature still retries at orchestrator level.** Fake `BuildResult` output `Could not resolve all files for configuration ':compileClasspath' … Read timed out`; assert `retry_events` flags `1,1,0` (coordinate with `IngestionRetryTest` — keep one of the two if runtime is a concern).

```bash
./gradlew test --tests 'pipeline.integration.IngestionSettingsReproductionTest'
./gradlew test   # full suite before merge
```

### 6.4 Manual reproduction commands (pre-fix / post-fix checklist)

```bash
REPO="/Users/rohengiralt/Documents/Code/School/CS 6158/llm-type-annotation-synthesis"
TARGET=0602abad862a29e1233a0b2b2695fe8d8d2b64d1
PARENT=6f147fe8b04ab059c6c22c897424ba4785397e19

# 1. Confirm the target's shape.
git -C "$REPO/eval-repos/cmsx" cat-file -e "$TARGET:build.gradle" && echo "build.gradle present"
git -C "$REPO/eval-repos/cmsx" cat-file -e "$TARGET:gradlew" && echo "gradlew present"
git -C "$REPO/eval-repos/cmsx" cat-file -e "$TARGET:settings.gradle" || echo "settings.gradle absent (expected)"

# 2. Isolated compile succeeds (throwaway worktree under a dir with no ancestor settings file).
TMP=$(mktemp -d)
git -C "$REPO/eval-repos/cmsx.git" worktree add --detach "$TMP/tree" "$PARENT"
(cd "$TMP/tree" && ./gradlew compileJava --no-daemon --console=plain)
git -C "$REPO/eval-repos/cmsx.git" worktree remove --force "$TMP/tree"; rm -rf "$TMP"

# 3. Nested under the harness reproduces the error; adding a stub makes it succeed.
#    (Automated by IngestionSettingsReproductionTest; see §1.3 for the probe shape.)

# 4. Downstream-clean regression: the ignored stub must be re-created at build time.
#    Self-contained materialization so $WT is always defined (a replay worktree works too).
WT="$REPO/.worktrees/manual-clean-probe/ingestion"
git -C "$REPO/eval-repos/cmsx.git" worktree add --detach "$WT" "$TARGET" >/dev/null
# Emulate Track A's creation-time stub and its common-dir ignore rule.
EXCLUDE=$(git -C "$WT" rev-parse --path-format=absolute --git-path info/exclude)
grep -qxF '/settings.gradle' "$EXCLUDE" || printf '\n/settings.gradle\n' >> "$EXCLUDE"
printf "rootProject.name = 'ingestion'\n" > "$WT/settings.gradle"
git -C "$WT" check-ignore -q settings.gradle && echo "stub ignored (expected)"
git -C "$WT" clean -fdxn                    # reports "Would remove settings.gradle"
git -C "$WT" clean -fdx
test ! -e "$WT/settings.gradle" && echo "stub deleted by clean (expected)"
# Next GradleBuildRunner.compile/runTests/runChecker call must restore it;
# assert with: test -f "$WT/settings.gradle" && git -C "$WT" check-ignore -q settings.gradle
git -C "$REPO/eval-repos/cmsx.git" worktree remove --force "$WT" >/dev/null
```

---

## 7. Verification & rollout

### 7.1 Before/after acceptance criteria

| Check | Before (failed runs) | After (all three tracks) |
| --- | --- | --- |
| Ingestion pre-warm for `0602abad` | Gradle `InvalidUserDataException`, 3 attempts | `:compileJava` succeeds on attempt 1; one `step_trajectories` row with `success=1` and a published ingestion **success** bundle |
| `commits.triage_status` for the commit | `pending`, no discard metadata | `pending` on success; config error leaves `pending` with **no** false `build_broken_unpatched` metadata; a genuine compile failure writes `discarded_build_broken` + `compiler_error_log` |
| `retry_events` for ingestion | 3 rows per run, `will_retry=1,1,0` | 0 for a successful pre-warm or a deterministic config error; `1,1,0` only for a genuine network/`timedOut` signature |
| Worktree registrations | stale `run_*` paths / `prunable` entries after failed runs | No `prunable` entries for the run's four destination paths **with intact `gitdir` pointers**; every registration the run actually created is cleared on **all** outcomes (the four-name loop at `PipelineOrchestrator.kt:~197-212` only attempts those four paths), while failed/discarded/stopped runs keep their files (§2.11). A deliberately redirected `gitdir` pointer is the documented exception (§5.3 point 4): its admin entry stays registered, is logged by `pruneStaleWorktreeEntry`, and may appear `prunable` under the redirected path — never under a run destination path. Triage sandboxes are covered by `TriageVerifier`'s own **per-attempt** `finally` (`TriageVerifier.kt:~251-255`, §5.3 point 6, including the c1-materialization exception). |
| Settings stub across downstream cleans | none exists; pre-warm fails at settings evaluation | Stub present at every Gradle invocation; `git clean -fdx` in application/repair/verification deletes it but `GradleBuildRunner.runGradle` re-creates it before the build, and `Git.changedPaths` stays empty |
| Agent/LLM stages | never reached | reached normally; `--stop-after ingestion` stops cleanly and retains files by design |
| Checker init script / tasks | not exercised | unchanged arguments and absolute init-script path (`GradleBuildRunnerTest` green, new assertions for console/stacktrace/watch flags) |

Scope note: the "After (all three tracks)" column describes the end state once every track lands. The four Track A test classes (`IngestionSettingsIsolationTest`, `IngestionSettingsReproductionTest`, `GradleBuildRunnerTest`, `CacheKeySampleIdentityTest`) cover only the settings-stub rows. The `commits.triage_status`, `retry_events`, CAS-bundle-reuse and worktree-cleanup-across-outcomes rows are exercised by Tracks B/C tests and the replays in §7.2–§7.3; Track A alone does not verify them.

### 7.2 Re-running the two failed benchmark IDs

Both failed **runs** share one benchmark id, `cmsx-0602abad`; the UUIDs are run ids, not benchmark ids. The crawler-only id cannot be resolved as a repo id in `repos.yaml`; replay uses manifest mode.

`BenchmarkManifestLoader.load` resolves a relative `repo_url` against **the manifest's parent directory**, not the process cwd (`src/main/kotlin/pipeline/config/BenchmarkManifest.kt:38-49`; crawler mode does the same at `CrawlerManifest.kt:41-59`). Therefore **place the replay manifest in the repository root** with a distinct temporary filename so `eval-repos/cmsx` resolves exactly as it did in the crawler run; placing it in an external temp directory would make `Git.ensureMirror` clone a nonexistent source and would change `repoIdentity` (and thus the CAS key).

Create `<repo>/benchmarks-replay-0602abad.yaml` (temporary) and `<repo>/project_config.replay.yaml` (temporary copy of `project_config.yaml` with `triage.mode: "manifest"`, `triage.manifest_file: "benchmarks-replay-0602abad.yaml"`, `cache.enabled: false`, `stage.attempts: 3`). Manifest:

```yaml
benchmarks:
  - id: "cmsx-0602abad"
    repo_url: "eval-repos/cmsx"          # repo-root-relative: preserves repoIdentity and the CAS key
    commit_hash: "0602abad862a29e1233a0b2b2695fe8d8d2b64d1"
    parent_hash: "6f147fe8b04ab059c6c22c897424ba4785397e19"
    regression_test_class: "cms.controller.DummyTest"   # unused with --stop-after ingestion
    regression_test_method: "placeholder"
    default_branch: "master"
    source_compatibility: "21"
    target_compatibility: "21"
    production_roots: ["src"]
    test_roots: ["test", "regression/src"]
    build:
      tool: "gradle"
      wrapper_executable: "./gradlew"
      subproject: ""
      compile_task: "compileJava"
      test_task: "test"
      checker_task: "checkerPass"
```

`build.gradle.kts` applies `kotlin("jvm")`, `kotlin("plugin.serialization")` and `application` (`build.gradle.kts:1-5`), configures `application {}` (`~37-40`) and `tasks.test` (`~42-45`); it does **not** forward Clikt options. `main()` registers three sibling subcommands — `init`, `run`, `verify-benchmark` (`Main.kt:~282-287`) — so `run` is not required first; the replay uses `run` only because `--benchmark`/`--stop-after` live on `RunCommand` (`Main.kt:~134-145`). The runnable form is the README form (`README.md:99-120`):

```bash
cd "$REPO"
./gradlew installDist
./build/install/pipeline/bin/pipeline run \
    --config project_config.replay.yaml \
    --benchmark cmsx-0602abad --seed 0 --stop-after ingestion
# equivalent alternative: ./gradlew run --args='run --config project_config.replay.yaml --benchmark cmsx-0602abad --seed 0 --stop-after ingestion'
```

**What each replay covers (AC6):** the `--stop-after ingestion` replay with `cache.enabled: false` validates **Track A** (successful pre-warm, no retry) and **Track C** for the retained-run path (registration cleared, files kept). It does **not** exercise the downstream `git clean -fdx` blocker; that is covered by the `GradleBuildRunnerTest` re-creation test (§6.1) and the hermetic integration test (§6.3), and should be spot-checked manually with §6.4 step 4. The lifecycle regression for `20ee5822` (directory deleted while the registration at the same path remains, producing "missing but already registered worktree" on attempts 2–3) is covered by `GitWorktreeLifecycleTest.kt:~37-61` (`worktree can be re-added at the same path after its directory was deleted`) and the orchestrator throw-path test in §6.2, not by a single successful replay; the distinct renamed-admin `ingestion430` shape is covered at `~82-106`. The `7611e50d` shape (three pre-warm failures) is covered by the deterministic-classification and forced-discard tests. A second replay with `cache.enabled: true` covers the CAS-hit path (§7.3). A full-pipeline run needs a real regression coordinate; delete both temporary files afterwards.

### 7.3 CAS / cache-key regression check

1. Record the **two distinct** pre-change ingestion keys: `68b4cc…` (`20ee5822`) and `01de4e…` (`7611e50d`), both verified in `step_trajectories.cas_key` and the rolling log's `cas_key` MDC (`retry_events` has no CAS-key column). Per §2.2, the three tracks fork every stage key once; these keys are expected to become stale. No existing `.cache/stages` bundle should be reused across the change.
2. Post-change, run ingestion for the same commit twice with different `--seed` values (`--seed 0` and `--seed 1`) and `cache.enabled: true`: the second run must be a `CAS HIT for ingestion` (`PipelineOrchestrator.kt:445-481`) with the **same** key, and `worktree_info.json` must contain only `commit` and `parent` (`IngestionStage.kt:163-169`).
3. Confirm `repoIdentity` normalization is unchanged: keep `repo_url: "eval-repos/cmsx"` in the **repo-root** replay manifest so the field at `IngestionStage.kt:44` resolves identically to the crawler run (§7.2). An absolute `repo_url` **inside the process cwd** normalizes to the same project-relative identity and the same key (`repoIdentity` → `FileOps.isWithin`, `IngestionStage.kt:~228-238` / `Support.kt:~177-181`); only an absolute path **outside** cwd falls back to the basename and changes the key. Keep the replay manifest in the repo root so replay identity matches — do not claim that any absolute URL necessarily changes the key.
4. Confirm no absolute path or stub content leaks: `grep -R -n "settings.gradle\|[./]worktrees/" .cache/stages/ingestion` must return no path-valued entries (the fixture's README is under `src/test/resources`, not the CAS). **Pattern note:** the worktree root is `.worktrees/run_<id>/…` (§1.2), so the character preceding `worktrees` is a dot; a bare `/worktrees/` cannot match `/.worktrees/` and would let a leaked worktree path go undetected. `[./]` matches both the worktree root (`.worktrees/`) and the mirror's `<repo>.git/worktrees/` admin paths.
5. Keep `CacheKeySampleIdentityTest` green: deterministic keys ignore sample identity; LLM stage keys include it (`CacheKeySampleIdentityTest.kt:161-323`).

### 7.4 Rollout sequence

1. Land the tests from §6.1/§6.2 first (red for A/B/C as applicable) on a branch.
2. Land **Track A** + hermetic reproduction test and the `GradleBuildRunnerTest` re-creation test; replay `cmsx-0602abad` with `--stop-after ingestion` and confirm a successful pre-warm on attempt 1 plus a stub that survives the downstream-clean check (§6.4 step 4).
3. Land **Track C**; confirm `git worktree list --porcelain` cleanliness after a forced discard, after `--stop-after ingestion`, and after a simulated transient-retry exhaustion, while retained files remain.
4. Land **Track B**; confirm a synthetic deterministic configuration error yields exactly one step row, no `retry_events`, and no false `build_broken_unpatched` metadata. Per §4.3's decision table, "no false metadata" means no `updateCommit` discard write at all: the commit row stays `pending` with `discard_reason=NULL` and `compiler_error_log=NULL`, while the `[class=…]` signature remains auditable in `step_trajectories.compiler_diagnostics`. Both a synthetic `Read timed out` and the observed `Timed out waiting for finished message from client socket connection … Discarding connection.` signature (when presented alone) must yield three attempts with `will_retry=1,1,0`.
5. Run the full suite (`./gradlew test`) and a crawler smoke test with small `--depth`/`--limit 1`; remove the two temporary replay files. No production config default changes for A/B/C.

---

## 8. Risks, non-goals, and open questions

### Risks

* **Overwriting a real settings file.** The helper checks both `settings.gradle` and `settings.gradle.kts` and never overwrites; losing `include ':regression'` would silently change CMSX test fan-out. Covered by §6.1.
* **`info/exclude` is shared.** The pattern lives in the common git dir, so it applies to every worktree of the mirror. It affects only *untracked* files, and the stub is created only where no settings file exists; tracked settings files in other worktrees are unaffected. Documented rather than hidden.
* **Stub deleted by downstream cleans (blocking for a creation-only fix).** `git clean -fdx` removes ignored files: confirmed by controlled experiment and by `ApplicationStage.kt:535`, `RepairStage.kt:567`, `VerificationStage.kt:95`, each followed by Gradle builds. Mitigation: the idempotent helper also runs at the top of `GradleBuildRunner.runGradle` (`BuildRunner.kt:230-237`); pinned by `GradleBuildRunnerTest` and the hermetic test (§6.1/§6.3). Note `git reset --hard` does **not** remove ignored files — respond to cleans, not resets.
* **Stub leaking into patches/agent workspaces.** Verified mechanism: `git rev-parse --git-path info/exclude` + idempotent append. `ApplicationStage` and `RepairStage` name-based `MIRROR_EXCLUDES` also hide real settings files from agent workspaces (accepted tradeoff, §3.4).
* **Over-broad deterministic classification.** Misclassifying a genuine timeout as `DETERMINISTIC_BUILD_CONFIG` would discard a good commit. Mitigation: paired settings markers (no bare `InvalidUserDataException`), `timedOut` wins first, transient fixtures pinned in tests.
* **Cleanup masking the original failure.** `finally` cleanup swallows its own errors (`runCatching` + log), never replaces the outcome or the rethrown exception, and never deletes retained files.
* **One-time global CAS key fork.** Per §2.2, editing any `pipeline/**` Kotlin file forks **all** stage keys, not just ingestion. Document in the change description; verify in §7.3 that stale bundles are not silently reused.
* **Concurrent runs sharing the mirror.** `triage.jobs` bounds concurrent runners (default 1, no upper bound configured); never use global `git worktree prune` — it removes registrations whose worktree directory is gone, which can include another run's stale-but-live registration. All cleanup stays path-scoped under the existing common-git-dir lock (`Git.kt:~49-62`).
* **Wrapper-name variability.** Each `Git.addWorktree` caller derives the name from the build/source in scope (`ctx.build` in `IngestionStage`, `entry.build` in `materializeC1`/`InitCommand`, a threaded `BuildSection` in `restoreIngestionWorktree`; see §3.3), and `GradleBuildRunner.runGradle` uses `File(build.wrapperExecutable).name` for re-establishment. Triage sandboxes pass no argument and use the default `gradlew`. Repos whose wrapper script is named something else **at the worktree root** are covered; a wrapper path that is not a file relative to the worktree root (including a subproject-relative path) is a documented no-op at both call sites.

### Non-goals

* Changing `BuildRunner` ports / `BuildResult` schema (B4).
* Fixing Gradle wrapper downloads, dependency resolution, or network reliability in target repos.
* Adding a DB column/schema migration; the `updateCommit` change is a condition widening only.
* Changing `DiscardReason` values.
* Relocating the default worktree root (option (a)) — analyzed and left as an opt-in follow-up that must also update `analysis/viewer.py`.
* Publishing ingestion discard bundles (would require replaying DB side effects in `stageOrDiscard:427-444`).
* Back-filling the rows of the two already-failed runs; the replay creates new runs.
* Making crawler ids directly resolvable as CLI benchmark ids (separate CLI feature).

### Open questions for the implementer

1. Should `ensureGradleSettingsIsolation` live in `Git.kt` (no extra call-site plumbing beyond the wrapper argument) or a dedicated `GradleWorktree.kt`? Recommendation: `Git.kt` helper, because all worktree consumers funnel through `Git.addWorktree` (the triage sandboxes use the default wrapper) and `InitCommand` would otherwise be missed.
2. Should the shared `MIRROR_EXCLUDES` constant really include `settings.gradle` (hiding real settings files from agents), or should the agent workspace instead skip git-ignored files? Recommendation: the name-based exclusion for this fix; revisit if agents ever need to edit build settings.
3. Should the global key fork be called out in release notes? Yes — a one-time fork of all stage keys should be expected by anyone comparing `.cache/stages`.

---

## 9. Prioritized implementation sequence and rough effort

The A → C → B order is deliberate: **A** removes the cause so the replay can succeed; **C** must precede **B** because B creates new deterministic discards that would otherwise leak registrations, and it also precedes any optional worktree-root relocation; **B** is the safety net for residual deterministic errors and is verified with synthetic fixtures after C is in place.

| # | Item | Effort | Depends on |
| --- | --- | --- | --- |
| 1 | Unit + lifecycle regression tests (§6.1, §6.2) with recorded fixtures, the `e639ffbb` socket-timeout line, and the clean-deletes-stub test | 0.5–1 day | — |
| 2 | Track A: `ensureGradleSettingsIsolation` with common-dir `info/exclude`, wrapper argument, **re-establishment in `GradleBuildRunner.runGradle`**, hermetic + real-commit reproduction test | 0.75–1 day | 1 |
| 3 | Track C: `finally` around `withRunHandling` with `resolveRunMirror`, `unregisterWorktreeOnly`, extracted loop helper, single targeted prune, force logging, triage-cleanup warning, orchestrator throw-path test | 1–1.25 days | 1 |
| 4 | Track B: `classifyPrewarmFailure` with signature (including the observed socket timeout), `when` rewrite, `updateCommit` clearing condition, DB/retry tests | 0.75–1 day | 3 |
| 5 | Verification: installDist-based replay of `cmsx-0602abad`, CAS-key checks for both failed runs, full suite, worktree cleanliness | 0.75–1 day | 2–4 |
| 6 | Optional follow-up: configurable `paths.worktree_root` (option (a)) + `analysis/viewer.py` + tooling updates | 0.5–1 day | 5 |

**Total for the required fix (items 1–5):** roughly **3.75–5.25 engineer-days** (the extra `runGradle` call site is absorbed in item 2). The earlier 2.5–3.5-day estimate assumed the private-dir `info/exclude` sketch worked and that the replay command was runnable; both were false (§3.2(c), §7.2), so the redesign and replay-harness work is now included.

**Definition of done:** the replayed ingestion succeeds on attempt 1 with no `retry_events`; the ignored stub is present at every Gradle invocation even after `git clean -fdx`; a deterministic configuration error leaves no false `build_broken_unpatched` metadata; a genuine timeout (including the observed client-socket signature when alone) still retries with `will_retry=1,1,0`; `git worktree list --porcelain` shows no `prunable` entries or leaked registrations for the run's four destination paths with intact pointers while failed/discarded runs keep their files (the deliberately redirected-pointer entry of §5.3 point 4 is the logged exception); both Gradle wrappers keep working with unchanged task arguments; and all tests, including `GitWorktreeLifecycleTest`, `CacheKeySampleIdentityTest`, and `GradleBuildRunnerTest`, pass.

This DoD is for the combined three-track fix. Track A's tests verify only the settings-isolation criteria (stub present at every Gradle invocation, both wrappers unchanged, `GradleBuildRunnerTest` / `IngestionSettings*` / `CacheKeySampleIdentityTest` green). The DB triage-status, `retry_events`, CAS-bundle-reuse and worktree-cleanup-across-outcomes criteria require Tracks B/C and the replays (§7.2–§7.3); no claim that Track A alone satisfies the full DoD is verifiable.
