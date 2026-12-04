package pipeline.runners

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import pipeline.config.BuildSection
import pipeline.config.ExecutionBackendKind
import pipeline.config.ExecutionSection
import pipeline.config.ProjectConfig
import pipeline.ports.AgentLayout
import pipeline.ports.ExecSpec
import pipeline.ports.Mount
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.Fqcn
import pipeline.stages.RunContext
import pipeline.stages.RunId
import pipeline.stages.writeCheckerInitScript
import pipeline.stages.writeRunCheckerScript
import pipeline.util.FileOps
import pipeline.util.Processes

/**
 * Container lifecycle with real containers (Dockerization plan, Phase 3): what
 * is left after Ctrl+C and after a crash, the host user on Linux engines, and
 * the agents' checker helper. Skipped without Docker or the runtime image.
 */
class ContainerLifecycleIntegrationTest {

    private val root: File = Files.createTempDirectory("container-lifecycle").toFile().canonicalFile
    private val checkerHome = root.resolve("vendor/checker-framework").apply { mkdirs() }

    @AfterTest
    fun cleanup() {
        FileOps.deleteRecursively(root)
    }

    private val config = ProjectConfig(execution = ExecutionSection(backend = ExecutionBackendKind.DOCKER)).let {
        it.copy(environment = it.environment.copy(checkerFrameworkHome = checkerHome.path))
    }

    private fun docker(vararg args: String) = Processes.run(listOf("docker") + args, File("."), timeoutSeconds = 120)

    private fun backendOrSkip(): DockerBackend {
        val image = ExecutionSection().image
        val available = runCatching { docker("image", "inspect", image).exitCode == 0 }.getOrDefault(false)
        assumeTrue(available, "Docker daemon or image $image not available")
        return DockerBackend.connect(config)
    }

    private fun containersOf(pid: Long): List<String> =
        docker("ps", "-a", "--filter", "label=${ContainerOwner.LABEL_PID}=$pid", "--format", "{{.Names}}")
            .stdout.lines().filter { it.isNotBlank() }

    private fun waitFor(what: String, seconds: Long = 60, condition: () -> Boolean) {
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        while (!condition()) {
            assertTrue(System.nanoTime() < deadline, "timed out waiting for $what")
            Thread.sleep(200)
        }
    }

    /** A separate JVM that owns a running build, an agent, and an egress proxy, as a pipeline run does. */
    private fun startPipelineStandIn(log: File): Process {
        val process = ProcessBuilder(
            // Its own process group, so a test can signal the group as a terminal does.
            "perl", "-e", "setpgrp(0, 0); exec @ARGV or die", File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"),
            "pipeline.runners.PipelineStandIn", checkerHome.path, root.path
        ).redirectErrorStream(true).redirectOutput(log).start()
        waitFor("the stand-in's containers; log:\n${log.takeIf { it.isFile }?.readText()}") {
            if (!process.isAlive) error("the stand-in exited early:\n${log.readText()}")
            val names = containersOf(process.pid())
            listOf("build", "agent", "egress").all { kind -> names.any { it.startsWith("lltas-$kind-") } }
        }
        return process
    }

    @Test
    fun `Ctrl+C leaves no containers and records no result for the builds it killed`() {
        backendOrSkip()
        // "TTY": Ctrl+C in a terminal signals the whole process group, docker clients
        // included, and an impatient second one also hits the cleanup's own commands.
        listOf("INT", "TERM", "TTY").forEach { signal ->
            val log = root.resolve("standin-$signal.log")
            val process = startPipelineStandIn(log)
            val kill = if (signal == "TTY") listOf("kill", "-INT", "--", "-${process.pid()}") else listOf("kill", "-$signal", process.pid().toString())
            assertEquals(0, Processes.run(kill, root).exitCode)
            if (signal == "TTY") { Thread.sleep(150); Processes.run(kill, root) }
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "SIG$signal must end the process:\n${log.readText()}")
            assertEquals(emptyList(), containersOf(process.pid()), "SIG$signal:\n${log.readText()}")
            assertFalse("RESULT" in log.readText(), "a build killed by SIG$signal must not return a result:\n${log.readText()}")
        }
    }

    @Test
    fun `containers of a crashed process are removed at the next start, and a live process keeps its own`() {
        backendOrSkip()
        val crashed = startPipelineStandIn(root.resolve("crashed.log"))
        val live = startPipelineStandIn(root.resolve("live.log"))
        try {
            crashed.destroyForcibly().waitFor()
            assertEquals(3, containersOf(crashed.pid()).size, "SIGKILL runs no shutdown hook")

            DockerBackend.connect(config)

            assertEquals(emptyList(), containersOf(crashed.pid()))
            assertEquals(3, containersOf(live.pid()).size, "another running pipeline must not be touched")
        } finally {
            live.destroy()
            live.waitFor(60, TimeUnit.SECONDS)
        }
        assertEquals(emptyList(), containersOf(live.pid()))
    }

    /** Named volumes are Linux filesystems on every platform, so their ownership is checked here even on macOS. */
    @Test
    fun `a host uid the image does not know can build, and takes over an old volume`() {
        val image = backendOrSkip().image
        val uid = 61234L
        val backend = DockerBackend(image, "1g", 1.0, user = ContainerUser.create(uid, uid, image.home))
        docker("volume", "rm", "-f", backend.gradleHomeVolume)
        try {
            // As an image from before this uid was supported would have left it.
            assertEquals(0, docker("volume", "create", backend.gradleHomeVolume).exitCode)
            val old = docker(
                "run", "--rm", "--user", "0:0", "--mount", "type=volume,source=${backend.gradleHomeVolume},target=/v", image.id,
                "sh", "-c", "mkdir -p /v/caches/modules-2 && chown -R 1000:1000 /v && chmod 755 /v /v/caches"
            )
            assertEquals(0, old.exitCode, old.output)

            backend.prepareGradleHome()
            backend.prepareGradleHome()

            val probe = root.resolve("P.java").apply {
                writeText("public class P { public static void main(String[] a) { System.out.println(\"user.home=\" + System.getProperty(\"user.home\")); } }")
            }
            val work = root.resolve("work").apply { mkdirs() }
            val result = backend.run(
                ExecSpec(
                    listOf("bash", "-c", "id -un; id -u; touch /gradle-home/caches/modules-2/x \"\$HOME/x\" && echo WRITABLE; " +
                        "for v in 8 21; do /opt/java/\$v/bin/javac -d /tmp/\$v ${probe.path} 2>/dev/null || { mkdir -p /tmp/\$v; /opt/java/\$v/bin/javac -d /tmp/\$v ${probe.path}; }; " +
                        "/opt/java/\$v/bin/java -cp /tmp/\$v P; done"),
                    work, mapOf("HOME" to image.home), listOf(Mount(work, readOnly = false), Mount(probe))
                ), timeoutSeconds = 120
            )
            assertEquals(0, result.exitCode, result.output)
            assertContains(result.stdout, "lltas\n$uid\nWRITABLE\n")
            assertEquals(2, result.stdout.lines().count { it == "user.home=${image.home}" }, result.output)
        } finally {
            docker("volume", "rm", "-f", backend.gradleHomeVolume)
        }
    }

    private fun checkerContext(workspace: File) = RunContext(
        config = config, build = BuildSection(), sourceCompatibility = "17", targetCompatibility = "17",
        runId = RunId("lifecycle"), sampleIndex = 0, sampleTemperature = 0.0, repoDir = root, casDir = root,
        worktreeDir = root, agentWorkspaceDir = workspace, database = PipelineStandIn.NoopDatabase
    )

    /**
     * The helper once filtered its output through a script and a `python3` the
     * container did not have, so agents saw no diagnostics and replaced the
     * filter with their own. This runs the real script in a real agent container.
     */
    @Test
    fun `run-checker prints redacted diagnostics in an agent container, and checker runs take turns`() {
        val backend = backendOrSkip()
        val created = runCatching { DockerAgentSandbox.create(config.copy(repair = config.repair.copy(internetAccess = true)), backend) }
        assumeTrue(created.isSuccess, "agent containers unavailable: ${created.exceptionOrNull()?.message}")
        val sandbox = created.getOrThrow()
        // One slot, whatever this machine's memory allows.
        val oneSlot = DockerAgentSandbox(backend, checkerHome, AgentNetwork.Open, "1g", checkerSlots = 1)
        assertContains(sandbox.layout.checkerSlotPrelude, "flock")

        fun workspace(name: String): File {
            val workspace = root.resolve("$name/ws").apply { mkdirs() }
            workspace.resolve("gradlew").apply {
                // Leaves a process behind, as the wrapper leaves the Gradle daemon; it must not keep the slot.
                writeText(
                    "#!/usr/bin/env bash\necho start \$(date +%s%3N)\nsetsid sleep 60 9<&- >/dev/null 2>&1 &\nsleep 4\n" +
                        "echo '/workspace/A.java:3: error: [assignment] found   : \"secret-regex\" required: @Regex(\"secret\") String'\necho end \$(date +%s%3N)\nexit 1\n"
                )
                setExecutable(true)
            }
            val ctx = checkerContext(workspace)
            writeCheckerInitScript(workspace)
            writeRunCheckerScript(
                workspace, CheckerConfig(root.resolve("q.jar"), "p.C", CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY, listOf(Fqcn("q.Q"))), ctx, oneSlot.layout
            )
            return workspace
        }

        fun run(workspace: File): pipeline.util.ProcResult {
            val session = workspace.resolveSibling("session").apply { mkdirs() }
            val spec = oneSlot.spec(
                // A stand-in python3 on PATH, as agents tried, must not replace the filter.
                listOf("bash", "-c", "mkdir -p /tmp/bin && printf '#!/bin/sh\\nexec cat\\n' > /tmp/bin/python3 && chmod +x /tmp/bin/python3 && PATH=/tmp/bin:\$PATH ./run-checker.sh 2>&1 | cat"),
                workspace, session, emptyMap()
            )
            return backend.run(spec.copy(container = spec.container.copy(interactive = false)), timeoutSeconds = 120)
        }

        val workspaces = listOf("a", "b").map(::workspace)
        val results = workspaces.map { ws -> java.util.concurrent.CompletableFuture.supplyAsync { run(ws) } }.map { it.get() }

        results.forEach { result ->
            assertContains(result.stdout, "/workspace/A.java:3: error: [assignment]", message = result.output)
            assertFalse("secret" in result.output, "literals must be redacted: ${result.output}")
        }
        fun stamp(result: pipeline.util.ProcResult, what: String) =
            Regex("""(?m)^$what (\d+)$""").find(result.stdout)!!.groupValues[1].toLong()
        val (first, second) = results.sortedBy { stamp(it, "start") }
        assertTrue(stamp(second, "start") >= stamp(first, "end"), "two checker runs overlapped:\n${first.output}\n${second.output}")
        assertContains(second.output, "waiting for another checker run")
        workspaces.forEach { ws -> assertEquals("1", AgentLayout.counterDir(ws).resolve("count").readText().trim(), "one counted run") }
    }
}

/** Entry point of the separate JVM in [ContainerLifecycleIntegrationTest]. */
object PipelineStandIn {
    @JvmStatic
    fun main(args: Array<String>) {
        val (checkerHome, rootPath) = args
        val work = File(rootPath, "standin-${ProcessHandle.current().pid()}").apply { mkdirs() }
        val config = ProjectConfig(execution = ExecutionSection(backend = ExecutionBackendKind.DOCKER)).let {
            it.copy(environment = it.environment.copy(checkerFrameworkHome = checkerHome))
        }
        // The same wiring as the CLI: startup checks, then the shutdown hook.
        val (resolved, backend) = ExecutionBackends.create(config)
        val sandbox = DockerAgentSandbox.create(resolved, backend as DockerBackend)
        val session = work.resolve("session").apply { mkdirs() }
        val workspace = work.resolve("ws").apply { mkdirs() }
        val specs = listOf(
            ExecSpec(listOf("sleep", "600"), work, mounts = listOf(Mount(work, readOnly = false))),
            sandbox.spec(listOf("sleep", "600"), workspace, session, emptyMap()),
        )
        // Non-daemon threads, like the pipeline's workers: they must not outlive the signal either.
        specs.forEach { spec -> Thread { println("RESULT ${backend.run(spec, 600)}") }.start() }
    }

    internal object NoopDatabase : pipeline.ports.DatabasePort {
        override suspend fun recordRunStart(run: pipeline.db.EvaluationRunRecord) = Unit
        override suspend fun recordStep(step: pipeline.db.StepTrajectoryRecord) = Unit
        override suspend fun recordStageTelemetry(projection: pipeline.db.TelemetryProjection) = Unit
        override suspend fun recordVerdict(runId: RunId, verdict: pipeline.stages.EvalVerdict) = Unit
        override suspend fun finishRun(runId: RunId, status: String) = Unit
        override suspend fun readVerdict(runId: RunId): pipeline.stages.EvalVerdict? = null
        override suspend fun updateCommit(update: pipeline.db.CommitTriageUpdate) = Unit
        override suspend fun recordRetry(event: pipeline.db.RetryEvent) = Unit
        override suspend fun recordSubprocess(metric: pipeline.db.SubprocessMetricRecord) = Unit
        override suspend fun recordDiscardedAttempt(record: pipeline.db.DiscardedAttemptRecord) = Unit
        override suspend fun readDiscardedAttempts(
            runId: RunId, stage: String?, stageAttemptNumber: Int?, internalAttemptNumber: Int?
        ): List<pipeline.db.DiscardedAttemptRecord> = emptyList()
    }
}
