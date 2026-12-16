package pipeline.config

import com.charleskorn.kaml.DuplicateKeyException
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlPathSegment
import com.charleskorn.kaml.YamlScalar
import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import pipeline.stages.AllowedCheckers
import pipeline.stages.BuiltinCheckerCatalog
import pipeline.stages.CastPolicy
import pipeline.stages.CheckerCategory
import pipeline.stages.DeclarationAnnotationPolicy
import pipeline.stages.FreedomLevel
import pipeline.stages.GuardrailsMode
import pipeline.stages.LocalAnnotationPolicy
import pipeline.stages.TriageMode
import pipeline.stages.VerificationScope
import pipeline.util.Env

private val yaml = Yaml(configuration = YamlConfiguration(strictMode = false))

@Serializable
data class TriageSection(
    val mode: TriageMode = TriageMode.MANIFEST,
    @SerialName("manifest_file") val manifestFile: String = "benchmarks.yaml",
    @SerialName("repos_file") val reposFile: String = "repos.yaml",
    val depth: Int = 20,
    val limit: Int? = null,
    val jobs: Int = 1,
    @SerialName("bugfix_threshold") val bugfixThreshold: Double = 0.75
) {
    init {
        require(jobs >= 1) { "triage.jobs must be at least 1" }
        require(limit == null || limit >= 0) { "triage.limit must be non-negative" }
    }
}

@Serializable
data class ConcurrencySection(val agents: Int = 8, val builds: Int = 2) {
    init {
        require(agents >= 1) { "concurrency.agents must be at least 1" }
        require(builds >= 1) { "concurrency.builds must be at least 1" }
    }
}

/**
 * Whole-stage transient retry budget used by the orchestrator for every stage.
 * Attempts are 1-indexed, so `attempts = 1` disables retries. `backoffMs` is the
 * base for exponential delay: base << attempt (1000 -> 2s, 4s, 8s, ...).
 */
@Serializable
data class StageRetrySection(
    val attempts: Int = 3,
    @SerialName("backoff_ms") val backoffMs: Long = 1_000
) {
    init {
        require(attempts >= 1) { "stage.attempts must be at least 1" }
        require(backoffMs >= 0) { "stage.backoff_ms must be non-negative" }
    }
}

@Serializable
data class EnvironmentSection(
    @SerialName("java_home") val javaHome: String = "",
    @SerialName("source_compatibility") val sourceCompatibility: String = "17",
    @SerialName("target_compatibility") val targetCompatibility: String? = null,
    @SerialName("checker_framework_home") val checkerFrameworkHome: String = "",
    @SerialName("gradle_user_home") val gradleUserHome: String = ""
) {
    val effectiveTargetCompatibility: String get() = targetCompatibility ?: sourceCompatibility
}

@Serializable
data class GuardrailsSection(val mode: GuardrailsMode = GuardrailsMode.LENIENT)

@Serializable
data class ModelSection(
    val default: String = "opencode-go/deepseek-v4.1-flash",
    val triage: String? = null,
    val synthesis: String? = null,
    val application: String? = null,
    val repair: String? = null
) {
    val triageModel: String get() = triage ?: default
    val synthesisModel: String get() = synthesis ?: default
    val applicationModel: String get() = application ?: default
    val repairModel: String get() = repair ?: default
}

@Serializable
data class AgentStepsSection(
    val synthesis: Int = 25,
    val application: Int = 20,
    val repair: Int = 50
)

@Serializable
data class AgentSection(
    val steps: AgentStepsSection = AgentStepsSection(),
    @SerialName("timeout_ms") val timeoutMs: Long = 1_800_000,
    @SerialName("max_checker_invocations") val maxCheckerInvocations: Int = 20
)

@Serializable
data class SampleSection(val temperature: Double = 0.0)

@Serializable
data class PathsSection(
    @SerialName("eval_repos_dir") val evalReposDir: String = "eval-repos",
    val database: String = "data/pipeline.db"
) {
    fun evalRepos(): File = File(evalReposDir)
    fun databaseFile(): File = File(database)
}

@Serializable
data class SynthesisSection(
    @SerialName("freedom_level") val freedomLevel: FreedomLevel = FreedomLevel.LEVEL_0,
    @SerialName("allowed_checkers") val allowedCheckers: AllowedCheckers = AllowedCheckers.ALL,
    /**
     * The single built-in Checker Framework processor an agent may select when
     * a built-in strategy is allowed. The choice is explicit per run, not a
     * fallback inferred from missing qualifier sources.
     */
    @SerialName("builtin_checker") val builtinChecker: String = "org.checkerframework.checker.nullness.NullnessChecker",
    /** Number of agent sessions (feedback rounds) inside one stage execution. */
    @SerialName("retry_sessions") val retrySessions: Int = 3,
    /**
     * When true, synthesis runs a two-step information-bottleneck pass:
     * Stage 1 distills the production diff into a repo-agnostic bug-class invariant,
     * and Stage 2 synthesizes the lattice and placement guide only from that invariant.
     */
    @SerialName("two_step_abstraction") val twoStepAbstraction: Boolean = true,
    @SerialName("feature_levels") val featureLevels: Map<String, String> = emptyMap()
) {
    init {
        require(retrySessions >= 1) { "synthesis.retry_sessions must be at least 1" }
    }
}

/** Application-stage settings. It has no other build-independent policy today. */
/**
 * How application treats a placement that misses every method the defect-fix
 * diff modified.
 *
 * - OFF: no derivation, no artifact, no prompt section, and no gate. The
 *   stage's prompt, cache key, and admission behavior match the pre-coverage
 *   pipeline exactly.
 * - WARN: derive and show the targets, record a miss in `coverage_audit.json`
 *   and the log, but keep the tree.
 * - ENFORCE: derive and show the targets, reject the attempt and re-prompt,
 *   exactly like a malformed declaration.
 */
@Serializable
enum class CoverageGateMode {
    @SerialName("off") OFF,
    @SerialName("warn") WARN,
    @SerialName("enforce") ENFORCE
}

@Serializable
data class ApplicationSection(
    /** Number of agent sessions (feedback rounds) inside one stage execution. */
    @SerialName("retry_sessions") val retrySessions: Int = 3,
    /** Whether a placement must reach a method touched by the defect diff. */
    @SerialName("coverage_gate") val coverageGate: CoverageGateMode = CoverageGateMode.ENFORCE,
    /**
     * When true, application may only add imports from lattice qualifier
     * packages and `org.checkerframework.*`. Default false so agents can
     * import types needed when expanding `var` declarations for annotations.
     */
    @SerialName("restrict_imports") val restrictImports: Boolean = false
) {
    init {
        require(retrySessions >= 1) { "application.retry_sessions must be at least 1" }
    }
}

@Serializable
data class CheckerSection(
    val processor: String = "org.checkerframework.common.subtyping.SubtypingChecker",
    val category: CheckerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY
    // No `quals` key: qualifiers are per-run synthesis output, never static config.
    // Every Gradle invocation takes them from the SynthesizedLattice.
)

@Serializable
data class RepairSection(
    @SerialName("local_variable_annotations") val localVariableAnnotations: LocalAnnotationPolicy = LocalAnnotationPolicy.FROZEN,
    @SerialName("cast_policy") val castPolicy: CastPolicy = CastPolicy.FROZEN,
    /**
     * Whether repair may remove or rewrite declaration annotations that
     * application added. `frozen` (default) locks every declaration annotation;
     * `application_added` allows editing only annotations absent from clean C-1,
     * while annotations present in clean C-1 stay frozen.
     */
    @SerialName("declaration_annotations")
    val declarationAnnotations: DeclarationAnnotationPolicy = DeclarationAnnotationPolicy.FROZEN,
    @SerialName("internet_access") val internetAccess: Boolean = false,
    /**
     * Whether checker diagnostics shown to the repair agent (and emitted by its
     * `run-checker.sh` helper) are sanitized. True replaces sensitive annotation
     * arguments, quoted found/required values and literal comparison arguments
     * with redaction tokens and canonicalizes worktree paths. False exposes the
     * raw diagnostics.
     */
    @SerialName("redact_diagnostics") val redactDiagnostics: Boolean = true,
    /** Turn budget; still bounded by agent.max_checker_invocations at runtime. */
    @SerialName("retry_turns") val retryTurns: Int = 4
) {
    init {
        require(retryTurns >= 1) { "repair.retry_turns must be at least 1" }
    }
}

@Serializable
data class PromptSection(
    @SerialName("tell_non_triviality_error") val tellNonTrivialityError: Boolean = false
)

@Serializable
data class BuildSection(
    val tool: String = "gradle",
    @SerialName("wrapper_executable") val wrapperExecutable: String = "./gradlew",
    val subproject: String = "",
    @SerialName("compile_task") val compileTask: String = "compileJava",
    @SerialName("test_task") val testTask: String = "test",
    /**
     * Builds every class the test task needs (main, generated and test
     * sources) without running tests. Repair's compile gate runs it.
     */
    @SerialName("test_compile_task") val testCompileTask: String = "testClasses",
    @SerialName("checker_task") val checkerTask: String = "checkerPass",
    /**
     * Extra Gradle compile tasks the agent's `run-checker.sh` runs before the
     * checker whenever it falls back to Gradle (for example a project-specific
     * generated-source compile task). This keeps the agent's own feedback loop
     * aligned with sources the harness compile gate builds, without pulling the
     * full test-compilation task into every checker invocation.
     */
    @SerialName("pre_checker_compile_tasks")
    val preCheckerCompileTasks: List<String> = emptyList(),
    /**
     * Feature version of the JDK that runs Gradle in the runtime image (set as
     * `JAVA_HOME` there). Old Gradle wrappers cannot run on JDK 21, and some
     * build plugins need a newer one. The local backend ignores it and uses
     * `environment.java_home` or the inherited `JAVA_HOME`.
     */
    @SerialName("runtime_jdk") val runtimeJdk: String = "21",
    /**
     * Test patterns excluded when running the full pre-existing suite
     * (e.g., `com.pkg.TestClass.brokenMethod` or `ClassName#method`).
     */
    @SerialName("excluded_tests") val excludedTests: List<String> = emptyList()
)

@Serializable
enum class ExecutionBackendKind {
    @SerialName("local") LOCAL,
    @SerialName("docker") DOCKER;

    val identifier: String get() = name.lowercase()
}

/**
 * Where harness builds and agent sessions run (Dockerization plan, section
 * 3.1). `local` runs Gradle and OpenCode on the host as before; `docker` runs
 * each Gradle invocation and each agent session in its own container from
 * [image]. Agent containers reach only [agentEgressHosts] through a proxy,
 * unless `repair.internet_access` is true (plan section 3.7).
 */
@Serializable
data class ExecutionSection(
    val backend: ExecutionBackendKind = ExecutionBackendKind.LOCAL,
    /** Image reference (tag or ID) for build containers. */
    val image: String = "lltas-runtime:0.3",
    /**
     * The image's ID. Blank: resolved from [image] at startup and recorded
     * here, so the run's config snapshot names the exact image. Set: startup
     * refuses to run if [image] resolves to a different ID.
     */
    @SerialName("image_id") val imageId: String = "",
    /** Memory limit per build container (`docker run --memory`). */
    @SerialName("build_memory") val buildMemory: String = "6g",
    /** CPU limit per build container (`docker run --cpus`). */
    val cpus: Double = 4.0,
    /** Memory limit per agent container, including the checker runs its helpers start. */
    @SerialName("agent_memory") val agentMemory: String = "6g",
    /**
     * Hosts agent containers may reach (HTTPS only, exact names): the LLM
     * provider. The `opencode-go` models are served by opencode.ai.
     */
    @SerialName("agent_egress_hosts") val agentEgressHosts: List<String> = listOf("opencode.ai"),
) {
    init {
        require(cpus > 0) { "execution.cpus must be positive" }
        listOf("build_memory" to buildMemory, "agent_memory" to agentMemory).forEach { (key, value) ->
            require(Regex("""\d+[bkmg]?""", RegexOption.IGNORE_CASE).matches(value)) {
                "execution.$key must look like 6g or 6144m, got '$value'"
            }
        }
        agentEgressHosts.forEach { host ->
            require(Regex("""[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)+""").matches(host)) {
                "execution.agent_egress_hosts entries must be plain host names, got '$host'"
            }
        }
    }
}

@Serializable
data class CacheSection(
    @SerialName("stages_dir") val stagesDir: String = ".cache/stages",
    val enabled: Boolean = true
)

@Serializable
data class VerificationSection(
    val scope: VerificationScope = VerificationScope.FULL_SUITE,
    val baseline: String = "none"
)

/**
 * Build-integration preflight (Dockerization plan, section 7.3). When enabled
 * it runs between ingestion and triage; a repository outside the supported
 * envelope ends with lifecycle status `unsupported` before any LLM call. It is
 * enabled by default so the build/regression screens run before any LLM stage;
 * set `enabled: false` to skip it. `pipeline preflight` always runs it.
 */
@Serializable
data class PreflightSection(
    val enabled: Boolean = true,
    /**
     * Check P7: run the full test task at clean C-1 under the build timeout.
     * Application and verification both run the full suite, so a suite that
     * cannot finish or already fails means the run cannot reach a verdict.
     */
    @SerialName("suite_check") val suiteCheck: Boolean = true
)

@Serializable
data class ProjectConfig(
    val triage: TriageSection = TriageSection(),
    val concurrency: ConcurrencySection = ConcurrencySection(),
    val stage: StageRetrySection = StageRetrySection(),
    val paths: PathsSection = PathsSection(),
    val environment: EnvironmentSection = EnvironmentSection(),
    val guardrails: GuardrailsSection = GuardrailsSection(),
    val model: ModelSection = ModelSection(),
    val agent: AgentSection = AgentSection(),
    val sample: SampleSection = SampleSection(),
    val synthesis: SynthesisSection = SynthesisSection(),
    val application: ApplicationSection = ApplicationSection(),
    val checker: CheckerSection = CheckerSection(),
    val repair: RepairSection = RepairSection(),
    val prompt: PromptSection = PromptSection(),
    val cache: CacheSection = CacheSection(),
    val verification: VerificationSection = VerificationSection(),
    val preflight: PreflightSection = PreflightSection(),
    val execution: ExecutionSection = ExecutionSection(),
    @Transient val sourceFile: File = File("project_config.yaml")
) {
    fun effectiveFreedomPolicy(): EffectiveFreedomPolicy = FreedomPolicy.from(synthesis)

    companion object {
        fun load(file: File): ProjectConfig {
            val absolute = file.absoluteFile
            require(absolute.isFile) { "Configuration file not found: ${absolute.absolutePath}" }
            val raw = absolute.readText()
            validateFeatureLevelNode(raw)
            val decoded = yaml.decodeFromString(ProjectConfig.serializer(), raw)
            validateFeatureLevels(decoded.synthesis.featureLevels)
            val base = absolute.parentFile ?: File(".")
            fun resolve(raw: String): String = if (raw.isBlank()) raw else {
                val path = File(raw).let { if (it.isAbsolute) it else File(base, raw) }
                path.toPath().normalize().toString()
            }
            val checkerHome = decoded.environment.checkerFrameworkHome
                .takeIf { it.isNotBlank() }
                ?: Env.get("CHECKERFRAMEWORK")?.takeIf { it.isNotBlank() }
                ?: "vendor/checker-framework-3.42.0"
            val config = decoded.copy(
                triage = decoded.triage.copy(
                    manifestFile = resolve(decoded.triage.manifestFile),
                    reposFile = resolve(decoded.triage.reposFile)
                ),
                paths = decoded.paths.copy(
                    evalReposDir = resolve(decoded.paths.evalReposDir),
                    database = resolve(decoded.paths.database)
                ),
                environment = decoded.environment.copy(
                    checkerFrameworkHome = resolve(checkerHome),
                    javaHome = resolve(decoded.environment.javaHome),
                ),
                cache = decoded.cache.copy(stagesDir = resolve(decoded.cache.stagesDir)),
                sourceFile = absolute
            )
            require(config.verification.baseline == "none") {
                "verification.baseline='${config.verification.baseline}' is not supported in the MVP; only 'none' is accepted"
            }
            require(config.synthesis.builtinChecker in BuiltinCheckerCatalog.supportedProcessors) {
                "synthesis.builtin_checker='${config.synthesis.builtinChecker}' is not supported; " +
                    "supported: ${BuiltinCheckerCatalog.supportedProcessors.sorted().joinToString(", ")}"
            }
            return config
        }
    }
}

private fun YamlMap.child(key: String): YamlNode? =
    entries.entries.firstOrNull { it.key.content == key }?.value

/**
 * Structural pre-validation of the feature-level block. Inspecting kaml's
 * parsed node tree (instead of scanning raw text) handles quoted keys, flow
 * maps, repeated blocks and nested mappings, and distinguishes null, scalars
 * and lists from a real mapping before decoding turns them into a raw
 * SerializationException.
 */
private fun validateFeatureLevelNode(raw: String) {
    val root = try {
        yaml.parseToYamlNode(raw)
    } catch (e: DuplicateKeyException) {
        val keys = e.duplicatePath.segments
            .filterIsInstance<YamlPathSegment.MapElementKey>()
            .map { it.key }
        val scope = if ("synthesis" in keys && "feature_levels" in keys) {
            "synthesis.feature_levels "
        } else {
            "Configuration "
        }
        val key = e.key.trim('\'', '"')
        throw IllegalArgumentException("${scope}contains duplicate key '$key': ${e.message}", e)
    }
    val synthesis = (root as? YamlMap)?.child("synthesis") ?: return
    val node = (synthesis as? YamlMap)?.child("feature_levels") ?: return
    require(node is YamlMap) {
        "synthesis.feature_levels must be a map of feature id to level; got ${describeNode(node)}"
    }
    node.entries.forEach { (key, value) ->
        require(value is YamlScalar) {
            "synthesis.feature_levels['${key.content}'] must be a level string; got ${describeNode(value)}"
        }
    }
}

private fun describeNode(node: YamlNode): String = when (node) {
    is YamlNull -> "null"
    is YamlScalar -> "scalar '${node.content.trim()}'"
    is YamlList -> "list of ${node.items.size} items"
    is YamlMap -> "a map"
    else -> node.javaClass.simpleName
}

private fun validateFeatureLevels(levels: Map<String, String>) {
    levels.forEach { (id, raw) ->
        val spec = FeatureCatalog.find(id)
        if (spec == null) {
            val suggestion = closestFeatureId(id)?.let { "; did you mean '$it'?" } ?: ""
            throw IllegalArgumentException(
                "synthesis.feature_levels contains unknown feature '$id'$suggestion; " +
                    "valid feature ids: ${FeatureCatalog.validIds.joinToString(", ")}"
            )
        }
        val level = FeatureCatalog.parseLevel(id, raw)
        require(!(spec.required && level == FeatureLevel.DISABLED)) {
            "synthesis.feature_levels['$id'] cannot be 'disabled': required features cannot be disabled"
        }
    }
}

private fun closestFeatureId(id: String): String? =
    FeatureCatalog.validIds
        .map { it to editDistance(id.lowercase(), it) }
        .minByOrNull { it.second }
        ?.takeIf { it.second <= maxOf(2, id.length / 3) }
        ?.first

private fun editDistance(a: String, b: String): Int {
    var previous = (0..b.length).toList()
    a.forEachIndexed { i, ca ->
        val current = mutableListOf(i + 1)
        b.forEachIndexed { j, cb ->
            current.add(
                minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + if (ca == cb) 0 else 1
                )
            )
        }
        previous = current
    }
    return previous.last()
}
