package pipeline.redaction

import java.io.File
import pipeline.config.FeatureCatalog

/**
 * Single canonicalization/redaction boundary for every checker diagnostic channel the
 * pipeline controls. Only the text handed to the repair agent is rewritten: the raw
 * diagnostics log is still copied into artifacts and telemetry by the stage.
 *
 * Diagnostic structure (severity, file, line, column and checker category) and all
 * annotation/qualifier names, including polymorphic qualifier fully-qualified names,
 * are public and survive unchanged.
 */
object CheckerLogRedactor {
    const val VALUE_TOKEN = "[REDACTED]"
    const val CONTRACT_TOKEN = "<contract redacted>"
    const val BOUND_TOKEN = "<bound redacted>"

    /** Names from *all* feature groups: a new feature cannot leak by omission. */
    private val sensitiveSimpleNames: Set<String> = FeatureCatalog.features
        .flatMap { it.nameHints + it.sensitiveNames }
        .map { it.substringAfterLast('.') }
        .filter { it.isNotEmpty() }
        .toSet()

    private val contractSimpleNames: Set<String> = FeatureCatalog
        .inGroup(FeatureCatalog.CONTRACT_GROUP)
        .flatMap { it.nameHints + it.sensitiveNames }
        .map { it.substringAfterLast('.') }
        .toSet()

    private val annotationPattern = Regex(
        "@\\s*(?:[A-Za-z_][\\w]*\\s*\\.\\s*)*(" +
            sensitiveSimpleNames.sortedByDescending { it.length }
                .joinToString("|") { Regex.escape(it) } +
            ")\\s*\\("
    )

    private val foundRequiredPattern = Regex(
        """(?i)\b(found|required)\s*:\s*(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')"""
    )

    private val comparisonCallPattern = Regex(
        """\b(equals|equalsIgnoreCase|matches|contains|startsWith|endsWith|compareTo|contentEquals)\s*\(\s*(?:"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*\)"""
    )

    /** Any `.worktrees/run_...` checkout, regardless of which stage owned it. */
    private val runWorktreePattern = Regex(
        """[^\s"'<>]*?\.worktrees/run_[^/\s"'<>]+/(?:(?:application|repair|ingestion|preflight|verification|triage)/)?"""
    )

    /** Worktree-relative paths for all pipeline-owned checkouts. */
    fun canonicalizePaths(text: String, worktrees: Iterable<File>): String {
        var result = text
        worktrees.forEach { worktree ->
            listOf(worktree.canonicalPath, worktree.absolutePath).forEach { path ->
                result = result.replace("$path/", "./").replace(path, ".")
            }
        }
        return result.replace(runWorktreePattern, "./")
    }

    fun canonicalizePaths(text: String, vararg worktrees: File): String =
        canonicalizePaths(text, worktrees.asList())

    /** Canonicalize paths, then redact values without touching diagnostic structure. */
    fun redact(text: String, worktrees: Iterable<File>): String {
        val canonical = canonicalizePaths(text, worktrees)
        val annotations = redactAnnotationArguments(canonical)
        val values = foundRequiredPattern.replace(annotations) { match ->
            match.groupValues[1] + ": " + VALUE_TOKEN
        }
        return comparisonCallPattern.replace(values) { match ->
            match.value.substringBefore('(') + "(" + VALUE_TOKEN + ")"
        }
    }

    fun redact(text: String, vararg worktrees: File): String = redact(text, worktrees.asList())

    /**
     * Replaces the whole argument list of a sensitive annotation with an opaque
     * category token. The `@` and the annotation name (including a fully-qualified
     * polymorphic qualifier name) are preserved.
     */
    fun redactAnnotationArguments(text: String): String {
        val output = StringBuilder()
        var cursor = 0
        while (cursor < text.length) {
            val match = annotationPattern.find(text, cursor)
            if (match == null) {
                output.append(text, cursor, text.length)
                break
            }
            output.append(text, cursor, match.range.first)
            val open = match.range.last
            val close = matchingCloseParen(text, open)
            if (close == null) {
                output.append(text, match.range.first, text.length)
                break
            }
            val name = match.groupValues[1]
            output.append(text, match.range.first, open + 1)
            output.append(if (name in contractSimpleNames) CONTRACT_TOKEN else BOUND_TOKEN)
            output.append(')')
            cursor = close + 1
        }
        return output.toString()
    }

    /** Index of the `)` matching the `(` at [open], respecting quoted literals and comments. */
    private fun matchingCloseParen(text: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < text.length) {
            when (val ch = text[i]) {
                '"', '\'' -> {
                    i = skipQuoted(text, i, ch)
                    continue
                }
                '/' -> when (text.getOrNull(i + 1)) {
                    '/' -> {
                        i += 2
                        while (i < text.length && text[i] != '\n') i++
                        continue
                    }
                    '*' -> {
                        i += 2
                        while (i + 1 < text.length && !(text[i] == '*' && text[i + 1] == '/')) i++
                        i = minOf(i + 2, text.length)
                        continue
                    }
                }
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

    /** Index just past the closing quote, honouring backslash escapes. */
    private fun skipQuoted(text: String, start: Int, quote: Char): Int {
        var i = start + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                quote -> return i + 1
                else -> i++
            }
        }
        return text.length
    }
}
