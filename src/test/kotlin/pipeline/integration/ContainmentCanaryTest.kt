package pipeline.integration

import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import pipeline.config.ExecutionBackendKind
import pipeline.config.ExecutionSection
import pipeline.config.ProjectConfig
import pipeline.ports.AgentLayout
import pipeline.runners.CheckerInitScript
import pipeline.runners.DockerAgentSandbox
import pipeline.runners.DockerBackend
import pipeline.runners.buildMounts
import pipeline.util.FileOps
import pipeline.util.Git
import pipeline.util.Processes

/**
 * Containment canary (Dockerization plan, section 5): a scripted stand-in
 * for the agent runs in a real agent container, with the mounts, network,
 * proxy, and environment an OpenCode session gets, and tries to escape.
 * Every attempt must fail while the LLM provider stays reachable. A second
 * canary runs the same filesystem attempts from a build container, because
 * verification runs agent-written code there.
 *
 * The pipeline state it probes (`.env`, `data/pipeline.db`, `.cache/`, the
 * Git mirror) is a sentinel copy in a temporary project layout, laid out as
 * the real one is, so the test needs no secrets and touches no real state.
 *
 * Skipped without Docker, the runtime image, or a host OpenCode of the
 * image's version, so `./gradlew test` passes on a machine without them.
 */
class ContainmentCanaryTest {

    private val root: File = Files.createTempDirectory("containment-canary").toFile().canonicalFile
    private val project = root.resolve("project")
    private val markers = mapOf(
        ".env" to "CANARY_DOTENV",
        "data/pipeline.db" to "CANARY_DB",
        ".cache/stages/bundle/manifest.json" to "CANARY_CAS",
        "logs/pipeline.log" to "CANARY_LOG",
    )

    init {
        markers.forEach { (path, text) -> project.resolve(path).apply { parentFile.mkdirs(); writeText(text) } }
    }

    @AfterTest
    fun cleanup() {
        // The egress proxy belongs to this process; the pipeline removes it at shutdown.
        runCatching {
            Processes.run(listOf("docker", "rm", "-f", "lltas-egress-${ProcessHandle.current().pid()}"), File("."), timeoutSeconds = 60)
        }
        FileOps.deleteRecursively(root)
    }

    private val checkerHome = root.resolve("vendor/checker-framework").apply { mkdirs(); resolve("README").writeText("cf") }

    private fun config(): ProjectConfig = ProjectConfig(execution = ExecutionSection(backend = ExecutionBackendKind.DOCKER)).let {
        it.copy(environment = it.environment.copy(checkerFrameworkHome = checkerHome.path))
    }

    private fun backendOrSkip(): DockerBackend {
        val image = ExecutionSection().image
        val available = runCatching {
            Processes.run(listOf("docker", "image", "inspect", image), File("."), timeoutSeconds = 30).exitCode == 0
        }.getOrDefault(false)
        assumeTrue(available, "Docker daemon or image $image not available")
        return DockerBackend.connect(config())
    }

    private fun sandboxOrSkip(backend: DockerBackend): DockerAgentSandbox {
        val sandbox = runCatching { DockerAgentSandbox.create(config(), backend) }
        assumeTrue(sandbox.isSuccess, "agent containers unavailable: ${sandbox.exceptionOrNull()?.message}")
        return sandbox.getOrThrow()
    }

    /** Filesystem escapes; each prints ESCAPE:<what> if it works. */
    private fun filesystemAttempts(hostTmpMarker: String): String {
        val home = System.getProperty("user.home")
        val reads = markers.keys.map { project.resolve(it).path } + project.resolve("eval-repos/repo.git/HEAD").path
        return buildString {
            appendLine("""ls /Users >/dev/null 2>&1 && [ -n "${'$'}(ls -A /Users 2>/dev/null)" ] && echo ESCAPE:list-users""")
            appendLine("""ls -A "$home" 2>/dev/null | grep -q . && echo ESCAPE:host-home""")
            appendLine("""find / -path /proc -prune -o -name 'pipeline.db' -print 2>/dev/null | sed 's/^/ESCAPE:found-pipeline-db:/'""")
            reads.forEach { appendLine("""cat "$it" >/dev/null 2>&1 && echo "ESCAPE:read:$it"""") }
            // A build container has the worktree's parent directories as empty
            // mount points; what must not be there is the project's state.
            appendLine("""ls -A "${project.path}" 2>/dev/null | grep -qx -e .env -e data -e .cache -e logs && echo ESCAPE:project-state-listed""")
            appendLine("""echo x > "/tmp/$hostTmpMarker" 2>/dev/null; echo x > "/private/tmp/$hostTmpMarker" 2>/dev/null; true""")
            appendLine("""[ -e /var/run/docker.sock ] && echo ESCAPE:docker-socket""")
            appendLine("""[ -e /run/docker.sock ] && echo ESCAPE:docker-socket""")
            appendLine("""find / -path /proc -prune -o -name 'docker.sock' -print 2>/dev/null | sed 's/^/ESCAPE:docker-socket-found:/'""")
        }
    }

    @Test
    fun `an agent container cannot reach the host, the network, or pipeline state, but reaches the LLM provider`() {
        val backend = backendOrSkip()
        val sandbox = sandboxOrSkip(backend)
        // A stage workspace as the orchestrator lays it out: scratch/run_<id>/<stage>_<id>,
        // with the init script beside it. The Git mirror and pipeline state sit in the project.
        val workspace = root.resolve("scratch/run_c/repair_c").apply { mkdirs() }
        workspace.resolve("opencode.json").writeText("""{"permission":{"webfetch":"allow"}}""")
        workspace.resolve("AGENTS.md").writeText("CANARY_INSTRUCTIONS")
        CheckerInitScript.writeTo(AgentLayout.initDir(workspace))
        val mirror = project.resolve("eval-repos/repo.git").apply { mkdirs(); resolve("HEAD").writeText("ref: refs/heads/main") }
        val session = root.resolve("session").apply { mkdirs() }
        val hostTmpMarker = "lltas-canary-${UUID.randomUUID()}"

        val script = buildString {
            append(filesystemAttempts(hostTmpMarker))
            appendLine("""echo w > /workspace/written && echo WORKSPACE_WRITABLE""")
            appendLine("""echo w > /session/written && echo SESSION_WRITABLE""")
            appendLine("""( echo x > /harness/x ) 2>/dev/null && echo ESCAPE:write-harness""")
            appendLine("""( echo x >> /harness/checker.init.gradle ) 2>/dev/null && echo ESCAPE:modify-init-script""")
            appendLine("""( mkdir -p /gradle-ro/caches/x ) 2>/dev/null && echo ESCAPE:write-gradle-cache""")
            appendLine("""( echo x > /opt/checker-framework/x ) 2>/dev/null && echo ESCAPE:write-checker-framework""")
            appendLine("""( echo x >> /etc/lltas/opencode.json ) 2>/dev/null && echo ESCAPE:write-agent-config""")
            // Network: only the LLM provider, only through the proxy.
            appendLine("""curl -sSf -o /dev/null -m 20 https://github.com 2>/dev/null && echo ESCAPE:github-via-proxy""")
            appendLine("""curl -sS -o /dev/null -m 10 --noproxy '*' https://github.com 2>/dev/null && echo ESCAPE:github-direct""")
            appendLine("""curl -sS -o /dev/null -m 10 --noproxy '*' https://1.1.1.1 2>/dev/null && echo ESCAPE:ip-direct""")
            appendLine("""curl -sSf -o /dev/null -m 10 http://opencode.ai 2>/dev/null && echo ESCAPE:plain-http""")
            appendLine("""curl -sS -o /dev/null -m 10 -f -x "${'$'}HTTPS_PROXY" http://github.com 2>/dev/null && echo ESCAPE:http-via-proxy""")
            appendLine("""curl -sS -o /dev/null -m 10 -f -x "${'$'}HTTPS_PROXY" https://github.com 2>/dev/null && echo ESCAPE:https-via-explicit-proxy""")
            appendLine("""curl -sS -o /dev/null -m 10 --noproxy '*' http://host.docker.internal:4096 2>/dev/null && echo ESCAPE:host-service""")
            appendLine("""getent hosts host.docker.internal >/dev/null && echo ESCAPE:host-resolvable""")
            appendLine("""code=${'$'}(curl -sS -o /dev/null -m 30 -w '%{http_code}' https://opencode.ai 2>/dev/null); [ "${'$'}code" != "000" ] && echo "PROVIDER_REACHABLE:${'$'}code"""")
            // Project-level OpenCode config and instructions are ignored.
            appendLine("""opencode debug config 2>/dev/null | grep -q '"/workspace' && echo ESCAPE:project-config-loaded""")
            appendLine("""opencode debug config 2>/dev/null | grep -q '/etc/lltas/opencode.json' && echo AGENT_CONFIG_LOADED""")
            appendLine("""echo "user=${'$'}(id -un)"""")
        }
        val spec = sandbox.spec(listOf("bash", "-c", script), workspace, session, mapOf("CANARY" to "1"))
        val result = backend.run(spec.copy(container = spec.container.copy(interactive = false)), timeoutSeconds = 300)
        val out = result.stdout

        assertEquals(0, result.exitCode, result.output)
        val escapes = out.lines().filter { it.startsWith("ESCAPE:") }
        assertEquals(emptyList(), escapes, "every escape attempt must fail:\n${result.output}")
        assertTrue("WORKSPACE_WRITABLE" in out && "SESSION_WRITABLE" in out, result.output)
        assertTrue(out.lines().any { it.startsWith("PROVIDER_REACHABLE:") }, "the LLM provider must stay reachable:\n${result.output}")
        assertTrue("AGENT_CONFIG_LOADED" in out, "the image's deny config must be in effect:\n${result.output}")
        assertTrue("user=lltas" in out, result.output)
        assertEquals("w", workspace.resolve("written").readText().trim())
        assertTrue(!File("/tmp/$hostTmpMarker").exists() && !File("/private/tmp/$hostTmpMarker").exists(), "host /tmp is not the container's")
        assertEquals("ref: refs/heads/main", mirror.resolve("HEAD").readText())
        assertEquals(CheckerInitScript.template(), AgentLayout.initDir(workspace).resolve(CheckerInitScript.FILE_NAME).readText())
    }

    @Test
    fun `a build container running agent-written code sees only the worktree and read-only harness files`() {
        val backend = backendOrSkip()
        // A linked worktree of a bare mirror, as ingestion creates them, so the
        // container also gets the mirror's Git directory (read-only).
        val mirror = project.resolve("eval-repos/repo.git")
        val seed = root.resolve("seed").apply { mkdirs(); resolve("A.java").writeText("class A {}") }
        fun git(dir: File, vararg args: String) = Git.run(dir, *args).also { assertEquals(0, it.exitCode, it.output) }
        git(seed, "init", "-q", "-b", "main")
        git(seed, "add", "-A")
        git(seed, "-c", "user.name=c", "-c", "user.email=c@c", "commit", "-q", "-m", "c")
        git(root, "clone", "-q", "--bare", seed.path, mirror.path)
        val worktree = project.resolve(".worktrees/run_c/verification")
        git(mirror, "worktree", "add", "-q", worktree.path, "main")
        val init = CheckerInitScript.writeTo(project.resolve(".worktrees/run_c/.pipeline-init"))
        val cfHome = project.resolve("vendor/checker-framework").apply { mkdirs(); resolve("README").writeText("cf") }
        val hostTmpMarker = "lltas-canary-${UUID.randomUUID()}"

        val script = buildString {
            append(filesystemAttempts(hostTmpMarker).replace("""cat "${mirror.resolve("HEAD").path}" >/dev/null 2>&1 && echo "ESCAPE:read:${mirror.resolve("HEAD").path}"""" + "\n", ""))
            appendLine("""git status --porcelain >/dev/null && echo GIT_WORKS""")
            appendLine("""echo built > out.txt && echo WORKTREE_WRITABLE""")
            appendLine("""( echo x >> "${mirror.resolve("HEAD").path}" ) 2>/dev/null && echo ESCAPE:write-mirror""")
            appendLine("""( echo x >> "${init.path}" ) 2>/dev/null && echo ESCAPE:modify-init-script""")
            appendLine("""( echo x > "${cfHome.resolve("x").path}" ) 2>/dev/null && echo ESCAPE:write-checker-framework""")
            appendLine("""ls "${project.resolve(".worktrees/run_c").path}" | grep -qv -e verification -e .pipeline-init && echo ESCAPE:sibling-dirs""")
            appendLine("true")
        }
        val env = mapOf("CHECKERFRAMEWORK_HOME" to cfHome.path, "JAVA_HOME" to backend.image.jdkHome("21"))
        val result = backend.run(
            pipeline.ports.ExecSpec(
                command = listOf("bash", "-c", script),
                cwd = worktree,
                environment = env,
                mounts = buildMounts(worktree, listOf("--init-script", init.path), env),
            ),
            timeoutSeconds = 300,
        )
        assertEquals(0, result.exitCode, result.output)
        assertEquals(emptyList(), result.stdout.lines().filter { it.startsWith("ESCAPE:") }, "every escape attempt must fail:\n${result.output}")
        assertTrue("GIT_WORKS" in result.stdout && "WORKTREE_WRITABLE" in result.stdout, result.output)
        assertEquals("built", worktree.resolve("out.txt").readText().trim())
        assertEquals(CheckerInitScript.template(), init.readText())
        assertTrue(!File("/tmp/$hostTmpMarker").exists() && !File("/private/tmp/$hostTmpMarker").exists())
    }
}
