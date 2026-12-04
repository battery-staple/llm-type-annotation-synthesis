package pipeline.runners

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.ports.AgentLayout
import pipeline.stages.AgentEventType
import pipeline.util.FileOps

/**
 * Agent containers (Dockerization plan, Phase 2): what one session's
 * container is given, and the runner's use of it, with a fake `docker` that
 * records its arguments and stdin. No Docker daemon needed; the canary in
 * [AgentContainmentCanaryTest] runs the real thing.
 */
class AgentSandboxTest {

    private val image = RuntimeImage(
        id = "sha256:abc",
        jdks = mapOf("17" to "/opt/java/17", "21" to "/opt/java/21"),
        gradleHome = "/gradle-home",
        home = "/home/lltas",
        opencodeVersion = "2.3.2",
    )

    private fun sandbox(docker: String = "docker", network: AgentNetwork = AgentNetwork.Proxied("lltas-agents", "http://lltas-egress-1:8888")) =
        DockerAgentSandbox(DockerBackend(image, "6g", 2.0, docker = docker, owner = ContainerOwner(1, "t", "scope")), File("/vendor/cf"), network, "5g")

    private fun envOf(args: List<String>): Map<String, String> =
        args.withIndex().filter { it.value == "--env" }.map { args[it.index + 1] }
            .associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun mountsOf(args: List<String>): List<String> =
        args.withIndex().filter { it.value == "--mount" }.map { args[it.index + 1] }

    @Test
    fun `an agent container sees only its workspace, harness, session, and read-only caches`() {
        val root = Files.createTempDirectory("agent-sandbox").toFile().canonicalFile
        try {
            val workspace = root.resolve("run_1/repair_1").apply { mkdirs() }
            AgentLayout.initDir(workspace).mkdirs()
            val session = root.resolve("session").apply { mkdirs() }
            val sandbox = sandbox()
            val spec = sandbox.spec(
                listOf("opencode", "run"), workspace, session,
                mapOf("CHECKER_QUAL_JAR" to workspace.resolve(".agent-libs/checker-qual.jar").path, "OTHER" to "/elsewhere"),
            )
            val args = sandbox.backend.runArgs(spec, "n")
            val mounts = mountsOf(args)
            assertEquals(
                listOf(
                    "type=volume,source=lltas-gradle-home,target=/gradle-ro,readonly",
                    "type=volume,source=lltas-agent-locks,target=/locks,readonly",
                    "type=bind,source=${root.resolve("run_1/.pipeline-init")},target=/harness,readonly",
                    "type=bind,source=/vendor/cf,target=/opt/checker-framework,readonly",
                    "type=bind,source=$session,target=/session",
                    "type=bind,source=${root.resolve("run_1/.checker-invocations")},target=/state/checker-invocations",
                    "type=bind,source=$workspace,target=/workspace",
                ),
                mounts,
            )
            assertTrue(root.resolve("run_1/.checker-invocations").isDirectory, "the counter directory is created")
            assertEquals("lltas-agents", args[args.indexOf("--network") + 1])
            assertEquals("/workspace", args[args.indexOf("--workdir") + 1])
            assertEquals("5g", args[args.indexOf("--memory") + 1])
            assertTrue("--interactive" in args, "the prompt goes on stdin: $args")

            val env = envOf(args)
            assertEquals("/workspace/.agent-libs/checker-qual.jar", env["CHECKER_QUAL_JAR"], "workspace paths are container paths")
            assertEquals("/elsewhere", env["OTHER"])
            assertEquals("/session/opencode.db", env["OPENCODE_DB"])
            assertEquals("/gradle-ro/caches", env["GRADLE_RO_DEP_CACHE"])
            assertEquals("true", env["OPENCODE_DISABLE_PROJECT_CONFIG"], "\"1\" does not disable it; only \"true\" does")
            assertEquals("true", env["OPENCODE_DISABLE_CLAUDE_CODE"])
            assertEquals("http://lltas-egress-1:8888", env["HTTPS_PROXY"])
            assertEquals("http://lltas-egress-1:8888", env["https_proxy"])
            assertFalse("HTTP_PROXY" in env || "http_proxy" in env, "plain HTTP gets no route: $env")
            assertFalse(args.any { root.path in it && "target=${root.path}" in it }, "no host path is mounted at its own path: $mounts")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `a workspace without harness files gets no harness mount, and open network has no proxy`() {
        val root = Files.createTempDirectory("agent-sandbox-triage").toFile().canonicalFile
        try {
            val workspace = root.resolve("triage-llm").apply { mkdirs() }
            val sandbox = sandbox(network = AgentNetwork.Open)
            val args = sandbox.backend.runArgs(sandbox.spec(listOf("opencode"), workspace, root.resolve("s"), emptyMap()), "n")
            assertFalse(mountsOf(args).any { "/harness" in it || "/state" in it }, "${mountsOf(args)}")
            assertFalse(root.resolve(".checker-invocations").exists())
            assertFalse("--network" in args, "open network is the default bridge: $args")
            assertFalse(envOf(args).keys.any { it.lowercase().endsWith("_proxy") }, "${envOf(args)}")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `the agent layout uses container paths, offline Gradle, and the image's JDKs`() {
        val layout = sandbox().layout
        assertEquals("/harness/checker.init.gradle", layout.initScript)
        assertEquals("/state/checker-invocations", layout.counterDir)
        assertEquals("/opt/checker-framework", layout.checkerFrameworkHome)
        assertEquals(image.jdks, layout.jdkHomes)
        assertEquals("--offline", layout.gradleArgs.first())
        assertTrue("-Porg.gradle.java.installations.auto-download=false" in layout.gradleArgs)
        assertEquals("/workspace/.agent-libs/x.jar", layout.agentPath(File("/s/ws"), File("/s/ws/.agent-libs/x.jar")))
        assertEquals("/s/ws/x.jar", AgentLayout.HOST.agentPath(File("/s/ws"), File("/s/ws/x.jar")))
    }

    @Test
    fun `a blank Checker Framework home is refused, not resolved to the project root`() {
        // File("") is the working directory: the project root, with data/ and .env.
        val error = kotlin.test.assertFailsWith<IllegalStateException> {
            DockerAgentSandbox.create(pipeline.config.ProjectConfig(), sandbox(docker = "/nonexistent/docker").backend)
        }
        assertTrue("checker_framework_home" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `checker slots follow how many agent limits fit the Docker host`() {
        val gib = 1024L * 1024 * 1024
        assertEquals(1, DockerAgentSandbox.checkerSlots((7.7 * gib).toLong(), 6 * gib))
        assertEquals(2, DockerAgentSandbox.checkerSlots(12 * gib, 6 * gib))
        assertEquals(1, DockerAgentSandbox.checkerSlots(null, 6 * gib), "unknown memory is treated as tight")
        assertEquals(64, DockerAgentSandbox.checkerSlots(4096 * gib, gib))

        assertEquals(null, DockerAgentSandbox.memoryWarning(12 * gib, 6 * gib, agents = 2, slots = 2))
        assertEquals(null, DockerAgentSandbox.memoryWarning(null, 6 * gib, agents = 8, slots = 1))
        val warning = DockerAgentSandbox.memoryWarning(8 * gib, 6 * gib, agents = 8, slots = 1).orEmpty()
        assertTrue("concurrency.agents=8" in warning && "--agent-jobs" in warning, warning)
    }

    @Test
    fun `egress filter lines match each host exactly`() {
        val lines = DockerAgentSandbox.egressFilter(listOf("opencode.ai", "API.Example.com"))
        assertEquals(listOf("^opencode\\.ai$", "^api\\.example\\.com$"), lines)
        val regex = Regex(lines.first())
        assertTrue(regex.matches("opencode.ai"))
        assertFalse(regex.containsMatchIn("opencodexai"))
        assertFalse(regex.containsMatchIn("evil.opencode.ai"))
        assertFalse(regex.containsMatchIn("opencode.ai.example.com"))
    }

    @Test
    fun `OpenCode versions parse from the CLI and the label`() {
        assertEquals("2.3.2", DockerAgentSandbox.parseOpenCodeVersion("opencode v2.3.2\n"))
        assertEquals("2.3.2", DockerAgentSandbox.parseOpenCodeVersion("2.3.2"))
        assertEquals(null, DockerAgentSandbox.parseOpenCodeVersion("command not found"))
    }

    @Test
    fun `a containerized session gets its prompt on stdin, a private database, and is cleaned up`() = runBlocking {
        val root = Files.createTempDirectory("agent-runner-docker").toFile().canonicalFile
        try {
            val record = root.resolve("record").apply { mkdirs() }
            val docker = root.resolve("docker").apply {
                writeText(
                    """
                    #!/usr/bin/env bash
                    printf '%s\n' "${'$'}@" > "${record.path}/args"
                    if [ "${'$'}1" = "run" ]; then
                      cat > "${record.path}/stdin"
                      for a in "${'$'}@"; do
                        case "${'$'}a" in type=bind,source=*,target=/session) d="${'$'}{a#type=bind,source=}"; d="${'$'}{d%,target=/session}"; ls "${'$'}d" > "${record.path}/session-files";; esac
                      done
                      echo '{"type":"step_start","sessionID":"ses_1","part":{"id":"p1","messageID":"m1"}}'
                      echo '{"type":"text","sessionID":"ses_1","part":{"id":"p2","messageID":"m1","text":"done"}}'
                      echo '{"type":"step_finish","sessionID":"ses_1","part":{"id":"p3","messageID":"m1","tokens":{"input":3,"output":1}}}'
                    fi
                    exit 0
                    """.trimIndent() + "\n"
                )
                setExecutable(true)
            }
            val workspace = root.resolve("run/ws").apply { mkdirs() }
            val runner = CoroutineOpenCodeRunner(sandbox = sandbox(docker = docker.path))
            assertEquals("/workspace", runner.layout.workspacePath)
            val prompt = "fix it " + "x".repeat(200_000)
            val result = runner.runAgent(prompt, workspace, "repair-agent", "opencode-go/m", 5, 30, 3, 0.0)

            assertEquals(0, result.exitCode)
            assertTrue(result.transcript.any { it.eventType == AgentEventType.MESSAGE && it.content == "done" }, "${result.transcript}")
            val args = record.resolve("args").readLines()
            assertEquals(prompt, record.resolve("stdin").readText(), "the whole prompt arrives on stdin")
            assertFalse(args.any { it.startsWith("fix it") }, "the prompt is not an argument (128 KiB limit)")
            assertEquals(listOf("opencode", "run", "--standalone", "--auto", "--format", "json", "--thinking", "-m", "opencode-go/m"), args.takeLast(9))
            assertEquals(listOf("opencode.db"), record.resolve("session-files").readLines(), "a seeded private DB is mounted")
            assertEquals("3", envOf(args)["PIPELINE_AGENT_SEED"])
            val sessionDir = args.first { it.endsWith(",target=/session") }.removePrefix("type=bind,source=").removeSuffix(",target=/session")
            assertFalse(File(sessionDir).exists(), "the session directory is deleted after the session")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }
}
