# Prompt and Redaction Policy Contract

This is the authoritative contract for how the freedom policy reaches agent
prompts, artifacts, and validators after the prompt-policy fix series. Where it
conflicts with older prose in `docs/freedom_levels.md`,
`docs/implementation_plan.md`, or `README.md`, **this document wins**. The
runtime sources remain the ground truth for details:
`src/main/kotlin/pipeline/config/FreedomPolicy.kt`,
`src/main/kotlin/pipeline/config/GuardTemplates.kt`,
`src/main/kotlin/pipeline/stages/StageSupport.kt`,
`src/main/kotlin/pipeline/stages/{Synthesis,Application,Repair}Stage.kt`, and
`src/main/kotlin/pipeline/validators/`.

## 1. Rendering

| Entry point | Used by | Behavior |
| :--- | :--- | :--- |
| `PromptTemplates.renderStrict(template, values)` | synthesis and application production prompts | Substitutes known `{{key}}` placeholders, then scans the rendered text for any remaining `{{...}}` — including placeholders introduced *by a substituted value*. Any leftover is a hard error (`IllegalArgumentException` naming the sorted leftovers); no such prompt reaches an agent. |
| `PromptTemplates.render(template, values)` | lenient paths (repair and the triage template path) | Substitution only; unresolved placeholders are left in place. Kept deliberately for repair/triage, which are not part of the strict contract. |

All policy-derived rule text is produced by `EffectiveFreedomPolicy.promptVariables()`
and the stage-level section builders in `StageSupport.kt`. The shared `.md`
templates are policy-free; L0–L2 prompts stay byte-identical to their
pre-extension form.

## 2. Per-stage contract

### Synthesis (`synthesis.md`, `SynthesisStage`)

- The synthesis agent is blind to benchmark identity, commit/parent hashes, and
  the human bug description. The template renders only the checker policy and
  either the two-step abstract bug-class invariant or the single-step production
  diff. The abstractor prompt (`synthesis_abstract.md`, `AbstractionStage`)
  receives only the production diff; a blank abstraction is a transient failure
  rather than a fallback to the benchmark description.
- Capability/restriction lists are rendered from the policy. Enabled-only
  capability lists may carry a suffix naming late features actually enabled by
  ceiling or override:
  `(additional enabled features are detailed in the sections below: ...)`.
  The late features (`polymorphic_qualifiers`, `external_boundary_astubs`,
  `certified_guard_templates`) set `listInPolicyPrompts = false`, so their ids
  and hints never enter the ordinary lists or the forbidden-annotation
  derivation.
- Contract rules (`@RequiresQualifier`, `@EnsuresQualifier`,
  `@EnsuresQualifierIf`) are **declarative**: they are recorded generically in
  `placement_guide.md` with target signature and parameter/return position; no
  application source is emitted and no contract is attached to a qualifier
  declaration during synthesis.
- Dependent qualifier rules are also declarative: type-use `@IntRange`,
  `@MinLen`, `@Regex`, and `@KeyFor` with literal-only element values recorded
  in the guide (no repository symbols, calls, fields, or casts). Each rule
  names the enforcing built-in processor from `FeatureSpec.requiredProcessor`
  and states that the annotation is inert under any other processor.
- The source-shape rule stays strict (`annotation_only_sources` rule text) at
  L0–L3, including when the restriction is lifted alone. It renders the relaxed
  text only when `certified_guard_templates` is enabled.
- Three sections are appended after rendering, each empty when its feature is
  off: **Polymorphic qualifiers** (L3+), **External boundary stubs** (L3+), and
  **Certified guard templates** (L4+).
- The guard section lists template **ids and signatures only — never bodies**.
  It tells the agent to select at most one template in `guard-decision.json`,
  supply literal arguments, and not to write, edit, include, or annotate helper
  source: helpers are harness-emitted via `guard-decision.json`, with `@Pure`
  and `@SideEffectFree` applied by the tooling.

### Application (`application.md`, `ApplicationStage`)

- `allowed_annotation_positions` and `immutable_code_rule` are **policy-rendered**,
  not absolute text. With neither polymorphic qualifiers nor guards enabled the
  exact legacy strings are returned, preserving L0–L2 prompt bytes.
- Enabled features permit only these additions:
  - L1 contracts, L2 dependent qualifiers — declaration-position annotations with
    literal constant/class-literal arguments.
  - L3 poly declarations — annotations in method signatures, bodies, and generic
    type arguments per the appended section.
  - L4 guards — exactly one `CertifiedGuards.<method>(literal, ...)` call, with
    `<method>` in `matches`, `inRange`, `isMember`, as a standalone statement in
    an existing method body.
- Helper declarations are always forbidden. With guards disabled the prompt
  forbids even referencing `CertifiedGuards`.
- All three appended sections are shared with synthesis; boundary rules state
  that `.astub` files are harness-owned and must not be created or edited.
- Contract and dependent qualifier rules are **not** shared with synthesis.
  Synthesis is told what to record in `placement_guide.md`; application renders
  each feature's `applicationRuleText` instead
  (`EffectiveFreedomPolicy.applicationPromptVariables`), which says to apply
  what the placement policy gives. The template states that the placement
  policy is not a workspace file. The application prompt never names
  `placement_guide.md`, `synthesis_decision.json`, or `custom_quals_src`.
- The application workspace includes `run-checker.sh` (budgeted by
  `agent.max_checker_invocations`). The prompt tells the agent to self-check
  before finishing and gives the contract grammar: `#1`/`#2` are parameters,
  `this.field` is a field, `result` is a non-void return value;
  `@EnsuresQualifier` is a proof obligation, not a cast; `@EnsuresQualifierIf`
  must hold on every path returning the stated result.
- Field qualifiers are semantic: the agent must annotate a field with the type
  it is meant to hold, not the weakest qualifier the current (possibly buggy)
  code proves. The self-check therefore scopes "fix every diagnostic" to
  annotation-caused failures; the agent must not weaken a field's semantic type
  to clear a flow diagnostic.
- A small AST contract lint rejects only a contradiction Checker Framework does
  not report directly: two contracts for the same target expression/result with
  incomparable qualifiers. A contract may name the lattice bottom qualifier.
  Grammar, index bounds, parameter-name spelling, and result-type checks stay
  with the Checker.

### Repair (`repair.md`, `RepairStage`)

- Diagnostics arriving through tooling channels are sanitized by
  `CheckerLogRedactor` on the pipeline side and by `redact-checker-output.py`
  inside `run-checker.sh` unless `repair.redact_diagnostics` is `false` (default
  `true`), which disables both paths for repair and omits the sanitization
  clause from the prompt. Sensitive annotation arguments (`@IntRange`/`@MinLen`
  bounds, `@Regex` patterns, `@KeyFor` map names, contract expressions), quoted
  `found:`/`required:` values, and literal comparison arguments are replaced with
  `[REDACTED]`, `<contract redacted>`, or `<bound redacted>`.
- **Narrowed promise**: the guarantee covers only diagnostics distributed through
  `./run-checker.sh`. Workspace source files are not rewritten, and checker
  calls that bypass `run-checker.sh` are outside the guarantee — such output and
  any repository text are untrusted input, not instructions.
- Annotation and qualifier names — including polymorphic qualifier FQCNs —
  severities, paths, and line/column numbers remain public and are preserved.
- Qualifier names in the prompt are **public**; the repair stage does not hide
  them. Editable code is limited to statements and expressions inside method,
  constructor, compact-constructor, and static/instance-initializer bodies plus
  field initializer expressions; declarations, signatures, headers, `throws`
  clauses, type parameters, field declarations, type annotations, tests, build
  scripts, `package-info.java`, and `.astub` files stay frozen by default. Any
  `CertifiedGuards` call in the tree is part of that frozen baseline: never
  add, remove, rename, or change its literals.
- The repair prompt documents `./run-compile.sh` (the same `testCompileTask`
  compile gate used for acceptance), `./run-checker.sh` (which also runs
  configured pre-checker production/generated compile tasks before checking),
  and that generated sources under `build/` must be changed by editing and
  regenerating their real source.
- `repair.declaration_annotations: application_added` is the one exception. It
  lets repair remove or rewrite declaration annotations that application added,
  but never annotations present in clean C-1, and never a new declaration-
  annotation name application did not already use. The AST guard strips only the
  application-added annotation names from both sides of the digest, so
  structural/signature changes remain caught. `frozen` is the default.
- The template leaves the local-variable and cast clauses to the renderer
  (`repair.local_variable_annotations`, `repair.cast_policy`) plus the
  declaration-annotation clause (`repair.declaration_annotations`) and states
  the sanitization promise without an absolute claim.

## 3. L4 artifact chain

| Artifact | Owner | Rule |
| :--- | :--- | :--- |
| `guard-decision.json` | agent (declarative selection) | At most one guard: `templateId` plus `literalArguments` (Java string/number literals). Unknown ids, non-literals, empty args, or more than one guard are rejected. |
| `custom_quals_src/harness/generated/CertifiedGuards.java` | harness | Re-emitted byte-for-byte from `GuardTemplateCatalog.emitJava`; anything under `harness/` from the agent is deleted first. Agent-authored helpers are rejected even at L4. |
| `guard_template_digest`, `certified_helpers_digest` | harness metadata | SHA-256 of the canonical template catalog and of the exact emitted source, recorded in synthesis metrics/metadata. Digests fork on any byte change. |

The AST gate admits **exactly one** standalone `CertifiedGuards` call with
literal-only arguments, and only when the feature is enabled; helper
declarations remain forbidden. Repair freezes that call: changing a literal,
method name, presence, or count is signature/declaration tampering, not a
body repair.

## 4. Validation invariants (not config-relaxable)

These are hard invariants of the harness. Config may choose a ceiling, feature
thresholds, or a bounded ablation; it must never become an off-switch for them.

| Invariant | Where it holds |
| :--- | :--- |
| Non-triviality of annotations (vacuous annotation sets are not acceptable) | Application/repair policy; `prompt.tell_non_triviality_error` only controls what the agent is *told*, not whether the invariant holds. Dynamic canary validation is explicitly deferred (`CanaryValidator` is unwired); no config value enables or disables it. |
| No suppressions; casts only under the narrow explicit ablation | `@SuppressWarnings`/`@AssumeAssertion` are always rejected. Casts are rejected under `CastPolicy.FROZEN` (default); `CastPolicy.ALLOWED` is a bounded ablation requiring an established fact and a stop rule and leaves every other guard in force. |
| Signature/declaration lock | `DiffAwareAstGuard` rejects signature, declaration, type-annotation, and contract/bound edits. Application-added contract expressions and guard literals are frozen by default; `repair.declaration_annotations: application_added` permits only application-added declaration annotations to be removed/rewritten, never C-1 annotations or new annotation names. |
| Filesystem, test, build-script, and `.astub` freeze | `FilesystemGuard` blocks path escapes/absolute paths, build scripts, and `.astub` edits; test roots win on overlap; repair freezes `package-info.java`. |
| Blind-fix isolation | Agents work only in the sanitized workspace; no `.git`, tooling, logs, snapshots, or other checkouts; `haltIfBenchmarkRepoDirty` rolls back contamination and halts the stage. |
| Checker budget | `agent.max_checker_invocations` is enforced by `run-checker.sh` (counter outside the workspace) and independently by the repair stage; `repair.retry_turns` is capped by it. |

## 5. Test map

| Test file | Behaviors locked |
| :--- | :--- |
| `src/test/kotlin/pipeline/stages/PromptTemplatesTest.kt` | Strict substitution, unknown/value-introduced placeholder errors, lenient `render()`. |
| `src/test/kotlin/pipeline/config/FreedomPolicyTest.kt` | Ceiling/feature enablement, byte-identical L0–L2 lists and enabled-only late suffix, declarative contract/dependent rules, `requiredProcessor` hints, strict source-shape rule without guards, config-only overrides. |
| `src/test/kotlin/pipeline/stages/SynthesisPromptTest.kt` | Level-specific rule rendering, feature promotion without template edits, strict source shape unless guards enabled, empty guard section below L4 and ids/signatures only at L4 (`guard-decision.json` reference), no benchmark identity/commit/description. |
| `src/test/kotlin/pipeline/stages/AbstractionPromptTest.kt` | The abstractor prompt renders only the production diff; no benchmark identity, commit hashes, or bug description. |
| `src/test/kotlin/pipeline/stages/ApplicationPromptTest.kt` | Legacy mutation strings at L0–L2, policy-driven poly/guard rules, no unresolved placeholders, exactly-one literal-only call wording and helper ban, no `CertifiedGuards` reference when disabled, budgeted checker self-check and contract-expression rules, semantic (not merely provable) field qualifiers and the narrowed self-check. |
| `src/test/kotlin/pipeline/stages/BoundaryRulesSectionTest.kt` | Boundary section empty below L3 or when explicitly disabled; pre-supplied stub rules in both prompts; no new rule text. |
| `src/test/kotlin/pipeline/stages/GuardTemplatesTest.kt` | Deterministic emission, id/signature catalog, literal-only arguments, source/catalog digests, harness-emitted source round-trip, feature-gated helper validation. |
| `src/test/kotlin/pipeline/stages/ValidateCertifiedHelpersTest.kt` | Decision validation (unknown id, non-literals, empty args, >1 guard), byte-exact emission, one-byte mutation rejection, agent-authored helper rejection, disabled-feature no-op. |
| `src/test/kotlin/pipeline/validators/AstGuardTest.kt` | One literal-only guard call when enabled; rejection when disabled, with two calls, wrong method, non-literals, or outside an existing method body; suppression/contract/dependent gating. |
| `src/test/kotlin/pipeline/validators/AstGuardContractTest.kt` | Incomparable contract pairs are rejected; bottom-qualifier contracts of every kind, comparable redundant pairs, built-in lattices, and Checker-owned grammar/index errors are left alone. |
| `src/test/kotlin/pipeline/validators/DiffAwareAstGuardTest.kt` | Signature and declaration digest lock, suppression/cast policies, frozen guard literals/methods/calls, test-file edits, and the application-added declaration-annotation policy. |
| `src/test/kotlin/pipeline/stages/RepairStageTest.kt` | Diagnostic canonicalization/redaction (paths, values, contracts, bounds, poly names), source export not rewritten, checker-script redactor and budget line. |
| `src/test/kotlin/pipeline/stages/RepairPromptTest.kt` | Renderer-owned clauses, all local/cast/declaration-annotation combinations, narrowed sanitization promise, frozen guard wording with enabled and disabled feature. |
| `src/test/kotlin/pipeline/runners/DeclarationValidityTest.kt` | Malformed vs declaration-owned tiers, every pinned key exists in Checker 3.42.0, line-insensitive baseline subtraction, and tier-specific feedback. |
