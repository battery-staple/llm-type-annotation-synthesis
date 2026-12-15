# Negative examples: handoff and progress log

Read this first if you are picking up this work. The plan is
`docs/negative_examples_plan.md` (v3). The study's files are in
`docs/negative_examples/`. Last updated 2026-12-14 18:00Z.

## The task (as the user gave it, 2026-12-14)

The user wants a plan for adding negative examples to the benchmarks, and an
implementation of it. Requirements:

- Define TP, FP, TN and FN for this pipeline and its research purpose.
- Label every benchmark with an expected fit, as a discrete label or a
  percentage.
- Curate negatives from the Java repositories already in the benchmarks: some
  obvious negatives, plus a good number of near-misses that could become
  false positives.
- Define the mechanism that decides TP, FP, TN and FN.
- Have separate reviewer agents review the plan, iterating until they find no
  flaws.
- Crawl the repositories with parallel subagents.
- Review any code with separate code-review agents, iterating until they find
  no issues.
- Finally, run the pipeline on all benchmarks and report the TP, FP, TN and FN
  rates.

Ground rules:

- Work only on the branch `negative-examples`, made off `main` at 795631f.
- Keep `caffeinate` running.
- The user confirmed that nothing else runs the pipeline. Even so, never let
  two pipeline processes run at once: only the coordinating session starts the
  pipeline, and subagents never do.
- **AGENTS.md: never read or write `data/pipeline.db` while any pipeline
  process is running, our own included.** Read it only between runs.
- If weekly usage gets to about 90–95%, stop and bring this file up to date.
- Never commit the user's own uncommitted changes: `deviations.md`,
  `docs/dockerization_plan.md`, `report/`, `eval-repos/cmsx`, `.idea/`,
  `project_config.local.yaml`.
- CMSX is private: never commit CMSX analysis text. CMSX free-text ratings
  and audit text go to `docs/private/negative_examples/`, which
  `.git/info/exclude` excludes.
- Do not push without the user's permission.

## Environment facts

- `JAVA_HOME=/Users/ss3579/Library/Java/JavaVirtualMachines/corretto-21.0.13.1/Contents/Home`
  for `./gradlew` and `build/install/pipeline/bin/pipeline`. The binary was
  built at 795631f: **do not rebuild it** until the study ends, because any
  class change changes every cache key.
- The Docker VM has 7.7 GiB, which is why the batch runs at J=1 (plan §6.3).
- Run one pipeline process at a time: `pipeline run --all --jobs J`. A second
  process marks the first one's runs stale.
- The committed model `opencode-go/hy4-flash` is not in image
  `lltas-runtime:0.3` (smoke run 4baf2ff9, `provider.no-route`). The batch
  config uses `opencode-go/deepseek-v4.1-flash`. Report this as a deviation.
- `benchmarks.yaml` names a missing test patch for `cmsx-privilege-level-viewas`
  (`benchmarks/cmsx-privilege-level-viewas.diff`). This is pre-existing, and
  screening should exclude the entry.

## Files

| Path | What |
|---|---|
| `docs/negative_examples_plan.md` | The plan (v3), including the pre-registered rule table (§7.1) |
| `benchmarks.negatives-batch.yaml` | Screening manifest: 110 entries, opaque ids `<repo>-bNNN`, commit-subject descriptions, shuffled (seed 20261214). Never regenerate it. |
| `project_config.negatives-batch.yaml` | Batch config (manifest, agents 1, builds 1, deepseek model, docker backend) |
| `docs/negative_examples/id_map.json` | Opaque id → original id, kind, commit |
| `docs/negative_examples/candidates/*.json` | Crawler records for the 41 candidates |
| `docs/negative_examples/make_batch_manifest.py` | Generator of the screening manifest (already run; do not rerun) |
| `docs/negative_examples/make_subset_manifest.py` | Block-deletion subsets for the batch, reruns and replays (plan §6.3) |
| `docs/negative_examples/make_packets.py` | Blind rating packets, read from sandbox mirrors |
| `docs/negative_examples/rater_instructions.md` | Rater rubric v3 (F1–F4, p_fit, p_findable, localized_fix, anchors) |
| `analysis/negative_examples_report.py` + `analysis/test_negative_examples_report.py` | Classifier and analysis; `--subtypes`, `--covariates` second pass (51 tests) |
| `analysis/negative_examples_audit.py` + `analysis/test_negative_examples_audit.py` | Mechanical audit: hunk-level attribution, base rates, §7.2 covariates; needs `--report-json` (17 tests) |
| `analysis/negative_examples_labels.py` + `analysis/test_negative_examples_labels.py` | Ratings → `labels.json`, `fit_ratings.json`, `reliability.json`; `--write-benchmarks [--add-candidates-from benchmarks.negatives-batch.yaml]` (18 tests) |
| `analysis/negative_examples_subtypes.py` + `analysis/test_negative_examples_subtypes.py` | §2.5 sub-type rule (leak → bypass → incorrect → attributed → unattributed) from audit + auditor JSON (12 tests) |
| `docs/negative_examples/make_config_copy.py` | Config copies in the repo root: manifest_file only, or with `--no-cache --stages-dir .cache/stages-flake` (the §6.5 config for replays and re-screens); checks that no other line changed |
| `analysis/test_negative_examples_packets.py` | Tests for `make_audit_packets.py`, `make_subset_manifest.py` and `make_config_copy.py` (11 tests) |
| `analysis/negative_examples_frame.py` + `analysis/test_negative_examples_frame.py` | Screening → `frame.json`, `prior_runs.json`, and a decision table. It flags halts as undecided and OOM-suspect discards, and exits 3 until re-screens resolve them. `--exclusions` puts a deterministic pre-verdict failure out of frame (3 tests) |
| `docs/negative_examples/frame_exclusions.json` | The 7 exclusions (6 resilience4j grolifant:0.10, cmsx-privilege-level-viewas missing test patch), with evidence run ids |
| `docs/negative_examples/frame.json`, `prior_runs.json` | The fixed frame (79 in, 31 out) and prior-run counts |
| `benchmarks.negatives-rescreen.yaml`, `project_config.negatives-rescreen.yaml` | The re-screen subset (6 resilience4j) and its no-cache config copy |
| `/private/tmp/claude-502/s/131086548697/scratchpad/rater_prompt_template.md` | Rater agent prompt; placeholders `{SANDBOX}`, `{PACKETS}`, `{OUT}`, `{CODES}` (v2) |
| `docs/negative_examples/auditor_instructions.md` + `docs/negative_examples/make_audit_packets.py` | §8 auditor rubric; blind R###.md audit packets (`build`) and auditor output → sub-type records (`convert`) |
| `logs/negatives-2026-12-14/` (gitignored) | `summary.txt` (timestamps, shas), `screen.sh`, `screen.log`, OOM logs |
| `/private/tmp/claude-502/s/131086548697/scratchpad/rater-env/` | Rater sandbox: `packets/` (107) and `repos/*.git` mirrors (remotes removed) |
| `/private/tmp/claude-502/s/131086548697/scratchpad/packet_mapping.json` | Packet code → id, plus per-packet sha256; outside the sandbox on purpose |

Run the tests with `python3 -m unittest analysis.test_negative_examples_report analysis.test_negative_examples_audit analysis.test_negative_examples_labels analysis.test_negative_examples_subtypes analysis.test_negative_examples_packets analysis.test_negative_examples_frame` (113 tests).

## Progress

- [x] Branch `negative-examples` created off main (795631f); caffeinate running.
- [x] Crawl: 5 parallel crawlers proposed 44 candidates. 3 were dropped before
      screening (1 targets Java 11, 2 are design changes), leaving 41
      (27 near-miss, 14 obvious).
- [x] Smoke test: 0c4ff03a reached full_success in Docker with deepseek.
- [x] Screening manifest and config built (110 entries: 69 originals + 41
      candidates).
- [x] **Screening run done** (05:43:13Z–14:03:16Z, exit 0), batch
      `51da7ecb-c34d-49f1-b49a-7383e20505ac`: 82 stopped_after_triage, 14
      unsupported, 14 failed. Frame script: 0 OOM-suspect, 7 undecided.
- [x] **Re-screen** of the 6 undecided resilience4j candidates with the cache
      disabled, batch `e6d99b66-60cf-470e-b01d-3dc68e4f8f1b`: all failed again
      at ingestion pre-warm with "Could not find
      org.ysb33r.gradle:grolifant:0.10". Their commits use
      `org.asciidoctor.convert` 1.6.0, so the failure is deterministic. The
      pipeline's TRANSIENT_NETWORK class for it is wrong.
      `cmsx-privilege-level-viewas` crashed in triage on its never-committed
      test patch; it was not re-screened.
- [x] **Frame fixed** (plan §6.1 amendment, `--exclusions
      docs/negative_examples/frame_exclusions.json`): 79 in frame (49
      originals, 30 candidates), 31 out. The out-of-frame 31 are:
      - 14 unsupported;
      - 6 discarded;
      - 7 excluded;
      - 3 flake drops;
      - the toy.

      Labels in frame: high 2, medium 5, low 72. All 4 flake-replay
      candidates are among the excluded, so no replay runs.
- [x] Pruned `.worktrees/run_*/{ingestion,preflight}` of both batches (186
      directories, which had already been unregistered from git).
- [x] OOM logging: `docker events --filter event=oom --format '{{json .}}'`
      appends to `logs/negatives-2026-12-14/docker-oom-events.jsonl` (since
      05:54:31Z). The earlier text-format log, `docker-oom-events.log`
      (`<unix time> <container name> oom` lines), covers 05:44:52Z to 05:54:33Z,
      so there is no gap.
- [x] Plan v1 → v2 → v3. Review rounds:
  - research design: rounds 1–3 (blockers and majors, all fixed); round 4
    (1 major: the audited TPR used a looser rule than FP-typedriven, now one
    rule for every cell in §2.5 and `negative_examples_subtypes.py`). Round 5
    is running (agent a4fd3459e4e803348).
  - feasibility: rounds 1–3 (all fixed); round 4 clean, "NO BLOCKER OR MAJOR
    FLAWS REMAIN" (nits A–E fixed).
- [x] Report-code fixes from research round 3 (reg_test_passed, undefined
      bootstrap resamples, H1 indeterminate bounds).
- [x] Frame-script `--exclusions` review: both reviewers say NO ISSUES FOUND
      on the 09:26:26 local version. A took 6 rounds and B took 3; every
      finding was fixed, and the tests use mutation-checked refusals.
- [x] Labels written (`negative_examples_labels.py --frame --prior-runs
      --write-benchmarks --add-candidates-from benchmarks.negatives-batch.yaml`):
      - `benchmarks.yaml` now has 99 entries (69 originals and the 30
        in-frame candidates), and every one has `expected_result`,
        `expected_fit_p`, `curation_stratum` and `localized_fix`;
      - the pipeline's own `BenchmarkManifestLoader.load` reads all 99;
      - `docs/negative_examples/{labels,fit_ratings,reliability,needs_adjudication}.json`
        hold no CMSX free text; that text is in
        `docs/private/negative_examples/cmsx_fit_text.json`;
      - `docs/negative_examples/packet_mapping.json` holds the code→id map
        and the 107 packet sha256s, which match the packets on disk.
- [x] Code review loop: both reviewers say "NO ISSUES FOUND" (07:2xZ).
      - Reviewer A (af3a969d2a391be8e): report, subtypes, make_audit_packets,
        make_config_copy; 6 rounds.
      - Reviewer B (a5978df9b1fd8edbe): labels, subset manifest, audit, frame;
        3 rounds.
      Re-review any script that changes later (resume the same agent by id).
- [ ] **Open decision for the user (raised 2026-12-14 ~07:10Z).** The first labels
      pass (`scratchpad/labels-pass1/`) gives high 2, medium 6, low 99. So H1 is
      "not testable" under the pre-registered rule, and TPR rests on at most 2
      positives; the FPR is well powered. The options put to the user:
      (a) proceed as pre-registered (the default if there is no answer before
      the pre-registration commit); (b) before that commit, crawl and blindly
      rate extra candidate positives with the same protocol. Do not change the
      rubric or the thresholds after seeing these labels.
- [x] **Rating done (07:04Z).** All 20 primary and 6 adjudicator batches are
      accepted; first labels pass has 0 pending. Details below.
- [ ] ~~Rating (primary ratings done 06:51Z; adjudication 04–05 running).~~
      All 20 primary batches are accepted (opus 01–10, sonnet 01–10). Of 107
      packets, 42 need adjudication, in batches 01–06 (8, 8, 8, 8, 8, 2).
      Accepted so far: adjudicator-01, -02, -03 and -06. Still running: 04
      (agent a879603b3f7e49746) and 05 (adef77a5e0c5837ca); accept them with
      `scratchpad/accept_adj.py <NN> <task-id> v1`, which uses the same rule as
      the raters (logged in summary.txt before any adjudicator output was
      read). Then run the first labels pass, without `--frame`, into the
      scratchpad, and check that `needs_adjudication.json` is `[]`:
      `python3 -m analysis.negative_examples_labels --ratings-dir $S/ratings
      --mapping $S/packet_mapping.json --out-dir $S/labels-pass1 --private-out
      $S/labels-pass1/cmsx_private.json` (S = the scratchpad).
      Packets are ready (107 = 110 minus the 3
      flake-rule drops), and `rater-env/INSTRUCTIONS.md` is a copy of
      `docs/negative_examples/rater_instructions.md`.
      - Two raters per packet: an Opus general-purpose agent, and a Sonnet one
        via `model: "sonnet"`. Batches NN = 01..10 of 11 packets each:
        P[(NN-1)*11+1 .. NN*11], with batch 10 covering P100–P107.
      - Prompt: `scratchpad/rater_prompt_template.md`, with `{OUT}` =
        `scratchpad/ratings/<opus|sonnet>-NN.json`.
      - Acceptance rule (in `summary.txt` and plan §3.2): `rater-env/check_output.py`
        OK and at least 2 git reads per packet (`scratchpad/diligence.py
        <task-id>`). `scratchpad/accept.py <kind> <NN> <task-id> <v1|v2>`
        applies the rule, logs it, and moves rejected files to
        `ratings-rejected/`. Prompt v2 (`rater_prompt_template.md`) is used for
        every launch after the first wave; v1 is `rater_prompt_template.v1.md`.
      - Accepted files are in `scratchpad/ratings/`; the per-batch log is in
        `summary.txt`. Before relaunching a batch, check which files exist.
      - Adjudication: `scratchpad/make_adjudication.py <ratings> <out> 8` writes
        `disagreements-NN.json` (raters anonymised as A and B). Launch one
        fresh Opus agent per file with `scratchpad/adjudicator_prompt_template.md`
        (`{SANDBOX}`, `{DISAGREEMENTS}`, `{PACKETS}`, `{OUT}` =
        `ratings/adjudicator-NN.json`).
      - Then run `negative_examples_labels.py` (it writes
        `needs_adjudication.json`). Then adjudicate (§3.2 step 4) with a fresh
        Opus agent per packet group, writing `ratings/adjudicator-NN.json`.
- [x] `analysis/negative_examples_labels.py` (written; it replaces the
      planned `build_labels.py`). It aggregates ratings into
      `docs/negative_examples/labels.json` (keyed by original id) and
      `fit_ratings.json`, with these fields:
      - `label`, `p_fit`, `p_findable`, `localized_fix`, `label_without_f3`;
      - `curation_stratum`;
      - `cluster`: connected components of `families:`;
      - `repo`;
      - `in_frame`, from screening;
      - `old_expected_fit`, from `benchmarks.yaml` `expected_fit`;
      - `prior_runs`: DB runs of the same commit before 2026-12-14, read
        when no pipeline runs.

      It also mirrors `expected_result`, `expected_fit_p`, `curation_stratum`
      and `localized_fix` into `benchmarks.yaml`, and adds survivor
      candidates under descriptive ids.
- [ ] After screening, with no pipeline running:
  - record the screening batch id in summary.txt
    (`SELECT DISTINCT batch_id FROM evaluation_runs WHERE started_at >= '2026-12-14T05:43'`);
  - run `python3 -m analysis.negative_examples_frame --db data/pipeline.db
    --batch-ids <screen> --idmap docs/negative_examples/id_map.json
    --oom-log logs/negatives-2026-12-14/docker-oom-events.jsonl --oom-log
    logs/negatives-2026-12-14/docker-oom-events.log --oom-log-start
    2026-12-14T05:44:52Z --cutoff 2026-12-14T05:43:13Z --flake-drops resilience4j-retry-async-predicate-throws,resilience4j-retry-async-result-consumer,wiremock-scenario-remove-order
    --out-frame docs/negative_examples/frame.json --out-prior-runs
    docs/negative_examples/prior_runs.json --out-table logs/negatives-2026-12-14/frame_table.json`.
    Add to `--flake-drops` any of the 4 replay candidates (plan §4) that fails
    a replay; run the replays before this step.
    Exit 3 lists UNDECIDED runs (halts) and SUSPECT ones (OOM). Re-screen those
    with the cache disabled: `make_subset_manifest.py --keep <ids>` writes a
    block-deletion manifest, and `make_config_copy.py --no-cache --stages-dir
    .cache/stages-flake` writes the config copy. Then run `pipeline run --config
    <copy> --all --preflight --stop-after triage --jobs 1 --build-jobs 1 --seed 3`,
    and rerun the script with `--batch-ids <screen>,<rescreen>`;
  - run the flake-rule replays for 4 candidates (plan §4, §6.5): a `--keep`
    subset manifest of the 4, a `--no-cache` config copy, and
    `pipeline run --config <copy> --all --stop-after triage --jobs 1 --build-jobs 1 --seed 3`
    five times in sequence, without `--preflight` (plan §6.5). Record every
    batch id;
  - fix the frame;
  - prune `.worktrees/run_*/{ingestion,preflight}`.
- [x] Pre-registration commit `fde1463`, 39 files (rebased onto origin/main 8458d5d
      as `10b5cb9` and pushed to origin/negative-examples on 2026-12-15, user request). The
      commit hash and every file's sha256 are in `summary.txt`. The user never
      answered the (a)/(b) question, so the study proceeds as pre-registered
      (a).
- [x] **Batch, first process**: batch id `cb83ec38-6129-4f8b-a008-499766d3e4c4`,
      14:29:52Z–16:06:40Z, run with `logs/negatives-2026-12-14/batch.sh`
      (J=1). It was stopped with SIGTERM so the user could restart Docker
      with more memory.
      - Run 72feff15 (`jsqlparser-index-kind`) finished with verdict
        FIXER_INCOMPLETE.
      - Run d016eb02 (`roaringbitmap-reverse-iter-short`) is interrupted, so
        indeterminate. Its restart run is its single rerun (plan §6.4).
- [x] **Batch restart 1** (batch id `25eff422-b4d5-45d8-9850-f88430bb7fb2`,
      J=2) ran 16:18:58Z–17:00:01Z and was killed when the Claude Code session
      restarted:
      - Run 9b8d527c (roaringbitmap-b801, the rerun) halted at the coverage
        gate.
      - Run 9d5b8aea (roaringbitmap-b951) finished with verdict
        fixer_incomplete.
      - Runs 0f3cbc97 (resilience4j-b288) and 33855cfb (roaringbitmap-b406)
        were interrupted; their restart runs are their reruns.
- [ ] **Batch restart 2 (running since 2026-12-14T17:59:05Z, J=4).**
      - Launched with `logs/negatives-2026-12-14/restart2.sh` in its own
        session (Python `start_new_session`), so a Claude Code restart cannot
        kill it.
      - 76 benchmarks from `benchmarks.negatives-batch-restart2.yaml`, run with
        `--jobs 4 --agent-jobs 4 --build-jobs 1`. The log is `restart2.log`.
      - The OOM logger runs detached as well (pid in `summary.txt`).
      - There is no task notification on exit. Look for `restart2 exit` in
        `summary.txt`.
      - The user chose option A: keep the frozen binary, and do not adopt
        `origin/main`, which got many synthesis and checker changes on
        2026-12-14.
      - If it dies again, the next restart is the benchmarks without a
        terminal run across batches `cb83ec38`, `25eff422` and restart 2's
        id. Launch it detached.
- [ ] After the batch, with no pipeline running:
      - record the batch id;
      - copy `logs/pipeline.log*`, `logs/runs/` and every
        `.worktrees/run_*/incomplete_summary.json` into
        `logs/negatives-2026-12-14/`, keeping the layout
        `worktrees/run_<id>/incomplete_summary.json` (plan §6.3);
      - if the process crashed, restart it with a manifest of the benchmarks
        that have no terminal run (plan §6.4).
- [ ] Reruns of indeterminates (plan §6.4), then the §6.5 checks: the suite
      recheck, and triage replays for every full_success.
- [ ] Report, in this order (plan §7.3):
  1. `negative_examples_report.py --json-out report.json` (with `--oom-log`
     for both OOM logs, `--adjustments`, and `--worktrees` pointing at the
     copied `run_<id>/incomplete_summary.json` tree);
  2. `negative_examples_audit.py --report-json report.json --json-out audit.json`;
  3. `make_audit_packets.py build` (into a fresh sandbox, with repos/ mirrors),
     then the LLM auditors (Opus and Sonnet; a fresh Opus agent as tie-break)
     write the §8 JSON records (`auditor_instructions.md`), and
     `make_audit_packets.py convert` maps them to run ids;
  4. `negative_examples_subtypes.py` (exit 3 while a run is pending);
  5. the report again with `--subtypes` and `--covariates audit.json`;
  6. final results doc; commit.

## State at the v3 switch (2026-12-15 05:43Z) and post-batch steps

- **Running:** v3 batch, launched with `logs/negatives-2026-12-14/v3.sh`; the log is `v3.log` and
  the exit line is `v3 exit` in `summary.txt`. It covers 36 benchmarks
  (`benchmarks.negatives-batch-v3.yaml`) at J=6, using `build/install-negatives-v3` (jar `5073abce`)
  built from branch `negative-examples-v3` (worktree
  `/private/tmp/claude-502/s/982382811502/scratchpad/v3`). Analysis code and plan §11 deviations
  6–7 are committed there, not on this branch.
- **Fallback:** if v3 misbehaves, use `v2.sh` / `build/install-negatives-v2`
  (branch `negative-examples-v2` at 6ba0855).
- **Batches:**
  - old binary: cb83ec38, 25eff422, 4a51f5f9;
  - v2: 5b98844f;
  - v3: read it from the DB after exit.
- **Kept and superseded:** 43 determinate outcomes are kept (`v3_kept.json`). `superseded.json`
  lists 9 runs.
- **After v3 exits, with no pipeline running:**
  1. Record the batch id and copy logs and `incomplete_summary.json` files as above.
  2. Apply plan §6.4 reruns (within one version only) and the §6.5 checks.
  3. Run
     `python3 <v3>/analysis/negative_examples_suite_patch_tests.py --db data/pipeline.db --batch <v3 id> --benchmarks <v3>/benchmarks.yaml --idmap docs/negative_examples/id_map.json --cache .cache/stages --out logs/negatives-2026-12-14/suite_patch_tests.json`.
     Read every excused test's failure message in `details`: the rule excuses per method, so a
     test the patch added one row or assertion to is excused as a whole. Then merge the
     `suite_failure_patch_tests_only` list into the `--adjustments` JSON.
  4. Run the report from the v3 worktree with `--superseded logs/negatives-2026-12-14/superseded.json --allow-determinate-superseded`
     and `--batch-pipeline cb83ec38-…=old --batch-pipeline 25eff422-…=old --batch-pipeline 4a51f5f9-…=old --batch-pipeline 5b98844f-…=v2 --batch-pipeline <v3 id>=v3`.
     The label `v3` is required for the adjustment. Then run the audit, including the transcript
     scan for test-class and build-cache access.
- **For the teammate (nothing pushed):** 41af6f7's verification reset runs tests that the fix
  commit modified in their C-1 form, with no T_reg exclusion. A correct fix can then score
  suite_failure. The suggested fix is to keep the reset but also exclude T_reg and every test
  method the patch adds or modifies (details in `summary.txt`, review of 82d27c6..41af6f7). PR #3
  (our fixes) is still open.

## STOPPED 2026-12-15 08:55Z: OpenCode Go weekly usage limit

- **What happened:** from ~07:56Z every agent session failed with HTTP 429 `GoUsageLimitError`
  ("OpenCode Go usage limit reached (weekly, resets in 5d 15h)"). v3 batch `80b50913` exited at
  08:55Z after 27 of its runs had hit the limit.
- **v3 runs:**
  - 8 real outcomes are kept.
  - agrona-b950 is indeterminate (baseline checker did not complete; one rerun under plan §6.4).
  - The 27 quota-hit runs are listed in `superseded.json`, which now holds 36 runs.
- **Prepared, NOT launched:** `logs/negatives-2026-12-14/v3b.sh` runs 28 benchmarks
  (`benchmarks.negatives-batch-v3b.yaml` / `project_config.negatives-batch-v3b.yaml`) on the same v3
  binary. 51 outcomes are kept (`v3b_kept.json`); 28 + 51 = 79.
- **Needs a user decision:** wait for the quota reset (~2026-12-20), or have an owner enable paid
  "Use balance" in the OpenCode console. Switching models would change the treatment.
- **Before launching v3b:**
  - Confirm no other pipeline runs (AGENTS.md).
  - Run one smoke benchmark to check that the quota works.
  - The v3 and v2 worktrees live in a scratchpad under /private/tmp. If they are gone, recreate
    them with `git worktree add <dir> negative-examples-v3`; the branches are in this repo. The
    binaries are in `build/install-negatives-v{2,3}`.
- **Interim report:** `logs/negatives-2026-12-14/report-interim-2026-12-15.{txt,json}`. It omits the
  quota runs from `--superseded`, because the report refuses a superseded run with no later run.
  So b125, b563 (fixer_incomplete) and b311 (invalid_annotation) appear there as negatives, though
  they are provider failures. Do not cite it as final.
- Logs, `runs/` and 227 `incomplete_summary.json` files have been copied to
  `logs/negatives-2026-12-14/`. Copy them again after v3b.

## Lessons and decisions

- An auto-mode classifier blocks DB reads while our own pipeline runs. That is
  correct under AGENTS.md: wait for the run to end.
- Cache keys include the benchmark id, the manifest's repo identity, the jar
  classes and the config slices. Never regenerate opaque ids. Make subsets by
  deleting blocks only.
- Removing `origin` from a mirror deletes its `refs/remotes/*`. Commits stay
  addressable by hash, since the objects stay in the packs: the packets were
  regenerated byte-identically afterwards. Do not run `git gc` in the
  sandbox mirrors.
- Before rerunning a success-status indeterminate, move its verification CAS
  bundle aside (plan §6.4). Otherwise the rerun replays the cached verdict.
