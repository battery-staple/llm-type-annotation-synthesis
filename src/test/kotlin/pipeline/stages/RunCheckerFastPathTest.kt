package pipeline.stages

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.AgentSection
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.db.CommitTriageUpdate
import pipeline.db.EvaluationRunRecord
import pipeline.db.StepTrajectoryRecord
import pipeline.db.TelemetryProjection
import pipeline.ports.AgentLayout
import pipeline.ports.DatabasePort
import pipeline.util.FileOps
import pipeline.util.Git

/**
 * Executes the generated `run-checker.sh` in a temp git workspace with a fake
 * javac and a fake Gradle wrapper. This isolates the agent-side direct javac
 * fast path from Gradle startup and from the pipeline itself: the fake javac
 * records its invocation and exits non-zero with distinctive output, so a fast
 * path run is distinguishable from the Gradle fallback without a build.
 *
 * Filtered runs pass fully qualified class names and use `-AonlyDefs`; the
 * filtering semantics are exercised in the checker fixture tests.
 */
class RunCheckerFastPathTest {

    @Test
    fun `fast path runs on a matching workspace with fresh flag zero and preserves status and output`() = fixture().use { f ->
        val out = f.runChecker()
        f.assertFastPath(out)
        assertContains(f.javacArgsText(), "-XX:TieredStopAtLevel=1")
        assertContains(f.javacArgsText(), "@${f.cacheDir.resolve("javac.args").absolutePath}")
        assertEquals("1", f.countText())
    }

    @Test
    fun `fast path converts FQDN arguments into an anchored onlyDefs regex`() = fixture().use { f ->
        val out = f.runChecker(args = arrayOf("com.example.Foo", "com.example.Bar"))
        f.assertFastPath(out)
        assertContains(
            f.javacArgsText(),
            "-AonlyDefs=^(?:\\Qcom.example.Foo\\E|\\Qcom.example.Bar\\E)(?:\\..*)?\$",
        )
    }

    @Test
    fun `fast path runs with fresh flag one when sources are older than the stamp`() = fixture().use { f ->
        f.fastPathFresh("1")
        Files.setLastModifiedTime(f.stamp.toPath(), FileTime.from(Instant.now()))
        Files.setLastModifiedTime(f.javaSource.toPath(), FileTime.from(Instant.now().minusSeconds(3600)))

        f.assertFastPath(f.runChecker())
    }

    @Test
    fun `fast path still runs when the only change is a listed Java source`() = fixture().use { f ->
        f.javaSource.writeText("class Foo { void changed() {} }\n")

        f.assertFastPath(f.runChecker())
    }

    @Test
    fun `falls back when the workspace sentinel names a foreign workspace`() = fixture().use { f ->
        f.cacheDir.resolve("workspace.txt").writeText("${f.root.resolve("elsewhere").absolutePath}\n")

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back when a source listed in metadata does not exist`() = fixture().use { f ->
        f.sources("src/main/java/Missing.java")

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back when a tracked source is deleted`() = fixture().use { f ->
        assertEquals(0, Git.run(f.workspace, "rm", "-q", "src/main/java/Foo.java").exitCode)

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back when an untracked Java file appears`() = fixture().use { f ->
        f.workspace.resolve("src/main/java/Added.java").writeText("class Added {}\n")

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back when a Java file is staged as added`() = fixture().use { f ->
        val added = f.workspace.resolve("src/main/java/Added.java").also { it.writeText("class Added {}\n") }
        assertEquals(0, Git.run(f.workspace, "add", added.absolutePath).exitCode)

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back when a Java source is renamed`() = fixture().use { f ->
        assertEquals(
            0,
            Git.run(
                f.workspace, "mv", "src/main/java/Foo.java", "src/main/java/Renamed.java"
            ).exitCode,
        )
        // Point metadata at the new path so only git's rename status can
        // disqualify the fast path; an existence check would also fire.
        f.sources("src/main/java/Renamed.java")

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back when a non-Java tracked file changes`() = fixture().use { f ->
        f.workspace.resolve("notes.txt").writeText("changed by an annotation processor config\n")

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back with fresh flag one when a source is newer than the stamp`() = fixture().use { f ->
        f.fastPathFresh("1")
        Files.setLastModifiedTime(f.stamp.toPath(), FileTime.from(Instant.now().minusSeconds(3600)))
        Files.setLastModifiedTime(f.javaSource.toPath(), FileTime.from(Instant.now()))

        f.assertFallback(f.runChecker())
    }

    @Test
    fun `falls back when any required cache metadata file is missing`() = fixture().use { f ->
        for (name in f.requiredMetadata) {
            val file = f.cacheDir.resolve(name)
            val bytes = file.readBytes()
            check(file.delete()) { "could not remove $name" }
            val out = f.runChecker()
            f.assertFallback(out, "missing metadata: $name")
            file.writeBytes(bytes)
        }
    }

    @Test
    fun `budget exhaustion still short circuits before the fast path`() = fixture().use { f ->
        f.assertFastPath(f.runChecker())
        f.counterFile.writeText("${f.maxInvocations}\n")

        val out = f.runChecker()
        assertEquals(2, out.exitCode, out.text)
        assertContains(out.text, "checker invocation budget exhausted")
        assertFalse(f.javacArgsMarker.isFile, "fake javac ran after budget exhaustion: ${out.text}")
        assertFalse(f.gradleArgsMarker.isFile, "Gradle ran after budget exhaustion: ${out.text}")
    }

    @Test
    fun `CF_FORCE_GRADLE forces the wrapper even with valid fast path metadata`() = fixture().use { f ->
        val out = f.runChecker(mapOf("CF_FORCE_GRADLE" to "1"))
        f.assertFallback(out)
        assertContains(f.gradleArgsText(), ":core:checkerPass")
    }

    private data class Output(val exitCode: Int, val text: String)

    private fun fixture(): Fixture = Fixture()

    /** One isolated temp git workspace, generated helper, cache and fake tools. */
    private inner class Fixture : AutoCloseable {
        val root: File = Files.createTempDirectory(
            Paths.get("/home/developer/.sandbox-tmp/opencode"), "run-checker-fastpath"
        ).toFile()
        val workspace: File = root.resolve("workspace").also { it.mkdirs() }
        val javaSource: File
        val script: File
        val cacheDir: File
        val stamp: File
        val counterFile: File
        val javacArgsMarker: File = root.resolve("javac-args.txt")
        val gradleArgsMarker: File = root.resolve("gradle-args.txt")
        val maxInvocations: Int
        val requiredMetadata = listOf(
            "javac.args", "javac.jvm-args", "javac.bin", "javac.workdir",
            "workspace.txt", "sources.txt", "fastpath-fresh.txt", "javac.stamp",
        )

        init {
            javaSource = workspace.resolve("src/main/java/Foo.java").also {
                it.parentFile.mkdirs()
                it.writeText("class Foo {}\n")
            }
            workspace.resolve("notes.txt").writeText("baseline\n")
            writeExecutable(
                workspace.resolve("gradlew"),
                """
                #!/usr/bin/env bash
                printf '%s\n' "${'$'}@" > "${gradleArgsMarker.absolutePath}"
                echo "FALLBACK_GRADLE_STDOUT"
                exit 0
                """.trimIndent(),
            )
            // Snapshot before adding the cache, so cache files stay untracked
            // and cannot show up as tracked changes in git diff HEAD.
            Git.initSnapshot(workspace)

            val layout = AgentLayout(
                initScript = root.resolve("fake.init.gradle").absolutePath,
                counterDir = root.resolve("counters").absolutePath,
                redactCommand = "python3 -c 'import sys; sys.stdout.write(sys.stdin.read())'",
            )
            val config = ProjectConfig(agent = AgentSection(maxCheckerInvocations = 20))
            maxInvocations = config.agent.maxCheckerInvocations
            val ctx = RunContext(
                config = config,
                build = BuildSection(subproject = "core"),
                sourceCompatibility = "21",
                targetCompatibility = "21",
                runId = RunId("test-run"),
                sampleIndex = 0,
                sampleTemperature = 0.0,
                repoDir = root,
                casDir = root,
                worktreeDir = root,
                agentWorkspaceDir = workspace,
                database = FastPathNoopDatabase,
            )
            writeRunCheckerScript(workspace, checker(root), ctx, layout)
            script = workspace.resolve("run-checker.sh")

            val fakeJavac = root.resolve("fake-javac").also {
                it.writeText(
                    """
                    #!/usr/bin/env bash
                    printf '%s\n' "${'$'}@" > "${javacArgsMarker.absolutePath}"
                    echo "FAST_JAVAC_STDOUT"
                    echo "FAST_JAVAC_STDERR" >&2
                    exit 7
                    """.trimIndent(),
                )
                it.setExecutable(true)
            }
            cacheDir = workspace.resolve("core/build/checker-cache").also { it.mkdirs() }
            cacheDir.resolve("javac.args").writeText("-proc:only\n")
            cacheDir.resolve("javac.jvm-args").writeText("-XX:TieredStopAtLevel=1\n")
            cacheDir.resolve("javac.bin").writeText("${fakeJavac.absolutePath}\n")
            cacheDir.resolve("javac.workdir").writeText("${workspace.canonicalPath}\n")
            cacheDir.resolve("workspace.txt").writeText("${workspace.canonicalPath}\n")
            sources("src/main/java/Foo.java")
            fastPathFresh("0")
            stamp = cacheDir.resolve("javac.stamp").also { it.writeText("stamp\n") }
            counterFile = root.resolve("counters/count")
        }

        fun sources(path: String) = cacheDir.resolve("sources.txt").writeText("$path\n")

        fun fastPathFresh(value: String) = cacheDir.resolve("fastpath-fresh.txt").writeText("$value\n")

        fun javacArgsText(): String = javacArgsMarker.readText()

        fun gradleArgsText(): String = gradleArgsMarker.readText()

        fun countText(): String = counterFile.readText().trim()

        fun runChecker(env: Map<String, String> = emptyMap(), vararg args: String): Output {
            listOf(javacArgsMarker, gradleArgsMarker).forEach { it.delete() }
            val builder = ProcessBuilder("bash", script.absolutePath, *args)
                .directory(workspace)
                .redirectErrorStream(true)
            env.forEach { (key, value) -> builder.environment()[key] = value }
            val process = builder.start()
            val text = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return Output(process.waitFor(), text)
        }

        fun assertFastPath(out: Output) {
            assertEquals(7, out.exitCode, "fake javac exit status was not preserved:\n${out.text}")
            assertContains(out.text, "FAST_JAVAC_STDOUT")
            assertContains(out.text, "FAST_JAVAC_STDERR")
            assertTrue(javacArgsMarker.isFile, "fake javac was not invoked:\n${out.text}")
            assertFalse(gradleArgsMarker.isFile, "Gradle fallback ran instead of the fast path:\n${out.text}")
        }

        fun assertFallback(out: Output, hint: String = "") {
            assertEquals(0, out.exitCode, "$hint\n${out.text}")
            assertContains(out.text, "FALLBACK_GRADLE_STDOUT")
            assertTrue(gradleArgsMarker.isFile, "fake gradlew was not invoked: $hint\n${out.text}")
            assertFalse(javacArgsMarker.isFile, "fake javac ran instead of Gradle: $hint\n${out.text}")
        }

        override fun close() {
            FileOps.deleteRecursively(root)
        }

        private fun checker(root: File) = CheckerConfig(
            customQualsJar = File(root, "custom-quals.jar"),
            processor = "org.checkerframework.common.subtyping.SubtypingChecker",
            checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
            qualifierClassNames = listOf(Fqcn("policy.qual.RawPolicyState")),
        )
    }

    private fun writeExecutable(file: File, text: String) {
        file.writeText(text)
        file.setExecutable(true)
    }

    private object FastPathNoopDatabase : DatabasePort {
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
            runId: RunId,
            stage: String?,
            stageAttemptNumber: Int?,
            internalAttemptNumber: Int?,
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }
}
