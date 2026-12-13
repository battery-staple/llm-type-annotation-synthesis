package pipeline.ports

import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import pipeline.db.CommitTriageUpdate
import pipeline.db.DiscardedAttemptRecord
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.db.RetryEvent
import pipeline.db.SubprocessMetricRecord
import pipeline.stages.AgentTranscriptEvent
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.CommitClassification
import pipeline.stages.EvalVerdict
import pipeline.stages.Fqcn
import pipeline.stages.GuardrailsMode
import pipeline.stages.RunId
import pipeline.stages.TestCoordinate
import pipeline.stages.TokenUsage

// Port 1: Single-Shot LLM Client (Triage Classification and Extraction)
@Serializable
data class TriageClassification(
    val isBugfix: Boolean,
    val bugfixScore: Double,
    val category: CommitClassification,
    val rationale: String,
    val regressionTest: TestCoordinate?
)

data class SingleShotLlmResponse<T>(
    val value: T,
    val usage: TokenUsage,
    val latencyMs: Long,
    val transcript: List<AgentTranscriptEvent> = emptyList()
)

/** Why a single-shot classification could not be decoded. */
enum class SingleShotFailure {
    NO_MESSAGE,
    STEP_CAP,
    TIMEOUT,
    NO_JSON
}

/** Classification failure that still carries the model interaction for auditing. */
class SingleShotLlmException(
    message: String,
    cause: Throwable? = null,
    val transcript: List<AgentTranscriptEvent> = emptyList(),
    val reason: SingleShotFailure? = null,
    /** Tokens actually spent before the failure; defaults to zero for legacy callers. */
    val usage: TokenUsage = TokenUsage()
) : RuntimeException(message, cause)

interface SingleShotLlmClient {
    suspend fun classifyCommit(
        prompt: String,
        model: String,
        temperature: Double = 0.0
    ): SingleShotLlmResponse<TriageClassification>
}

// Port 2: Multi-Turn Agent Runner
data class AgentRunResult(
    val exitCode: Int,
    val stepsCounted: Int,
    val transcript: List<AgentTranscriptEvent>,
    val timedOut: Boolean,
    /**
     * Steps that started but never reported usable token usage. Distinguishes a
     * genuinely free run from a run whose usage the provider never delivered.
     */
    val unmeteredSteps: Int = 0,
    /**
     * The runner killed the session because it reached its step cap. The exit
     * code does not say so: a host process usually exits with 130, a container
     * removed by `docker rm -f` with 137.
     */
    val stepCapped: Boolean = false
)

interface AgentRunner {
    /** Where this runner's agents find the harness; stages write helper scripts for it. */
    val layout: AgentLayout get() = AgentLayout.HOST

    /**
     * The optional [onEvent] callback is invoked per parsed turn/event so a caller can
     * audit and roll back an edit before the next turn. If it is not supplied, the
     * caller must perform the same audit post-hoc on the terminal transcript and
     * roll back rejected edits before accepting the stage output.
     */
    suspend fun runAgent(
        prompt: String,
        cwd: File,
        agentRole: String,
        model: String,
        maxSteps: Int,
        timeoutSeconds: Long,
        seed: Long,
        temperature: Double,
        environment: Map<String, String> = emptyMap(),
        onEvent: (suspend (AgentTranscriptEvent) -> Unit)? = null
    ): AgentRunResult
}

// Port 3: Build & Test Tooling (Gradle / Future Maven)
data class BuildResult(val success: Boolean, val exitCode: Int, val output: String, val timedOut: Boolean = false)

@Serializable
enum class TestStatus {
    @SerialName("passed") PASSED,
    @SerialName("failed") FAILED,
    @SerialName("skipped") SKIPPED,
    @SerialName("error") ERROR
}

@Serializable
data class TestOutcome(
    val testClass: Fqcn,
    val testMethod: String,
    val status: TestStatus,
    val durationMs: Long,
    val failureMessage: String? = null,
    /** JUnit `<failure type="...">` / `<error type="...">`, kept separate from the message. */
    val failureType: String? = null
)

data class TestRunResult(
    val success: Boolean,
    val exitCode: Int,
    val outcomes: List<TestOutcome>,
    val xmlPaths: List<File>,
    val compileFailed: Boolean,
    val testsFound: Int,
    val output: String,
    val timedOut: Boolean = false
)

@Serializable
data class CheckerDiagnostic(
    val filePath: String,
    val lineNumber: Int,
    val columnNumber: Int? = null,
    val severity: String,
    val errorCategory: String,
    val message: String
)

data class CheckerResult(
    val success: Boolean, // invocation completed and diagnostics were parsed; NOT "zero errors"
    val exitCode: Int,
    val checkerInvoked: Boolean,
    val errorCount: Int,
    val warningCount: Int,
    val diagnostics: List<CheckerDiagnostic>,
    val diagnosticsLog: File,
    val timedOut: Boolean = false
)

interface BuildRunner {
    /**
     * Compiles the tree. A non-null [checker] injects the checker init script so
     * sources annotated with the synthesized qualifiers resolve them; it must be
     * the same lattice the checker pass uses, because the init script reads the
     * full checker configuration even when only `compileJava` runs.
     */
    suspend fun compile(
        worktreeDir: File,
        checker: CheckerConfig? = null,
        extraClasspath: List<File> = emptyList()
    ): BuildResult

    /**
     * Compiles everything the test task compiles before any test runs
     * (`build.test_compile_task`, `testClasses` by default): main, generated
     * and test sources. [compile] runs only `compileJava`, which misses
     * sources a build generates from main sources, such as agrona's primitive
     * specialisations. [checker] has the same meaning as in [compile].
     *
     * The default throws so a runner that cannot build tests fails loudly
     * instead of passing a weaker check; test fakes that never reach a caller
     * of this method can rely on it.
     */
    suspend fun compileTests(
        worktreeDir: File,
        checker: CheckerConfig? = null,
    ): BuildResult = throw UnsupportedOperationException("compileTests is not supported by ${this::class.simpleName}")

    /** Runs tests; [checker] has the same meaning as in [compile]. */
    suspend fun runTests(
        worktreeDir: File,
        testFilter: TestCoordinate? = null,
        checker: CheckerConfig? = null,
        extraClasspath: List<File> = emptyList()
    ): TestRunResult

    suspend fun runChecker(
        worktreeDir: File,
        checkerHome: File,
        customQualsJar: File,
        processor: String,
        quals: List<Fqcn>,
        checkerCategory: CheckerCategory,
        guardrailsMode: GuardrailsMode
    ): CheckerResult
}

/**
 * Arbitrary Gradle invocations for preflight, which runs task lists and probe
 * init scripts that the stage-specific [BuildRunner] calls do not cover.
 * [tasks] are passed to Gradle verbatim (callers qualify project paths); a
 * non-null [checker] adds the harness init script and environment exactly as
 * [BuildRunner.compile] does, and [extraEnv] overrides that environment.
 * [writableDirs] are directories outside the worktree the build writes to (a
 * probe report); a build container mounts them writable, and everything else
 * outside the worktree read-only or not at all.
 */
interface GradleTaskRunner {
    suspend fun runTasks(
        worktreeDir: File,
        tasks: List<String>,
        checker: CheckerConfig? = null,
        extraInitScripts: List<File> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        writableDirs: List<File> = emptyList()
    ): BuildResult
}

// Port 3b: Execution backend (Dockerization plan, section 3.1)

/**
 * A host path made visible to a container. Build containers mount at the
 * same path ([target] null); agent containers use fixed container paths
 * (plan section 3.2), so the agent never sees the host layout.
 */
data class Mount(val path: File, val readOnly: Boolean = true, val target: String? = null)

/**
 * Container-only settings; the local backend ignores them. The defaults are
 * a build container: the default bridge network, the working directory at the
 * host path, the backend's build memory limit, and the shared Gradle home
 * mounted writable.
 */
data class ContainerOptions(
    /** Docker network to attach to; null is the default bridge. */
    val network: String? = null,
    /** Working directory inside the container; null is [ExecSpec.cwd]'s host path. */
    val workdir: String? = null,
    /** `--memory` for this container; null is the backend's build limit. */
    val memory: String? = null,
    /** Mount the shared Gradle home read-only at this path instead of writable at its own. */
    val gradleHomeReadOnlyAt: String? = null,
    /** Further Docker volumes, by name, and where they are mounted read-only. */
    val readOnlyVolumes: Map<String, String> = emptyMap(),
    /** Keep stdin open (`docker run -i`) so the caller can write to it. */
    val interactive: Boolean = false,
)

/**
 * One subprocess invocation. For the local backend, [environment] is laid over
 * the pipeline's own environment as before; for a container backend it is the
 * container's whole environment, so callers pass an explicit allowlist.
 * [mounts] are ignored by the local backend, which sees the whole host.
 */
data class ExecSpec(
    val command: List<String>,
    val cwd: File,
    val environment: Map<String, String> = emptyMap(),
    val mounts: List<Mount> = emptyList(),
    /** Short label for container names and labels ("build" or "agent"). */
    val kind: String = "build",
    val container: ContainerOptions = ContainerOptions(),
)

/**
 * How an agent's helper scripts (`run-compile.sh`, `run-checker.sh`) reach
 * the harness, written into the scripts by the stages. On the host the
 * harness files sit next to the workspace; in an agent container they are at
 * fixed container paths, Gradle runs offline from the read-only shared cache,
 * and toolchains come only from the image (plan sections 3.2, 3.4, 3.5).
 */
data class AgentLayout(
    /** Shell expression for the checker init script. */
    val initScript: String,
    /** Shell expression for the directory holding the checker-invocation counter. */
    val counterDir: String,
    /**
     * Shell command that filters checker output (`redact-checker-output.py`,
     * written next to the init script). No default, so a new layout cannot
     * silently inherit a path or an interpreter it does not have.
     */
    val redactCommand: String,
    /** The Checker Framework as the agent sees it; null means the configured host path. */
    val checkerFrameworkHome: String? = null,
    /** JDK feature version to its home, for `JAVA_HOME`; empty leaves `JAVA_HOME` inherited. */
    val jdkHomes: Map<String, String> = emptyMap(),
    /** Appended to every agent-side Gradle invocation. */
    val gradleArgs: List<String> = emptyList(),
    /** Shell lines run before Gradle, after `SCRIPT_DIR` is set. */
    val gradlePrelude: String = "",
    /** Shell lines run before a checker run is counted: waits for a free checker slot in a container. */
    val checkerSlotPrelude: String = "",
    /** Where the agent sees its workspace; null means the host path. */
    val workspacePath: String? = null,
) {
    /** How the agent names [file], a file inside [workspace]. */
    fun agentPath(workspace: File, file: File): String {
        val root = workspacePath ?: return file.absolutePath
        val relative = file.absoluteFile.relativeTo(workspace.absoluteFile).invariantSeparatorsPath
        return if (relative.isEmpty()) root else "$root/$relative"
    }

    companion object {
        /** Host agents: today's layout, unchanged. */
        val HOST = AgentLayout(
            initScript = "\$SCRIPT_DIR/../.pipeline-init/checker.init.gradle",
            counterDir = "\$SCRIPT_DIR/../.checker-invocations",
            redactCommand = "python3 \"\$SCRIPT_DIR/../.pipeline-init/$REDACTOR_FILE\"",
        )

        /** The checker output filter, written next to the init script. */
        const val REDACTOR_FILE = "redact-checker-output.py"

        /** Host directory holding the init script for the agent in [workspace]. */
        fun initDir(workspace: File): File = workspace.absoluteFile.parentFile.resolve(".pipeline-init")

        /** Host directory holding the checker-invocation counter for the agent in [workspace]. */
        fun counterDir(workspace: File): File = workspace.absoluteFile.parentFile.resolve(".checker-invocations")
    }
}

/**
 * A running invocation. A plain [Process] is not enough for containers: there
 * the process is the `docker` client, killing it leaves the container running,
 * and it can exit while the container still runs. [kill] stops the whole
 * invocation, container included.
 */
interface ExecutionHandle {
    val stdout: java.io.InputStream
    val stderr: java.io.InputStream
    val stdin: java.io.OutputStream
    fun isAlive(): Boolean
    fun waitFor(timeout: Long, unit: java.util.concurrent.TimeUnit): Boolean
    fun exitValue(): Int
    fun kill()
}

interface ExecutionBackend {
    /** "local" or "docker"; recorded with results. */
    val name: String

    /** The runtime image's ID, or null for the local backend. */
    val imageIdentity: String?

    fun start(spec: ExecSpec): ExecutionHandle

    /** Runs to completion, killing the invocation after [timeoutSeconds]. */
    fun run(spec: ExecSpec, timeoutSeconds: Long, stdin: String? = null): pipeline.util.ProcResult =
        pipeline.util.Processes.collect(start(spec), timeoutSeconds, stdin)
}

// Port 4: In-Process Compiler & Packaging
data class JavacDiagnostic(
    val kind: String,
    val lineNumber: Long?,
    val columnNumber: Long?,
    val message: String
)

data class JavacResult(
    val success: Boolean,
    val exitCode: Int,
    val diagnostics: List<JavacDiagnostic>
)

interface JavacCompiler {
    fun compileAndPackageJar(
        sourceFiles: List<File>,
        outputJar: File,
        classpath: List<File> = emptyList()
    ): JavacResult
}

// Port 5: Persistence (injected into RunContext and used by every stage)
interface DatabasePort {
    suspend fun recordRunStart(run: EvaluationRunRecord)
    suspend fun recordStep(step: StepTrajectoryRecord)
    suspend fun recordStageTelemetry(projection: TelemetryProjection)

    /**
     * Re-key the origin run's verification evidence onto a run whose verification
     * stage was served from the CAS cache. Returns true when the run has evidence
     * (copied now or already present), false when no origin evidence was found.
     * Stores that do not keep verification telemetry can keep the default no-op.
     */
    suspend fun copyCachedVerificationEvidence(
        runId: RunId,
        stepId: String,
        casKey: String?
    ): Boolean = false

    suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict)
    suspend fun finishRun(runId: RunId, status: String)
    suspend fun readVerdict(runId: RunId): EvalVerdict?
    suspend fun updateCommit(update: CommitTriageUpdate)
    suspend fun recordRetry(event: RetryEvent)
    suspend fun recordSubprocess(metric: SubprocessMetricRecord)

    /** Persist a discarded agent attempt and the paths of its durable artifacts. */
    suspend fun recordDiscardedAttempt(record: DiscardedAttemptRecord)

    /**
     * Query discarded attempts by run, optionally narrowed by stage and either
     * attempt counter. Results are ordered oldest internal attempt first.
     */
    suspend fun readDiscardedAttempts(
        runId: RunId,
        stage: String? = null,
        stageAttemptNumber: Int? = null,
        internalAttemptNumber: Int? = null
    ): List<DiscardedAttemptRecord>

    /** Records one preflight outcome; a no-op for stores that do not keep them. */
    suspend fun recordPreflight(result: pipeline.db.PreflightResultRecord) {}
}
