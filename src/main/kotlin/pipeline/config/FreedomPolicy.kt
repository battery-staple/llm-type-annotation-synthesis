package pipeline.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import pipeline.stages.FreedomLevel

/** Prompt-only guidance derived from a dependent feature's validator processor. */
private fun dependentProcessorHint(processor: String): String =
    " The element values are enforced only by $processor, which is a supported `builtin_checker`; " +
        "under any other processor (including SubtypingChecker) these annotations are inert. " +
        "If the configured built-in is a poor fit, choose `builtin_checker` with $processor in synthesis_decision.json."

/** The application-stage form of [dependentProcessorHint]: the processor is already chosen. */
private fun appliedProcessorHint(processor: String): String =
    " The element values are enforced only by $processor; under any other processor " +
        "(including SubtypingChecker) these annotations are inert."

@Serializable
enum class FeatureLevel(val wireName: String, val rank: Int) {
    @SerialName("level0") LEVEL_0("level0", 0),
    @SerialName("level1") LEVEL_1("level1", 1),
    @SerialName("level2") LEVEL_2("level2", 2),
    @SerialName("level3") LEVEL_3("level3", 3),
    @SerialName("level4") LEVEL_4("level4", 4),
    @SerialName("disabled") DISABLED("disabled", Int.MAX_VALUE)
}

enum class FeatureKind { CAPABILITY, RESTRICTION }

@Serializable
data class FeatureSpec(
    val id: String,
    val kind: FeatureKind,
    val defaultLevel: FeatureLevel,
    val required: Boolean = false,
    val label: String,
    val group: String,
    val ruleText: String,
    /** Rule rendered when a restriction is lifted instead of enforced. */
    val relaxedRuleText: String? = null,
    /**
     * Rule rendered in the application prompt in place of [ruleText], for a
     * feature whose [ruleText] tells synthesis what to write into
     * `placement_guide.md`. The application agent reads the guide in its
     * prompt and must not write it, so it gets the applying side of the rule.
     */
    val applicationRuleText: String? = null,
    val validatorRuleId: String? = null,
    /** Annotation names used for matching, not for decoding config; all exist in vendored CF 3.42.0. */
    val nameHints: List<String> = emptyList(),
    /**
     * Sensitive annotation names reserved for diagnostic redaction. This metadata is independent of
     * [nameHints] and AST allowlists, which may legitimately overlap with it (polymorphic qualifiers
     * are both name hints and redaction targets). It never gates [EffectiveFreedomPolicy.enabled].
     */
    val sensitiveNames: List<String> = emptyList(),
    val requiredProcessor: String? = null,
    /**
     * Whether this feature's id and hints participate in rendered policy lists and the
     * forbidden-annotation derivation. Later-phase features opt out so adding them leaves
     * L0-L2 prompts byte-identical; their rule groups remain available for later phases.
     */
    val listInPolicyPrompts: Boolean = true
)

object FeatureCatalog {
    const val LATTICE_GROUP = "lattice"
    const val CONTRACT_GROUP = "contract"
    const val DEPENDENT_GROUP = "dependent"
    const val SOURCE_SHAPE_GROUP = "source_shape"
    const val POLYMORPHIC_GROUP = "polymorphic"
    const val BOUNDARY_GROUP = "boundary"
    const val GUARD_GROUP = "guard"

    val features: List<FeatureSpec> = listOf(
        FeatureSpec(
            id = "marker_lattice",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_0,
            required = true,
            label = "Marker qualifier lattice",
            group = LATTICE_GROUP,
            ruleText = "- Build a strict single-root marker lattice with one bottom qualifier.\n" +
                "     An explicit `@SubtypeOf(...)` annotation is required on EVERY qualifier, root included.\n" +
                "     The root MUST be written as `@SubtypeOf({})` so it registers an empty supertype edge.\n" +
                "     Omitting `@SubtypeOf` on the root or relying on `@DefaultQualifierInHierarchy` alone\n" +
                "     makes the Checker Framework crash with \"is not a key in the directSuperMap\".",
            validatorRuleId = "lattice.marker",
            nameHints = listOf(
                "org.checkerframework.framework.qual.SubtypeOf",
                "org.checkerframework.framework.qual.DefaultQualifierInHierarchy"
            )
        ),
        FeatureSpec(
            id = "default_qualifier",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_0,
            required = true,
            label = "Default qualifier",
            group = LATTICE_GROUP,
            ruleText = "- Exactly one qualifier carries @DefaultQualifierInHierarchy.",
            validatorRuleId = "lattice.default",
            nameHints = listOf(
                "org.checkerframework.framework.qual.DefaultQualifierInHierarchy",
                "org.checkerframework.framework.qual.DefaultFor"
            )
        ),
        FeatureSpec(
            id = "default_qualifier_must_be_root",
            kind = FeatureKind.RESTRICTION,
            defaultLevel = FeatureLevel.LEVEL_0,
            label = "Default qualifier must be the lattice root",
            group = LATTICE_GROUP,
            ruleText = "- The qualifier marked @DefaultQualifierInHierarchy must also be the lattice root (the one declared @SubtypeOf({})).",
            relaxedRuleText = "- The @DefaultQualifierInHierarchy qualifier may be any qualifier in the lattice (root or child), " +
                "not necessarily the root. The root is the qualifier declared @SubtypeOf({}). " +
                "Think twice before marking the bottom (or any non-root) qualifier as default: unless the bug semantics genuinely require it, " +
                "making the root the default avoids widespread false positives. If you do use a non-root default, `@DefaultFor` (with `TypeUseLocation`) " +
                "is allowed on qualifiers — be careful with locations the Checker Framework implicitly defaults to top (such as `EXCEPTION_PARAMETER` in `catch` blocks and implicit upper bounds).",
            validatorRuleId = "lattice.default_must_be_root"
        ),
        FeatureSpec(
            id = "annotation_only_sources",
            kind = FeatureKind.RESTRICTION,
            defaultLevel = FeatureLevel.LEVEL_2,
            required = true,
            label = "Annotation-only qualifier sources",
            group = SOURCE_SHAPE_GROUP,
            ruleText = "- Custom qualifier sources contain only annotation declarations: no classes, interfaces, " +
                "enums, records, methods, fields, or helpers. Annotation declarations with no members only.",
            relaxedRuleText = "- Helper classes, interfaces, enums, records, methods, fields, and other declarations " +
                "are permitted in custom qualifier sources; annotation-only sources are not required by the current policy.",
            validatorRuleId = "source.annotation_only"
        ),
        FeatureSpec(
            id = "requires_qualifier",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_1,
            label = "@RequiresQualifier contracts",
            group = CONTRACT_GROUP,
            ruleText = "- @RequiresQualifier preconditions are declarative: do not emit application source or " +
                "attach contracts to qualifier declarations during synthesis. In `placement_guide.md`, describe " +
                "the broad semantic category of operations that require the qualifier (no repository symbols, and " +
                "do not narrow the rule to a single disguised method signature from the diff) along with which " +
                "semantic role (receiver, parameter role, or field) the precondition applies to. " +
                "The application stage applies the recorded contract to matching declarations.",
            applicationRuleText = "- @RequiresQualifier preconditions: the placement policy describes the " +
                "semantic category of target operations and which receiver, parameter role, or field the " +
                "precondition applies to. Add the contract to matching declarations.",
            validatorRuleId = "contract.requires_qualifier",
            nameHints = listOf("org.checkerframework.framework.qual.RequiresQualifier")
        ),
        FeatureSpec(
            id = "ensures_qualifier",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_1,
            label = "@EnsuresQualifier contracts",
            group = CONTRACT_GROUP,
            ruleText = "- @EnsuresQualifier postconditions are declarative: do not emit application source or " +
                "attach contracts to qualifier declarations during synthesis. In `placement_guide.md`, describe " +
                "the broad semantic category of operations that establish the qualifier (no repository symbols, " +
                "and do not narrow the rule to a single disguised method signature from the diff) along with which " +
                "field or parameter role (`this.field`, parameter, ...) the postcondition establishes — NEVER the " +
                "return value (`result`/`#result` is invalid and causes `flowexpr.parse.error`; return-value " +
                "qualifiers must be placed directly as type-use annotations on the return type). " +
                "The application stage applies the recorded contract to matching declarations.",
            applicationRuleText = "- @EnsuresQualifier postconditions: the placement policy describes the " +
                "semantic category of target operations and which field or parameter role (`this.field`, `#1`, ...) " +
                "is established on exit — NEVER the return value (`result`/`#result` causes " +
                "`flowexpr.parse.error`; return-value qualifiers must be placed directly as type-use annotations on " +
                "the return type). Add the contract to matching declarations.",
            validatorRuleId = "contract.ensures_qualifier",
            nameHints = listOf("org.checkerframework.framework.qual.EnsuresQualifier")
        ),
        FeatureSpec(
            id = "ensures_qualifier_if",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_1,
            label = "@EnsuresQualifierIf contracts",
            group = CONTRACT_GROUP,
            ruleText = "- @EnsuresQualifierIf conditional postconditions are declarative: do not emit application " +
                "source or attach contracts to qualifier declarations during synthesis. In `placement_guide.md`, " +
                "describe the broad semantic category of `boolean`-returning predicate operations (valid ONLY on " +
                "`boolean`-returning methods — NEVER on constructors or non-boolean methods; no repository symbols " +
                "and do not narrow to a single disguised method signature), the `result` (`true` or `false`, " +
                "representing the boolean return value), and the field or parameter role (`this.field`, parameter, ...; " +
                "never the return value) that holds when that boolean result is returned. The application stage " +
                "applies the recorded contract to matching declarations.",
            applicationRuleText = "- @EnsuresQualifierIf conditional postconditions: valid ONLY on " +
                "`boolean`-returning methods (never constructors or non-boolean methods). The placement policy " +
                "describes the semantic category of `boolean`-returning predicates, the boolean `result` (`true` " +
                "or `false`), and the field or parameter role (`this.field`, `#1`, ...; never the return value) " +
                "that holds when that result is returned. Add " +
                "`@EnsuresQualifierIf(result = ..., expression = ..., qualifier = ...)` to matching declarations.",
            validatorRuleId = "contract.ensures_qualifier_if",
            nameHints = listOf("org.checkerframework.framework.qual.EnsuresQualifierIf")
        ),
        FeatureSpec(
            id = "value_range_qualifiers",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_2,
            label = "Value and range qualifiers",
            group = DEPENDENT_GROUP,
            ruleText = "- Value-dependent qualifiers use @IntRange and @MinLen only. Declare them as TYPE_USE " +
                "annotations under `custom_quals_src`. Their element values are literal bounds: record each " +
                "bound in `placement_guide.md` as a literal value (no repository symbols), with no method calls, " +
                "field access, casts, or other executable expressions." +
                dependentProcessorHint("org.checkerframework.common.value.ValueChecker"),
            applicationRuleText = "- Value-dependent qualifiers use @IntRange and @MinLen only. Use the literal " +
                "bounds the placement policy gives, with no method calls, field access, casts, or other " +
                "executable expressions." +
                appliedProcessorHint("org.checkerframework.common.value.ValueChecker"),
            validatorRuleId = "dependent.value_range",
            nameHints = listOf(
                "org.checkerframework.common.value.qual.IntRange",
                "org.checkerframework.common.value.qual.MinLen"
            ),
            requiredProcessor = "org.checkerframework.common.value.ValueChecker"
        ),
        FeatureSpec(
            id = "regex_qualifiers",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_2,
            label = "Regex qualifiers",
            group = DEPENDENT_GROUP,
            ruleText = "- Regex-dependent qualifiers use @Regex only. Declare them as TYPE_USE annotations " +
                "under `custom_quals_src`. Record each regular-expression pattern in `placement_guide.md` as a " +
                "literal string (no repository symbols), with no method calls, field access, casts, or other " +
                "executable expressions." +
                dependentProcessorHint("org.checkerframework.checker.regex.RegexChecker"),
            applicationRuleText = "- Regex-dependent qualifiers use @Regex only. Use the literal patterns the " +
                "placement policy gives, with no method calls, field access, casts, or other executable " +
                "expressions." +
                appliedProcessorHint("org.checkerframework.checker.regex.RegexChecker"),
            validatorRuleId = "dependent.regex",
            nameHints = listOf("org.checkerframework.checker.regex.qual.Regex"),
            requiredProcessor = "org.checkerframework.checker.regex.RegexChecker"
        ),
        FeatureSpec(
            id = "key_for_qualifiers",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_2,
            label = "Map key qualifiers",
            group = DEPENDENT_GROUP,
            ruleText = "- Map keys may use @KeyFor to tie a value to a particular map. Declare it as a TYPE_USE " +
                "annotation under `custom_quals_src`. Record each map name in `placement_guide.md` as a literal " +
                "identifier (no repository symbols), with no method calls, field access, casts, or other " +
                "executable expressions." +
                dependentProcessorHint("org.checkerframework.checker.nullness.NullnessChecker"),
            applicationRuleText = "- Map keys may use @KeyFor to tie a value to a particular map. Use the literal " +
                "map names the placement policy gives, with no method calls, field access, casts, or other " +
                "executable expressions." +
                appliedProcessorHint("org.checkerframework.checker.nullness.NullnessChecker"),
            validatorRuleId = "dependent.key_for",
            nameHints = listOf("org.checkerframework.checker.nullness.qual.KeyFor"),
            requiredProcessor = "org.checkerframework.checker.nullness.NullnessChecker"
        ),
        FeatureSpec(
            id = "polymorphic_qualifiers",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_3,
            label = "Polymorphic qualifier declarations",
            group = POLYMORPHIC_GROUP,
            ruleText = "- Custom polymorphic qualifiers are declared as annotation types meta-annotated with\n" +
                "     `@PolymorphicQualifier(...)` from org.checkerframework.framework.qual.\n" +
                "     A companion `@QualifierForLiterals(...)` declaration may supply the default qualifier for literal expressions.\n" +
                "     A polymorphic qualifier MUST NOT carry `@SubtypeOf` and MUST NOT appear in any `@SubtypeOf` annotation.\n" +
                "     Polymorphic qualifiers belong in method signatures and bodies and in generic type arguments;\n" +
                "     they do not belong on type-variable declarations or on classes.",
            validatorRuleId = "lattice.polymorphic",
            nameHints = listOf(
                "org.checkerframework.framework.qual.PolymorphicQualifier",
                "org.checkerframework.framework.qual.QualifierForLiterals"
            ),
            sensitiveNames = listOf(
                "org.checkerframework.framework.qual.PolymorphicQualifier",
                "org.checkerframework.framework.qual.QualifierForLiterals"
            ),
            listInPolicyPrompts = false
        ),
        FeatureSpec(
            id = "external_boundary_astubs",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_3,
            label = "External boundary stub specifications",
            group = BOUNDARY_GROUP,
            ruleText = "- Pre-supplied `.astub` boundary stubs are active in this workspace and are passed\n" +
                "     with `-Astubs=<paths>`. Every annotation used in a stub must be imported, and stub\n" +
                "     declarations override the annotations found in bytecode. Agents MUST NOT create or\n" +
                "     edit `.astub` files; stubs are authored and owned exclusively by the build tooling.",
            validatorRuleId = "boundary.astub",
            listInPolicyPrompts = false
        ),
        FeatureSpec(
            id = "certified_guard_templates",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_4,
            label = "Certified guard templates",
            group = GUARD_GROUP,
            ruleText = "- Guard helpers may only be instantiated from registered certified templates, and every\n" +
                "     instantiation must pass literal arguments. Helpers must be pre-supplied methods\n" +
                "     annotated `@Pure` or `@SideEffectFree` (org.checkerframework.dataflow.qual).\n" +
                "     Purity is annotation-based verification, not a formal proof.",
            validatorRuleId = "guard.certified_template",
            sensitiveNames = listOf(
                "org.checkerframework.dataflow.qual.Pure",
                "org.checkerframework.dataflow.qual.SideEffectFree"
            ),
            listInPolicyPrompts = false
        )
    )

    private val byId: Map<String, FeatureSpec> = features.associateBy { it.id }

    val validIds: List<String> = features.map { it.id }.sorted()
    val validLevelNames: List<String> = FeatureLevel.entries.map { it.wireName }
    private val levelNames: Map<FreedomLevel, String> = mapOf(
        FreedomLevel.LEVEL_0 to FeatureLevel.LEVEL_0.wireName,
        FreedomLevel.LEVEL_1 to FeatureLevel.LEVEL_1.wireName,
        FreedomLevel.LEVEL_2 to FeatureLevel.LEVEL_2.wireName,
        FreedomLevel.LEVEL_3 to FeatureLevel.LEVEL_3.wireName,
        FreedomLevel.LEVEL_4 to FeatureLevel.LEVEL_4.wireName
    )

    fun find(id: String): FeatureSpec? = byId[id]

    fun require(id: String): FeatureSpec = byId[id] ?: throw IllegalArgumentException(
        "unknown feature '$id'; valid feature ids: ${validIds.joinToString(", ")}"
    )

    fun defaultLevels(): Map<String, FeatureLevel> = features.associate { it.id to it.defaultLevel }

    fun parseLevel(id: String, raw: String): FeatureLevel =
        FeatureLevel.entries.firstOrNull { it.wireName == raw } ?: throw IllegalArgumentException(
            "synthesis.feature_levels['$id'] has invalid level '$raw'; valid values: " +
                validLevelNames.joinToString(", ")
        )

    fun levelName(level: FreedomLevel): String = levelNames.getValue(level)

    fun inGroup(group: String): List<FeatureSpec> = features.filter { it.group == group }

    /** Features whose ids and hints are safe to render into existing prompts. */
    fun listedInPrompts(): List<FeatureSpec> = features.filter { it.listInPolicyPrompts }
}

object FreedomPolicy {
    fun from(synthesisSection: SynthesisSection): EffectiveFreedomPolicy = EffectiveFreedomPolicy(
        ceiling = synthesisSection.freedomLevel,
        levels = synthesisSection.featureLevels.mapValues { (id, raw) -> FeatureCatalog.parseLevel(id, raw) }
    )
}

/**
 * Explicit ordering for ceiling presets. Kept local (rather than relying on
 * FreedomLevel.ordinal) so reordering either enum cannot silently change which
 * features are enabled; adding a new ceiling without a rank fails fast.
 */
private val ceilingRanks: Map<FreedomLevel, Int> = mapOf(
    FreedomLevel.LEVEL_0 to 0,
    FreedomLevel.LEVEL_1 to 1,
    FreedomLevel.LEVEL_2 to 2,
    FreedomLevel.LEVEL_3 to 3,
    FreedomLevel.LEVEL_4 to 4
)

data class EffectiveFreedomPolicy(
    val ceiling: FreedomLevel,
    val levels: Map<String, FeatureLevel>,
) {
    private val resolvedLevels: Map<String, FeatureLevel> = FeatureCatalog.defaultLevels() + levels

    init {
        val unknown = levels.keys - FeatureCatalog.validIds.toSet()
        require(unknown.isEmpty()) {
            "synthesis.feature_levels contains unknown feature ids: ${unknown.sorted().joinToString(", ")}; " +
                "valid feature ids: ${FeatureCatalog.validIds.joinToString(", ")}"
        }
        val disabledRequired = levels.filter { (id, level) -> level == FeatureLevel.DISABLED && FeatureCatalog.require(id).required }
        require(disabledRequired.isEmpty()) {
            "synthesis.feature_levels cannot disable required features: ${disabledRequired.keys.sorted().joinToString(", ")}"
        }
    }

    fun enabled(id: String): Boolean {
        val spec = FeatureCatalog.find(id) ?: return false
        val level = resolvedLevels.getValue(id)
        if (level == FeatureLevel.DISABLED) return false
        val ceilingRank = ceilingRanks.getValue(ceiling)
        return when (spec.kind) {
            FeatureKind.CAPABILITY -> ceilingRank >= level.rank
            FeatureKind.RESTRICTION -> ceilingRank <= level.rank
        }
    }

    fun fingerprint(): String =
        FeatureCatalog.levelName(ceiling) + "|" + resolvedLevels.toSortedMap().entries.joinToString(",") { (id, level) ->
            "$id=${level.wireName}"
        }

    // A lifted restriction must be stated positively: omission alone would
    // leave the agent assuming the restriction still applies.
    private fun rules(group: String, application: Boolean = false): String = FeatureCatalog.inGroup(group)
        .mapNotNull { spec ->
            when {
                enabled(spec.id) -> if (application) spec.applicationRuleText ?: spec.ruleText else spec.ruleText
                else -> spec.relaxedRuleText
            }
        }
        .joinToString("\n")

    /**
     * [promptVariables] for the application prompt. Contract and dependent
     * qualifier rules tell synthesis what to record in `placement_guide.md`;
     * the application agent gets the guide inside its prompt and may write only
     * source files, so it gets each feature's [FeatureSpec.applicationRuleText].
     */
    fun applicationPromptVariables(): Map<String, String> = promptVariables() + mapOf(
        "contract_rules" to rules(FeatureCatalog.CONTRACT_GROUP, application = true),
        "dependent_qualifier_rules" to rules(FeatureCatalog.DEPENDENT_GROUP, application = true),
    )

    fun promptVariables(): Map<String, String> {
        fun names(kind: FeatureKind, active: Boolean): String {
            val base = FeatureCatalog.listedInPrompts()
                .filter { it.kind == kind && enabled(it.id) == active }
                .joinToString(", ") { it.id }
            if (kind != FeatureKind.CAPABILITY || !active) return base
            val late = listOf("polymorphic_qualifiers", "external_boundary_astubs", "certified_guard_templates")
                .filter(::enabled)
            return if (late.isEmpty()) base else
                "$base (additional enabled features are detailed in the sections below: ${late.joinToString(", ")})"
        }
        return mapOf(
            // Kept for cache keys and telemetry; not rendered into prompts.
            "freedom_level" to FeatureCatalog.levelName(ceiling),
            "capabilities_enabled" to names(FeatureKind.CAPABILITY, true),
            "capabilities_disabled" to names(FeatureKind.CAPABILITY, false),
            "restrictions_enforced" to names(FeatureKind.RESTRICTION, true),
            "restrictions_lifted" to names(FeatureKind.RESTRICTION, false),
            "lattice_rules" to rules(FeatureCatalog.LATTICE_GROUP),
            "contract_rules" to rules(FeatureCatalog.CONTRACT_GROUP),
            "dependent_qualifier_rules" to rules(FeatureCatalog.DEPENDENT_GROUP),
            "source_shape_rule" to if (!enabled("annotation_only_sources") && enabled("certified_guard_templates"))
                rules(FeatureCatalog.SOURCE_SHAPE_GROUP)               // relaxed, genuinely admissible
            else
                FeatureCatalog.require("annotation_only_sources").ruleText,   // strict at L0-L3
            "polymorphic_rules" to rules(FeatureCatalog.POLYMORPHIC_GROUP),
            "boundary_rules" to rules(FeatureCatalog.BOUNDARY_GROUP),
            "guard_template_rules" to rules(FeatureCatalog.GUARD_GROUP)
        )
    }

    companion object {
        fun from(synthesisSection: SynthesisSection): EffectiveFreedomPolicy = FreedomPolicy.from(synthesisSection)
    }
}
