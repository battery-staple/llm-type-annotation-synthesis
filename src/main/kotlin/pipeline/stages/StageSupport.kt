package pipeline.stages

import com.github.javaparser.StaticJavaParser
import com.github.javaparser.ast.CompilationUnit
import com.github.javaparser.ast.body.AnnotationDeclaration
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration
import com.github.javaparser.ast.body.MethodDeclaration
import com.github.javaparser.ast.expr.AnnotationExpr
import com.github.javaparser.ast.expr.MarkerAnnotationExpr
import com.github.javaparser.ast.expr.NormalAnnotationExpr
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.delay
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import mu.KotlinLogging
import pipeline.config.BuildSection
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.GuardTemplateCatalog
import pipeline.db.AgentTurnRecord
import pipeline.db.AnnotationPlacementRecord
import pipeline.db.LlmInvocationRecord
import pipeline.db.RetryEvent
import pipeline.ports.AgentRunResult
import pipeline.ports.AgentRunner
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.runners.BuildMetrics
import pipeline.util.Git
import pipeline.util.PipelineJson

/**
 * Every [BuildSection] field the build runner reads, for inclusion in a
 * stage cache key.
 *
 * Hashing only the "obvious" task is not enough: `runTests` compiles first and
 * derives `cleanTest` from `testTask`, `runChecker` honours `checkerTask`, and
 * every task is project-qualified by `subproject`. A stage that shells out to
 * the runner must key all of these or it can reuse a bundle produced by a
 * different build configuration.
 */
internal fun buildConfigSlice(build: BuildSection): Map<String, Any?> = buildMap {
    put("build_tool", build.tool)
    put("gradle_wrapper", build.wrapperExecutable)
    put("build_subproject", build.subproject)
    put("compile_task", build.compileTask)
    put("test_task", build.testTask)
    put("checker_task", build.checkerTask)
    if (build.excludedTests.isNotEmpty()) {
        put("excluded_tests", build.excludedTests)
    }
}

/**
 * Cache-key value for the retired `checker.quals` config key. It was always
 * `[]` and is no longer read: every Gradle invocation now takes its qualifiers
 * from the synthesized lattice. Pinning the old slot to its only value keeps
 * existing CAS keys (including LLM-stage bundles) valid.
 */
internal val RETIRED_CHECKER_QUALS_KEY: List<String> = emptyList()

/** Outcome-affecting wall-clock budget used by every Gradle invocation. */
internal fun buildTimeoutConfig(ctx: RunContext): Map<String, Any?> =
    mapOf("build_timeout_ms" to ctx.config.agent.timeoutMs)

/** A different whole-stage retry budget can change whether a stage succeeds. */
internal fun buildStageRetryConfig(ctx: RunContext): Map<String, Any?> =
    mapOf("stage_attempts" to ctx.config.stage.attempts)

object PromptTemplates {
    fun load(name: String): String {
        val resource = PromptTemplates::class.java.getResourceAsStream("/templates/prompts/$name")
            ?: error("Prompt template not found on classpath: templates/prompts/$name")
        return resource.bufferedReader().use { it.readText() }
    }

    fun render(template: String, values: Map<String, String>): String {
        var result = template
        values.forEach { (key, value) ->
            result = result.replace("{{$key}}", value)
        }
        return result
    }

    /**
     * Strict rendering for production prompts. Substitution behaves exactly as in
     * [render], then the rendered text is scanned for any remaining `{{...}}`: a
     * leftover means the template and the value map disagree, or a value itself
     * introduced a placeholder. Neither should ever reach an agent, so fail loudly
     * instead of shipping a prompt with unresolved placeholders.
     */
    fun renderStrict(template: String, values: Map<String, String>): String {
        val result = render(template, values)
        val unresolved = Regex("""\{\{[^{}]+\}\}""")
            .findAll(result)
            .map { it.value }
            .sorted()
            .toList()
        if (unresolved.isNotEmpty()) {
            throw IllegalArgumentException(
                "unresolved prompt placeholder(s): ${unresolved.joinToString(", ")}"
            )
        }
        return result
    }
}

/**
 * Level 3+ polymorphic-qualifier rules, appended by the stages after the shared
 * template has been rendered.
 *
 * The templates deliberately contain no `{{polymorphic_rules}}` placeholder: at
 * L0-L2 this section is the empty string, so rendered prompts stay byte-identical
 * to their pre-Level-3 form. The stage still forwards the variable to the render
 * map (it is simply not consumed by the template).
 */
internal fun polymorphicRulesSection(policy: EffectiveFreedomPolicy): String =
    if (!policy.enabled("polymorphic_qualifiers")) {
        ""
    } else {
        "\n\n## Polymorphic qualifiers\n\n" +
            policy.promptVariables().getValue("polymorphic_rules") + "\n"
    }

/**
 * Level 4 certified-guard rules, appended after rendering. Empty at L0-L3 so
 * the shared template and lower-level prompts stay byte-identical.
 *
 * Helpers are generated by the tooling: this section only lists the selectable
 * template ids and signatures. Bodies are deliberately never rendered.
 */
internal fun guardTemplateRulesSection(policy: EffectiveFreedomPolicy): String {
    if (!policy.enabled("certified_guard_templates")) return ""
    val signatures = GuardTemplateCatalog.templates.sortedBy { it.id }
        .joinToString("\n") { "- `${it.id}`: `${it.signature}`" }
    return buildString {
        append("\n\n## Certified guard templates\n\n")
        append("Certified guard helpers are generated for you. Do not write, edit, or include\n")
        append("helper source. Select at most one template in `guard-decision.json` using its\n")
        append("`templateId`, and supply `literalArguments` as Java string or numeric literals.\n")
        append("Both `@Pure` and `@SideEffectFree` are applied to the generated helper by the\n")
        append("tooling; do not write those annotations, a helper class, a helper method, or a\n")
        append("helper body yourself.\n\n")
        append("Registered template ids and signatures:\n")
        append(signatures)
        append('\n')
    }
}

/**
 * Level 3 external-boundary-stub rules, appended after rendering. Empty whenever
 * the feature is disabled, so lower-level (or explicitly downgraded) prompts stay
 * byte-identical to their pre-Feature form. The rules tell the agent that stubs are
 * harness-owned and that it must not create or edit `.astub` files.
 */
internal fun boundaryRulesSection(policy: EffectiveFreedomPolicy): String =
    if (!policy.enabled("external_boundary_astubs")) "" else
        "\n\n## External boundary stubs\n\n" + policy.promptVariables().getValue("boundary_rules") + "\n"

/**
 * Mutation rules rendered into the two `application.md` bullets that used to be
 * absolute. With neither polymorphic qualifiers nor certified guards enabled the
 * exact legacy strings are returned, so L0-L2 prompts stay byte-identical.
 * Exceptions are gated on `policy.enabled(...)` rather than on the ceiling name:
 * an explicit feature override can enable (or disable) them at any level.
 * When guards are enabled the AST gate admits exactly one literal-only
 * `CertifiedGuards` call as a standalone statement in an existing method body;
 * helper declarations remain forbidden. With the feature disabled the same
 * reference is forbidden outright.
 */
internal fun applicationMutationRules(policy: EffectiveFreedomPolicy): Map<String, String> {
    val legacyAllowed =
        "- ONLY type-use qualifier annotations on declarations/types (fields, parameters,\n" +
            "  return types, type arguments, local types governed by the same lattice)."
    val legacyImmutable =
        "- Never change executable statements, expressions, method bodies, signatures,\n" +
            "  declarations, initializers, or control flow."

    val poly = policy.enabled("polymorphic_qualifiers")
    val guards = policy.enabled("certified_guard_templates")
    if (!poly && !guards) {
        return mapOf(
            "allowed_annotation_positions" to legacyAllowed,
            "immutable_code_rule" to legacyImmutable,
        )
    }

    val allowed = if (poly) {
        legacyAllowed + " Polymorphic qualifier annotations are also permitted in method " +
            "signatures, bodies, and generic type arguments as described in the " +
            "Polymorphic qualifiers section."
    } else {
        legacyAllowed
    }

    val immutable = buildString {
        if (poly) {
            append("- Never change executable statements, expressions, method bodies,\n")
            append("  initializers, or control flow; signatures may change only for\n")
            append("  policy-authorized annotation placements, including polymorphic qualifiers.\n")
            append("  Declarations may change only through those annotations and their imports.")
        } else {
            append(legacyImmutable)
        }
        if (guards) {
            append(" The one additional executable edit allowed is a standalone statement\n")
            append("  `CertifiedGuards.<method>(literal, ...)` inside a method body that already\n")
            append("  exists, where `<method>` is one of `matches`, `inRange`, or `isMember` and\n")
            append("  every argument is a Java string or numeric literal. Do not declare helper\n")
            append("  classes or methods, and do not use variables, casts, nested calls, field\n")
            append("  access, or other expressions as arguments. At most one such call may be added.")
        } else if (poly) {
            append(" Do not reference `CertifiedGuards` or add guard-helper declarations or\n")
            append("  calls; that feature is not enabled for this run.")
        }
    }
    return mapOf(
        "allowed_annotation_positions" to allowed,
        "immutable_code_rule" to immutable,
    )
}

object TelemetryIds {
    fun id(): String = UUID.randomUUID().toString()
}

/**
 * Human-readable reason an agent invocation failed. The runner records CLI
 * stderr as a transcript MESSAGE on nonzero exit; surface it so a bad model ID
 * or auth failure is not reported as a missing output file.
 */
fun agentFailureMessage(result: AgentRunResult): String? {
    if (!result.timedOut && result.exitCode == 0) return null
    val messages = result.transcript.asReversed().filter {
        it.eventType == AgentEventType.MESSAGE && !it.content.isNullOrBlank()
    }
    val detail = messages.firstOrNull { it.content!!.startsWith("stderr:") }?.content
        ?: messages.firstOrNull()?.content
    return buildString {
        append(if (result.timedOut) "agent timed out" else "agent exited with code ${result.exitCode}")
        if (detail != null) append(": ").append(detail.take(2000))
    }
}

/**
 * A nonzero exit with no completed agent step means the CLI never started the
 * model loop (bad model name, auth failure, missing executable). Retrying the
 * same input cannot help, so stages halt instead of burning retry attempts.
 */
fun agentStartupFailure(result: AgentRunResult): String? =
    agentFailureMessage(result)?.takeIf { !result.timedOut && result.stepsCounted == 0 }

private val stageSupportLogger = KotlinLogging.logger {}

/**
 * Retry budget for transient provider/network startup failures (such as
 * `provider.no-route` / `Model unavailable`, HTTP 429/5xx, or connection resets)
 * where the agent exited before completing any step.
 */
data class AgentStartupRetryConfig(
    val maxRetries: Int = DEFAULT_STARTUP_RETRIES,
    val backoffBaseMs: Long = DEFAULT_STARTUP_BACKOFF_MS,
) {
    init {
        require(maxRetries >= 0) { "startup maxRetries must be non-negative" }
        require(backoffBaseMs >= 0L) { "startup backoffBaseMs must be non-negative" }
    }

    companion object {
        const val DEFAULT_STARTUP_RETRIES = 3
        const val DEFAULT_STARTUP_BACKOFF_MS = 2_000L
    }
}

internal data class AgentStartupOutcome(
    val result: AgentRunResult,
    val unmeteredSteps: Int,
    val transcript: List<AgentTranscriptEvent>,
    val startupFailure: String? = null,
    val transientExhausted: Boolean = false,
)

private val permanentStartupMarkers = listOf(
    "unknown model",
    "invalid api key",
    "invalid_api_key",
    "authentication failed",
    "unauthorized",
    "forbidden",
    "permission denied",
    "command not found",
    "no such file or directory",
)

private val transientStartupMarkers = listOf(
    "provider.no-route",
    "model unavailable",
    "rate limit",
    "rate_limit",
    "too many requests",
    "overloaded",
    "temporarily unavailable",
    "service unavailable",
    "bad gateway",
    "gateway timeout",
    "internal server error",
    "connection reset",
    "connection refused",
    "econnreset",
    "econnrefused",
    "etimedout",
    "socket hang up",
    "network error",
    "fetch failed",
    "unable to connect",
    "unexpected eof",
    "broken pipe",
)

private val transientStartupStatusRegex = Regex("""\b(?:429|50[0234]|52[0-4])\b""")

internal fun isTransientStartupFailure(result: AgentRunResult, failureMessage: String): Boolean {
    val combined = buildString {
        append(failureMessage)
        result.transcript.forEach { event ->
            if (event.eventType == AgentEventType.MESSAGE && !event.content.isNullOrBlank()) {
                append('\n').append(event.content)
            }
        }
    }.lowercase()
    if (permanentStartupMarkers.any { it in combined }) return false
    return transientStartupMarkers.any { it in combined } || transientStartupStatusRegex.containsMatchIn(combined)
}

/**
 * Invokes [AgentRunner.runAgent] and retries transient provider/network startup
 * failures (where `stepsCounted == 0`) with exponential backoff without burning
 * a normal stage attempt. Permanent startup failures return immediately so the
 * caller can halt; exhausted transient failures set [AgentStartupOutcome.transientExhausted].
 */
internal suspend fun runAgentWithStartupRetry(
    ctx: RunContext,
    stage: StageName,
    agentRunner: AgentRunner,
    prompt: String,
    cwd: File,
    agentRole: String,
    model: String,
    maxSteps: Int,
    timeoutSeconds: Long,
    seed: Long,
    temperature: Double,
    environment: Map<String, String> = emptyMap(),
    retryConfig: AgentStartupRetryConfig = AgentStartupRetryConfig(),
    onEvent: (suspend (AgentTranscriptEvent) -> Unit)? = null,
): AgentStartupOutcome {
    var totalUnmeteredSteps = 0
    val combinedTranscript = mutableListOf<AgentTranscriptEvent>()
    val maxAttempts = retryConfig.maxRetries + 1
    for (startupAttempt in 0 until maxAttempts) {
        val runResult = agentRunner.runAgent(
            prompt,
            cwd,
            agentRole,
            model,
            maxSteps,
            timeoutSeconds,
            seed,
            temperature,
            environment,
            onEvent,
        )
        totalUnmeteredSteps += runResult.unmeteredSteps
        combinedTranscript += runResult.transcript
        val failure = agentStartupFailure(runResult)
            ?: return AgentStartupOutcome(
                result = runResult,
                unmeteredSteps = totalUnmeteredSteps,
                transcript = combinedTranscript,
            )
        if (!isTransientStartupFailure(runResult, failure)) {
            return AgentStartupOutcome(
                result = runResult,
                unmeteredSteps = totalUnmeteredSteps,
                transcript = combinedTranscript,
                startupFailure = failure,
                transientExhausted = false,
            )
        }
        val willRetry = startupAttempt < retryConfig.maxRetries
        val delayMs = if (willRetry && retryConfig.backoffBaseMs > 0L) {
            retryConfig.backoffBaseMs shl startupAttempt
        } else {
            0L
        }
        runCatching {
            ctx.database.recordRetry(
                RetryEvent(
                    retryId = TelemetryIds.id(),
                    runId = ctx.runId.value,
                    stepId = ctx.stepId,
                    stage = stage.identifier,
                    attemptNumber = startupAttempt + 1,
                    maxAttempts = maxAttempts,
                    willRetry = willRetry,
                    delayMs = delayMs,
                    errorClass = "AgentStartupTransientFailure",
                    errorMessage = failure.take(1000),
                )
            )
        }
        if (!willRetry) {
            stageSupportLogger.warn {
                "Transient agent startup failure in ${stage.identifier} exhausted $maxAttempts attempt(s): $failure"
            }
            return AgentStartupOutcome(
                result = runResult,
                unmeteredSteps = totalUnmeteredSteps,
                transcript = combinedTranscript,
                startupFailure = failure,
                transientExhausted = true,
            )
        }
        stageSupportLogger.warn {
            "Transient agent startup failure in ${stage.identifier} (attempt ${startupAttempt + 1}/$maxAttempts), " +
                "retrying in ${delayMs}ms: $failure"
        }
        if (delayMs > 0L) delay(delayMs)
    }
    error("unreachable")
}

internal const val FLAKY_RETRY_MAX_FAILURES = 3
internal const val FLAKY_RETRY_MIN_EXECUTED = 50

private val testExecutorCrashMarkers = listOf(
    Regex("""Process 'Gradle Test Executor \d+' finished with non-zero exit value"""),
    Regex("""Could not complete execution for Gradle Test Executor"""),
    Regex("""Test process encountered an unexpected problem"""),
    Regex("""TestSuiteExecutionException"""),
)

/**
 * Gradle reports a test worker that died (OOM kill, non-zero System.exit, JVM crash)
 * only in its console output: the exit code is 1 either way, and the classes
 * the worker never reached simply have no XML. Such a run must never be
 * resolved to success, whatever the recorded outcomes say.
 */
internal fun testExecutorCrashed(output: String): Boolean =
    testExecutorCrashMarkers.any { it.containsMatchIn(output) }

internal fun normalizeExcludedTestPattern(raw: String): String =
    raw.trim().replace('#', '.')

internal fun normalizeSuiteTestMethodName(raw: String): String {
    val trimmed = raw.trim()
    val invocation = Regex("""^([A-Za-z_$][\w$]*)\(.*\)(?:\[\d+])?$""").find(trimmed)
    if (invocation != null) return invocation.groupValues[1]
    val indexed = Regex("""^([A-Za-z_$][\w$]*)\[\d+]$""").find(trimmed)
    return indexed?.groupValues?.get(1) ?: trimmed
}

internal fun isTestExcludedByConfig(outcome: TestOutcome, excludedTests: List<String>): Boolean {
    if (excludedTests.isEmpty()) return false
    val normalizedMethod = normalizeSuiteTestMethodName(outcome.testMethod)
    val fqcnMethod = "${outcome.testClass.value}.$normalizedMethod"
    val fqcnRawMethod = "${outcome.testClass.value}.${outcome.testMethod}"
    val simpleMethod = "${outcome.testClass.simpleName}.$normalizedMethod"
    val simpleRawMethod = "${outcome.testClass.simpleName}.${outcome.testMethod}"
    return excludedTests.any { raw ->
        val pattern = normalizeExcludedTestPattern(raw)
        if (pattern.isEmpty()) return@any false
        if ('*' in pattern) {
            val regex = Regex("^" + pattern.split('*').joinToString(".*") { Regex.escape(it) } + "$")
            regex.matches(fqcnMethod) || regex.matches(fqcnRawMethod) ||
                regex.matches(outcome.testClass.value) || regex.matches(simpleMethod)
        } else {
            pattern == outcome.testClass.value ||
                pattern == outcome.testClass.simpleName ||
                pattern == fqcnMethod ||
                pattern == fqcnRawMethod ||
                pattern == simpleMethod ||
                pattern == simpleRawMethod
        }
    }
}

/**
 * Filters excluded tests from [initial] and retries up to [FLAKY_RETRY_MAX_FAILURES]
 * failing tests by class once when at least [FLAKY_RETRY_MIN_EXECUTED] tests
 * executed cleanly, so single-test flakes do not fail `pre_existing_suite`.
 */
internal suspend fun resolvePreExistingSuiteWithFlakeRetry(
    ctx: RunContext,
    metrics: BuildMetrics,
    worktree: File,
    checker: CheckerConfig,
    initial: TestRunResult,
    stageLabel: String,
    isExcluded: (TestOutcome) -> Boolean,
    beforeRetry: (() -> File?)? = null,
): TestRunResult {
    val nonExcluded = initial.outcomes.filterNot(isExcluded)
    val excludedCount = initial.outcomes.size - nonExcluded.size
    val executed = nonExcluded.count { it.status != TestStatus.SKIPPED }
    val failing = nonExcluded.filter { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR }
    if (initial.timedOut || initial.compileFailed || initial.outcomes.isEmpty()) {
        return if (excludedCount == 0) initial else initial.copy(outcomes = nonExcluded, testsFound = nonExcluded.size)
    }
    val executorCrashed = testExecutorCrashed(initial.output)
    if (failing.isEmpty()) {
        // Only a failing excluded test explains a non-zero exit. Without one,
        // or when a test worker died as well, the run broke for another reason
        // (a killed worker, System.exit, a Test-task failure) and must stay
        // unsuccessful so callers report missing evidence, not a clean suite.
        val excludedFailed = initial.outcomes.any {
            isExcluded(it) && (it.status == TestStatus.FAILED || it.status == TestStatus.ERROR)
        }
        val resolvedSuccess = initial.success || (excludedFailed && nonExcluded.isNotEmpty() && !executorCrashed)
        return if (excludedCount == 0 && resolvedSuccess == initial.success) {
            initial
        } else {
            initial.copy(
                success = resolvedSuccess,
                exitCode = if (resolvedSuccess) 0 else initial.exitCode,
                outcomes = nonExcluded,
                testsFound = nonExcluded.size,
            )
        }
    }
    val failingClasses = failing.map { it.testClass }.distinct()
    if (failing.size > FLAKY_RETRY_MAX_FAILURES || executed < FLAKY_RETRY_MIN_EXECUTED) {
        return if (excludedCount == 0) initial else initial.copy(outcomes = nonExcluded, testsFound = nonExcluded.size)
    }

    val preservedXml = beforeRetry?.invoke()
    val retriedByClass = linkedMapOf<Fqcn, List<TestOutcome>>()
    val retryXmls = mutableListOf<File>()
    var allRetriedPassed = true
    for (testClass in failingClasses) {
        val retry = metrics.tests(
            "$stageLabel suite flake retry (${testClass.simpleName})",
            worktree,
            TestCoordinate(testClass, "*"),
            checker,
        )
        retryXmls += retry.xmlPaths
        val retryOutcomes = retry.outcomes.filterNot(isExcluded)
        val retryExecuted = retryOutcomes.count { it.status != TestStatus.SKIPPED }
        val retryFailed = retryOutcomes.filter { it.status == TestStatus.FAILED || it.status == TestStatus.ERROR }
        val classPassed = !retry.timedOut && !retry.compileFailed && retry.success && retryExecuted > 0 && retryFailed.isEmpty()
        if (classPassed) {
            retriedByClass[testClass] = retryOutcomes
        } else {
            allRetriedPassed = false
        }
    }
    runCatching {
        ctx.database.recordRetry(
            RetryEvent(
                retryId = TelemetryIds.id(),
                runId = ctx.runId.value,
                stepId = ctx.stepId,
                stage = stageLabel,
                attemptNumber = 1,
                maxAttempts = 2,
                willRetry = true,
                delayMs = 0L,
                errorClass = when {
                    !allRetriedPassed -> "FlakyTestRetryFailed"
                    executorCrashed -> "FlakyTestRetryPassedAfterCrash"
                    else -> "FlakyTestAbsorbed"
                },
                errorMessage = failing.joinToString("; ") { "${it.testClass.value}.${it.testMethod}" }.take(1000),
            )
        )
    }
    val survivingXmls = (listOfNotNull(preservedXml) + initial.xmlPaths + retryXmls).filter { it.isFile }.distinct()
    if (!allRetriedPassed) {
        return initial.copy(
            outcomes = nonExcluded,
            testsFound = nonExcluded.size,
            xmlPaths = survivingXmls.ifEmpty { initial.xmlPaths },
        )
    }
    if (executorCrashed) {
        stageSupportLogger.warn {
            "$stageLabel pre-existing suite: ${failing.size} failure(s) across ${failingClasses.size} class(es) passed on retry, " +
                "but a test worker crashed, so the run stays unsuccessful"
        }
    } else {
        stageSupportLogger.info {
            "$stageLabel pre-existing suite absorbed ${failing.size} flaky failure(s) across ${failingClasses.size} class(es) on retry"
        }
    }
    val merged = buildList {
        val emittedClasses = mutableSetOf<Fqcn>()
        for (outcome in nonExcluded) {
            val replacement = retriedByClass[outcome.testClass]
            if (replacement != null) {
                if (emittedClasses.add(outcome.testClass)) {
                    addAll(replacement)
                }
            } else {
                add(outcome)
            }
        }
    }
    // A crashed worker left classes unrun. Passing retries clear the recorded
    // failures but cannot vouch for those classes, so the run is reported as
    // unsuccessful with no failing outcome: callers then see missing evidence.
    return initial.copy(
        success = !executorCrashed,
        exitCode = if (executorCrashed) initial.exitCode else 0,
        outcomes = merged,
        testsFound = merged.size,
        xmlPaths = survivingXmls.ifEmpty { initial.xmlPaths },
    )
}

/** Contamination state is shared by every run using the same local checkout. */
internal fun contaminationScopeFor(repoDir: File): String =
    runCatching { repoDir.canonicalPath }.getOrDefault(repoDir.absolutePath)

/**
 * Agents are not OS-sandboxed: they can reach the benchmark checkout even when
 * their working directory is a scratch export. Detect and roll back any such
 * edit after every agent invocation; a contaminated benchmark invalidates the
 * sample and must not be allowed to continue.
 */
fun haltIfBenchmarkRepoDirty(ctx: RunContext, stage: String) {
    val repo = ctx.repoDir
    if (!repo.isDirectory) return
    BenchmarkCheckoutGuard.check(repo, ctx.contaminationScope, stage)
}

/** Serializes contamination detection/rollback and poisons a shared checkout for all runs on it. */
internal object BenchmarkCheckoutGuard {
    private data class State(val lock: Any = Any(), var contaminated: Boolean = false)
    private val states = ConcurrentHashMap<String, State>()

    fun reset(repo: File, scope: String) {
        val key = key(repo, scope)
        val state = states.computeIfAbsent(key) { State() }
        synchronized(state.lock) { state.contaminated = false }
    }

    fun check(repo: File, scope: String, stage: String) {
        val key = key(repo, scope)
        val state = states.computeIfAbsent(key) { State() }
        synchronized(state.lock) {
            if (state.contaminated) throw StageHaltException("$stage stopped: benchmark checkout contamination was already detected")
            val status = try { Git.statusPorcelain(repo) } catch (t: Throwable) {
                state.contaminated = true
                throw StageHaltException("$stage could not verify benchmark checkout cleanliness: ${t.message}")
            }
            if (status.isBlank()) return
            state.contaminated = true
            runCatching { Git.run(repo, "checkout", "--", ".") }
            runCatching { Git.run(repo, "clean", "-fd") }
            throw StageHaltException(
                "$stage modified the benchmark repository; the checkout was rolled back. Status was:\n" + status.take(2000)
            )
        }
    }

    private fun key(repo: File, scope: String): String =
        "${runCatching { repo.canonicalPath }.getOrDefault(repo.absolutePath)}::$scope"
}

data class QualifierInfo(
    val fqcn: Fqcn,
    val packageName: String,
    val simpleName: String,
    val subtypesOf: List<String>,
    /**
     * Whether an `@SubtypeOf` annotation is present at all. This is deliberately
     * distinct from `subtypesOf.isEmpty()`: an omitted annotation and an explicit
     * `@SubtypeOf({})` both yield no parents, but only the latter registers the
     * empty edge the Checker Framework needs to build its hierarchy map.
     */
    val hasSubtypeOf: Boolean,
    /** Structural root of the lattice: an explicit `@SubtypeOf` with no parents. */
    val isTop: Boolean,
    /** Carries `@DefaultQualifierInHierarchy`; at Level 1 this need not be [isTop]. */
    val isDefaultQualifier: Boolean,
    val isBottom: Boolean,
    val typeUse: Boolean,
    val targetType: String = "java.lang.Object",
    /** Carries CF's `@PolymorphicQualifier` meta-annotation. */
    val isPolymorphic: Boolean = false,
    /** Qualifier named by `@PolymorphicQualifier(...)`, as written in source. */
    val polymorphicTarget: String? = null,
    /** Qualifier named by `@QualifierForLiterals(...)`, as written in source. */
    val qualifierForLiterals: String = "",
)

object QualifierDiscovery {
    private const val POLYMORPHIC_QUALIFIER =
        "org.checkerframework.framework.qual.PolymorphicQualifier"
    private const val QUALIFIER_FOR_LITERALS =
        "org.checkerframework.framework.qual.QualifierForLiterals"

    /** Matches a meta-annotation whether imported, simple, or fully qualified. */
    private fun isNamed(annotation: AnnotationExpr, fqcn: String): Boolean {
        val simple = fqcn.substringAfterLast('.')
        val written = annotation.nameAsString
        return written == fqcn || written == simple || written.endsWith(".$simple")
    }

    /** Extracts the qualifier class named by a meta-annotation's `value`. */
    private fun classLiteralValue(annotation: AnnotationExpr): String? {
        val text = when (annotation) {
            is SingleMemberAnnotationExpr -> annotation.memberValue.toString()
            is NormalAnnotationExpr -> annotation.pairs
                .firstOrNull { it.nameAsString == "value" }?.value?.toString()
            else -> null
        } ?: return null
        return Regex("""([A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*)\.class""")
            .find(text)?.groupValues?.get(1)
    }

    fun discover(sourceDir: File): List<QualifierInfo> {
        if (!sourceDir.isDirectory) return emptyList()
        val discovered = sourceDir.walkTopDown()
            .filter { it.isFile && it.extension == "java" }
            .flatMap { file -> discoverInFile(file).asSequence() }
            .sortedBy { it.fqcn.value }
            .toList()
        val parentNames = discovered.flatMap { it.subtypesOf }.toSet()
        return discovered.map { info ->
            info.copy(
                isTop = info.hasSubtypeOf && info.subtypesOf.isEmpty(),
                isBottom = info.subtypesOf.isNotEmpty() && info.simpleName !in parentNames,
            )
        }
    }

    private fun discoverInFile(file: File): List<QualifierInfo> {
        val cu: CompilationUnit = StaticJavaParser.parse(file)
        val pkg = cu.packageDeclaration.map { it.nameAsString }.orElse("")
        return cu.findAll(AnnotationDeclaration::class.java).mapNotNull { declaration ->
            val target = declaration.annotations.firstOrNull { it.nameAsString.endsWith("Target") }
            val typeUse = target?.toString()?.contains("TYPE_USE") == true
            val subtypeAnnotation = declaration.annotations.firstOrNull { it.nameAsString.endsWith("SubtypeOf") }
            val parents = subtypeAnnotation?.let { parseSubtypeOf(it) } ?: emptyList()
            val isDefaultQualifier = declaration.annotations.any {
                it.nameAsString.endsWith("DefaultQualifierInHierarchy")
            }
            val polymorphicMeta = declaration.annotations.firstOrNull {
                isNamed(it, POLYMORPHIC_QUALIFIER)
            }
            val literalsMeta = declaration.annotations.firstOrNull {
                isNamed(it, QUALIFIER_FOR_LITERALS)
            }
            val simple = declaration.nameAsString
            QualifierInfo(
                fqcn = Fqcn(if (pkg.isEmpty()) simple else "$pkg.$simple"),
                packageName = pkg,
                simpleName = simple,
                subtypesOf = parents,
                hasSubtypeOf = subtypeAnnotation != null,
                isTop = false,
                isDefaultQualifier = isDefaultQualifier,
                isBottom = false,
                typeUse = typeUse,
                isPolymorphic = polymorphicMeta != null,
                polymorphicTarget = polymorphicMeta?.let(::classLiteralValue),
                qualifierForLiterals = literalsMeta?.let(::classLiteralValue) ?: "",
            )
        }
    }

    private fun parseSubtypeOf(annotation: AnnotationExpr): List<String> {
        val text = when (annotation) {
            is SingleMemberAnnotationExpr -> annotation.memberValue.toString()
            is NormalAnnotationExpr -> annotation.pairs.firstOrNull { it.nameAsString == "value" }?.value?.toString() ?: ""
            is MarkerAnnotationExpr -> ""
            else -> ""
        }
        return Regex("([A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*)\\.class")
            .findAll(text)
            .map { it.groupValues[1].substringAfterLast('.') }
            .toList()
    }

    /** All TYPE_USE annotations, including the root/default qualifier, for -Aquals. */
    fun typeUseQualifiers(sourceDir: File): List<QualifierInfo> =
        discover(sourceDir).filter { it.typeUse }

    fun packagePrefixes(sourceDir: File): Set<String> =
        discover(sourceDir).filter { it.typeUse }.map { it.packageName }.filter { it.isNotBlank() }.toSet()
}

object QualifierValidator {
    /**
     * While the `annotation_only_sources` restriction is enforced, every top-level
     * type must be an annotation declaration with no elements. Any class, interface,
     * record, enum, or utility method is rejected.
     */
    /** Legacy entry point: identical to passing the level-0 policy. */
    fun validatePureMarkerSources(sourceDir: File): List<String> =
        validatePureMarkerSources(sourceDir, EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))

    /** Annotation-only sources are checked only while that restriction is enabled. */
    fun validatePureMarkerSources(sourceDir: File, policy: EffectiveFreedomPolicy): List<String> {
        if (!sourceDir.isDirectory) return listOf("custom_quals_src/ is missing")
        val annotationOnly = policy.enabled("annotation_only_sources")
        // The restriction is lifted at L3/L4 by the ceiling-rank comparison, but
        // helpers are still only admissible when a feature explicitly permits
        // them. Otherwise L3 would silently become a general-helper level.
        if (!annotationOnly && policy.enabled("certified_guard_templates")) return emptyList()
        val problems = mutableListOf<String>()
        val files = sourceDir.walkTopDown().filter { it.isFile && it.extension == "java" }.toList()
        if (files.isEmpty()) problems += "custom_quals_src/ contains no Java sources"
        files.forEach { file ->
            val cu = runCatching { StaticJavaParser.parse(file) }.getOrElse {
                problems += "${file.name}: parse error: ${it.message}"
                return@forEach
            }
            if (cu.types.isEmpty()) problems += "${file.name}: contains no type declarations"
            cu.types.forEach { type ->
                if (type !is AnnotationDeclaration) {
                    problems += if (annotationOnly) {
                        "${file.name}: top-level ${type.javaClass.simpleName} '${type.nameAsString}' is not an annotation declaration"
                    } else {
                        "${file.name}: helper declarations require the certified_guard_templates feature"
                    }
                } else {
                    if (type.members.isNotEmpty()) {
                        problems += "${file.name}: annotation '${type.nameAsString}' declares members; " +
                            "the 'annotation_only_sources' restriction requires pure markers"
                    }
                }
            }
        }
        return problems
    }

    /**
     * Level 4 admits helper declarations only when they are harness-certified
     * guard templates: one `CertifiedGuards` class, one pure method, and a body
     * exactly matching a registered template. Arbitrary helper code is rejected.
     */
    fun validateCertifiedHelpers(sourceDir: File, policy: EffectiveFreedomPolicy): List<String> {
        if (!policy.enabled("certified_guard_templates")) return emptyList()
        if (!sourceDir.isDirectory) return listOf("custom_quals_src/ is missing")
        val problems = mutableListOf<String>()
        // The harness decision, when present, pins the exact expected bytes.
        // Without it, the source's own template header is re-emitted and compared.
        val decision = listOf(
            sourceDir.resolveSibling(GuardDecision.FILE_NAME),
            sourceDir.resolve(GuardDecision.FILE_NAME),
        ).firstNotNullOfOrNull { file ->
            runCatching { GuardDecisionParser.parse(file, policy) }.getOrNull()
        }
        val expected = if (decision != null && GuardDecisionValidator.validate(decision).isEmpty()) {
            decision.guard?.let { selection ->
                runCatching {
                    GuardTemplateCatalog.emitJava(selection.templateId, selection.literalArguments)
                }.getOrNull()
            }
        } else {
            null
        }
        var emittedFound = false
        sourceDir.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { file ->
            val cu = runCatching { StaticJavaParser.parse(file) }.getOrElse {
                problems += "${file.name}: parse error: ${it.message}"
                return@forEach
            }
            cu.types.filterIsInstance<ClassOrInterfaceDeclaration>().forEach { type ->
                if (type.nameAsString != "CertifiedGuards") {
                    problems += "${file.name}: helper class '${type.nameAsString}' is not a certified guard template"
                    return@forEach
                }
                emittedFound = true
                val source = file.readText()
                val matches = if (expected != null) {
                    source == expected
                } else {
                    GuardTemplateCatalog.isHarnessEmitted(source)
                }
                if (!matches) {
                    problems += "${file.name}: helper source is not a byte-exact harness-emitted certified template"
                }
            }
        }
        if (expected != null && !emittedFound) {
            problems += "guard decision requires the harness-emitted CertifiedGuards.java; " +
                "delete any agent-authored helper and let the harness generate it"
        }
        return problems
    }

    fun certifiedHelperCount(sourceDir: File, policy: EffectiveFreedomPolicy): Int =
        if (!policy.enabled("certified_guard_templates") || !sourceDir.isDirectory) 0 else
            sourceDir.walkTopDown().filter { it.isFile && it.extension == "java" }.sumOf { file ->
                runCatching { StaticJavaParser.parse(file).types.count { it is ClassOrInterfaceDeclaration } }
                    .getOrDefault(0)
            }

    /**
     * Helpers are not admissible while annotation-only sources are enforced.
     *
     * `annotation_only_sources` ships as a required restriction at level 2, so
     * it is enabled at every supported ceiling (level0/1/2) and cannot be set
     * to `disabled`. Under the default policy the count is therefore always 0,
     * which is why the telemetry field mirrors the former hardcoded zero. Only
     * an explicit feature-level downgrade relaxes the restriction enough for
     * real helpers to be counted.
     */
    fun helperCount(sourceDir: File, policy: EffectiveFreedomPolicy): Int =
        if (policy.enabled("annotation_only_sources")) 0 else helperCount(sourceDir)

    fun helperCount(sourceDir: File): Int {
        if (!sourceDir.isDirectory) return 0
        return sourceDir.walkTopDown().filter { it.isFile && it.extension == "java" }.sumOf { file ->
            runCatching {
                StaticJavaParser.parse(file).types.count { it !is AnnotationDeclaration }
            }.getOrDefault(0)
        }
    }

    /**
     * Structural validation for a custom marker hierarchy. Compilation only
     * proves the annotations are legal Java; this proves they form a single-root /
     * single-bottom strict lattice.
     *
     * Every qualifier must carry an explicit `@SubtypeOf`: the root must declare
     * `@SubtypeOf({})`, otherwise the Checker Framework omits it from its
     * directSuperMap and crashes before reporting any source diagnostics.
     *
     * The lattice root is a structural notion (empty `@SubtypeOf`), distinct from
     * the default qualifier marked `@DefaultQualifierInHierarchy`. The
     * `default_qualifier_must_be_root` restriction, when enforced, requires those to
     * be the same qualifier; otherwise the default may sit anywhere in the lattice.
     * The Checker Framework only requires exactly one default per hierarchy, and a
     * non-root default is legal (it may merely produce an
     * `inconsistent.constructor.type` warning).
     */
    /** Legacy entry point: identical to passing a policy with the given ceiling. */
    fun validateTypeUseLattice(
        sourceDir: File,
        freedomLevel: FreedomLevel = FreedomLevel.LEVEL_0,
    ): List<String> = validateTypeUseLattice(
        sourceDir,
        EffectiveFreedomPolicy(freedomLevel, emptyMap()),
    )

    fun validateTypeUseLattice(
        sourceDir: File,
        policy: EffectiveFreedomPolicy,
    ): List<String> = if (policy.enabled("polymorphic_qualifiers")) {
        validateTypeUseLatticeWithPolymorphism(sourceDir, policy)
    } else {
        validateTypeUseLatticeLegacy(sourceDir, policy)
    }

    /** Pre-Level-3 lattice checks. Kept byte-for-byte for the disabled feature. */
    private fun validateTypeUseLatticeLegacy(
        sourceDir: File,
        policy: EffectiveFreedomPolicy,
    ): List<String> {
        if (!sourceDir.isDirectory) return listOf("custom_quals_src/ is missing")
        val all = QualifierDiscovery.discover(sourceDir)
        if (all.isEmpty()) return listOf("custom_quals_src/ contains no annotation declarations")

        val problems = mutableListOf<String>()
        all.filterNot { it.typeUse }.forEach {
            problems += "@${it.simpleName} is missing @Target(ElementType.TYPE_USE)"
        }
        val qualifiers = all.filter { it.typeUse }
        if (qualifiers.isEmpty()) return problems + "no TYPE_USE qualifiers discovered"

        val bySimpleName = qualifiers.groupBy { it.simpleName }
        bySimpleName.filterValues { it.size > 1 }.keys.forEach {
            problems += "duplicate qualifier simple name '@$it'; qualifier names must be unique"
        }
        val unique = qualifiers.filter { bySimpleName.getValue(it.simpleName).size == 1 }
        if (unique.isEmpty()) return problems

        // An omitted @SubtypeOf is NOT equivalent to @SubtypeOf({}) for the
        // Checker Framework: the latter registers an empty supertype edge, while
        // the former leaves the qualifier out of directSuperMap entirely and
        // crashes the processor with "X is not a key in the directSuperMap".
        unique.filterNot { it.hasSubtypeOf }.forEach {
            problems += "@${it.simpleName} is missing @SubtypeOf; every qualifier, including the root, " +
                "must declare it explicitly (root: @SubtypeOf({}))"
        }

        unique.forEach { qualifier ->
            qualifier.subtypesOf.forEach { parent ->
                if (parent !in bySimpleName) {
                    problems += "@${qualifier.simpleName} declares @SubtypeOf parent '$parent' " +
                        "that is not a declared qualifier"
                }
            }
        }
        findCycle(unique, unique.associateBy { it.simpleName })?.let { cycle ->
            problems += "qualifier hierarchy contains a @SubtypeOf cycle: ${cycle.joinToString(" -> ")}"
        }

        // The root is defined by the empty @SubtypeOf edge, not by the default
        // qualifier marker. This keeps Level 1 free to place the default anywhere
        // in the lattice while still giving Checker an unambiguous top.
        val roots = unique.filter { it.isTop }
        when {
            roots.isEmpty() -> problems += "no root qualifier; exactly one qualifier must declare @SubtypeOf({})"
            roots.size > 1 -> problems += "multiple root qualifiers: " +
                roots.joinToString(", ") { "@${it.simpleName}" } + "; exactly one is required"
        }

        // Checker crashes with BugInCF both when no default exists ("Every checker
        // must specify a default qualifier") and when two qualifiers in the same
        // hierarchy carry the marker ("Only one qualifier from a hierarchy can be
        // the default"). Exactly one default is therefore the weakest legal rule
        // at every policy; only its placement can be relaxed by lifting the
        // root-default restriction.
        val defaults = unique.filter { it.isDefaultQualifier }
        when {
            defaults.isEmpty() -> problems += "no default qualifier; exactly one qualifier must be " +
                "annotated @DefaultQualifierInHierarchy"
            defaults.size > 1 -> problems += "multiple default qualifiers: " +
                defaults.joinToString(", ") { "@${it.simpleName}" } + "; exactly one is required"
        }
        if (policy.enabled("default_qualifier_must_be_root") && roots.size == 1 && defaults.size == 1 &&
            roots.single().simpleName != defaults.single().simpleName
        ) {
            problems += "root qualifier @${roots.single().simpleName} must also carry " +
                "@DefaultQualifierInHierarchy; the 'default_qualifier_must_be_root' restriction " +
                "requires the default to be the lattice root"
        }

        val parentNames = qualifiers.flatMap { it.subtypesOf }.toSet()
        val bottoms = unique.filter { it.subtypesOf.isNotEmpty() && it.simpleName !in parentNames }
        when {
            bottoms.isEmpty() -> problems += "no bottom qualifier; a strict hierarchy needs exactly one"
            bottoms.size > 1 -> problems += "multiple bottom qualifiers: " +
                bottoms.joinToString(", ") { "@${it.simpleName}" } + "; exactly one is required"
        }

        if (roots.size == 1) {
            val root = roots.single().simpleName
            val byName = unique.associateBy { it.simpleName }
            unique.forEach { qualifier ->
                if (!reachesRoot(qualifier, byName, root)) {
                    problems += "@${qualifier.simpleName} does not reach the root qualifier @$root"
                }
            }
        }
        return problems
    }

    /**
     * Level 3+ lattice checks: polymorphic qualifiers live outside the ordinary
     * `@SubtypeOf` hierarchy. Checker forbids them from carrying `@SubtypeOf`, from
     * being named in any `@SubtypeOf`, and from being the hierarchy default, but a
     * declaration must still name a real, non-polymorphic qualifier as its target.
     * All regular qualifiers keep the single-root/single-bottom/single-default
     * requirements.
     */
    private fun validateTypeUseLatticeWithPolymorphism(
        sourceDir: File,
        policy: EffectiveFreedomPolicy,
    ): List<String> {
        if (!sourceDir.isDirectory) return listOf("custom_quals_src/ is missing")
        val all = QualifierDiscovery.discover(sourceDir)
        if (all.isEmpty()) return listOf("custom_quals_src/ contains no annotation declarations")

        val problems = mutableListOf<String>()
        all.filterNot { it.typeUse }.forEach {
            problems += "@${it.simpleName} is missing @Target(ElementType.TYPE_USE)"
        }
        val qualifiers = all.filter { it.typeUse }
        if (qualifiers.isEmpty()) return problems + "no TYPE_USE qualifiers discovered"

        val bySimpleName = qualifiers.groupBy { it.simpleName }
        bySimpleName.filterValues { it.size > 1 }.keys.forEach {
            problems += "duplicate qualifier simple name '@$it'; qualifier names must be unique"
        }
        val unique = qualifiers.filter { bySimpleName.getValue(it.simpleName).size == 1 }
        if (unique.isEmpty()) return problems

        val poly = unique.filter { it.isPolymorphic }
        val regular = unique.filterNot { it.isPolymorphic }
        val regularByName = regular.associateBy { it.simpleName }
        val polyNames = poly.map { it.simpleName }.toSet()

        // The regular qualifiers must still form a strict single-root lattice.
        // A polymorphic qualifier neither declares nor participates in @SubtypeOf.
        regular.filterNot { it.hasSubtypeOf }.forEach {
            problems += "@${it.simpleName} is missing @SubtypeOf; every qualifier, including the root, " +
                "must declare it explicitly (root: @SubtypeOf({}))"
        }
        regular.forEach { qualifier ->
            qualifier.subtypesOf.forEach { parent ->
                if (parent !in regularByName && parent !in polyNames) {
                    problems += "@${qualifier.simpleName} declares @SubtypeOf parent '$parent' " +
                        "that is not a declared qualifier"
                }
            }
        }
        findCycle(regular, regularByName)?.let { cycle ->
            problems += "qualifier hierarchy contains a @SubtypeOf cycle: ${cycle.joinToString(" -> ")}"
        }

        val roots = regular.filter { it.isTop }
        when {
            roots.isEmpty() -> problems += "no root qualifier; exactly one qualifier must declare @SubtypeOf({})"
            roots.size > 1 -> problems += "multiple root qualifiers: " +
                roots.joinToString(", ") { "@${it.simpleName}" } + "; exactly one is required"
        }

        val defaults = regular.filter { it.isDefaultQualifier }
        when {
            defaults.isEmpty() -> problems += "no default qualifier; exactly one qualifier must be " +
                "annotated @DefaultQualifierInHierarchy"
            defaults.size > 1 -> problems += "multiple default qualifiers: " +
                defaults.joinToString(", ") { "@${it.simpleName}" } + "; exactly one is required"
        }
        if (policy.enabled("default_qualifier_must_be_root") && roots.size == 1 && defaults.size == 1 &&
            roots.single().simpleName != defaults.single().simpleName
        ) {
            problems += "root qualifier @${roots.single().simpleName} must also carry " +
                "@DefaultQualifierInHierarchy; the 'default_qualifier_must_be_root' restriction " +
                "requires the default to be the lattice root"
        }

        val parentNames = regular.flatMap { it.subtypesOf }.toSet()
        val bottoms = regular.filter { it.subtypesOf.isNotEmpty() && it.simpleName !in parentNames }
        when {
            bottoms.isEmpty() -> problems += "no bottom qualifier; a strict hierarchy needs exactly one"
            bottoms.size > 1 -> problems += "multiple bottom qualifiers: " +
                bottoms.joinToString(", ") { "@${it.simpleName}" } + "; exactly one is required"
        }

        if (roots.size == 1) {
            val root = roots.single().simpleName
            regular.forEach { qualifier ->
                if (!reachesRoot(qualifier, regularByName, root)) {
                    problems += "@${qualifier.simpleName} does not reach the root qualifier @$root"
                }
            }
        }

        // Polymorphic-specific constraints, all with distinct error text so a
        // rejection can be attributed to the new feature rather than the lattice.
        unique.forEach { qualifier ->
            qualifier.subtypesOf.filter { it in polyNames }.forEach { parent ->
                problems += "polymorphic qualifier @$parent must not be named in @SubtypeOf; " +
                    "it was declared as a parent of @${qualifier.simpleName}"
            }
        }
        poly.forEach { qualifier ->
            if (qualifier.hasSubtypeOf) {
                problems += "polymorphic qualifier @${qualifier.simpleName} must not declare @SubtypeOf"
            }
            if (qualifier.isDefaultQualifier) {
                problems += "polymorphic qualifier @${qualifier.simpleName} must not be the default; " +
                    "@DefaultQualifierInHierarchy belongs to a regular qualifier"
            }
            val target = qualifier.polymorphicTarget
            if (target.isNullOrBlank()) {
                problems += "polymorphic qualifier @${qualifier.simpleName} must name a qualifier " +
                    "in @PolymorphicQualifier(...)"
            } else {
                val targetSimple = target.substringAfterLast('.')
                if (targetSimple in polyNames) {
                    problems += "polymorphic qualifier @${qualifier.simpleName} targets another " +
                        "polymorphic qualifier '$target'; @PolymorphicQualifier must name a declared " +
                        "non-polymorphic qualifier"
                } else if (targetSimple !in regularByName) {
                    problems += "polymorphic qualifier @${qualifier.simpleName} targets '$target', " +
                        "which is not a declared non-polymorphic qualifier"
                }
            }
        }
        return problems
    }

    private fun reachesRoot(
        start: QualifierInfo,
        byName: Map<String, QualifierInfo>,
        root: String,
    ): Boolean {
        val seen = mutableSetOf<String>()
        val stack = ArrayDeque<String>()
        stack += start.simpleName
        while (stack.isNotEmpty()) {
            val name = stack.removeLast()
            if (name == root) return true
            if (!seen.add(name)) continue
            byName[name]?.subtypesOf?.forEach { parent -> stack += parent }
        }
        return false
    }

    /** Returns one cycle as a child-to-parent path, or null when the graph is acyclic. */
    private fun findCycle(
        qualifiers: List<QualifierInfo>,
        byName: Map<String, QualifierInfo>,
    ): List<String>? {
        val visiting = mutableSetOf<String>()
        val visited = mutableSetOf<String>()

        fun walk(name: String, path: MutableList<String>): List<String>? {
            if (name in visiting) {
                return path.dropWhile { it != name } + name
            }
            if (name in visited) return null
            visiting += name
            path += name
            byName[name]?.subtypesOf.orEmpty().forEach { parent ->
                if (parent in byName) {
                    walk(parent, path)?.let { return it }
                }
            }
            path.removeAt(path.lastIndex)
            visiting -= name
            visited += name
            return null
        }

        qualifiers.forEach { qualifier ->
            walk(qualifier.simpleName, mutableListOf())?.let { return it }
        }
        return null
    }
}

object PlacementGuideParser {
    fun parse(text: String): DeclarativePlacementGuide {
        val rules = mutableListOf<PlacementRule>()
        var current: RuleCategory? = null
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.startsWith("#")) {
                current = when {
                    line.contains("semantics", ignoreCase = true) -> RuleCategory.SEMANTICS
                    line.contains("default", ignoreCase = true) -> RuleCategory.DEFAULT
                    line.contains("source", ignoreCase = true) || line.contains("introducer", ignoreCase = true) -> RuleCategory.SOURCE
                    line.contains("sink", ignoreCase = true) || line.contains("consumer", ignoreCase = true) -> RuleCategory.SINK
                    line.contains("sanitiz", ignoreCase = true) || line.contains("coercion", ignoreCase = true) -> RuleCategory.SANITIZER
                    else -> null
                }
            } else if (current != null && (line.startsWith("- ") || line.startsWith("* "))) {
                val ruleText = line.removePrefix("- ").removePrefix("* ").trim()
                if (ruleText.isNotEmpty()) rules += PlacementRule(current!!, ruleText)
            }
        }
        return DeclarativePlacementGuide(rules)
    }

    fun validateStructure(guide: DeclarativePlacementGuide): List<String> {
        val problems = mutableListOf<String>()
        RuleCategory.entries.forEach { category ->
            if (guide.rules.none { it.category == category }) {
                problems += "placement guide has no rules in category '${category.name.lowercase()}'"
            }
        }
        return problems
    }
}

data class ScannedPlacement(
    val filePath: String,
    val lineNumber: Int,
    val symbol: String,
    val qualifier: String
)

object AnnotationScanner {
    fun scan(root: File, qualifierSimpleNames: Set<String>): List<ScannedPlacement> {
        if (qualifierSimpleNames.isEmpty()) return emptyList()
        val results = mutableListOf<ScannedPlacement>()
        root.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { file ->
            val cu = runCatching { StaticJavaParser.parse(file) }.getOrNull() ?: return@forEach
            cu.findAll(AnnotationExpr::class.java).forEach { annotation ->
                val name = annotation.nameAsString.substringAfterLast('.')
                if (name !in qualifierSimpleNames) return@forEach
                val parent = annotation.parentNode.orElse(null) ?: return@forEach
                val symbol = when {
                    parent is com.github.javaparser.ast.body.Parameter ->
                        "parameter:${parent.nameAsString}"
                    parent is com.github.javaparser.ast.body.VariableDeclarator ->
                        "variable:${parent.nameAsString}"
                    parent is com.github.javaparser.ast.body.FieldDeclaration ->
                        "field"
                    parent is com.github.javaparser.ast.body.MethodDeclaration ->
                        "return:${parent.nameAsString}"
                    else -> parent.javaClass.simpleName
                }
                val line = annotation.range.map { it.begin.line }.orElse(0)
                val relative = file.relativeTo(root).invariantSeparatorsPath
                results += ScannedPlacement(relative, line, symbol, "@$name")
            }
        }
        return results
    }
}

object AgentTelemetry {
    /** One INITIAL_PROMPT seeds each runAgent() call, so its ordinal is the session index. */
    private fun sessionIndexes(transcript: List<AgentTranscriptEvent>): List<Int> {
        var session = 0
        return transcript.map { event ->
            if (event.eventType == AgentEventType.INITIAL_PROMPT) session++
            maxOf(1, session)
        }
    }

    fun turns(ctx: RunContext, stage: StageName, transcript: List<AgentTranscriptEvent>): List<AgentTurnRecord> {
        val indexes = sessionIndexes(transcript)
        return transcript.withIndex()
            .filter { (_, event) -> event.eventType == AgentEventType.TOOL_CALL || event.eventType == AgentEventType.MESSAGE }
            .map { (i, event) ->
                AgentTurnRecord(
                    turnId = TelemetryIds.id(),
                    runId = ctx.runId,
                    stepId = ctx.stepId,
                    stage = stage.identifier,
                    turnIndex = event.turnIndex,
                    actionType = if (event.eventType == AgentEventType.TOOL_CALL) "tool_call" else "message",
                    toolName = event.toolName,
                    toolArguments = event.toolArguments?.let {
                        kotlinx.serialization.json.JsonObject(it).toString()
                    },
                    toolResultSummary = event.toolResult?.take(4000),
                    sessionIndex = indexes[i]
                )
            }
    }

    /** One record per application or repair session, with zero counts included, so "never by hand" is recorded too. */
    fun checkerUse(ctx: RunContext, stage: StageName, transcript: List<AgentTranscriptEvent>): List<pipeline.db.AgentCheckerUseRecord> {
        if (stage != StageName.APPLICATION && stage != StageName.REPAIR) return emptyList()
        val indexes = sessionIndexes(transcript)
        return transcript.withIndex().groupBy({ indexes[it.index] }, { it.value }).map { (session, events) ->
            val counts = events.fold(AgentCheckerUse.Counts()) { sum, event -> sum + AgentCheckerUse.of(event, ctx.build.checkerTask) }
            pipeline.db.AgentCheckerUseRecord(
                useId = TelemetryIds.id(),
                runId = ctx.runId,
                stepId = ctx.stepId,
                stage = stage.identifier,
                sessionIndex = session,
                helperRuns = counts.helperRuns,
                byHandRuns = counts.byHandRuns
            )
        }
    }

    /**
     * One record per metered STEP_FINISH. Latency is the per-call value measured
     * by the runner between STEP_START and STEP_FINISH; reasoning events carry no
     * usage and are deliberately excluded, so reasoning is counted exactly once
     * (through [TokenUsage.totalTokens] on the step-finish event).
     */
    fun llmInvocations(
        ctx: RunContext,
        stage: StageName,
        transcript: List<AgentTranscriptEvent>,
        model: String
    ): List<LlmInvocationRecord> {
        val finishes = transcript.withIndex()
            .filter { (_, event) -> event.eventType == AgentEventType.STEP_FINISH && event.tokenUsage != null }
        if (finishes.isEmpty()) return emptyList()
        val indexes = sessionIndexes(transcript)
        return finishes.map { (i, event) ->
            val usage = event.tokenUsage!!
            LlmInvocationRecord(
                callId = TelemetryIds.id(),
                runId = ctx.runId,
                // Match invocationFromUsage(): a blank default step id has no row
                // in step_trajectories and would violate the FK on step_id.
                stepId = ctx.stepId.takeIf { it.isNotBlank() },
                repoId = ctx.repoId,
                stage = stage.identifier,
                turnIndex = event.turnIndex,
                modelName = model,
                promptTokens = usage.promptTokens,
                completionTokens = usage.completionTokens,
                totalTokens = usage.totalTokens,
                reasoningTokens = usage.reasoningTokens,
                latencyMs = event.latencyMs ?: 0L,
                sessionIndex = indexes[i]
            )
        }
    }

    /** Build a telemetry row for single-shot/failure paths that only hold a [TokenUsage]. */
    fun invocationFromUsage(
        ctx: RunContext,
        stage: StageName,
        model: String,
        usage: TokenUsage,
        latencyMs: Long,
        turnIndex: Int = 1,
        sessionIndex: Int = 1
    ): LlmInvocationRecord = LlmInvocationRecord(
        callId = TelemetryIds.id(),
        runId = ctx.runId,
        stepId = ctx.stepId.takeIf { it.isNotBlank() },
        repoId = ctx.repoId,
        stage = stage.identifier,
        turnIndex = turnIndex,
        modelName = model,
        promptTokens = usage.promptTokens,
        completionTokens = usage.completionTokens,
        totalTokens = usage.totalTokens,
        reasoningTokens = usage.reasoningTokens,
        latencyMs = latencyMs,
        sessionIndex = sessionIndex
    )
}

fun annotationsOn(node: NodeWithAnnotations<*>): Set<String> =
    node.annotations.map { it.nameAsString.substringAfterLast('.') }.toSet()

fun formatCheckerErrors(diagnosticsLog: File): String = if (diagnosticsLog.isFile) diagnosticsLog.readText() else ""
