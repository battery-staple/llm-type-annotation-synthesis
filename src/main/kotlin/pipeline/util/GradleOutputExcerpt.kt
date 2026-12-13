package pipeline.util

/**
 * Cuts Gradle output down to the part an agent can act on, before it goes into
 * a prompt or feedback with a size cap.
 *
 * The head of the output is usually noise. In a build container Gradle 9 prints
 * a deprecation warning with a full stack trace for each `-P` toolchain
 * property, about 76,000 characters on Agrona, before any task runs. Taking
 * the first N characters therefore kept only that trace. Checker output also
 * mixes warnings in with the errors, and Gradle prints the compiler output a
 * second time under "What went wrong".
 */
object GradleOutputExcerpt {
    /** A javac or checker diagnostic's first line; Gradle's indented echo does not match. */
    private val diagnosticStart = Regex("""^\S.*\.java:\d+:\s*(error|warning):.*$""")
    private val errorStart = Regex("""^\S.*\.java:\d+:\s*error:.*$""")

    /** Lines that end a diagnostic block: summaries and Gradle's own output. */
    private val blockEnd = Regex(
        """^(\d+ (errors?|warnings?)\s*$|> Task |> Configure |FAILURE:|\* |BUILD |\[Incubating]|Note: |\s*$)"""
    )
    private val stackFrame = Regex("""^\s+at \S+\(.*\)\s*$""")
    private val moreFrames = Regex("""^\s+\.\.\. \d+ more\s*$""")
    private val failureAnchor = Regex(
        """^(> Task \S+ FAILED\s*$|\S.*\.java:\d+:\s*error:|\* What went wrong|FAILURE:)"""
    )

    /**
     * Every diagnostic block, errors first and then warnings, each once, cut at
     * whole blocks to [limit] characters. A note says how many were left out.
     * Returns an empty string when the output has no diagnostics.
     */
    fun diagnostics(output: String, limit: Int): String {
        val blocks = LinkedHashSet<String>()
        var current: MutableList<String>? = null
        for (line in output.lines()) {
            when {
                diagnosticStart.matches(line) -> {
                    current?.let { blocks += it.joinToString("\n") }
                    current = mutableListOf(line)
                }
                current == null -> Unit
                blockEnd.containsMatchIn(line) || stackFrame.matches(line) -> {
                    blocks += current!!.joinToString("\n")
                    current = null
                }
                else -> current!!.add(line)
            }
        }
        current?.let { blocks += it.joinToString("\n") }
        if (blocks.isEmpty()) return ""

        val (errors, warnings) = blocks.partition { errorStart.matches(it.lineSequence().first()) }
        val shown = StringBuilder()
        var shownErrors = 0
        var shownWarnings = 0
        for (block in errors + warnings) {
            val needed = block.length + if (shown.isEmpty()) 0 else 1
            if (shown.length + needed > limit) break
            if (shown.isNotEmpty()) shown.append('\n')
            shown.append(block)
            if (shownErrors < errors.size) shownErrors++ else shownWarnings++
        }
        val omittedErrors = errors.size - shownErrors
        val omittedWarnings = warnings.size - shownWarnings
        if (omittedErrors > 0 || omittedWarnings > 0) {
            shown.append("\n[")
                .append(omittedErrors).append(" more error(s) and ")
                .append(omittedWarnings).append(" more warning(s) not shown]")
        }
        return shown.toString()
    }

    /**
     * A failed build: from the first failed task, compiler error or failure
     * summary onward, without stack frames, cut to [limit] characters. Without
     * any of those it keeps the end of the output, where Gradle reports why a
     * build stopped.
     */
    fun failure(output: String, limit: Int): String {
        val lines = output.lines().filterNot { stackFrame.matches(it) || moreFrames.matches(it) }
        val start = lines.indexOfFirst { failureAnchor.containsMatchIn(it) }
        val text = if (start >= 0) {
            lines.drop(start).joinToString("\n").trim().take(limit)
        } else {
            lines.joinToString("\n").trim().takeLast(limit)
        }
        return text
    }

    /** [diagnostics] when the output has any, otherwise [failure]. */
    fun checkerOutput(output: String, limit: Int): String =
        diagnostics(output, limit).ifEmpty { failure(output, limit) }
}
