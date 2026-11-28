package pipeline.stages

import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog

/**
 * One Checker Framework built-in checker that the pipeline can select
 * explicitly. The catalog is the single source of truth for the configured
 * `synthesis.builtin_checker`, the qualifier names advertised to the
 * application agent, and the import package the agent should use.
 */
data class BuiltinChecker(
    val processor: String,
    val displayName: String,
    val qualifierNames: List<String>,
    val importPrefix: String,
)

/**
 * Built-in checkers supported by the explicit-decision path.
 *
 * The list is intentionally small: each entry must be a single Checker
 * Framework processor whose annotations exist in `checker-qual.jar`, so the
 * checker post-pass can run without custom qualifier sources or `-Aquals`.
 *
 * Dependent qualifiers (`@IntRange`, `@MinLen`, `@Regex`, `@KeyFor`) are listed
 * on the checkers that support them. They are never removed from the catalog:
 * whether an agent may import/use them is decided by the effective freedom
 * policy in the prompt and the AST guard, never by mutating this catalog.
 */
object BuiltinCheckerCatalog {
    val nullness = BuiltinChecker(
        processor = "org.checkerframework.checker.nullness.NullnessChecker",
        displayName = "Nullness Checker",
        qualifierNames = listOf(
            "org.checkerframework.checker.nullness.qual.NonNull",
            "org.checkerframework.checker.nullness.qual.Nullable",
            "org.checkerframework.checker.nullness.qual.MonotonicNonNull",
            "org.checkerframework.checker.nullness.qual.KeyFor",
        ),
        importPrefix = "org.checkerframework.checker.nullness.qual",
    )

    val signedness = BuiltinChecker(
        processor = "org.checkerframework.checker.signedness.SignednessChecker",
        displayName = "Signedness Checker",
        qualifierNames = listOf(
            "org.checkerframework.checker.signedness.qual.Signed",
            "org.checkerframework.checker.signedness.qual.Unsigned",
        ),
        importPrefix = "org.checkerframework.checker.signedness.qual",
    )

    val index = BuiltinChecker(
        processor = "org.checkerframework.checker.index.IndexChecker",
        displayName = "Index Checker",
        qualifierNames = listOf(
            "org.checkerframework.checker.index.qual.NonNegative",
            "org.checkerframework.checker.index.qual.Positive",
            "org.checkerframework.checker.index.qual.IndexFor",
            "org.checkerframework.checker.index.qual.IndexOrLow",
            "org.checkerframework.checker.index.qual.IndexOrHigh",
            "org.checkerframework.checker.index.qual.LTLengthOf",
            "org.checkerframework.checker.index.qual.LTOMLengthOf",
            "org.checkerframework.checker.index.qual.SubstringIndexFor",
        ),
        importPrefix = "org.checkerframework.checker.index.qual",
    )

    val regex = BuiltinChecker(
        processor = "org.checkerframework.checker.regex.RegexChecker",
        displayName = "Regex Checker",
        qualifierNames = listOf("org.checkerframework.checker.regex.qual.Regex"),
        importPrefix = "org.checkerframework.checker.regex.qual",
    )

    val formatString = BuiltinChecker(
        processor = "org.checkerframework.checker.formatter.FormatterChecker",
        displayName = "Format String Checker",
        qualifierNames = listOf(
            "org.checkerframework.checker.formatter.qual.Format",
            "org.checkerframework.checker.formatter.qual.InvalidFormat",
        ),
        importPrefix = "org.checkerframework.checker.formatter.qual",
    )

    /** Checker Framework's value-dependent qualifier checker (L2 dependent feature). */
    val value = BuiltinChecker(
        processor = "org.checkerframework.common.value.ValueChecker",
        displayName = "Value Checker",
        qualifierNames = listOf(
            "org.checkerframework.common.value.qual.IntRange",
            "org.checkerframework.common.value.qual.MinLen",
        ),
        importPrefix = "org.checkerframework.common.value.qual",
    )

    val all: Map<String, BuiltinChecker> = listOf(
        nullness,
        signedness,
        index,
        regex,
        formatString,
        value,
    ).associateBy { it.processor }

    val supportedProcessors: Set<String> = all.keys

    /**
     * Dependent annotation name -> feature id that governs its visibility.
     * Derived from the catalog, so adding a dependent qualifier to a feature
     * automatically propagates to prompts, cache keys and AST guard allowlists.
     */
    val dependentQualifierFeature: Map<String, String> =
        FeatureCatalog.inGroup(FeatureCatalog.DEPENDENT_GROUP)
            .flatMap { spec -> spec.nameHints.map { hint -> hint to spec.id } }
            .toMap()

    fun get(processor: String): BuiltinChecker? = all[processor]

    fun require(processor: String): BuiltinChecker = all[processor]
        ?: error("unsupported built-in checker '${processor}'; supported: ${supportedProcessors.sorted().joinToString(", ")}")

    /** Dependent qualifier names currently enabled by [policy]. */
    fun enabledDependentQualifierNames(policy: EffectiveFreedomPolicy): Set<String> =
        dependentQualifierFeature.filterValues { policy.enabled(it) }.keys

    /**
     * Names advertised to the agent: the given base names (catalog entries or
     * synthesized lattice qualifiers) minus dependent names whose feature is
     * disabled, plus every enabled dependent name. This keeps prompts and the
     * AST guard in agreement even when a checker's catalog entry lists a
     * dependent qualifier whose feature is currently off.
     */
    fun visibleQualifierNames(base: Collection<String>, policy: EffectiveFreedomPolicy): List<String> =
        (base.filter { name -> dependentQualifierFeature[name]?.let { policy.enabled(it) } ?: true } +
            enabledDependentQualifierNames(policy)).distinct()

    /** Contract declaration annotations enabled by [policy], as fully-qualified names. */
    fun enabledContractAnnotationNames(policy: EffectiveFreedomPolicy): Set<String> =
        FeatureCatalog.inGroup(FeatureCatalog.CONTRACT_GROUP)
            .filter { policy.enabled(it.id) }
            .flatMap { it.nameHints }
            .toSet()
}
