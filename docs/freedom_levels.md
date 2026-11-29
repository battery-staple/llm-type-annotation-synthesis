# Freedom Levels and the Feature Policy

This document is the user-facing reference for what the synthesis pipeline is
allowed to generate. The policy has two parts, both under the `synthesis:` section
of `project_config.yaml`:

- `synthesis.freedom_level` is a **ceiling preset** (`level0`, `level1`, `level2`,
  `level3`, or `level4`). It bounds what the run may do.
- `synthesis.feature_levels` is an optional **per-feature threshold map**. It
  raises or lowers individual features relative to their catalog defaults.

Both parts are resolved into one `EffectiveFreedomPolicy` that is used by the
synthesis prompt, the validators, the application AST gate, the repair prompt,
and the stage cache keys. See `src/main/kotlin/pipeline/config/FreedomPolicy.kt`
for the authoritative model.

## How a feature is enabled

Each feature has a `kind` and a default level:

- A **capability** is enabled iff `ceilingRank >= featureRank`. Raising the
  feature's threshold makes it *harder* to enable; a capability whose threshold
  is above the ceiling stays off.
- A **restriction** is enforced iff `ceilingRank <= featureRank`. Raising the
  restriction's threshold makes it apply at *more* ceilings; lowering it narrows
  the set of ceilings where it applies.
- A feature set to `disabled` is always off, regardless of kind or ceiling.
  Features marked `required` in the catalog cannot be set to `disabled`.

Ranks are explicit, never enum ordinals: `FeatureLevel` carries `rank` values
`level0=0`, `level1=1`, `level2=2`, `level3=3`, `level4=4`, and
`disabled=Int.MAX_VALUE`; the ceiling presets use a separate `ceilingRanks` map.
Reordering an enum therefore cannot silently change what a run permits, and
adding a ceiling without a rank fails fast.

With catalog defaults, the effective sets are:

| Ceiling | Capabilities enabled | Restrictions enforced |
| :--- | :--- | :--- |
| `level0` | `marker_lattice`, `default_qualifier` | `default_qualifier_must_be_root`, `annotation_only_sources` |
| `level1` | the above plus `requires_qualifier`, `ensures_qualifier`, `ensures_qualifier_if` | `annotation_only_sources` |
| `level2` | the above plus `value_range_qualifiers`, `regex_qualifiers`, `key_for_qualifiers` | `annotation_only_sources` |
| `level3` | the above plus `polymorphic_qualifiers`, `external_boundary_astubs` | none |
| `level4` | the above plus `certified_guard_templates` | none |

`annotation_only_sources` is a required restriction defaulting to `level2`. It
is enforced at L0–L2, so custom qualifier sources there stay annotation
declarations only (zero executable helpers). At L3 and L4 the ceiling-rank
comparison *lifts* it. Lifting the restriction does not turn L3 into a
general-helper level: `QualifierValidator.validatePureMarkerSources` still
rejects helper declarations with `helper declarations require the
certified_guard_templates feature`. Only at L4, where
`certified_guard_templates` is enabled, are helpers admissible — and even then
only as harness-certified guard templates (see below).

## Feature catalog

The thirteen catalog features are listed below. `validator rule` and
`required processor` are metadata fields (`validatorRuleId` and
`requiredProcessor` on `FeatureSpec`); they document the intended validator and
Checker Framework processor but are not themselves runtime gates. `sensitive
names` (`sensitiveNames`) reserves annotation names for diagnostic redaction and
is independent of `nameHints` and the AST allowlist; it never gates
`enabled()`.

| id | kind | default | required | label | annotation name hints | sensitive names | validator rule | required processor |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `marker_lattice` | capability | `level0` | yes | Marker qualifier lattice | `@SubtypeOf`, `@DefaultQualifierInHierarchy` | — | `lattice.marker` | — |
| `default_qualifier` | capability | `level0` | yes | Default qualifier | `@DefaultQualifierInHierarchy` | — | `lattice.default` | — |
| `default_qualifier_must_be_root` | restriction | `level0` | no | Default qualifier must be the lattice root | — | — | `lattice.default_must_be_root` | — |
| `annotation_only_sources` | restriction | `level2` | yes | Annotation-only qualifier sources | — | — | `source.annotation_only` | — |
| `requires_qualifier` | capability | `level1` | no | `@RequiresQualifier` contracts | `org.checkerframework.framework.qual.RequiresQualifier` | — | `contract.requires_qualifier` | — |
| `ensures_qualifier` | capability | `level1` | no | `@EnsuresQualifier` contracts | `org.checkerframework.framework.qual.EnsuresQualifier` | — | `contract.ensures_qualifier` | — |
| `ensures_qualifier_if` | capability | `level1` | no | `@EnsuresQualifierIf` contracts | `org.checkerframework.framework.qual.EnsuresQualifierIf` | — | `contract.ensures_qualifier_if` | — |
| `value_range_qualifiers` | capability | `level2` | no | Value and range qualifiers | `org.checkerframework.common.value.qual.IntRange`, `org.checkerframework.common.value.qual.MinLen` | — | `dependent.value_range` | `org.checkerframework.common.value.ValueChecker` |
| `regex_qualifiers` | capability | `level2` | no | Regex qualifiers | `org.checkerframework.checker.regex.qual.Regex` | — | `dependent.regex` | `org.checkerframework.checker.regex.RegexChecker` |
| `key_for_qualifiers` | capability | `level2` | no | Map key qualifiers | `org.checkerframework.checker.nullness.qual.KeyFor` | — | `dependent.key_for` | `org.checkerframework.checker.nullness.NullnessChecker` |
| `polymorphic_qualifiers` | capability | `level3` | no | Polymorphic qualifier declarations | `org.checkerframework.framework.qual.PolymorphicQualifier`, `org.checkerframework.framework.qual.QualifierForLiterals` | same two names | `lattice.polymorphic` | — |
| `external_boundary_astubs` | capability | `level3` | no | External boundary stub specifications | — | — | `boundary.astub` | — |
| `certified_guard_templates` | capability | `level4` | no | Certified guard templates | — | `org.checkerframework.dataflow.qual.Pure`, `org.checkerframework.dataflow.qual.SideEffectFree` | `guard.certified_template` | — |

Features belong to one of seven groups used to render rules into prompts:
`lattice`, `contract`, `dependent`, `source_shape`, `polymorphic`, `boundary`,
and `guard`. The three later-phase features (`polymorphic_qualifiers`,
`external_boundary_astubs`, `certified_guard_templates`) set
`listInPolicyPrompts = false`: their ids and hints are kept out of the rendered
policy lists and the forbidden-annotation derivation so that L0–L2 prompts stay
byte-identical to their pre-Level-3 form.

### Annotation names

Use the Checker Framework 3.42.0 names. L3 and L4 introduce **no Checker
Framework upgrade — the pinned version stays 3.42.0**:

- `@IntRange` and `@MinLen` — `ValueChecker` (feature
  `value_range_qualifiers`).
- `@Regex` — `RegexChecker` (feature `regex_qualifiers`).
- `@KeyFor` — `NullnessChecker` (feature `key_for_qualifiers`).
- `@PolymorphicQualifier` and `@QualifierForLiterals` —
  `org.checkerframework.framework.qual.*` (feature `polymorphic_qualifiers`).
  There is **no `@PolyQualifier` annotation**; older design sketches used that
  invented name and are wrong.
- `@Pure` and `@SideEffectFree` —
  `org.checkerframework.dataflow.qual.*` (feature
  `certified_guard_templates`); enforced by
  `org.checkerframework.framework.util.PurityChecker` with
  `-AcheckPurityAnnotations`.

Older design documents used `@Range` and `@Pattern` for the first two; those
names are wrong. The catalog `nameHints`, the prompt text, the AST allowlist,
and the repair-log canonicalizer all use `@IntRange`, `@MinLen`, `@Regex`, and
`@KeyFor`.

## Configuration examples

### Defaults (ceiling only)

Omit `feature_levels` entirely to use the catalog defaults. The shipped
`project_config.yaml` instead sets `level2` with explicit overrides (below); this
example shows the un-overridden baseline:

```yaml
synthesis:
  freedom_level: "level0"
  allowed_checkers: "all"
  builtin_checker: "org.checkerframework.checker.nullness.NullnessChecker"
  retry_sessions: 3
```

### Promote a capability to a higher threshold

`ensures_qualifier` defaults to `level1`. Raise it so postconditions are only
allowed under a `level2` ceiling:

```yaml
synthesis:
  freedom_level: "level2"
  feature_levels:
    ensures_qualifier: "level2"
```

At `level1` or `level0` this override makes no difference: the capability is
already off because its threshold is above the ceiling.

### Disable a capability

```yaml
synthesis:
  freedom_level: "level1"
  feature_levels:
    value_range_qualifiers: "disabled"
```

`value_range_qualifiers` is not required, so `disabled` is accepted. It suppresses
`@IntRange`/`@MinLen` even at `level2`, where they would otherwise be enabled.
Trying to disable `marker_lattice`, `default_qualifier`, or
`annotation_only_sources` is rejected.

### Widen a restriction

`default_qualifier_must_be_root` is a restriction defaulting to `level0`, so by
default it applies only at the `level0` ceiling. Set it to `level2` to enforce
it at all implemented ceilings:

```yaml
synthesis:
  freedom_level: "level1"
  feature_levels:
    default_qualifier_must_be_root: "level2"
```

Setting a restriction to a level above the ceiling widens it; setting it below
the ceiling narrows it. Setting it to `level0` when it is already enforced
changes nothing.

### An effective `level0` policy without the root-default restriction

At `level0` you cannot enable capabilities above the ceiling, but you can relax
the non-required restriction:

```yaml
synthesis:
  freedom_level: "level0"
  feature_levels:
    default_qualifier_must_be_root: "disabled"
```

The default qualifier may then be any qualifier in the lattice, not just the
`@SubtypeOf({})` root. This is the only override in the shipped example block
that changes behavior at `level0`.

### Level 3: polymorphic qualifiers and boundary stubs

`level3` enables `polymorphic_qualifiers` and `external_boundary_astubs` at their
catalog defaults. The `.astub` stubs are authored by the harness, never by the
agent:

```yaml
synthesis:
  freedom_level: "level3"
  allowed_checkers: "custom_only"
```

### Level 4: certified guard templates

`level4` additionally enables `certified_guard_templates`. Helpers become
admissible only as harness-emitted instances of a registered template:

```yaml
synthesis:
  freedom_level: "level4"
  allowed_checkers: "custom_only"
```

### Promoting or demoting a later-phase feature

The three later-phase features have higher default thresholds but can be
promoted below their default ceiling, or held off at a higher ceiling. For
example, make polymorphic qualifiers available already at `level2`, or keep
certified guard templates off even at `level4`:

```yaml
synthesis:
  freedom_level: "level2"
  feature_levels:
    polymorphic_qualifiers: "level2"

# or, at level4:
synthesis:
  freedom_level: "level4"
  feature_levels:
    certified_guard_templates: "disabled"
```

None of these features is `required`, so each may be set to `disabled`.

## Validation errors

`project_config.yaml` is validated before decoding and again after decoding.
Errors are raised as `IllegalArgumentException` with these messages:

- `synthesis.feature_levels must be a map of feature id to level; got ...` —
  the block is not a mapping (`null`, scalar, or list).
- `synthesis.feature_levels['<id>'] must be a level string; got ...` — a value
  is not a scalar.
- `synthesis.feature_levels contains duplicate key '<key>': ...` — duplicate
  YAML keys, including inside repeated blocks.
- `synthesis.feature_levels contains unknown feature '<id>'; valid feature ids: ...`
  — an unknown id; a close match is appended as `; did you mean '<id>'?`.
- `synthesis.feature_levels['<id>'] has invalid level '<raw>'; valid values: level0, level1, level2, level3, level4, disabled`
  — the level string is not one of the six wire values.
- `synthesis.feature_levels['<id>'] cannot be 'disabled': required features cannot be disabled`
  — an attempt to disable a required feature.
- `synthesis.feature_levels cannot disable required features: ...` — the same
  invariant rechecked on the effective policy (`EffectiveFreedomPolicy.init`).

`FreedomLevel` accepts `level0` through `level4`; any other ceiling is rejected
as invalid.

## Downstream effects

### Prompts

`EffectiveFreedomPolicy.promptVariables()` renders twelve variables:
`freedom_level`, `capabilities_enabled`, `capabilities_disabled`,
`restrictions_enforced`, `restrictions_lifted`, `lattice_rules`,
`contract_rules`, `dependent_qualifier_rules`, `source_shape_rule`,
`polymorphic_rules`, `boundary_rules`, and `guard_template_rules`. The bare
level name is retained as a cache-key/telemetry value but is no longer shown to
the agent: per-feature overrides can make the ceiling label a misleading
summary of the effective policy. Capabilities and restrictions are listed
separately because "not enabled" means opposite things for them — a lifted
restriction is explicitly listed as lifted, not as "prohibited". Each `*_rules`
variable is the `ruleText` of an enforced feature in that group, or its
`relaxedRuleText` when a restriction is lifted, so a reduced constraint is stated
positively rather than by omission.

The shared `synthesis.md` and `application.md` templates intentionally contain
no `{{polymorphic_rules}}`, `{{boundary_rules}}`, or `{{guard_template_rules}}`
placeholder. The stages forward all twelve variables to the render map, then
append `polymorphicRulesSection(policy)` and `guardTemplateRulesSection(policy)`
after rendering. Those sections are the empty string while the corresponding
feature is off, so L0–L2 prompts remain byte-identical to their pre-Level-3 form.
The application prompt adds `enabled_contract_names`,
`enabled_dependent_qualifier_names`, and `forbidden_annotation_names` (only
annotations whose feature is disabled), and warns instead of suggesting
annotations when the policy enables none. The synthesis prompt warns when the
configured built-in checker has no policy-visible annotations. The repair prompt
receives only qualifiers already filtered through
`BuiltinCheckerCatalog.visibleQualifierNames(...)`.

### Validators

`QualifierValidator.validatePureMarkerSources`, `validateTypeUseLattice`, and
`helperCount` all take the effective policy. The annotation-only restriction
enforces zero generated helpers at L0–L2 (`helperCount` returns 0); at L3/L4
helper declarations are still rejected unless `certified_guard_templates` is
enabled. The lattice validator checks exactly one root, one default, and one
bottom, and applies the root-default restriction only when it is enforced.

When `polymorphic_qualifiers` is enabled, `validateTypeUseLattice` switches to a
poly-aware validator. Polymorphic qualifiers live outside the ordinary
`@SubtypeOf` hierarchy: each must be a TYPE_USE annotation meta-annotated with
`@PolymorphicQualifier(...)`, must **not** carry `@SubtypeOf`, must **not** be
named in any `@SubtypeOf`, and must **not** be the hierarchy default. Its target
must name a declared, non-polymorphic qualifier (optionally with a companion
`@QualifierForLiterals(...)` supplying the default for literal expressions).
Distinct error text makes each rejection attributable to the feature rather
than to the lattice.

When `certified_guard_templates` is enabled, `validateCertifiedHelpers`
admit only a single `CertifiedGuards` class with exactly one `@Pure`/
`@SideEffectFree` method whose body matches a registered template verbatim;
`certifiedHelperCount` reports those helpers separately from `helperCount`.

### Contract canary

When any of `requires_qualifier`, `ensures_qualifier`, or `ensures_qualifier_if`
is enabled, synthesis runs a second harness-side canary after the ordinary
checker canary succeeds. It needs exactly one root and one bottom qualifier and
requires all three diagnostic categories:

- `contracts.precondition`
- `contracts.postcondition`
- `contracts.conditional.postcondition`

Genuine contract diagnostics exit nonzero by design; the canary passes when all
three categories are present and there is no crash, launcher error, timeout, or
unstructured compile error.

The canary proves the synthesized hierarchy *can* emit contract diagnostics. It
does not prove that the application agent's contracts are parseable. That is a
separate handoff invariant: after the application checker pass, declaration-level
failures (for example `flowexpr.parse.error` from `expression = "result"`) are
fed back to the application agent and, on exhaustion, end the run as
`invalid_annotation` instead of entering repair. Satisfiability diagnostics stay
repair-owned. See `deviations.md` 105.

### Polymorphism canary

When `polymorphic_qualifiers` is enabled and the synthesized hierarchy contains
a polymorphic qualifier, synthesis runs `CheckerCanary.runPolymorphismCanary`.
It generates an identity method with the polymorphic qualifier, calls it once in
a type-correct context and once in a deliberately ill-typed context, and
requires a diagnostic on the second call but none on the first. This catches a
qualifier that compiles but is silently ignored because it was not advertised
in `-Aquals` or its target is unsupported by the processor. As with the contract
canary, a pass normally exits nonzero, so no `exitCode != 0` rule is applied;
crashes, launcher failures, timeouts, echoed source, generic compile errors, and
exit codes above 1 are rejected.

### Purity canary

When `certified_guard_templates` is enabled, synthesis runs
`CheckerCanary.runPurityCanary` before accepting the helper jar. It invokes
`org.checkerframework.framework.util.PurityChecker` with
`-AcheckPurityAnnotations` on a method annotated `@Pure @SideEffectFree` that
assigns a field, and requires the exact diagnostic
`purity.not.deterministic.not.sideeffectfree.assign.field`. This is a **liveness
check that the pinned Checker Framework actually enforces purity annotations,
not a formal verification of the synthesized helpers**. Purity checking is
conservative and annotation-based. Helper correctness comes from the certified
template digest, not from the canary.

### Boundary stubs (`.astub` plumbing)

When `external_boundary_astubs` is enabled, the harness supplies library
boundary stubs to the checker post-pass. The stubs are written by
`HarnessAstub.writeTo` to `<worktree-parent>/.pipeline-astubs/<worktree-name>/boundary.astub`
— beside the worktree, outside the worktree and every agent workspace — so they
never appear in a patch and are never readable by an agent. Agents must not
create or edit `.astub` files; stubs are authored and owned exclusively by the
harness. Every annotation used in a stub must be imported, and stub declarations
override annotations found in bytecode.

`BuildRunner.checkerEnv` exports the stub paths as `CF_ASTUBS`, a
`File.pathSeparator`-separated list. The rendered `checker.init.gradle` reads it
and passes it to javac through `CheckerStubsArgumentProvider` as
`-Astubs=<paths>`; a provider is required because `CheckerCompileSanitizer`
drops `-Astubs` from `compilerArgs`. Empty or whitespace-only entries are
filtered out, so a raw `"::"` emits no flag. A digest of the stub bytes
(`astubSha`) participates in the cache key of the init-script stages so two runs
with different stub contents cannot reuse each other's bundles.

### Certified guard templates

`GuardTemplateCatalog` registers three harness-owned templates —
`regex_matches` (`REGEX`), `range_contains` (`RANGE`), and `enum_membership`
(`ENUM_MEMBERSHIP`). An agent selects a template id and literal arguments; the
harness emits the Java source (`CertifiedGuards`, one `@Pure @SideEffectFree`
method), so no arbitrary helper body can enter the qualifier jar. Bodies must be
Java literals (strings or numbers). The catalog's SHA-256 `digest()` over the
canonical template specs is written to `synthesis_metadata.json` and
`synthesis_metrics.json` as `guard_template_digest`, alongside
`template_helpers_count`, so a change to the registered templates invalidates
accepted results.

### Application AST allowlist

`AstGuard` derives its framework-annotation allowlist from the enabled features'
`nameHints`; there is no blanket allowance for added
`org.checkerframework.*` annotations. Names are resolved to fully qualified
form via imports (or an exact qualified spelling) before being accepted, so a
disabled contract or dependent qualifier cannot be smuggled in under a matching
simple name. Later-phase features contribute no hints to this list, so
`@PolymorphicQualifier`, `@QualifierForLiterals`, `@Pure`, and `@SideEffectFree`
do not become generally available through it. Contract annotations are permitted
only on methods and constructors, and annotation arguments must be literal or
class constants: method calls, object creation, field access, casts, and
executable contract expressions are rejected. Callers that omit the policy get a
fail-closed `level0` policy.

### Repair diagnostics

The repair prompt canonicalizes checker output before showing it to the blind
fixer. Worktree paths become `.`; `@IntRange`/`@MinLen` bounds, `@Regex`
patterns, and `@KeyFor` map names are replaced with `<bound redacted>` or
`<contract redacted>`. Severity, file, line, and checker category are preserved.
The unmodified log stays in the artifacts and telemetry.

### Cache keys

The effective policy participates in all three LLM-backed stage keys:

- synthesis: `freedom_level` plus `policy_fingerprint`;
- application: `freedom_policy` plus the sorted `dependent_qualifiers`;
- repair: `freedom_policy` plus the sorted `dependent_qualifiers`.

`fingerprint()` is the ceiling name followed by all thirteen resolved levels,
sorted by feature id, so a per-feature override invalidates cached synthesis,
application, and repair bundles even when the ceiling is unchanged. The
fingerprint is also written into `synthesis_metadata.json` and
`synthesis_metrics.json`. Init-script stages additionally include the stub
digest (`astubSha`) described above.

### Built-in checker catalog

`BuiltinCheckerCatalog` includes `ValueChecker` alongside Nullness, Signedness,
Index, Regex, and FormatString. Dependent qualifiers are never removed from the
catalog; their visibility in prompts and AST allowlists is decided by the
effective policy.

## Implemented versus future

- **Implemented:** `level0` through `level4` ceilings, all thirteen features,
  feature-level overrides and validation, policy-rendered prompts and
  validators, the contract, polymorphism, and purity canaries, harness-owned
  boundary stub plumbing, certified guard templates and their digest,
  policy-derived AST allowlists, and policy fingerprints in cache keys.
- **Future:** Levels 5 and 6 (algorithmic helpers and nominal refactoring)
  remain design sketches in `design_plan.md` §7.2. No `level5` or `level6`
  ceiling is accepted today.

For the conceptual rationale, see `docs/design_plan.md`; for the engineering
specification, see `docs/implementation_plan.md`.
