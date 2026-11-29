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
)

/**
 * Durable evidence for the application handoff gate.
 *
 * [baselineMalformedKeys] is the multiset of malformed-declaration diagnostics
 * already present on pristine C-1. Verification subtracts the same set from its
 * final checker run, so a pre-existing repository defect never masquerades as
 * an application defect (or vice versa).
 */
@Serializable
data class DeclarationValidityEvidence(
    val gateVersion: String,
    val classifierRev: String,
    val admissible: Boolean,
    val baselineFingerprint: String,
    val baselineMalformedKeys: List<CheckerDiagnosticKey>,
    val malformedKeys: List<CheckerDiagnosticKey>,
) {
    val malformedCount: Int get() = malformedKeys.size
    val baselineMalformedCount: Int get() = baselineMalformedKeys.size
}

/**
 * Static classification of Checker Framework diagnostics by message key.
 *
 * This deliberately uses the Checker's own key set rather than re-parsing Java
 * expressions. The pinned keys are the declaration-level failures that a blind
 * body repair can never resolve: the annotation itself is unparseable,
 * misapplied, or contradicts an override. Satisfiability keys
 * (`contracts.precondition`, `contracts.postcondition`, `return`, ...) are not
 * here; repair owns those and fixes them with body edits.
 *
 * The table is pinned to Checker Framework 3.42.0. [MALFORMED_DECLARATION_KEYS]
 * is asserted against the vendored `messages.properties` by
 * `DeclarationValidityTest`, so a framework upgrade fails loudly instead of
 * silently widening the repair bucket.
 */
object DeclarationValidity {
    const val GATE_VERSION: String = "declaration-validity-v1"
    // v2 adds the override.* keys: a bundle admitted under v1 may contain a
    // declaration-owned diagnostic that blind repair was never able to fix.
    const val CLASSIFIER_REV: String = "checker-3.42.0-v2"

    /**
     * Keys whose fix necessarily touches a declaration or annotation.
     *
     * Excluded on purpose:
     * - `flowexpr.parameter.not.final` — a body edit can remove the assignment
     *   that makes the parameter non-final.
     * - `contracts.precondition` / `contracts.postcondition` /
     *   `contracts.conditional.postcondition` — blind repair can satisfy these
     *   with guards and return-value changes (the CMSX run eliminated all 281
     *   precondition errors this way).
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
        "override.param",
        "override.return",
        "override.receiver",
        "contracts.precondition.methodref",
        "contracts.postcondition.methodref",
        "contracts.conditional.postcondition.true.methodref",
        "contracts.conditional.postcondition.false.methodref",
        "annotations.on.use",
        "annotations.conflicts",
        "annotation.not.completed",
        "annotation.intrange.on.noninteger",
        "type.invalid",
    )

    fun isMalformedDeclaration(key: String): Boolean =
        key in MALFORMED_DECLARATION_KEYS ||
            // Any future subkey of a declaration-expression grammar failure is
            // still application-owned. `flowexpr.parameter.not.final` is not
            // under this prefix and stays body-repairable.
            key.startsWith("flowexpr.parse.") ||
            key.startsWith("expression.unparsable") ||
            key.startsWith("expression.parameter.name") ||
            (key.startsWith("contracts.") && (key.endsWith(".override") || key.endsWith(".methodref")))

    /** Malformed-declaration errors in [diagnostics], normalized against [worktreeRoot]. */
    fun malformed(diagnostics: List<CheckerDiagnostic>, worktreeRoot: File): List<CheckerDiagnosticKey> =
        diagnostics
            .asSequence()
            .filter { it.severity == "error" && isMalformedDeclaration(it.errorCategory) }
            .map { it.key(worktreeRoot) }
            .toList()

    /**
     * Malformed-declaration errors that are not already on the C-1 baseline.
     *
     * Subtraction is a multiset operation: two identical diagnostics after
     * application are one new failure when the baseline had one.
     */
    fun newMalformed(
        diagnostics: List<CheckerDiagnostic>,
        worktreeRoot: File,
        baseline: List<CheckerDiagnosticKey>,
    ): List<CheckerDiagnosticKey> {
        val remaining = baseline.groupingBy { it }.eachCount().toMutableMap()
        return malformed(diagnostics, worktreeRoot).filter { key ->
            val count = remaining[key] ?: 0
            if (count > 0) {
                remaining[key] = count - 1
                false
            } else {
                true
            }
        }
    }

    /** Stable fingerprint of a diagnostic multiset, independent of order. */
    fun fingerprint(keys: List<CheckerDiagnosticKey>): String =
        Hashing.sha256(keys.map { it.identity() }.sorted().joinToString("\n"))

    /**
     * Feedback for the application agent. It contains only the offending
     * diagnostics, never the aggregate error count or the other (repair-owned)
     * errors, so the non-triviality signal stays blinded when
     * `prompt.tell_non_triviality_error` is off.
     */
    fun feedback(keys: List<CheckerDiagnosticKey>): String = buildString {
        appendLine("The selected Checker rejected annotations you added as malformed declarations.")
        appendLine("A later repair stage cannot change or remove a declaration, so fix these now:")
        keys.forEach { key ->
            appendLine(
                "- ${key.filePath}:${key.lineNumber} [${key.errorCategory}] ${key.message}"
            )
        }
        appendLine("Remove the offending annotation, or rewrite it so the Checker can parse and apply it.")
        if (keys.any { it.errorCategory.startsWith("override.") }) {
            appendLine(
                "An override.* error means the qualifier contradicts the overridden signature: " +
                    "move it to the supertype's type argument (for example " +
                    "`implements Comparator<@Qualified T>`) or leave the overriding " +
                    "parameter at the hierarchy root. A method body cannot fix it."
            )
        }
    }.trimEnd()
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

private fun CheckerDiagnosticKey.identity(): String =
    "$filePath|$lineNumber|$errorCategory|$message"
