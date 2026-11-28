package pipeline.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import pipeline.stages.FreedomLevel

@Serializable
enum class FeatureLevel(val wireName: String, val rank: Int) {
    @SerialName("level0") LEVEL_0("level0", 0),
    @SerialName("level1") LEVEL_1("level1", 1),
    @SerialName("level2") LEVEL_2("level2", 2),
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
    val validatorRuleId: String? = null,
    /** Annotation names used for matching, not for decoding config; all exist in vendored CF 3.42.0. */
    val nameHints: List<String> = emptyList(),
    val requiredProcessor: String? = null
)

object FeatureCatalog {
    const val LATTICE_GROUP = "lattice"
    const val CONTRACT_GROUP = "contract"
    const val DEPENDENT_GROUP = "dependent"
    const val SOURCE_SHAPE_GROUP = "source_shape"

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
            ruleText = "- Exactly one qualifier carries @DefaultQualifierInHierarchy. Unless the root-default restriction is enabled, that default may be any qualifier in the lattice (root or child), not necessarily the root.",
            validatorRuleId = "lattice.default",
            nameHints = listOf("org.checkerframework.framework.qual.DefaultQualifierInHierarchy")
        ),
        FeatureSpec(
            id = "default_qualifier_must_be_root",
            kind = FeatureKind.RESTRICTION,
            defaultLevel = FeatureLevel.LEVEL_0,
            label = "Default qualifier must be the lattice root",
            group = LATTICE_GROUP,
            ruleText = "- The qualifier marked @DefaultQualifierInHierarchy must also be the lattice root (the one declared @SubtypeOf({})).",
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
            validatorRuleId = "source.annotation_only"
        ),
        FeatureSpec(
            id = "requires_qualifier",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_1,
            label = "@RequiresQualifier contracts",
            group = CONTRACT_GROUP,
            ruleText = "- Methods may declare @RequiresQualifier preconditions on their parameters.",
            validatorRuleId = "contract.requires_qualifier",
            nameHints = listOf("org.checkerframework.framework.qual.RequiresQualifier")
        ),
        FeatureSpec(
            id = "ensures_qualifier",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_1,
            label = "@EnsuresQualifier contracts",
            group = CONTRACT_GROUP,
            ruleText = "- Methods may declare @EnsuresQualifier postconditions on their return value.",
            validatorRuleId = "contract.ensures_qualifier",
            nameHints = listOf("org.checkerframework.framework.qual.EnsuresQualifier")
        ),
        FeatureSpec(
            id = "ensures_qualifier_if",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_1,
            label = "@EnsuresQualifierIf contracts",
            group = CONTRACT_GROUP,
            ruleText = "- Methods may declare @EnsuresQualifierIf conditional postconditions.",
            validatorRuleId = "contract.ensures_qualifier_if",
            nameHints = listOf("org.checkerframework.framework.qual.EnsuresQualifierIf")
        ),
        FeatureSpec(
            id = "value_range_qualifiers",
            kind = FeatureKind.CAPABILITY,
            defaultLevel = FeatureLevel.LEVEL_2,
            label = "Value and range qualifiers",
            group = DEPENDENT_GROUP,
            ruleText = "- Value-dependent qualifiers use @IntRange and @MinLen only.",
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
            ruleText = "- Regex-dependent qualifiers use @Regex only.",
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
            ruleText = "- Map keys may use @KeyFor to tie a value to a particular map.",
            validatorRuleId = "dependent.key_for",
            nameHints = listOf("org.checkerframework.checker.nullness.qual.KeyFor"),
            requiredProcessor = "org.checkerframework.checker.nullness.NullnessChecker"
        )
    )

    private val byId: Map<String, FeatureSpec> = features.associateBy { it.id }

    val validIds: List<String> = features.map { it.id }.sorted()
    val validLevelNames: List<String> = FeatureLevel.entries.map { it.wireName }
    private val levelNames: Map<FreedomLevel, String> = mapOf(
        FreedomLevel.LEVEL_0 to FeatureLevel.LEVEL_0.wireName,
        FreedomLevel.LEVEL_1 to FeatureLevel.LEVEL_1.wireName,
        FreedomLevel.LEVEL_2 to FeatureLevel.LEVEL_2.wireName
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
    FreedomLevel.LEVEL_2 to 2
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

    fun promptVariables(): Map<String, String> {
        fun rules(group: String): String = FeatureCatalog.inGroup(group)
            .filter { enabled(it.id) }
            .joinToString("\n") { it.ruleText }
        val enabledFeatures = FeatureCatalog.features.filter { enabled(it.id) }.joinToString(", ") { it.id }
        val prohibitedFeatures = FeatureCatalog.features.filterNot { enabled(it.id) }.joinToString(", ") { it.id }
        return mapOf(
            "freedom_level" to FeatureCatalog.levelName(ceiling),
            "enabled_features" to enabledFeatures,
            "prohibited_features" to prohibitedFeatures,
            "lattice_rules" to rules(FeatureCatalog.LATTICE_GROUP),
            "contract_rules" to rules(FeatureCatalog.CONTRACT_GROUP),
            "dependent_qualifier_rules" to rules(FeatureCatalog.DEPENDENT_GROUP),
            "source_shape_rule" to rules(FeatureCatalog.SOURCE_SHAPE_GROUP)
        )
    }

    companion object {
        fun from(synthesisSection: SynthesisSection): EffectiveFreedomPolicy = FreedomPolicy.from(synthesisSection)
    }
}
