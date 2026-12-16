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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.cas.CasEngine
import pipeline.config.ApplicationSection
import pipeline.config.CacheSection
import pipeline.config.CoverageGateMode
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
import pipeline.stages.*
import pipeline.util.Git
import pipeline.validators.CoverageTarget

class LatticeGeneralizationTest {

    private class RecordingDatabase : DatabasePort {
        val runs: MutableList<EvaluationRunRecord> = Collections.synchronizedList(mutableListOf())
        val steps: MutableList<StepTrajectoryRecord> = Collections.synchronizedList(mutableListOf())
        val telemetry: MutableList<TelemetryProjection> = Collections.synchronizedList(mutableListOf())
        val verdicts: MutableMap<RunId, EvalVerdict> = Collections.synchronizedMap(mutableMapOf())

        override suspend fun recordRunStart(run: EvaluationRunRecord) { runs += run }
        override suspend fun recordStep(step: StepTrajectoryRecord) { steps += step }
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) { telemetry += projection }
        override suspend fun recordVerdict(runId: RunId, verdict: EvalVerdict) { verdicts[runId] = verdict }
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): EvalVerdict? = verdicts[runId]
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
        private val keyHex: String = "a".repeat(64),
        private val body: suspend (RunContext, TIn) -> StageResult<TOut>
    ) : PipelineStage<TIn, TOut> {
        override fun computeCacheKey(ctx: RunContext, input: TIn): CasKey = CasKey.fromHex(keyHex)
        override suspend fun execute(ctx: RunContext, input: TIn): StageResult<TOut> = body(ctx, input)
        override fun restoreCached(bundleDir: File, manifest: ArtifactsManifest): TOut? = null
    }

    private fun initBugRepo(root: File, name: String, methodName: String): Triple<File, CommitHash, CommitHash> {
        val repo = root.resolve(name).apply { mkdirs() }
        assertEquals(0, Git.run(repo, "init").exitCode)
        assertEquals(0, Git.run(repo, "config", "user.email", "test@example.com").exitCode)
        assertEquals(0, Git.run(repo, "config", "user.name", "Test").exitCode)
        val javaFile = repo.resolve("src/main/java/demo/Sample.java")
        javaFile.parentFile.mkdirs()
        javaFile.writeText(
            """
            package demo;
            public class Sample {
                public int $methodName(int x) {
                    return x;
                }
            }
            """.trimIndent() + "\n"
        )
        assertEquals(0, Git.run(repo, "add", ".").exitCode)
        assertEquals(0, Git.run(repo, "commit", "-m", "parent").exitCode)
        val parent = CommitHash(Git.revParse(repo, "HEAD"))

        javaFile.writeText(
            """
            package demo;
            public class Sample {
                public int $methodName(int x) {
                    return x + 1;
                }
            }
            """.trimIndent() + "\n"
        )
        assertEquals(0, Git.run(repo, "add", ".").exitCode)
        assertEquals(0, Git.run(repo, "commit", "-m", "fix $methodName").exitCode)
        val commit = CommitHash(Git.revParse(repo, "HEAD"))
        return Triple(repo, parent, commit)
    }

    @Test
    fun `validateGeneralizeSelection and validateRunSelection enforce CLI rules`() {
        assertFailsWith<UsageError> {
            validateGeneralizeSelection(family = "f1", allFamilies = true, sourceOverride = null)
        }
        assertFailsWith<UsageError> {
            validateGeneralizeSelection(family = null, allFamilies = false, sourceOverride = null)
        }
        assertFailsWith<UsageError> {
            validateGeneralizeSelection(family = null, allFamilies = true, sourceOverride = "b1")
        }
        validateGeneralizeSelection(family = "f1", allFamilies = false, sourceOverride = null)
        validateGeneralizeSelection(family = "f1", allFamilies = false, sourceOverride = "b2")
        validateGeneralizeSelection(family = null, allFamilies = true, sourceOverride = null)

        assertFailsWith<UsageError> {
            validateRunSelection(benchmark = "b1", allBenchmarks = false, jobs = null, mode = TriageMode.CRAWLER, latticeFrom = "b0")
        }
        assertFailsWith<UsageError> {
            validateRunSelection(benchmark = null, allBenchmarks = true, jobs = null, mode = TriageMode.MANIFEST, latticeFrom = "b0")
        }
        validateRunSelection(benchmark = "b1", allBenchmarks = false, jobs = null, mode = TriageMode.MANIFEST, latticeFrom = "b0")
    }

    @Test
    fun `runFamilyGeneralization synthesizes once on source, transfers lattice with target coverage targets, and records provenance`() = runBlocking {
        val root = Files.createTempDirectory("lattice-gen-test").toFile()
        val (srcRepo, srcParent, srcCommit) = initBugRepo(root, "repo-src", "sourceBugMethod")
        val (tgtRepo, tgtParent, tgtCommit) = initBugRepo(root, "repo-tgt", "targetBugMethod")

        val sourceEntry = BenchmarkEntry(
            benchmarkId = BenchmarkId.parse("src-bug"),
            repoUrl = srcRepo.path,
            commitHash = srcCommit,
            parentHash = srcParent,
            regressionTest = TestCoordinate(Fqcn("demo.SampleTest"), "testSrc"),
            description = "source bug"
        )
        val targetEntry = BenchmarkEntry(
            benchmarkId = BenchmarkId.parse("tgt-bug"),
            repoUrl = tgtRepo.path,
            commitHash = tgtCommit,
            parentHash = tgtParent,
            regressionTest = TestCoordinate(Fqcn("demo.SampleTest"), "testTgt"),
            description = "target bug"
        )
        val family = BenchmarkFamily(
            id = "demo-family",
            description = "Test family",
            sourceBenchmark = sourceEntry,
            benchmarks = listOf(sourceEntry, targetEntry)
        )

        val db = RecordingDatabase()
        val config = ProjectConfig(
            cache = CacheSection(stagesDir = root.resolve("cas").path, enabled = false),
            stage = StageRetrySection(attempts = 1, backoffMs = 0),
            application = ApplicationSection(coverageGate = CoverageGateMode.ENFORCE)
        )
        val cas = CasEngine(root.resolve("cas"), enabled = false)

        val sharedJar = root.resolve("custom-quals.jar").apply { writeText("jar-bytes") }
        val sharedGuide = root.resolve("placement_guide.md").apply { writeText("# guide") }
        val sharedQualSrc = root.resolve("quals-src").apply { mkdirs() }
        val emptyPatch = root.resolve("empty.patch").apply { writeText("") }
        val emptyLog = root.resolve("checker.log").apply { writeText("") }
        val emptyJson = root.resolve("audit.json").apply { writeText("{}") }

        val synthesisCalls = AtomicInteger()
        val appInputsByParent = Collections.synchronizedMap(mutableMapOf<String, ApplicationInput>())
        val coverageFileTextByParent = Collections.synchronizedMap(mutableMapOf<String, String>())
        val synthKeyHex = "c".repeat(64)

        val outcome = runFamilyGeneralization(
            family = family,
            sampleSeed = 0,
            jobs = 2,
            evalReposDir = root.resolve("mirrors"),
            ensureMirror = { repoUrl, _, _ -> File(repoUrl) },
            orchestratorFor = { entry ->
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, input ->
                    val wt = root.resolve("wt-ing-${entry.benchmarkId.canonical}").apply { mkdirs() }
                    StageResult.Success(
                        IngestionWorktree(input.commitHash, input.parentHash, wt, File(entry.repoUrl)),
                        CasKey.fromHex("1".repeat(64)),
                        ArtifactsManifest(StageName.INGESTION, CasKey.fromHex("1".repeat(64)), createdAt = Instant.now().toString())
                    )
                }
                val triage = FakeStage<ManifestTriageInput, VerifiedSample>(StageName.TRIAGE) { _, input ->
                    StageResult.Success(
                        VerifiedSample(input.benchmarkId, input.worktree.commitHash, input.worktree.parentHash, input.regressionTest, emptyPatch),
                        CasKey.fromHex("2".repeat(64)),
                        ArtifactsManifest(StageName.TRIAGE, CasKey.fromHex("2".repeat(64)), createdAt = Instant.now().toString())
                    )
                }
                val synthesis = FakeStage<SynthesisInput, SynthesizedLattice>(StageName.SYNTHESIS, keyHex = synthKeyHex) { _, input ->
                    synthesisCalls.incrementAndGet()
                    assertEquals("src-bug", input.bugContext.benchmarkId.canonical)
                    val srcTargets = listOf(CoverageTarget("src/main/java/demo/Sample.java", "Sample", "sourceBugMethod", 3))
                    val srcTargetsFile = root.resolve("src-coverage.json").apply { writeText("{}") }
                    StageResult.Success(
                        SynthesizedLattice(
                            customQualsJar = sharedJar,
                            placementGuideFile = sharedGuide,
                            customQualsSrcDir = sharedQualSrc,
                            qualifierClassNames = listOf(Fqcn("demo.qual.Top"), Fqcn("demo.qual.Bot")),
                            qualifiersCount = 2,
                            processor = "org.checkerframework.common.subtyping.SubtypingChecker",
                            checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
                            coverageTargetsFile = srcTargetsFile,
                            coverageTargets = srcTargets
                        ),
                        CasKey.fromHex(synthKeyHex),
                        ArtifactsManifest(StageName.SYNTHESIS, CasKey.fromHex(synthKeyHex), createdAt = Instant.now().toString())
                    )
                }
                val appKeyHex = "4".repeat(63) + if (entry.benchmarkId.canonical == "src-bug") "a" else "b"
                val application = FakeStage<ApplicationInput, AnnotatedRepo>(StageName.APPLICATION, keyHex = appKeyHex) { _, input ->
                    appInputsByParent[input.target.parentHash.hash] = input
                    input.lattice.coverageTargetsFile?.takeIf { it.isFile }?.let { file ->
                        coverageFileTextByParent[input.target.parentHash.hash] = file.readText()
                    }
                    val methodName = if (entry.benchmarkId.canonical == "src-bug") "sourceBugMethod" else "targetBugMethod"
                    val stagingDir = Files.createTempDirectory("fake-app-bundle").toFile()
                    val patchFile = stagingDir.resolve("annotations.patch").apply {
                        writeText(
                            """
                            diff --git a/src/main/java/demo/Sample.java b/src/main/java/demo/Sample.java
                            --- a/src/main/java/demo/Sample.java
                            +++ b/src/main/java/demo/Sample.java
                            @@ -1,6 +1,7 @@
                             package demo;
                             public class Sample {
                            +    // annotated
                                 public int $methodName(int x) {
                                     return x;
                                 }
                             }
                            """.trimIndent() + "\n"
                        )
                    }
                    StageResult.Success(
                        AnnotatedRepo(patchFile, emptyJson, emptyLog, checkerErrorCount = 1, isTrivial = false),
                        CasKey.fromHex(appKeyHex),
                        ArtifactsManifest(StageName.APPLICATION, CasKey.fromHex(appKeyHex), createdAt = Instant.now().toString()),
                        bundleDir = stagingDir
                    )
                }
                val repair = FakeStage<RepairInput, RepairResult>(StageName.REPAIR) { _, _ ->
                    StageResult.Success(
                        RepairResult(emptyPatch, emptyLog, emptyJson, emptyJson, remainingTypeErrors = 0),
                        CasKey.fromHex("5".repeat(64)),
                        ArtifactsManifest(StageName.REPAIR, CasKey.fromHex("5".repeat(64)), createdAt = Instant.now().toString())
                    )
                }
                val verification = FakeStage<VerificationInput, VerificationResult>(StageName.VERIFICATION) { _, _ ->
                    val summary = root.resolve("summary-${entry.benchmarkId.canonical}.md").apply { writeText("ok") }
                    StageResult.Success(
                        VerificationResult(EvalVerdict.FULL_SUCCESS, true, true, 0, null, null, summary),
                        CasKey.fromHex("6".repeat(64)),
                        ArtifactsManifest(StageName.VERIFICATION, CasKey.fromHex("6".repeat(64)), createdAt = Instant.now().toString())
                    )
                }
                PipelineOrchestrator(
                    ingestion = ingestion,
                    triage = triage,
                    synthesis = synthesis,
                    application = application,
                    repair = repair,
                    verification = verification,
                    cas = cas,
                    database = db,
                    config = config
                )
            }
        )

        // Synthesis ran exactly once (on source only)
        assertEquals(1, synthesisCalls.get())
        assertEquals(EvalVerdict.FULL_SUCCESS, outcome.sourceOutcome.result.verdict)
        assertEquals(1, outcome.targetOutcomes.size)
        assertEquals(EvalVerdict.FULL_SUCCESS, outcome.targetOutcomes.single().result.verdict)

        // Target ApplicationStage received source's CAS-rebound JAR + guide, but TARGET's coverage targets!
        val sourceAppInput = assertNotNull(appInputsByParent[srcParent.hash])
        val targetAppInput = assertNotNull(appInputsByParent[tgtParent.hash])
        assertEquals(sourceAppInput.lattice.customQualsJar, targetAppInput.lattice.customQualsJar)
        assertEquals(sourceAppInput.lattice.placementGuideFile, targetAppInput.lattice.placementGuideFile)
        assertTrue(targetAppInput.lattice.customQualsJar.path.contains(synthKeyHex))
        assertEquals(listOf("targetBugMethod"), targetAppInput.lattice.coverageTargets.map { it.memberName })
        val targetCoverageJson = assertNotNull(coverageFileTextByParent[tgtParent.hash])
        assertTrue(targetCoverageJson.contains("targetBugMethod"))

        // Provenance recorded on evaluation_runs
        val srcRun = db.runs.single { it.benchmarkId == "src-bug" }
        val tgtRun = db.runs.single { it.benchmarkId == "tgt-bug" }
        assertEquals(outcome.batchId, srcRun.batchId)
        assertEquals(outcome.batchId, tgtRun.batchId)
        assertEquals("demo-family", srcRun.familyId)
        assertEquals("demo-family", tgtRun.familyId)
        assertNull(srcRun.latticeSourceRunId)
        assertNull(srcRun.latticeSourceBenchmarkId)
        assertEquals(srcRun.runId.value, tgtRun.latticeSourceRunId)
        assertEquals("src-bug", tgtRun.latticeSourceBenchmarkId)

        // Target recorded a transferred synthesis step + synthesis_runs row with 0 LLM tokens
        val tgtSynthStep = db.steps.single { it.runId == tgtRun.runId && it.stepName == "synthesis" }
        assertTrue(tgtSynthStep.cacheHit)
        assertTrue(tgtSynthStep.success)
        assertEquals(synthKeyHex, tgtSynthStep.casKey)
        val transferredSynthRun = db.telemetry.mapNotNull { it.synthesisRun }.single { it.runId == tgtRun.runId }
        assertEquals("transferred", transferredSynthRun.decisionSource)
        assertTrue(transferredSynthRun.decisionRationale!!.contains("src-bug"))
    }

    @Test
    fun `runFamilyGeneralization skips targets when source triage discards`() = runBlocking {
        val root = Files.createTempDirectory("lattice-gen-discard-test").toFile()
        val (srcRepo, srcParent, srcCommit) = initBugRepo(root, "repo-src", "sourceBugMethod")
        val (tgtRepo, tgtParent, tgtCommit) = initBugRepo(root, "repo-tgt", "targetBugMethod")
        val sourceEntry = BenchmarkEntry(
            benchmarkId = BenchmarkId.parse("src-bug"),
            repoUrl = srcRepo.path,
            commitHash = srcCommit,
            parentHash = srcParent,
            regressionTest = TestCoordinate(Fqcn("demo.SampleTest"), "testSrc"),
            description = "source bug"
        )
        val targetEntry = BenchmarkEntry(
            benchmarkId = BenchmarkId.parse("tgt-bug"),
            repoUrl = tgtRepo.path,
            commitHash = tgtCommit,
            parentHash = tgtParent,
            regressionTest = TestCoordinate(Fqcn("demo.SampleTest"), "testTgt"),
            description = "target bug"
        )
        val family = BenchmarkFamily(
            id = "discard-family",
            sourceBenchmark = sourceEntry,
            benchmarks = listOf(sourceEntry, targetEntry)
        )
        val db = RecordingDatabase()
        val config = ProjectConfig(
            cache = CacheSection(stagesDir = root.resolve("cas").path, enabled = false),
            stage = StageRetrySection(attempts = 1, backoffMs = 0)
        )
        val cas = CasEngine(root.resolve("cas"), enabled = false)
        val unused = FakeStage<Any, Any>(StageName.VERIFICATION) { _, _ -> error("must not run") }

        val outcome = runFamilyGeneralization(
            family = family,
            sampleSeed = 0,
            jobs = 2,
            evalReposDir = root.resolve("mirrors"),
            ensureMirror = { repoUrl, _, _ -> File(repoUrl) },
            orchestratorFor = { entry ->
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, input ->
                    val wt = root.resolve("wt-ing-${entry.benchmarkId.canonical}").apply { mkdirs() }
                    StageResult.Success(
                        IngestionWorktree(input.commitHash, input.parentHash, wt, File(entry.repoUrl)),
                        CasKey.fromHex("1".repeat(64)),
                        ArtifactsManifest(StageName.INGESTION, CasKey.fromHex("1".repeat(64)), createdAt = Instant.now().toString())
                    )
                }
                val triage = FakeStage<ManifestTriageInput, VerifiedSample>(StageName.TRIAGE) { _, _ ->
                    StageResult.Discard(DiscardReason.TEST_PASSES_UNPATCHED, "discarded in test")
                }
                @Suppress("UNCHECKED_CAST")
                PipelineOrchestrator(
                    ingestion = ingestion,
                    triage = triage,
                    synthesis = unused as PipelineStage<SynthesisInput, SynthesizedLattice>,
                    application = unused as PipelineStage<ApplicationInput, AnnotatedRepo>,
                    repair = unused as PipelineStage<RepairInput, RepairResult>,
                    verification = unused as PipelineStage<VerificationInput, VerificationResult>,
                    cas = cas,
                    database = db,
                    config = config
                )
            }
        )

        assertTrue(outcome.sourceOutcome.discarded)
        assertTrue(outcome.targetOutcomes.isEmpty())
        assertEquals(listOf("src-bug"), db.runs.map { it.benchmarkId })
    }

    @Test
    fun `runFamiliesGeneralization runs multiple families in parallel bounded by shared jobs, deduplicates mirrors, and shares one batchId`() = runBlocking {
        val root = Files.createTempDirectory("lattice-multi-fam-test").toFile()
        val (repo1, p1, c1) = initBugRepo(root, "shared-repo", "bugOne")
        val (repo2, p2, c2) = initBugRepo(root, "other-repo", "bugTwo")

        val f1Src = BenchmarkEntry(BenchmarkId.parse("f1-src"), repo1.path, c1, p1, TestCoordinate(Fqcn("demo.SampleTest"), "t1"), description = "f1 src")
        val f1Tgt = BenchmarkEntry(BenchmarkId.parse("f1-tgt"), repo1.path, c1, p1, TestCoordinate(Fqcn("demo.SampleTest"), "t2"), description = "f1 tgt")
        val f2Src = BenchmarkEntry(BenchmarkId.parse("f2-src"), repo1.path, c1, p1, TestCoordinate(Fqcn("demo.SampleTest"), "t3"), description = "f2 src")
        val f2Tgt = BenchmarkEntry(BenchmarkId.parse("f2-tgt"), repo2.path, c2, p2, TestCoordinate(Fqcn("demo.SampleTest"), "t4"), description = "f2 tgt")

        val fam1 = BenchmarkFamily("fam-1", "Family 1", f1Src, listOf(f1Src, f1Tgt))
        val fam2 = BenchmarkFamily("fam-2", "Family 2", f2Src, listOf(f2Src, f2Tgt))

        val db = RecordingDatabase()
        val config = ProjectConfig(
            cache = CacheSection(stagesDir = root.resolve("cas").path, enabled = false),
            stage = StageRetrySection(attempts = 1, backoffMs = 0),
        )
        val cas = CasEngine(root.resolve("cas"), enabled = false)
        val mirrorCalls = Collections.synchronizedList(mutableListOf<String>())
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val unused = FakeStage<Any, Any>(StageName.VERIFICATION) { _, _ -> error("stopped after ingestion") }

        val outcomes = runFamiliesGeneralization(
            families = listOf(fam1, fam2),
            sampleSeed = 0,
            jobs = 2,
            evalReposDir = root.resolve("mirrors"),
            stopAfter = StageName.INGESTION,
            ensureMirror = { repoUrl, _, _ ->
                mirrorCalls += repoUrl
                File(repoUrl)
            },
            orchestratorFor = { entry ->
                val ingestion = FakeStage<IngestionInput, IngestionWorktree>(StageName.INGESTION) { _, input ->
                    val now = active.incrementAndGet()
                    maxActive.updateAndGet { maxOf(it, now) }
                    try {
                        kotlinx.coroutines.delay(60)
                        val wt = root.resolve("wt-ing-${entry.benchmarkId.canonical}").apply { mkdirs() }
                        StageResult.Success(
                            IngestionWorktree(input.commitHash, input.parentHash, wt, File(entry.repoUrl)),
                            CasKey.fromHex("1".repeat(64)),
                            ArtifactsManifest(StageName.INGESTION, CasKey.fromHex("1".repeat(64)), createdAt = Instant.now().toString())
                        )
                    } finally {
                        active.decrementAndGet()
                    }
                }
                @Suppress("UNCHECKED_CAST")
                PipelineOrchestrator(
                    ingestion = ingestion,
                    triage = unused as PipelineStage<ManifestTriageInput, VerifiedSample>,
                    synthesis = unused as PipelineStage<SynthesisInput, SynthesizedLattice>,
                    application = unused as PipelineStage<ApplicationInput, AnnotatedRepo>,
                    repair = unused as PipelineStage<RepairInput, RepairResult>,
                    verification = unused as PipelineStage<VerificationInput, VerificationResult>,
                    cas = cas,
                    database = db,
                    config = config,
                    stopAfter = StageName.INGESTION
                )
            }
        )

        assertEquals(listOf("fam-1", "fam-2"), outcomes.map { it.family.id })
        assertEquals(2, mirrorCalls.size, "expected 1 mirror call per distinct repo across families, got: $mirrorCalls")
        assertEquals(2, maxActive.get(), "expected both families' sources to overlap under jobs=2")
        assertEquals(outcomes[0].batchId, outcomes[1].batchId, "all families in one invocation must share a single batchId")
        assertEquals(setOf(outcomes[0].batchId), db.runs.map { it.batchId }.toSet())
        assertEquals(setOf("fam-1", "fam-2"), db.runs.map { it.familyId }.toSet())
    }
}
