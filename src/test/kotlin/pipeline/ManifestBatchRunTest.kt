package pipeline

import com.github.ajalt.clikt.core.UsageError
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import pipeline.cas.CasEngine
import pipeline.config.CacheSection
import pipeline.config.ProjectConfig
import pipeline.config.StageRetrySection
import pipeline.db.CommitTriageUpdate
import pipeline.db.DiscardedAttemptRecord
import pipeline.db.EvaluationRunRecord
import pipeline.db.RetryEvent
import pipeline.db.StepTrajectoryRecord
import pipeline.db.SubprocessMetricRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.DatabasePort
import pipeline.stages.ArtifactsManifest
import pipeline.stages.BenchmarkEntry
import pipeline.stages.BenchmarkId
import pipeline.stages.CasKey
import pipeline.stages.CommitHash
import pipeline.stages.EvalVerdict
import pipeline.stages.Fqcn
import pipeline.stages.IngestionInput
import pipeline.stages.IngestionWorktree
import pipeline.stages.PipelineStage
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.StageName
import pipeline.stages.StageResult
import pipeline.stages.TestCoordinate
import pipeline.stages.TriageMode

class ManifestBatchRunTest {

    private class SyncRecordingDatabase : DatabasePort {
        val runs: MutableList<EvaluationRunRecord> = Collections.synchronizedList(mutableListOf())
        override suspend fun recordRunStart(run: EvaluationRunRecord) { runs += run }
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = null
        override suspend fun updateCommit(update: CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: DiscardedAttemptRecord) = Unit
        override suspend fun readDiscardedAttempts(
            runId: RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?
        ): List<DiscardedAttemptRecord> = emptyList()
    }

    private class FakeStage<TIn, TOut>(
        override val stageName: StageName,
        private val body: suspend (RunContext, TIn) -> StageResult<TOut>
    ) : PipelineStage<TIn, TOut> {
        override fun computeCacheKey(ctx: RunContext, input: TIn): CasKey =
            CasKey.fromHex("a".repeat(64))

        override suspend fun execute(ctx: RunContext, input: TIn): StageResult<TOut> = body(ctx, input)

        override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): TOut? = null
    }

    @Test
    fun `validateRunSelection enforces mutually exclusive benchmark and all, and mode rules`() {
        assertFailsWith<UsageError> {
            validateRunSelection(benchmark = "b1", allBenchmarks = true, jobs = null, mode = TriageMode.MANIFEST)
        }
        assertFailsWith<UsageError> {
            validateRunSelection(benchmark = null, allBenchmarks = false, jobs = null, mode = TriageMode.MANIFEST)
        }
        assertFailsWith<UsageError> {
            validateRunSelection(benchmark = null, allBenchmarks = true, jobs = null, mode = TriageMode.CRAWLER)
        }
        assertFailsWith<UsageError> {
            validateRunSelection(benchmark = "b1", allBenchmarks = false, jobs = 2, mode = TriageMode.MANIFEST)
        }
        // Valid combinations
        validateRunSelection(benchmark = "b1", allBenchmarks = false, jobs = null, mode = TriageMode.MANIFEST)
        validateRunSelection(benchmark = null, allBenchmarks = true, jobs = null, mode = TriageMode.MANIFEST)
        validateRunSelection(benchmark = null, allBenchmarks = true, jobs = 4, mode = TriageMode.MANIFEST)
        validateRunSelection(benchmark = "repo1", allBenchmarks = false, jobs = 4, mode = TriageMode.CRAWLER)
    }

    @Test
    fun `runManifestBatch runs in parallel bounded by jobs, deduplicates mirrors, shares batchId, and isolates failures`() = runBlocking {
        val root = Files.createTempDirectory("manifest-batch-test").toFile()
        val db = SyncRecordingDatabase()
        val config = ProjectConfig(
            cache = CacheSection(stagesDir = root.resolve("cas").path, enabled = false),
            stage = StageRetrySection(attempts = 1, backoffMs = 0),
        )
        val cas = CasEngine(root.resolve("cas"), enabled = false)
        val repoA = root.resolve("repo-a")
        val repoB = root.resolve("repo-b")

        val entries = listOf(
            entry("bench-a1", repoA.path, "1".repeat(40), "2".repeat(40)),
            entry("bench-a2", repoA.path, "3".repeat(40), "4".repeat(40)),
            entry("bench-b1", repoB.path, "5".repeat(40), "6".repeat(40)),
            entry("bench-b2", repoB.path, "7".repeat(40), "8".repeat(40)),
        )

        val mirrorCalls = Collections.synchronizedList(mutableListOf<String>())
        val active = AtomicInteger()
        val maxActive = AtomicInteger()

        val outcomes = runManifestBatch(
            entries = entries,
            sampleSeed = 0,
            jobs = 2,
            evalReposDir = root.resolve("mirrors"),
            ensureMirror = { repoUrl, evalReposDir, repoName ->
                mirrorCalls += repoUrl
                evalReposDir.resolve("$repoName.git")
            },
            orchestratorFor = { entry ->
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, input ->
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { maxOf(it, now) }
                    try {
                        delay(40)
                        assertNotNull(input.mirror, "pre-resolved mirror must be passed to ingestion")
                        if (entry.benchmarkId.canonical == "bench-a2") {
                            error("simulated crash in bench-a2")
                        }
                        StageResult.Success(
                            IngestionWorktree(input.commitHash, input.parentHash, root.resolve("wt-${entry.benchmarkId.canonical}")),
                            CasKey.fromHex("b".repeat(64)),
                            ArtifactsManifest(StageName.INGESTION, CasKey.fromHex("b".repeat(64)), createdAt = Instant.now().toString())
                        )
                    } finally {
                        active.decrementAndGet()
                    }
                }
                val unused = FakeStage<Any, Any>(StageName.VERIFICATION) { _, _ -> error("should stop after ingestion") }
                @Suppress("UNCHECKED_CAST")
                PipelineOrchestrator(
                    ingestion = ingestion,
                    triage = unused as PipelineStage<pipeline.stages.ManifestTriageInput, pipeline.stages.VerifiedSample>,
                    synthesis = unused as PipelineStage<pipeline.stages.SynthesisInput, pipeline.stages.SynthesizedLattice>,
                    application = unused as PipelineStage<pipeline.stages.ApplicationInput, pipeline.stages.AnnotatedRepo>,
                    repair = unused as PipelineStage<pipeline.stages.RepairInput, pipeline.stages.RepairResult>,
                    verification = unused as PipelineStage<pipeline.stages.VerificationInput, pipeline.stages.VerificationResult>,
                    cas = cas,
                    database = db,
                    config = config,
                    stopAfter = StageName.INGESTION,
                    transcriptStreamRoot = root.resolve("transcripts")
                )
            }
        )

        // Mirror ensured once per distinct repo (2 repos, not 4 entries)
        assertEquals(2, mirrorCalls.size)
        assertEquals(setOf(repoA.path, repoB.path), mirrorCalls.toSet())

        // Parallelism bounded by jobs = 2
        assertTrue(maxActive.get() <= 2, "expected maxActive <= 2, was ${maxActive.get()}")

        // Results preserved in input order; bench-a2 failure isolated from the other 3
        assertEquals(4, outcomes.size)
        assertEquals(StageName.INGESTION, outcomes[0].stoppedAfter)
        assertTrue(outcomes[1].haltMessage?.contains("simulated crash in bench-a2") == true)
        assertEquals(StageName.INGESTION, outcomes[2].stoppedAfter)
        assertEquals(StageName.INGESTION, outcomes[3].stoppedAfter)

        // All recorded runs share the same non-null batchId
        val batchIds = db.runs.map { it.batchId }.toSet()
        assertEquals(1, batchIds.size)
        assertNotNull(batchIds.single())
    }

    private fun entry(id: String, repoUrl: String, commit: String, parent: String) = BenchmarkEntry(
        benchmarkId = BenchmarkId.parse(id),
        repoUrl = repoUrl,
        commitHash = CommitHash(commit),
        parentHash = CommitHash(parent),
        regressionTest = TestCoordinate(Fqcn("pkg.Test"), "testMethod"),
        description = "desc",
    )
}
