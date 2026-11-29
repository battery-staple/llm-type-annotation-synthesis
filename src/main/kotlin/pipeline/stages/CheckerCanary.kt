package pipeline.stages

import java.io.File
import java.nio.file.Files
import pipeline.runners.outputShowsCheckerCrash
import pipeline.util.Env
import pipeline.util.Processes

/**
 * Outcome of the harness-side Checker canary.
 *
 * [invoked] distinguishes "the Checker compiler ran" from "we could not even
 * start it"; [harnessFailure] further narrows the latter to a broken harness or
 * installation (as opposed to a rejected qualifier hierarchy). Only a clean,
 * invoked run passes.
 */
data class CheckerCanaryResult(
    val invoked: Boolean,
    val exitCode: Int,
    val output: String,
    val problem: String?,
    val harnessFailure: Boolean = false,
) {
    val passed: Boolean get() = problem == null && !harnessFailure
}

/**
 * Compiles one tiny annotated source with the vendored Checker Framework.
 *
 * The purpose is not to type-check the benchmark: it is to force the selected
 * processor to build its qualifier hierarchy before the synthesized JAR is
 * accepted. A malformed hierarchy (most notably a root with no `@SubtypeOf({})`
 * edge) crashes Checker before it emits any source diagnostics, which would
 * otherwise look like a clean run with zero errors.
 *
 * The Checker Framework is launched directly with `java -jar checker.jar`, which
 * is exactly what its `checker/bin/javac` shell wrapper ends up doing. The
 * wrapper is deliberately bypassed: it re-parses its command with `eval`, so an
 * installation path containing a space (e.g. "CS 6158") splits the -jar path and
 * Java fails before Checker ever starts. ProcessBuilder receives an argument
 * list here, so paths with spaces are passed through intact.
 */
object CheckerCanary {
    const val DEFAULT_TIMEOUT_SECONDS: Long = 120L
    private const val CANARY_CLASS_NAME = "SynthesisCheckerCanary"
    private const val POLY_CANARY_CLASS_NAME = "SynthesisCheckerCanaryPoly"
    /** In a source comment only: genuine checker output never echoes source text. */
    const val POLY_CANARY_SOURCE_SENTINEL = "POLY_CANARY_SOURCE_SENTINEL_7F3A2C"

    // Java launcher errors: the JVM never reached CheckerMain. Checker crash
    // markers take precedence, so a genuine hierarchy failure stays classified
    // as a rejection rather than a harness problem.
    private val launcherFailurePattern = Regex(
        """Unable to access jarfile|Could not find or load main class|Invalid or corrupt jarfile|no main manifest attribute|Could not create the Java Virtual Machine|Unrecognized option:|A JNI error has occurred|ClassNotFoundException""",
        RegexOption.IGNORE_CASE,
    )

    fun run(
        checkerHome: File,
        customQualsJar: File,
        checkerQualJar: File,
        processor: String,
        qualifiers: List<Fqcn>,
        javaHome: String? = null,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    ): CheckerCanaryResult {
        if (qualifiers.isEmpty()) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "checker canary needs at least one discovered qualifier for -Aquals",
            )
        }
        val checkerJar = File(checkerHome, "checker/dist/checker.jar")
        if (!checkerJar.isFile) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "checker canary could not start: checker JAR ${checkerJar.absolutePath} is missing",
                harnessFailure = true,
            )
        }
        val java = javaExecutable(javaHome)
        if (java == null) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "checker canary could not start: Java executable is missing or not executable (javaHome=${javaHome ?: "<unset>"})",
                harnessFailure = true,
            )
        }

        val workDir = Files.createTempDirectory("synthesis-checker-canary-").toFile()
        return try {
            val source = workDir.resolve("$CANARY_CLASS_NAME.java")
            // Fully qualified annotation: no imports to get wrong, and the
            // annotation is enough to make Checker initialize its hierarchy.
            source.writeText(
                buildString {
                    append("// Harness-side canary; never published as part of the bundle.\n")
                    append("final class $CANARY_CLASS_NAME {\n")
                    append("    @${qualifiers.first().value} Object sample;\n")
                    append("}\n")
                },
            )
            val classesDir = workDir.resolve("classes").also { it.mkdirs() }
            val classpath = listOf(customQualsJar.absolutePath, checkerQualJar.absolutePath)
                .joinToString(File.pathSeparator)
            val command = listOf(
                java.absolutePath,
                "-jar", checkerJar.absolutePath,
                "-cp", classpath,
                "-processor", processor,
                "-Aquals=" + qualifiers.joinToString(",") { it.value },
                "-d", classesDir.absolutePath,
                source.absolutePath,
            )
            val result = try {
                Processes.run(command, workDir, timeoutSeconds = timeoutSeconds)
            } catch (t: Throwable) {
                return CheckerCanaryResult(
                    invoked = false,
                    exitCode = -1,
                    output = "",
                    problem = "checker canary could not start: invocation threw: ${t.message}",
                    harnessFailure = true,
                )
            }
            val output = result.output
            val crashed = outputShowsCheckerCrash(output)
            val harnessProblem = !crashed && launcherFailurePattern.containsMatchIn(output)
            val problem = when {
                result.timedOut -> "checker canary timed out after ${timeoutSeconds}s"
                crashed -> "checker canary crashed: ${output.take(2000)}"
                harnessProblem -> "checker canary could not start: ${output.take(2000)}"
                result.exitCode != 0 -> "checker canary exited with code ${result.exitCode}: ${output.take(2000)}"
                else -> null
            }
            CheckerCanaryResult(
                invoked = !harnessProblem,
                exitCode = result.exitCode,
                output = output,
                problem = problem,
                harnessFailure = harnessProblem,
            )
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    /** Diagnostic categories the contract canary must observe in checker output. */
    val contractDiagnosticCategories: List<String> = listOf(
        "contracts.precondition",
        "contracts.postcondition",
        "contracts.conditional.postcondition",
    )

    /**
     * Forces the selected processor to evaluate all three method-contract kinds.
     *
     * Unlike [run], a successful run is expected to report contract diagnostics
     * and therefore exits nonzero: the pass criterion is the presence of all
     * three categories with no crash, launch failure, timeout or ordinary compile
     * error. A contract whose qualifier is not in `-Aquals` is silently ignored,
     * which is why each category must be asserted explicitly.
     */
    fun runContractsCanary(
        checkerHome: File,
        customQualsJar: File,
        checkerQualJar: File,
        processor: String,
        qualifiers: List<Fqcn>,
        rootQualifier: Fqcn,
        bottomQualifier: Fqcn,
        javaHome: String? = null,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    ): CheckerCanaryResult {
        if (qualifiers.isEmpty()) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "contract canary needs at least one discovered qualifier for -Aquals",
            )
        }
        val checkerJar = File(checkerHome, "checker/dist/checker.jar")
        if (!checkerJar.isFile) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "checker canary could not start: checker JAR ${checkerJar.absolutePath} is missing",
                harnessFailure = true,
            )
        }
        val java = javaExecutable(javaHome)
        if (java == null) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "checker canary could not start: Java executable is missing or not executable (javaHome=${javaHome ?: "<unset>"})",
                harnessFailure = true,
            )
        }

        val workDir = Files.createTempDirectory("synthesis-checker-contract-canary-").toFile()
        return try {
            val source = workDir.resolve("SynthesisCheckerCanaryContracts.java")
            val bottom = bottomQualifier.value
            val root = rootQualifier.value
            source.writeText(
                buildString {
                    append("// Harness-side contract canary; never published as part of the bundle.\n")
                    append("import org.checkerframework.framework.qual.EnsuresQualifier;\n")
                    append("import org.checkerframework.framework.qual.EnsuresQualifierIf;\n")
                    append("import org.checkerframework.framework.qual.RequiresQualifier;\n")
                    append("final class SynthesisCheckerCanaryContracts {\n")
                    append("    @RequiresQualifier(expression=\"#1\", qualifier=$bottom.class)\n")
                    append("    static void requireBottom(@$root Object p) {}\n")
                    append("    @EnsuresQualifier(expression=\"#1\", qualifier=$bottom.class)\n")
                    append("    static void ensureBottom(@$root Object p) {}\n")
                    append("    @EnsuresQualifierIf(result=true, expression=\"#1\", qualifier=$bottom.class)\n")
                    append("    static boolean impliesBottom(@$root Object p) { return true; }\n")
                    append("    static void call(@$root Object p) {\n")
                    append("        requireBottom(p);\n")
                    append("        ensureBottom(p);\n")
                    append("        impliesBottom(p);\n")
                    append("    }\n")
                    append("}\n")
                },
            )
            val classesDir = workDir.resolve("classes").also { it.mkdirs() }
            val classpath = listOf(customQualsJar.absolutePath, checkerQualJar.absolutePath)
                .joinToString(File.pathSeparator)
            val command = listOf(
                java.absolutePath,
                "-jar", checkerJar.absolutePath,
                "-cp", classpath,
                "-processor", processor,
                "-Aquals=" + qualifiers.joinToString(",") { it.value },
                "-d", classesDir.absolutePath,
                source.absolutePath,
            )
            val result = try {
                Processes.run(command, workDir, timeoutSeconds = timeoutSeconds)
            } catch (t: Throwable) {
                return CheckerCanaryResult(
                    invoked = false,
                    exitCode = -1,
                    output = "",
                    problem = "checker canary could not start: invocation threw: ${t.message}",
                    harnessFailure = true,
                )
            }
            val output = result.output
            val crashed = outputShowsCheckerCrash(output)
            val harnessProblem = !crashed && launcherFailurePattern.containsMatchIn(output)
            val missing = contractDiagnosticCategories.filterNot { it in observedContractCategories(output) }
            val genericError = firstGenericCompileError(output)
            // Deliberately no `exitCode != 0` rule: genuine contract diagnostics
            // are checker errors, so a passing contract canary exits nonzero.
            val problem = when {
                result.timedOut -> "contract canary timed out after ${timeoutSeconds}s"
                crashed -> "contract canary crashed: ${output.take(2000)}"
                harnessProblem -> "contract canary could not start: ${output.take(2000)}"
                genericError != null -> "contract canary compile error: ${genericError.take(500)}"
                missing.isNotEmpty() ->
                    "contract canary is missing diagnostic categories: ${missing.joinToString(", ")}; " +
                        "output: ${output.take(1000)}"
                else -> null
            }
            CheckerCanaryResult(
                invoked = !harnessProblem,
                exitCode = result.exitCode,
                output = output,
                problem = problem,
                harnessFailure = harnessProblem,
            )
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    /**
     * Proves that the pinned Checker Framework actually enforces purity annotations.
     *
     * Purity evidence is deliberately narrow: the exact diagnostic category for a
     * field assignment inside a @Pure/@SideEffectFree method. Like the other
     * inverted canaries, a genuine diagnostic exits nonzero, so no `exitCode != 0`
     * failure rule is applied. This proves the processor/flag are live; it does not
     * prove the purity of synthesized helpers, which is guaranteed by the certified
     * template digest instead.
     */
    fun runPurityCanary(
        checkerHome: File,
        checkerQualJar: File,
        javaHome: String? = null,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    ): CheckerCanaryResult {
        val checkerJar = File(checkerHome, "checker/dist/checker.jar")
        if (!checkerJar.isFile) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "purity canary could not start: checker JAR ${checkerJar.absolutePath} is missing",
                harnessFailure = true,
            )
        }
        val java = javaExecutable(javaHome)
            ?: return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "purity canary could not start: Java executable is missing or not executable",
                harnessFailure = true,
            )
        val workDir = Files.createTempDirectory("synthesis-purity-canary-").toFile()
        return try {
            val source = workDir.resolve("SynthesisCheckerCanaryPurity.java")
            source.writeText(
                """
                // Harness-side purity canary; never published as part of the bundle.
                import org.checkerframework.dataflow.qual.Pure;
                import org.checkerframework.dataflow.qual.SideEffectFree;
                final class SynthesisCheckerCanaryPurity {
                    private static int changed;
                    @Pure @SideEffectFree
                    static boolean impure() { changed = 1; return changed == 1; }
                }
                """.trimIndent(),
            )
            val classesDir = workDir.resolve("classes").also { it.mkdirs() }
            val command = listOf(
                java.absolutePath,
                "-jar", checkerJar.absolutePath,
                "-cp", checkerQualJar.absolutePath,
                "-processor", "org.checkerframework.framework.util.PurityChecker",
                "-AcheckPurityAnnotations",
                "-d", classesDir.absolutePath,
                source.absolutePath,
            )
            val result = try {
                Processes.run(command, workDir, timeoutSeconds = timeoutSeconds)
            } catch (t: Throwable) {
                return CheckerCanaryResult(
                    invoked = false,
                    exitCode = -1,
                    output = "",
                    problem = "purity canary could not start: invocation threw: ${t.message}",
                    harnessFailure = true,
                )
            }
            val output = result.output
            val expected = "purity.not.deterministic.not.sideeffectfree.assign.field"
            val observed = output.lineSequence().mapNotNull { raw ->
                val match = checkerDiagnosticPattern.matchEntire(raw.trim()) ?: return@mapNotNull null
                val (_, _, _, category, _) = match.destructured
                category.takeIf { it == expected }
            }.toSet()
            val generic = firstGenericCompileError(output) { line ->
                checkerDiagnosticPattern.matchEntire(line.trim()) != null
            }
            val problem = when {
                result.timedOut -> "purity canary timed out after ${timeoutSeconds}s"
                outputShowsCheckerCrash(output) -> "purity canary crashed: ${output.take(2000)}"
                !outputShowsCheckerCrash(output) && launcherFailurePattern.containsMatchIn(output) ->
                    "purity canary could not start: ${output.take(2000)}"
                generic != null -> "purity canary compile error: ${generic.take(500)}"
                observed.isEmpty() -> "purity canary did not observe $expected; output: ${output.take(1000)}"
                else -> null
            }
            CheckerCanaryResult(
                invoked = !launcherFailurePattern.containsMatchIn(output),
                exitCode = result.exitCode,
                output = output,
                problem = problem,
                harnessFailure = !outputShowsCheckerCrash(output) && launcherFailurePattern.containsMatchIn(output),
            )
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    /**
     * Proves a declarative polymorphic qualifier is actually active in Checker.
     *
     * The generated source declares a poly identity method, calls it once in a
     * type-correct context and once in a deliberately ill-typed context, and
     * requires a diagnostic on the second call but none on the first. Like the
     * contract canary, a pass normally exits nonzero, so no `exitCode != 0`
     * rule is applied: only crash markers, launcher failures, timeouts, echoed
     * source, generic compile errors, and exit codes above 1 are rejected.
     */
    fun runPolymorphismCanary(
        checkerHome: File,
        customQualsJar: File,
        checkerQualJar: File,
        processor: String,
        qualifiers: List<Fqcn>,
        polyQualifier: Fqcn,
        rootQualifier: Fqcn,
        bottomQualifier: Fqcn,
        javaHome: String? = null,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS,
    ): CheckerCanaryResult {
        if (qualifiers.isEmpty()) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "polymorphism canary needs at least one discovered qualifier for -Aquals",
            )
        }
        val checkerJar = File(checkerHome, "checker/dist/checker.jar")
        if (!checkerJar.isFile) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "checker canary could not start: checker JAR ${checkerJar.absolutePath} is missing",
                harnessFailure = true,
            )
        }
        val java = javaExecutable(javaHome)
        if (java == null) {
            return CheckerCanaryResult(
                invoked = false,
                exitCode = -1,
                output = "",
                problem = "checker canary could not start: Java executable is missing or not executable (javaHome=${javaHome ?: "<unset>"})",
                harnessFailure = true,
            )
        }

        val workDir = Files.createTempDirectory("synthesis-poly-canary-").toFile()
        return try {
            val source = workDir.resolve("$POLY_CANARY_CLASS_NAME.java")
            val poly = polyQualifier.value
            val root = rootQualifier.value
            val bottom = bottomQualifier.value
            val validCall = "Object ok = id(p);"
            val illTypedCall = "Object bad = id(p);"
            val sourceText = buildString {
                append("// Harness-side polymorphic-qualifier canary; never published as part of the bundle.\n")
                append("// $POLY_CANARY_SOURCE_SENTINEL\n")
                append("final class $POLY_CANARY_CLASS_NAME {\n")
                append("    static @$poly Object id(@$poly Object p) { return p; }\n")
                append("    static void valid(@$root Object p) {\n")
                append("        @$root $validCall\n")
                append("    }\n")
                append("    static void illTyped(@$root Object p) {\n")
                append("        @$bottom $illTypedCall\n")
                append("    }\n")
                append("}\n")
            }
            source.writeText(sourceText)
            val validLine = sourceText.lineSequence().indexOfFirst { validCall in it } + 1
            val illTypedLine = sourceText.lineSequence().indexOfFirst { illTypedCall in it } + 1
            val classesDir = workDir.resolve("classes").also { it.mkdirs() }
            val classpath = listOf(customQualsJar.absolutePath, checkerQualJar.absolutePath)
                .joinToString(File.pathSeparator)
            val command = listOf(
                java.absolutePath,
                "-jar", checkerJar.absolutePath,
                "-cp", classpath,
                "-processor", processor,
                "-Aquals=" + qualifiers.joinToString(",") { it.value },
                "-d", classesDir.absolutePath,
                source.absolutePath,
            )
            val result = try {
                Processes.run(command, workDir, timeoutSeconds = timeoutSeconds)
            } catch (t: Throwable) {
                return CheckerCanaryResult(
                    invoked = false,
                    exitCode = -1,
                    output = "",
                    problem = "checker canary could not start: invocation threw: ${t.message}",
                    harnessFailure = true,
                )
            }
            val output = result.output
            val crashed = outputShowsCheckerCrash(output)
            val harnessProblem = !crashed && launcherFailurePattern.containsMatchIn(output)
            val echoedSource = POLY_CANARY_SOURCE_SENTINEL in output
            val genericError = firstGenericCompileError(output) { structuredDiagnosticIn(it) }
            val diagnostics = observedCanaryDiagnostics(output)
            val illTypedEvidence = diagnostics.any { it.canaryFile && it.line == illTypedLine }
            val unexpectedValid = diagnostics.any { it.canaryFile && it.line == validLine }
            val problem = when {
                result.timedOut -> "polymorphism canary timed out after ${timeoutSeconds}s"
                crashed -> "polymorphism canary crashed: ${output.take(2000)}"
                harnessProblem -> "checker canary could not start: ${output.take(2000)}"
                echoedSource -> "polymorphism canary source was echoed in checker output: ${output.take(500)}"
                result.exitCode > 1 -> "polymorphism canary exited with code ${result.exitCode}: ${output.take(2000)}"
                genericError != null -> "polymorphism canary compile error: ${genericError.take(500)}"
                unexpectedValid -> "polymorphism canary reported a diagnostic on the valid call at line $validLine: " +
                    "${output.take(1000)}"
                !illTypedEvidence -> "polymorphism canary is missing the expected diagnostic on the " +
                    "ill-typed call at line $illTypedLine: ${output.take(1000)}"
                else -> null
            }
            CheckerCanaryResult(
                invoked = !harnessProblem,
                exitCode = result.exitCode,
                output = output,
                problem = problem,
                harnessFailure = harnessProblem,
            )
        } finally {
            runCatching { workDir.deleteRecursively() }
        }
    }

    /** A parsed Checker diagnostic, used to correlate evidence with source lines. */
    private data class CanaryDiagnostic(
        val canaryFile: Boolean,
        val line: Int,
        val category: String,
        val message: String,
    )

    private fun observedCanaryDiagnostics(output: String): List<CanaryDiagnostic> = output.lineSequence()
        .mapNotNull { raw ->
            val match = checkerDiagnosticPattern.matchEntire(raw.trim()) ?: return@mapNotNull null
            val (file, line, _, category, message) = match.destructured
            if (category.isEmpty()) return@mapNotNull null
            CanaryDiagnostic(
                canaryFile = file.substringAfterLast(File.separatorChar) == "$POLY_CANARY_CLASS_NAME.java" ||
                    file.endsWith("/$POLY_CANARY_CLASS_NAME.java"),
                line = line.toIntOrNull() ?: -1,
                category = category,
                message = message,
            )
        }
        .toList()

    /** True only for a line with a real category, i.e. a genuine Checker diagnostic. */
    private fun structuredDiagnosticIn(rawLine: String): Boolean {
        val match = checkerDiagnosticPattern.matchEntire(rawLine.trim()) ?: return false
        val (_, _, _, category, _) = match.destructured
        return category.isNotEmpty()
    }

    /**
     * Mirrors `BuildRunner.checkerLinePattern`: a Checker diagnostic has the form
     * `<file>.java:<line>: error|warning: [<category>] <message>`. The pattern
     * already restricts severity to error/warning. Parsing each line (instead of
     * searching the whole output) keeps a category echoed in a note or in source
     * text from counting as an observed contract diagnostic.
     */
    private val checkerDiagnosticPattern = Regex(
        """^(.+\.java):(\d+):\s*(error|warning):\s*(?:\[([^\]]+)\]\s*)?(.*)$"""
    )

    /** The exact contract category, but only for a real diagnostic line. */
    private fun contractCategoryIn(rawLine: String): String? {
        val match = checkerDiagnosticPattern.matchEntire(rawLine.trim()) ?: return null
        val (_, _, _, category, _) = match.destructured
        return category.takeIf { it in contractDiagnosticCategories }
    }

    private fun observedContractCategories(output: String): Set<String> = output.lineSequence()
        .mapNotNull(::contractCategoryIn)
        .toSet()

    /**
     * An `error:` line is a generic compile error unless it is a genuine contract
     * diagnostic line. A line that merely mentions a bracketed category is not
     * exempt: only the structured diagnostic form suppresses it.
     */
    private fun firstGenericCompileError(
        output: String,
        exempt: (String) -> Boolean = { contractCategoryIn(it) != null },
    ): String? = output.lineSequence()
        .map { it.trim() }
        .firstOrNull { line ->
            line.indexOf("error:", ignoreCase = true) >= 0 && !exempt(line)
        }

    private fun javaExecutable(javaHome: String?): File? {
        val home = javaHome?.takeIf { it.isNotBlank() }?.let(::File)
            ?: Env.get("JAVA_HOME")?.takeIf { it.isNotBlank() }?.let(::File)
            ?: System.getProperty("java.home")?.let(::File)
            ?: return null
        val name = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "bin/java.exe"
        } else {
            "bin/java"
        }
        return File(home, name).takeIf { it.isFile && it.canExecute() }
    }
}
