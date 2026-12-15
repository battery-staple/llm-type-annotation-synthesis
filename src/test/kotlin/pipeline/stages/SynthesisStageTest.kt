package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import pipeline.config.BuildSection
import pipeline.config.GuardTemplateCatalog
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.AgentRunner
import pipeline.ports.AgentRunResult
import pipeline.ports.DatabasePort
import pipeline.ports.JavacCompiler
import pipeline.ports.JavacResult

class SynthesisStageTest {
    private val customProcessor = ProjectConfig().checker.processor
    private val builtinProcessor = BuiltinCheckerCatalog.nullness.processor
    private val bug = BugContext(
        BenchmarkId("demo", "aaaaaaaa"),
        CommitHash("a".repeat(40)),
        CommitHash("b".repeat(40)),
        "",
        "A demo bug",
    )

    @Test
    fun `custom_only accepts an explicit custom decision`() = runBlocking {
        withFixture(AllowedCheckers.CUSTOM_ONLY) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val success = assertIs<StageResult.Success<SynthesizedLattice>>(result)
            assertEquals(CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY, success.data.checkerCategory)
            assertEquals(customProcessor, success.data.processor)
            assertTrue(success.data.qualifierClassNames.any { it.simpleName == "Child" || it.simpleName == "Root" })
            val metadataText = File(success.bundleDir, SynthesisStage.SYNTHESIS_METADATA).readText()
            val metadata = Json.parseToJsonElement(metadataText).jsonObject
            assertEquals("false", metadata.getValue("fallback_occurred").jsonPrimitive.content)
            assertEquals("agent", metadata.getValue("decision").jsonObject.getValue("source").jsonPrimitive.content)
            assertContains(metadataText, "custom_qualifier_hierarchy")
            assertEquals(fixture.context.config.effectiveFreedomPolicy().fingerprint(),
                metadata.getValue("policy_fingerprint").jsonPrimitive.content)
            assertTrue("builtin" !in metadataText)
            assertTrue(
                File(success.bundleDir, pipeline.cas.ArtifactNames.SYNTHESIS_DECISION).isFile,
                "accepted decision must be staged with the synthesis bundle"
            )
            assertEquals(1, fixture.database.projections.size)
            val invocations = fixture.database.projections.single().llmInvocations
            assertEquals(1, invocations.size, "a successful stage must not double-record its LLM invocation")
            assertEquals(120, invocations.single().totalTokens)
            assertEquals(250L, invocations.single().latencyMs)
            val run = fixture.database.projections.single().synthesisRun!!
            assertEquals("agent", run.decisionSource)
            assertEquals(false, run.fallbackOccurred)
            assertTrue(run.decisionRationale.orEmpty().isNotBlank())
            assertTrue(
                fixture.database.projections.single().compilationEvents.any { it.stage == "synthesis_canary" && it.exitCode == 0 },
                "a successful canary must be recorded on the compilation/telemetry path",
            )
        }
    }

    @Test
    fun `synthesis prompt omits benchmark identity, commit hashes, and description`() = runBlocking {
        withFixture(AllowedCheckers.CUSTOM_ONLY) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            assertIs<StageResult.Success<SynthesizedLattice>>(result)
            val prompt = fixture.agent.prompts.single()
            listOf(
                bug.benchmarkId.canonical,
                bug.commitHash.toString(),
                bug.parentHash.toString(),
                bug.bugDescription,
            ).forEach { leaked ->
                assertFalse(leaked in prompt, "synthesis prompt leaked '$leaked':\n$prompt")
            }
            listOf("Benchmark:", "Fixed commit:", "Description:").forEach { label ->
                assertFalse(label in prompt, "synthesis prompt leaked '$label':\n$prompt")
            }
        }
    }

    @Test
    fun `checker canary crash is retried and no bundle is published`() = runBlocking {
        val crashScript = """
            echo 'error: Root is not a key in the directSuperMap.  Does it have a @SubtypeOf annotation?'
            echo 'org.checkerframework.javacutil.TypeSystemError: Root is not a key in the directSuperMap.'
            exit 1
        """.trimIndent()
        withFixture(AllowedCheckers.CUSTOM_ONLY, canaryScript = crashScript) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val failure = assertIs<StageResult.TransientFailure>(result)
            assertContains(failure.error.message.orEmpty(), "directSuperMap")
            assertEquals(fixture.context.config.synthesis.retrySessions, fixture.agent.calls)
            // Telemetry is recorded once on the failure path: every agent session
            // contributes one metered invocation, but no synthesis run is published.
            assertEquals(1, fixture.database.projections.size)
            val projection = fixture.database.projections.single()
            assertEquals(null, projection.synthesisRun)
            assertEquals(fixture.agent.calls, projection.llmInvocations.size)
            assertTrue(projection.llmInvocations.all { it.latencyMs == 250L })
        }
    }

    @Test
    fun `configured retry sessions bound the feedback loop`() = runBlocking {
        val crashScript = """
            echo 'error: Root is not a key in the directSuperMap.  Does it have a @SubtypeOf annotation?'
            echo 'org.checkerframework.javacutil.TypeSystemError: Root is not a key in the directSuperMap.'
            exit 1
        """.trimIndent()
        withFixture(
            AllowedCheckers.CUSTOM_ONLY,
            canaryScript = crashScript,
            retrySessions = 5,
        ) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            assertIs<StageResult.TransientFailure>(result)
            assertEquals(5, fixture.agent.calls)
        }
    }

    @Test
    fun `checker canary harness failure halts the stage without publishing`() = runBlocking {
        val harnessScript = """
            echo 'Error: Unable to access jarfile /Users/ro/Documents/Code/School/CS'
            exit 1
        """.trimIndent()
        withFixture(AllowedCheckers.CUSTOM_ONLY, canaryScript = harnessScript) { fixture ->
            val error = assertFailsWith<StageHaltException> {
                fixture.stage.execute(fixture.context, SynthesisInput(bug))
            }
            assertContains(error.message.orEmpty(), "checker canary harness failure")
            assertContains(error.message.orEmpty(), "could not start")
            assertEquals(1, fixture.agent.calls)
            // The halt path must still record the invocation exactly once.
            assertEquals(1, fixture.database.projections.size)
            assertEquals(1, fixture.database.projections.single().llmInvocations.size)
            assertEquals(null, fixture.database.projections.single().synthesisRun)
        }
    }

    @Test
    fun `builtin_only accepts an explicit builtin decision without qualifier sources`() = runBlocking {
        withFixture(AllowedCheckers.BUILTIN_ONLY, sources = false, customDecision = false) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val success = assertIs<StageResult.Success<SynthesizedLattice>>(result)
            assertEquals(CheckerCategory.BUILTIN_CHECKER, success.data.checkerCategory)
            assertEquals(builtinProcessor, success.data.processor)
            assertTrue(success.data.qualifierClassNames.isEmpty())
            assertEquals(0, fixture.javac.calls)
            // Both canaries live on the custom-hierarchy arm; the builtin arm
            // must never launch either of them.
            assertEquals(1, fixture.database.projections.size)
            assertTrue(
                fixture.database.projections.single().compilationEvents.none { event ->
                    event.stage in setOf("synthesis_canary", "synthesis_contract_canary")
                },
                "the builtin arm must not run a checker or contract canary",
            )
        }
    }

    @Test
    fun `all accepts an explicit builtin decision`() = runBlocking {
        withFixture(AllowedCheckers.ALL, sources = false, customDecision = false) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val success = assertIs<StageResult.Success<SynthesizedLattice>>(result)
            assertEquals(CheckerCategory.BUILTIN_CHECKER, success.data.checkerCategory)
            assertEquals(builtinProcessor, success.data.processor)
            assertTrue(success.data.qualifierClassNames.isEmpty())
        }
    }

    @Test
    fun `missing decision is retried and fails instead of falling back`() = runBlocking {
        withFixture(AllowedCheckers.ALL, decision = false, sources = false) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val failure = assertIs<StageResult.TransientFailure>(result)
            assertEquals(fixture.context.config.synthesis.retrySessions, fixture.agent.calls)
            assertContains(failure.error.message.orEmpty(), "synthesis_decision.json")
        }
    }

    @Test
    fun `malformed qualifiers never trigger a builtin fallback`() = runBlocking {
        withFixture(AllowedCheckers.ALL, malformed = true) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val failure = assertIs<StageResult.TransientFailure>(result)
            assertEquals(fixture.context.config.synthesis.retrySessions, fixture.agent.calls)
            assertContains(failure.error.message.orEmpty(), "TYPE_USE")
            assertTrue("NullnessChecker" !in failure.error.message.orEmpty())
        }
    }

    @Test
    fun `level 0 rejects a custom hierarchy whose default qualifier is a child`() = runBlocking {
        withFixture(AllowedCheckers.CUSTOM_ONLY, sourcesWriter = ::writeDefaultOnChildSources) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val failure = assertIs<StageResult.TransientFailure>(result)
            assertContains(failure.error.message.orEmpty(), "@DefaultQualifierInHierarchy")
        }
    }

    @Test
    fun `level 1 accepts a custom hierarchy whose default qualifier is a child`() = runBlocking {
        withFixture(
            AllowedCheckers.CUSTOM_ONLY,
            freedomLevel = FreedomLevel.LEVEL_1,
            sourcesWriter = ::writeDefaultOnChildSources,
        ) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            assertIs<StageResult.Success<SynthesizedLattice>>(result)
        }
    }

    @Test
    fun `level 3 polymorphic qualifier runs the polymorphism canary`() = runBlocking {
        withFixture(
            AllowedCheckers.CUSTOM_ONLY,
            freedomLevel = FreedomLevel.LEVEL_3,
            sourcesWriter = ::writePolySources,
        ) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            assertIs<StageResult.Success<SynthesizedLattice>>(result)
            assertTrue(
                fixture.database.projections.single().compilationEvents.any {
                    it.stage == "synthesis_polymorphism_canary"
                },
                "the polymorphism canary must run when the feature is enabled and the custom arm succeeds",
            )
        }
    }

    @Test
    fun `polymorphism canary is not run at level 2`() = runBlocking {
        withFixture(
            AllowedCheckers.CUSTOM_ONLY,
            sourcesWriter = ::writePolySources,
        ) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            assertIs<StageResult.TransientFailure>(result)
            assertTrue(
                fixture.database.projections.single().compilationEvents.none {
                    it.stage == "synthesis_polymorphism_canary"
                },
            )
        }
    }

    @Test
    fun `guard decision emits a certified helper into the staged bundle and metadata`() = runBlocking {
        val args = listOf("\"[a-z]+\"", "\"abc\"")
        withFixture(
            AllowedCheckers.CUSTOM_ONLY,
            freedomLevel = FreedomLevel.LEVEL_4,
            guardDecision = """{"templateId":"regex_matches","literalArguments":["\"[a-z]+\"","\"abc\""]}""",
        ) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val success = assertIs<StageResult.Success<SynthesizedLattice>>(result)
            val generated = File(success.data.customQualsSrcDir, "harness/generated/CertifiedGuards.java")
            assertTrue(generated.isFile, "harness-emitted helper must be staged with the qualifier sources")
            assertEquals(GuardTemplateCatalog.emitJava("regex_matches", args), generated.readText())
            assertTrue(
                File(success.bundleDir, "custom_quals_src/harness/generated/CertifiedGuards.java").isFile,
                "harness-emitted helper must be published in the synthesis bundle",
            )
            val metadata = File(success.bundleDir, SynthesisStage.SYNTHESIS_METADATA).readText()
            assertTrue(metadata.contains("\"certified_helpers_digest\""), metadata)
            assertTrue(metadata.contains(GuardTemplateCatalog.sourceDigest(generated.readText())), metadata)
            assertTrue(metadata.contains("\"template_helpers_count\""), metadata)
            assertTrue(metadata.contains("\"guard_template_digest\""), metadata)
            assertTrue(
                fixture.database.projections.single().compilationEvents.any {
                    it.stage == "synthesis_purity_canary"
                },
                "the purity canary must run when the guard feature is enabled",
            )
        }
    }

    @Test
    fun `guard feature enabled without a decision leaves existing behavior`() = runBlocking {
        withFixture(AllowedCheckers.CUSTOM_ONLY, freedomLevel = FreedomLevel.LEVEL_4) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val success = assertIs<StageResult.Success<SynthesizedLattice>>(result)
            assertFalse(File(success.data.customQualsSrcDir, "harness/generated/CertifiedGuards.java").exists())
            val metadata = File(success.bundleDir, SynthesisStage.SYNTHESIS_METADATA).readText()
            assertFalse(metadata.contains("certified_helpers_digest"), metadata)
            assertTrue(metadata.contains("\"guard_template_digest\""), metadata)
        }
    }

    @Test
    fun `guard decision is ignored at level 2`() = runBlocking {
        withFixture(
            AllowedCheckers.CUSTOM_ONLY,
            guardDecision = """{"templateId":"regex_matches","literalArguments":["\"abc\""]}""",
        ) { fixture ->
            assertFalse(fixture.context.config.effectiveFreedomPolicy().enabled("certified_guard_templates"))
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val success = assertIs<StageResult.Success<SynthesizedLattice>>(result)
            assertFalse(File(success.data.customQualsSrcDir, "harness/generated/CertifiedGuards.java").exists())
            val metadata = File(success.bundleDir, SynthesisStage.SYNTHESIS_METADATA).readText()
            assertFalse(metadata.contains("certified_helpers_digest"), metadata)
            assertFalse(metadata.contains("guard_template_digest"), metadata)
            assertTrue(
                fixture.database.projections.single().compilationEvents.none {
                    it.stage == "synthesis_purity_canary"
                },
            )
        }
    }

    @Test
    fun `builtin decision rejects custom qualifier sources`() = runBlocking {
        withFixture(AllowedCheckers.BUILTIN_ONLY, customDecision = false) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val failure = assertIs<StageResult.TransientFailure>(result)
            assertContains(failure.error.message.orEmpty(), "must not include custom qualifier sources")
        }
    }

    @Test
    fun `custom decision with mismatched processor is rejected`() = runBlocking {
        withFixture(AllowedCheckers.CUSTOM_ONLY, customDecision = true, processor = builtinProcessor) { fixture ->
            val result = fixture.stage.execute(fixture.context, SynthesisInput(bug))
            val failure = assertIs<StageResult.TransientFailure>(result)
            assertContains(failure.error.message.orEmpty(), "must name processor")
        }
    }

    @Test
    fun `builtin checker setting forks the synthesis cache key`() = runBlocking {
        withFixture(AllowedCheckers.ALL) { fixture ->
            val baseline = fixture.stage.computeCacheKey(fixture.context, SynthesisInput(bug))
            val alternateConfig = fixture.context.config.copy(
                synthesis = fixture.context.config.synthesis.copy(
                    builtinChecker = BuiltinCheckerCatalog.signedness.processor,
                ),
            )
            val alternate = fixture.stage.computeCacheKey(
                fixture.context.copy(config = alternateConfig),
                SynthesisInput(bug),
            )
            assertNotEquals(baseline, alternate)
        }
    }

    @Test
    fun `retry settings fork the synthesis cache key`() = runBlocking {
        withFixture(AllowedCheckers.ALL) { fixture ->
            val baseline = fixture.stage.computeCacheKey(fixture.context, SynthesisInput(bug))
            val alternateConfig = fixture.context.config.copy(
                stage = fixture.context.config.stage.copy(attempts = 5),
                synthesis = fixture.context.config.synthesis.copy(retrySessions = 4),
            )
            val alternate = fixture.stage.computeCacheKey(
                fixture.context.copy(config = alternateConfig),
                SynthesisInput(bug),
            )
            assertNotEquals(baseline, alternate)
        }
    }

    @Test
    fun `feature-level policy forks the synthesis cache key`() = runBlocking {
        withFixture(AllowedCheckers.CUSTOM_ONLY) { fixture ->
            val baseline = fixture.stage.computeCacheKey(fixture.context, SynthesisInput(bug))
            val alternateConfig = fixture.context.config.copy(
                synthesis = fixture.context.config.synthesis.copy(
                    freedomLevel = FreedomLevel.LEVEL_0,
                    featureLevels = mapOf("requires_qualifier" to "level0"),
                ),
            )
            val alternate = fixture.stage.computeCacheKey(
                fixture.context.copy(config = alternateConfig),
                SynthesisInput(bug),
            )
            assertNotEquals(baseline, alternate)
        }
    }

    private data class Fixture(
        val context: RunContext,
        val stage: SynthesisStage,
        val agent: FakeAgent,
        val javac: FakeJavac,
        val database: RecordingDatabase,
    )

    private suspend fun withFixture(
        allowed: AllowedCheckers,
        decision: Boolean = true,
        sources: Boolean = true,
        customDecision: Boolean = true,
        malformed: Boolean = false,
        processor: String? = null,
        canaryScript: String? = null,
        retrySessions: Int? = null,
        freedomLevel: FreedomLevel = FreedomLevel.LEVEL_0,
        featureLevels: Map<String, String> = emptyMap(),
        guardDecision: String? = null,
        sourcesWriter: ((File) -> Unit)? = null,
        block: suspend (Fixture) -> Unit,
    ) {
        val root = Files.createTempDirectory("synthesis-stage-test").toFile()
        try {
            root.resolve("agent").mkdirs()
            root.resolve("cas").mkdirs()
            val checkerHome = root.resolve("checker-home")
            checkerHome.resolve("checker/dist").mkdirs()
            checkerHome.resolve("checker/dist/checker.jar").writeBytes(byteArrayOf())
            checkerHome.resolve("checker/dist/checker-qual.jar").writeBytes(byteArrayOf())
            // The canary launches `java -jar checker.jar` directly, so the
            // canary script now drives a fake JDK rather than checker/bin/javac.
            // There is deliberately no checker/bin/javac: if the canary ever
            // falls back to it, these tests fail because the script is never run.
            val fakeJdkHome = root.resolve("fake-jdk").also { it.resolve("bin").mkdirs() }
            fakeJdkHome.resolve("bin/java").apply {
                // The contract canary is a separate source file. Emit the three
                // real diagnostic categories for it; every other invocation uses
                // the configured regular-canary script.
                writeText(
                    buildString {
                        append("#!/bin/sh\n")
                        append("case \"\$*\" in\n")
                        append("  *SynthesisCheckerCanaryContracts.java*)\n")
                        append("    echo 'SynthesisCheckerCanaryContracts.java:5: error: [contracts.precondition] p'\n")
                        append("    echo 'SynthesisCheckerCanaryContracts.java:8: error: [contracts.postcondition] p'\n")
                        append("    echo 'SynthesisCheckerCanaryContracts.java:11: error: [contracts.conditional.postcondition] p'\n")
                        append("    exit 1;;\n")
                        append("  *SynthesisCheckerCanaryPoly.java*)\n")
                        append("    echo 'SynthesisCheckerCanaryPoly.java:9: error: [assignment] incompatible types'\n")
                        append("    exit 1;;\n")
                        append("  *SynthesisCheckerCanaryPurity.java*)\n")
                        append("    echo 'SynthesisCheckerCanaryPurity.java:5: error: [purity.not.deterministic.not.sideeffectfree.assign.field] changed'\n")
                        append("    exit 1;;\n")
                        append("esac\n")
                        append(canaryScript ?: "exit 0")
                        append('\n')
                    },
                )
                setExecutable(true)
            }
            // The stage checks that the benchmark checkout remains clean; keep the
            // agent/cas workspaces outside the git repository.
            val repo = root.resolve("repo").also { it.mkdirs() }
            ProcessBuilder("git", "init", repo.absolutePath).redirectErrorStream(true).start().waitFor()
            root.resolve(".gitignore").writeText("agent/\ncas/\n")
            ProcessBuilder("git", "-C", root.absolutePath, "add", ".gitignore")
                .redirectErrorStream(true).start().waitFor()
            val agent = FakeAgent { cwd ->
                if (decision) writeDecision(cwd, customDecision, processor)
                writeGuide(cwd)
                if (sources) {
                    if (sourcesWriter != null) sourcesWriter(cwd) else writeSources(cwd, malformed)
                }
                if (guardDecision != null) {
                    cwd.resolve(GuardDecision.FILE_NAME).writeText(guardDecision)
                }
            }
            val javac = FakeJavac()
            val database = RecordingDatabase()
            val base = ProjectConfig()
            val config = base.copy(
                environment = base.environment.copy(
                    checkerFrameworkHome = checkerHome.absolutePath,
                    javaHome = fakeJdkHome.absolutePath,
                ),
                synthesis = base.synthesis.copy(
                    allowedCheckers = allowed,
                    retrySessions = retrySessions ?: base.synthesis.retrySessions,
                    freedomLevel = freedomLevel,
                    featureLevels = featureLevels,
                    twoStepAbstraction = false,
                ),
            )
            val context = RunContext(
                config = config,
                build = BuildSection(),
                sourceCompatibility = "17",
                targetCompatibility = "17",
                runId = RunId("synthesis-test"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = repo,
                casDir = root.resolve("cas"),
                worktreeDir = repo,
                agentWorkspaceDir = root.resolve("agent"),
                database = database,
            )
            block(Fixture(context, SynthesisStage(agent, javac), agent, javac, database))
        } finally {
            pipeline.util.FileOps.deleteRecursively(root)
        }
    }

    private fun writeDecision(cwd: File, custom: Boolean, processor: String?) {
        cwd.resolve(SynthesisDecision.FILE_NAME).writeText(
            """{"checker_category":"${if (custom) "custom_qualifier_hierarchy" else "builtin_checker"}","processor":"${processor ?: if (custom) customProcessor else builtinProcessor}","rationale":"Selected based on the bug domain."}""",
        )
    }

    private fun writeGuide(cwd: File) {
        cwd.resolve("placement_guide.md").writeText(
            """
            # Default
            - Use the default qualifier conservatively.
            # Source
            - Mark values at their origin.
            # Sink
            - Mark values at sensitive consumers.
            # Sanitizer
            - Mark validated transformations.
            # Semantics
            - Preserve the meaning of each value.
            """.trimIndent(),
        )
    }

    private fun writeSources(cwd: File, malformed: Boolean) {
        val dir = cwd.resolve("custom_quals_src")
        dir.mkdirs()
        val target = if (malformed) "@Target(ElementType.FIELD)" else "@Target(ElementType.TYPE_USE)"
        dir.resolve("Root.java").writeText(
            """
            package demo.qual;
            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            import org.checkerframework.framework.qual.DefaultQualifierInHierarchy;
            import org.checkerframework.framework.qual.SubtypeOf;
            $target
            @Retention(RetentionPolicy.RUNTIME)
            @DefaultQualifierInHierarchy
            @SubtypeOf({})
            public @interface Root {}
            """.trimIndent(),
        )
        dir.resolve("Child.java").writeText(
            """
            package demo.qual;
            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            import org.checkerframework.framework.qual.SubtypeOf;
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            @SubtypeOf(Root.class)
            public @interface Child {}
            """.trimIndent(),
        )
    }

    private fun writePolySources(cwd: File) {
        val dir = cwd.resolve("custom_quals_src")
        dir.mkdirs()
        val header = """
            package demo.qual;
            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            import org.checkerframework.framework.qual.DefaultQualifierInHierarchy;
            import org.checkerframework.framework.qual.PolymorphicQualifier;
            import org.checkerframework.framework.qual.SubtypeOf;
        """.trimIndent()
        dir.resolve("Root.java").writeText(
            """
            $header
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            @DefaultQualifierInHierarchy
            @SubtypeOf({})
            public @interface Root {}
            """.trimIndent(),
        )
        dir.resolve("Bottom.java").writeText(
            """
            $header
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            @SubtypeOf(Root.class)
            public @interface Bottom {}
            """.trimIndent(),
        )
        dir.resolve("Poly.java").writeText(
            """
            $header
            @PolymorphicQualifier(Root.class)
            @Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})
            @Retention(RetentionPolicy.RUNTIME)
            public @interface Poly {}
            """.trimIndent(),
        )
    }

    private fun writeDefaultOnChildSources(cwd: File) {
        val dir = cwd.resolve("custom_quals_src")
        dir.mkdirs()
        dir.resolve("Root.java").writeText(
            """
            package demo.qual;
            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            import org.checkerframework.framework.qual.SubtypeOf;
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            @SubtypeOf({})
            public @interface Root {}
            """.trimIndent(),
        )
        dir.resolve("Child.java").writeText(
            """
            package demo.qual;
            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            import org.checkerframework.framework.qual.DefaultQualifierInHierarchy;
            import org.checkerframework.framework.qual.SubtypeOf;
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            @DefaultQualifierInHierarchy
            @SubtypeOf(Root.class)
            public @interface Child {}
            """.trimIndent(),
        )
    }

    private class FakeAgent(private val sourcesWriter: (File) -> Unit) : AgentRunner {
        var calls = 0
        val prompts = mutableListOf<String>()

        override suspend fun runAgent(
            prompt: String,
            cwd: File,
            agentRole: String,
            model: String,
            maxSteps: Int,
            timeoutSeconds: Long,
            seed: Long,
            temperature: Double,
            environment: Map<String, String>,
            onEvent: (suspend (AgentTranscriptEvent) -> Unit)?,
        ): AgentRunResult {
            calls++
            prompts += prompt
            sourcesWriter(cwd)
            return AgentRunResult(
                exitCode = 0,
                stepsCounted = 1,
                timedOut = false,
                transcript = listOf(
                    AgentTranscriptEvent(
                        timestamp = "2026-01-01T00:00:00Z",
                        eventType = AgentEventType.INITIAL_PROMPT,
                        turnIndex = 0,
                        content = prompt,
                    ),
                    AgentTranscriptEvent(
                        timestamp = "2026-01-01T00:00:01Z",
                        eventType = AgentEventType.MESSAGE,
                        turnIndex = 1,
                        content = "ok",
                    ),
                    AgentTranscriptEvent(
                        timestamp = "2026-01-01T00:00:02Z",
                        eventType = AgentEventType.STEP_FINISH,
                        turnIndex = 1,
                        tokenUsage = TokenUsage(promptTokens = 100, completionTokens = 20, totalTokens = 120),
                        latencyMs = 250L,
                    ),
                ),
            )
        }
    }

    private class FakeJavac : JavacCompiler {
        var calls = 0
        override fun compileAndPackageJar(
            sourceFiles: List<File>,
            outputJar: File,
            classpath: List<File>,
        ): JavacResult {
            calls++
            // The real compiler writes the staging jar; the stage registers it as
            // an artifact, so the fake must create it too.
            outputJar.parentFile?.mkdirs()
            outputJar.writeBytes(byteArrayOf())
            return JavacResult(success = true, exitCode = 0, diagnostics = emptyList())
        }
    }

    private class RecordingDatabase : DatabasePort {
        val projections = mutableListOf<TelemetryProjection>()

        override suspend fun recordRunStart(run: EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: TelemetryProjection) {
            projections += projection
        }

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
