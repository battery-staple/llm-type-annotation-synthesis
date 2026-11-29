package pipeline.runners

import java.io.File
import kotlinx.serialization.Serializable
import pipeline.ports.CheckerDiagnostic
import pipeline.util.Hashing

/**
 * A normalized, worktree-relative checker diagnostic identity.
 *
 * [message] is part of the identity on purpose: the same file/line/key can
 * carry different messages (for example two distinct flow-expression parse
 * failures), and subtracting by key alone would hide a new failure.
 */
@Serializable
data class CheckerDiagnosticKey(
    val filePath: String,
    val lineNumber: Int,
    val errorCategory: String,
    val message: String,
) {
    /**
     * Baseline identity that survives line drift.
     *
     * [lineNumber] is kept for feedback and display, but not for subtraction:
     * adding an import above a pre-existing defect moves its line without
     * making it a new defect.
     */
    fun stableKey(): String = "$filePath|$errorCategory|$message"
}

/**
 * Durable evidence for the application handoff gate.
 *
 * [baselineMalformedKeys] and [baselineDeclarationOwnedKeys] are the multisets
 * of declaration-owned diagnostics already present on pristine C-1.
 * Verification subtracts the same sets from its final checker run, so a
 * pre-existing repository defect never masquerades as an application defect (or
 * vice versa). Both baselines are matched by [CheckerDiagnosticKey.stableKey].
 */
@Serializable
data class DeclarationValidityEvidence(
    val gateVersion: String,
    val classifierRev: String,
    val admissible: Boolean,
    val baselineFingerprint: String,
    val baselineMalformedKeys: List<CheckerDiagnosticKey>,
    val malformedKeys: List<CheckerDiagnosticKey>,
    val baselineDeclarationOwnedKeys: List<CheckerDiagnosticKey> = emptyList(),
    val declarationOwnedKeys: List<CheckerDiagnosticKey> = emptyList(),
) {
    val malformedCount: Int get() = malformedKeys.size
    val baselineMalformedCount: Int get() = baselineMalformedKeys.size
    val declarationOwnedCount: Int get() = declarationOwnedKeys.size
    val baselineDeclarationOwnedCount: Int get() = baselineDeclarationOwnedKeys.size
}

/**
 * Static classification of Checker Framework diagnostics by message key.
 *
 * This deliberately uses the Checker's own key set rather than re-parsing Java
 * expressions. Two tiers are recognized:
 *
 * - **Malformed** ([MALFORMED_DECLARATION_KEYS]): the annotation itself is
 *   unparseable, misapplied, or contradicts an override.
 * - **Declaration-owned** ([DECLARATION_OWNED_KEYS]): the Checker parsed the
 *   annotation and disproved it — most notably a false postcondition. These are
 *   not malformed, but repair also cannot resolve them, because removing or
 *   weakening the annotation is a declaration edit.
 *
 * Both tiers are excluded from the body-repair bucket. Genuine satisfiability
 * keys that a body edit can satisfy (`contracts.precondition`, `return`,
 * `argument`, `assignment`, `type.argument`, ...) stay out of both sets.
 *
 * The tables are pinned to Checker Framework 3.42.0 and asserted against the
 * vendored `messages.properties` by `DeclarationValidityTest`, so a framework
 * upgrade fails loudly instead of silently widening the repair bucket.
 */
object DeclarationValidity {
    const val GATE_VERSION: String = "declaration-validity-v2"
    // v3 adds the declaration-owned tier and the high-confidence declaration
    // keys: a bundle admitted under v2 may contain a declaration-owned
    // diagnostic that blind repair was never able to fix.
    const val CLASSIFIER_REV: String = "checker-3.42.0-v3"

    /**
     * Keys whose fix necessarily touches a declaration or annotation.
     *
     * Excluded on purpose:
     * - `flowexpr.parameter.not.final` — a body edit can remove the assignment
     *   that makes the parameter non-final.
     * - `contracts.precondition` / `return` / `argument` / `assignment` /
     *   `type.argument` — blind repair can satisfy these with guards, casts and
     *   return-value changes (the CMSX run eliminated all 281 precondition
     *   errors this way).
     * - `contracts.postcondition` and `contracts.conditional.postcondition` —
     *   declaration-owned, but not malformed; see [DECLARATION_OWNED_KEYS].
     */
    val MALFORMED_DECLARATION_KEYS: Set<String> = setOf(
        // Flow-expression and dependent-type expression grammar.
        "flowexpr.parse.error",
        "flowexpr.parse.error.postcondition",
        "flowexpr.parse.context.not.determined",
        "flowexpr.parse.index.too.big",
        "expression.unparsable",
        "expression.parameter.name",
        "expression.parameter.name.shadows.field",
        // Declaration annotations applied to an incompatible declaration.
        "contracts.conditional.postcondition.returntype",
        "contracts.precondition.override",
        "contracts.postcondition.override",
        "contracts.conditional.postcondition.true.override",
        "contracts.conditional.postcondition.false.override",
        // A qualifier on an override's return/param/receiver contradicts the
        // inherited signature. Only a declaration edit can resolve it, so a
        // body-only repair loop must never receive one (see cmsx-00b0d381).
        "override",
        "override.param",
        "override.return",
        "override.receiver",
        "override.effect",
        "override.sideeffect",
        "owning.override.param",
        "owning.override.return",
        "overrides.equals",
        "contracts.precondition.methodref",
        "contracts.postcondition.methodref",
        "contracts.conditional.postcondition.true.methodref",
        "contracts.conditional.postcondition.false.methodref",
        // Method references expose the declaration they resolve to, so a
        // qualifier disagreement can only be fixed at that declaration.
        "methodref.param",
        "methodref.return",
        "methodref.receiver",
        "methodref.receiver.bound",
        // Hierarchy and constructor annotations that cannot be reconciled by a
        // body edit.
        "declaration.inconsistent.with.extends.clause",
        "declaration.inconsistent.with.implements.clause",
        "inconsistent.constructor.type",
        "superclass.annotated",
        "superclass.notannotated",
        // Qualifier-hierarchy declarations (polymorphism, defaults, monotonic
        // qualifiers) and their instantiation sites.
        "monotonic",
        "inherit",
        "polymorphism",
        "lsp.type.information",
        "invalid.polymorphic.qualifier",
        "invalid.polymorphic.qualifier.use",
        // Annotation placement, applicability and redundancy.
        "annotations.on.use",
        "annotations.conflicts",
        "annotation.not.completed",
        "annotation.intrange.on.noninteger",
        "conflicting.annos",
        "conflicting.qual.param",
        "invalid.method.annotation",
        "invalid.annotation.location.bytecode",
        "explicit.annotation.ignored",
        "anno.on.irrelevant",
        "redundant.anno",
        "too.few.annotations",
        "too.many.values.given",
        "too.many.values.given.int",
        "type.invalid",
        // Must-call obligations declared on constructors and overrides.
        "creates.mustcall.for.invalid.target",
        "creates.mustcall.for.override.invalid",
        "incompatible.creates.mustcall.for",
        "missing.creates.mustcall.for",
        "inconsistent.mustcall.subtype",
        "mustcall.not.inheritable",
        // Compile-time constants required by `@StaticallyExecutable`.
        "statically.executable.nonconstant.parameter.type",
        "statically.executable.nonconstant.return.type",
        // Qualifier parameters must be declared and instantiated at the
        // annotation site.
        "type.argument.hasqualparam",
        "missing.has.qual.param",
        // Malformed regular expressions inside declaration annotations.
        "invalid.matches.regex",
        "invalid.doesnotmatch.regex",
    )

    /**
     * Semantically declaration-owned keys that are not malformed.
     *
     * The Checker parsed these annotations successfully and then disproved
     * them: a postcondition the body cannot establish, or an `@EnsuresVarargs`
     * claim that does not hold at a call site. Repair only edits method bodies,
     * so it cannot remove or weaken the annotation that caused the failure.
     *
     * `contracts.precondition` is deliberately absent: blind repair can satisfy
     * it with guards, and the CMSX run eliminated all 281 such errors that way.
     */
    val DECLARATION_OWNED_KEYS: Set<String> = setOf(
        "contracts.postcondition",
        "contracts.conditional.postcondition",
        "contracts.exceptional.postcondition",
        "ensuresvarargs.invalid",
        "ensuresvarargs.unverified",
    )

    fun isMalformedDeclaration(key: String): Boolean =
        key in MALFORMED_DECLARATION_KEYS ||
            // Any future subkey of a declaration-expression grammar failure is
            // still application-owned. `flowexpr.parameter.not.final` is not
            // under this prefix and stays body-repairable.
            key.startsWith("flowexpr.parse.") ||
            key.startsWith("expression.unparsable") ||
            key.startsWith("expression.parameter.name") ||
            // Every subkey describes the annotation's placement on the
            // declaration that owns it.
            key.startsWith("nullness.on.") ||
            key.startsWith("field.invariant.") ||
            key.startsWith("guardsatisfied.") ||
            (key.startsWith("contracts.") && (key.endsWith(".override") || key.endsWith(".methodref")))

    /** True when a body-only repair cannot remove the offending annotation. */
    fun isDeclarationOwned(key: String): Boolean =
        isMalformedDeclaration(key) || key in DECLARATION_OWNED_KEYS

    /** Malformed-declaration errors in [diagnostics], normalized against [worktreeRoot]. */
    fun malformed(diagnostics: List<CheckerDiagnostic>, worktreeRoot: File): List<CheckerDiagnosticKey> =
        diagnostics
            .asSequence()
            .filter { it.severity == "error" && isMalformedDeclaration(it.errorCategory) }
            .map { it.key(worktreeRoot) }
            .toList()

    /**
     * Declaration-owned satisfiability errors in [diagnostics], normalized
     * against [worktreeRoot]. Malformed keys are intentionally excluded: they
     * have their own tier and feedback, and the application gate reports the
     * two lists as disjoint sets.
     */
    fun declarationOwned(
        diagnostics: List<CheckerDiagnostic>,
        worktreeRoot: File,
    ): List<CheckerDiagnosticKey> =
        diagnostics
            .asSequence()
            .filter { it.severity == "error" && it.errorCategory in DECLARATION_OWNED_KEYS }
            .map { it.key(worktreeRoot) }
            .toList()

    /**
     * Malformed-declaration errors that are not already on the C-1 baseline.
     *
     * Subtraction is a multiset operation on [CheckerDiagnosticKey.stableKey],
     * so a pre-existing diagnostic whose line moved (for example after added
     * imports) is not reported as new.
     */
    fun newMalformed(
        diagnostics: List<CheckerDiagnostic>,
        worktreeRoot: File,
        baseline: List<CheckerDiagnosticKey>,
    ): List<CheckerDiagnosticKey> =
        subtractBaseline(malformed(diagnostics, worktreeRoot), baseline)

    /**
     * Declaration-owned errors that are not already on the C-1 baseline.
     *
     * Uses the same line-insensitive multiset subtraction as [newMalformed].
     */
    fun newDeclarationOwned(
        diagnostics: List<CheckerDiagnostic>,
        worktreeRoot: File,
        baseline: List<CheckerDiagnosticKey>,
    ): List<CheckerDiagnosticKey> =
        subtractBaseline(declarationOwned(diagnostics, worktreeRoot), baseline)

    /** Stable fingerprint of a diagnostic multiset, independent of order and line drift. */
    fun fingerprint(keys: List<CheckerDiagnosticKey>): String =
        Hashing.sha256(keys.map { it.stableKey() }.sorted().joinToString("\n"))

    /**
     * Multiset subtraction keyed by [CheckerDiagnosticKey.stableKey].
     *
     * Line numbers are excluded so cosmetic line shifts do not resurrect a
     * baseline defect as if the application had introduced it.
     */
    private fun subtractBaseline(
        keys: List<CheckerDiagnosticKey>,
        baseline: List<CheckerDiagnosticKey>,
    ): List<CheckerDiagnosticKey> {
        val remaining = baseline.groupingBy { it.stableKey() }.eachCount().toMutableMap()
        return keys.filter { key ->
            val stable = key.stableKey()
            val count = remaining[stable] ?: 0
            if (count > 0) {
                remaining[stable] = count - 1
                false
            } else {
                true
            }
        }
    }

    /**
     * Feedback for the application agent.
     *
     * It contains only the offending diagnostics, never the aggregate error
     * count or the other (repair-owned) errors, so the non-triviality signal
     * stays blinded when `prompt.tell_non_triviality_error` is off.
     *
     * [malformed] and [owned] are rendered as separate sections because the
     * remedy differs: a malformed annotation must be removed or rewritten, while
     * a declaration-owned annotation was understood and disproved and must be
     * removed or weakened.
     */
    fun feedback(
        malformed: List<CheckerDiagnosticKey>,
        owned: List<CheckerDiagnosticKey> = emptyList(),
    ): String = buildString {
        if (malformed.isNotEmpty()) {
            appendLine("The selected Checker rejected annotations you added as malformed declarations.")
            appendLine("A later repair stage cannot change or remove a declaration, so fix these now:")
            malformed.forEach { key -> appendLine(describe(key)) }
            appendLine("Remove the offending annotation, or rewrite it so the Checker can parse and apply it.")
        }
        if (owned.isNotEmpty()) {
            appendLine("The selected Checker parsed these declaration annotations and disproved them:")
            owned.forEach { key -> appendLine(describe(key)) }
            appendLine(
                "A later repair stage only edits method bodies, so it cannot remove or weaken the " +
                    "declaration annotation that caused these errors. Fix them now."
            )
        }
        val all = malformed + owned
        if (all.any { it.errorCategory.startsWith("override.") }) {
            appendLine(
                "An override.* error means the qualifier contradicts the overridden signature: " +
                    "move it to the supertype's type argument (for example " +
                    "`implements Comparator<@Qualified T>`) or leave the overriding " +
                    "parameter at the hierarchy root. A method body cannot fix it."
            )
        }
        if (all.any { it.isContractKey() }) {
            appendLine(
                "Contract annotations are proof obligations, not casts. `@RequiresQualifier` refers to " +
                    "parameters as `#1`, `#2`, ... and never by name. `@EnsuresQualifier` lists `#N` for " +
                    "parameter N and `this.field` for a field, and every entry must hold when the call " +
                    "returns: if the body does not establish it, remove the contract. " +
                    "`@EnsuresQualifierIf` must hold on every path that returns the stated result."
            )
        }
    }.trimEnd()

    private fun describe(key: CheckerDiagnosticKey): String =
        "- ${key.filePath}:${key.lineNumber} [${key.errorCategory}] ${key.message}"

    /** Contract-shaped annotations, including varargs postconditions. */
    private fun CheckerDiagnosticKey.isContractKey(): Boolean =
        errorCategory.startsWith("contracts.") || errorCategory.startsWith("ensuresvarargs.")
}

/** Worktree-relative identity of a parsed diagnostic. */
fun CheckerDiagnostic.key(worktreeRoot: File): CheckerDiagnosticKey {
    val raw = File(filePath)
    val normalized = if (!raw.isAbsolute) {
        filePath
    } else {
        runCatching {
            val relative = raw.canonicalFile.relativeTo(worktreeRoot.canonicalFile).invariantSeparatorsPath
            if (relative == ".." || relative.startsWith("../")) filePath else relative
        }.getOrDefault(filePath)
    }
    return CheckerDiagnosticKey(normalized, lineNumber, errorCategory, message)
}
