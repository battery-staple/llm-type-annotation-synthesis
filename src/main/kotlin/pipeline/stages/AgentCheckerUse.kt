package pipeline.stages

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * How an agent session ran the checker: through `run-checker.sh`, which counts
 * against the budget and redacts contract and bound literals, or by hand with
 * `./gradlew checkerPass`, which does neither.
 *
 * Agents may do both (an experiment-design decision, deviations.md), so by-hand
 * runs are recorded rather than prevented. The counts come from the shell
 * commands in the transcript. They are a lower bound: a command the agent wrote
 * to a script and ran later, or ran in a loop, is not counted as often as it ran.
 */
internal object AgentCheckerUse {

    data class Counts(val helperRuns: Int = 0, val byHandRuns: Int = 0) {
        operator fun plus(o: Counts) = Counts(helperRuns + o.helperRuns, byHandRuns + o.byHandRuns)
    }

    /** Counts for one transcript event; zero for anything but a shell tool call. */
    fun of(event: AgentTranscriptEvent, checkerTask: String): Counts {
        if (event.eventType != AgentEventType.TOOL_CALL) return Counts()
        val command = (event.toolArguments?.get("command") as? JsonPrimitive)?.contentOrNull ?: return Counts()
        return count(command, checkerTask)
    }

    fun count(command: String, checkerTask: String): Counts =
        simpleCommands(command.replace("\\\n", " ")).fold(Counts()) { sum, raw ->
            val text = stripPrefixes(raw)
            val nested = NESTED_SHELL.find(text)?.groupValues?.get(2)
            sum + when {
                nested != null -> count(nested, checkerTask)
                HELPER.containsMatchIn(text) -> Counts(helperRuns = 1)
                GRADLE.containsMatchIn(text) && runsTask(text, checkerTask) -> Counts(byHandRuns = 1)
                else -> Counts()
            }
        }

    /** `checkerPass` or `:core:checkerPass` as a whole argument. */
    private fun runsTask(text: String, task: String): Boolean =
        text.split(Regex("\\s+")).drop(1).any { it.trim('"', '\'') == task || it.trim('"', '\'').let { a -> a.startsWith(":") && a.endsWith(":$task") } }

    private val ASSIGNMENT = Regex("""^(?:'[\w.]+=[^']*'|"[\w.]+=[^"]*"|[\w.]+=(?:"[^"]*"|'[^']*'|[^\s"'])*)\s+""")
    private val WRAPPER = Regex("""^(?:exec|time|nohup|env|command|then|do|else|!|timeout(?:\s+-[ks]\s+\S+|\s+-\S+)*\s+\S+)\s+""")
    private val NESTED_SHELL = Regex("""^(?:\S*/)?(?:bash|sh|zsh)\s+-\w*c\s+(["'])(.*)\1""", RegexOption.DOT_MATCHES_ALL)
    private val HELPER = Regex("""^(?:(?:\S*/)?(?:bash|sh)\s+(?:-\w+\s+)*)?(?:\S*/)?run-checker\.sh(?:\s|$)""")
    private val GRADLE = Regex("""^(?:(?:\S*/)?(?:bash|sh)\s+)?(?:\S*/)?gradlew?(?:\s|$)""")

    /** Leading `VAR=value` assignments and commands that run another command. */
    private fun stripPrefixes(raw: String): String {
        var text = raw.trim()
        while (true) {
            val next = text.replaceFirst(ASSIGNMENT, "").replaceFirst(WRAPPER, "").trimStart('{', ' ', '\t')
            if (next == text) return text
            text = next
        }
    }

    /** Splits at unquoted `;`, `&`, `|`, newlines, parentheses, and backticks. */
    private fun simpleCommands(command: String): List<String> {
        val out = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                c == '\\' && quote != '\'' && i + 1 < command.length -> { current.append(c).append(command[i + 1]); i++ }
                quote != null -> { current.append(c); if (c == quote) quote = null }
                c == '"' || c == '\'' -> { quote = c; current.append(c) }
                // `2>&1` and `>&2` are redirections, not separators.
                c == '&' && i > 0 && command[i - 1] == '>' -> current.append(c)
                c in ";&|\n()`" -> { out += current.toString(); current.clear() }
                else -> current.append(c)
            }
            i++
        }
        out += current.toString()
        return out.filter { it.isNotBlank() }
    }
}
