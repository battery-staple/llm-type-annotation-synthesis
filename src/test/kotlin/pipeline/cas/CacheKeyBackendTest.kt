package pipeline.cas

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import pipeline.config.BuildSection
import pipeline.config.ExecutionBackendKind
import pipeline.config.ExecutionSection
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.stages.EvalVerdict
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.StageName
import pipeline.runners.CheckerInitScript
import pipeline.util.Hashing

/**
 * Docker-mode results must never be served to a local run or the other way
 * around (Dockerization plan, section 3.9), while every existing local bundle
 * keeps its key: the backend fields exist only in Docker mode.
 */
class CacheKeyBackendTest {

    private fun ctx(execution: ExecutionSection, build: BuildSection = BuildSection()) = RunContext(
        config = ProjectConfig(execution = execution),
        build = build,
        sourceCompatibility = "17",
        targetCompatibility = "17",
        runId = RunId("cache-key-backend"),
        sampleIndex = 0,
        sampleTemperature = 0.0,
        repoDir = File("."),
        casDir = File("."),
        worktreeDir = File("."),
        agentWorkspaceDir = File("."),
        database = NoopDatabase,
    )

    private fun key(ctx: RunContext, stage: StageName = StageName.VERIFICATION) =
        CacheKeys.compute(ctx, stage, mapOf("input" to "same"), emptyList(), mapOf("config" to "same"), null)

    private val docker = ExecutionSection(backend = ExecutionBackendKind.DOCKER, imageId = "sha256:one")

    @Test
    fun `boundary stub bytes fork cache keys and missing stubs keep legacy keys`() {
        val context = ctx(ExecutionSection())
        val missing = CacheKeys.compute(context, StageName.VERIFICATION, mapOf("input" to "same"), emptyList(), mapOf("config" to "same"), null)
        assertEquals(missing, key(context))
        assertNotEquals(missing, CacheKeys.compute(context, StageName.VERIFICATION, mapOf("input" to "same"), emptyList(), mapOf("config" to "same"), null, astubSha = "abc"))
        assertNotEquals(
            CacheKeys.compute(context, StageName.VERIFICATION, mapOf("input" to "same"), emptyList(), mapOf("config" to "same"), null, astubSha = "abc"),
            CacheKeys.compute(context, StageName.VERIFICATION, mapOf("input" to "same"), emptyList(), mapOf("config" to "same"), null, astubSha = "def"),
        )
    }

    @Test
    fun `stub bytes only fork keys for stages whose builds use the checker init script`() {
        val context = ctx(ExecutionSection())
        // Ingestion, triage and synthesis never pass checker.init.gradle, so a
        // stub change cannot change their output and must invalidate nothing.
        listOf(StageName.INGESTION, StageName.TRIAGE, StageName.SYNTHESIS).forEach { stage ->
            fun withStub(sha: String) = CacheKeys.compute(
                context, stage, mapOf("input" to "same"), emptyList(),
                mapOf("config" to "same"), null, astubSha = sha
            )
            assertEquals(withStub("abc"), withStub("def"), "$stage never runs the checker init script")
        }
    }

    @Test
    fun `local keys ignore every execution setting`() {
        val plain = key(ctx(ExecutionSection()))
        assertEquals(plain, key(ctx(ExecutionSection(image = "other:1", imageId = "sha256:x", buildMemory = "2g", cpus = 1.0))))
        assertEquals(plain, key(ctx(ExecutionSection(), BuildSection(runtimeJdk = "25"))), "runtime_jdk is Docker-only")
    }

    /**
     * The local key written out field by field, as it was before Docker mode
     * existed. A field added for every backend changes it and orphans every
     * local bundle; add such a field only in Docker mode, or only when its value
     * is not the old default. (`stage_code` still changes with any code change,
     * and `checker_init_script` with the init script and its providers file.)
     */
    @Test
    fun `a local key has exactly the fields it had before Docker mode`() {
        val context = ctx(ExecutionSection(), BuildSection(runtimeJdk = "25"))
        StageName.entries.forEach { stage ->
            val usesInitScript = stage in setOf(StageName.PREFLIGHT, StageName.APPLICATION, StageName.REPAIR, StageName.VERIFICATION)
            val runtime = mapOf(
                "java_version" to System.getProperty("java.version"),
                "java_vendor" to System.getProperty("java.vendor"),
                "os_name" to System.getProperty("os.name"),
                "checker_framework_home" to context.config.environment.checkerFrameworkHome,
                "source_compatibility" to "17",
                "target_compatibility" to "17",
                "gradle_wrapper" to "./gradlew",
            ) + if (usesInitScript) mapOf("checker_init_script" to Hashing.sha256(CheckerInitScript.fingerprintSource())) else emptyMap()
            val expected = Hashing.canonicalHash(
                mapOf(
                    "stage_name" to stage.identifier,
                    "stage_input" to Hashing.canonicalHash(mapOf("input" to "same")),
                    "upstream_artifacts" to emptyList<String>(),
                    "config_slice" to Hashing.canonicalHash(mapOf("config" to "same")),
                    "prompt_template" to "",
                    "stage_code" to StageCodeFingerprint.forStage(stage),
                    "sample_seed" to 0,
                    "sample_temperature" to 0.0,
                    "runtime_environment" to Hashing.canonicalHash(runtime),
                    "extra" to Hashing.canonicalHash(emptyMap()),
                )
            )
            assertEquals(expected, key(context, stage).toString(), "$stage")
        }
    }

    @Test
    fun `docker keys differ from local ones and follow the image and runtime JDK`() {
        StageName.entries.forEach { stage ->
            assertNotEquals(key(ctx(ExecutionSection()), stage), key(ctx(docker), stage), "$stage")
        }
        assertNotEquals(key(ctx(docker)), key(ctx(docker.copy(imageId = "sha256:two"))))
        assertNotEquals(key(ctx(docker)), key(ctx(docker, BuildSection(runtimeJdk = "25"))))
        assertEquals(key(ctx(docker)), key(ctx(docker.copy(buildMemory = "2g", cpus = 1.0))), "resource limits do not change results")
    }

    private object NoopDatabase : DatabasePort {
        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: pipeline.db.RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: pipeline.db.SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: pipeline.db.DiscardedAttemptRecord) = Unit
        override suspend fun readDiscardedAttempts(
            runId: pipeline.stages.RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }
}
