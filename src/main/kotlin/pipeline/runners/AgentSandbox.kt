package pipeline.runners

import java.io.File
import mu.KotlinLogging
import pipeline.config.ProjectConfig
import pipeline.ports.AgentLayout
import pipeline.ports.ContainerOptions
import pipeline.ports.ExecSpec
import pipeline.ports.Mount
import pipeline.util.Processes

private val logger = KotlinLogging.logger {}

/** What an agent container can reach over the network (plan section 3.7). */
sealed interface AgentNetwork {
    /** An internal network with no external route; only [proxyUrl] leads out, to the allowlisted hosts. */
    data class Proxied(val network: String, val proxyUrl: String) : AgentNetwork

    /** The default bridge: `repair.internet_access: true`. */
    data object Open : AgentNetwork
}

/**
 * Runs each OpenCode session in its own agent container (plan sections
 * 3.2, 3.6, 3.7). The container sees only:
 *
 * - `/workspace`: the sanitized agent workspace, writable;
 * - `/harness`: the checker init script, read-only, when the stage wrote one;
 * - `/state`: the checker-invocation counter, writable, next to `/harness`;
 * - `/session`: this session's private OpenCode database, writable;
 * - `/opt/checker-framework`: the vendored Checker Framework, read-only;
 * - `/gradle-ro`: the shared Gradle home, read-only, for offline builds;
 * - `/locks`: the checker slots, read-only (see [checkerSlotPrelude]).
 *
 * OpenCode's tools execute inside OpenCode's own process, so running
 * OpenCode in the container contains every tool call. Project-level OpenCode
 * config and instruction files are ignored, and the image's root-owned
 * config denies web tools; the proxy is the first layer.
 */
class DockerAgentSandbox(
    val backend: DockerBackend,
    private val checkerFrameworkHome: File,
    val network: AgentNetwork,
    private val memory: String,
    /** How many agent-side checker runs may run at once on this Docker host. */
    private val checkerSlots: Int = 1,
) {
    /** Paths and Gradle settings the stages write into agent helper scripts. */
    val layout: AgentLayout = AgentLayout(
        initScript = "$HARNESS/${CheckerInitScript.FILE_NAME}",
        counterDir = "$STATE/checker-invocations",
        // The absolute path keeps a `python3` the agent puts on PATH out of the filter.
        redactCommand = "/usr/bin/python3 -I $HARNESS/${AgentLayout.REDACTOR_FILE}",
        checkerFrameworkHome = CHECKER_FRAMEWORK,
        jdkHomes = backend.image.jdks,
        gradleArgs = listOf("--offline") + backend.toolchainArgs,
        gradlePrelude = WRAPPER_PRELUDE,
        checkerSlotPrelude = checkerSlotPrelude(checkerSlots),
        workspacePath = WORKSPACE,
    )

    /**
     * The container for one session. [command] runs in `/workspace`;
     * [environment] values naming files inside [workspace] are rewritten to
     * container paths, and nothing else of the pipeline's environment
     * (including `.env`) reaches the container.
     */
    fun spec(command: List<String>, workspace: File, sessionDir: File, environment: Map<String, String>): ExecSpec {
        val ws = workspace.absoluteFile
        val initDir = AgentLayout.initDir(ws)
        val mounts = buildList {
            add(Mount(ws, readOnly = false, target = WORKSPACE))
            add(Mount(sessionDir.absoluteFile, readOnly = false, target = SESSION))
            add(Mount(checkerFrameworkHome.absoluteFile, readOnly = true, target = CHECKER_FRAMEWORK))
            if (initDir.isDirectory) {
                add(Mount(initDir, readOnly = true, target = HARNESS))
                val counter = AgentLayout.counterDir(ws).apply { mkdirs() }
                add(Mount(counter, readOnly = false, target = "$STATE/checker-invocations"))
            }
        }
        val env = buildMap {
            environment.forEach { (key, value) -> put(key, toContainerPath(ws, value)) }
            put("HOME", backend.image.home)
            put("GRADLE_USER_HOME", backend.image.gradleHome)
            put("GRADLE_RO_DEP_CACHE", "$GRADLE_RO/caches")
            put("OPENCODE_DB", "$SESSION/$SESSION_DB")
            // OpenCode reads opencode.json, .opencode/, AGENTS.md, and CLAUDE.md from the
            // workspace unless told not to. The export drops them; this also covers files
            // an agent writes for a later session. Only "true" works, not "1".
            put("OPENCODE_DISABLE_PROJECT_CONFIG", "true")
            put("OPENCODE_DISABLE_CLAUDE_CODE", "true")
            put("OPENCODE_DISABLE_AUTOUPDATE", "true")
            // HTTPS only: OpenCode needs nothing else, and without an HTTP
            // proxy setting plain HTTP has no route at all.
            (network as? AgentNetwork.Proxied)?.let { proxied ->
                listOf("HTTPS_PROXY", "https_proxy").forEach { put(it, proxied.proxyUrl) }
                listOf("NO_PROXY", "no_proxy").forEach { put(it, "localhost,127.0.0.1") }
            }
        }
        return ExecSpec(
            command = command,
            cwd = ws,
            environment = env,
            mounts = mounts,
            kind = KIND,
            container = ContainerOptions(
                network = (network as? AgentNetwork.Proxied)?.network,
                workdir = WORKSPACE,
                memory = memory,
                gradleHomeReadOnlyAt = GRADLE_RO,
                readOnlyVolumes = mapOf(LOCKS_VOLUME to LOCKS),
                interactive = true,
            ),
        )
    }

    private fun toContainerPath(workspace: File, value: String): String {
        val root = workspace.path
        return when {
            value == root -> WORKSPACE
            value.startsWith("$root/") -> WORKSPACE + value.removePrefix(root)
            else -> value
        }
    }

    companion object {
        const val KIND = "agent"
        const val WORKSPACE = "/workspace"
        const val HARNESS = "/harness"
        const val STATE = "/state"
        const val SESSION = "/session"
        const val SESSION_DB = "opencode.db"
        const val CHECKER_FRAMEWORK = "/opt/checker-framework"
        const val GRADLE_RO = "/gradle-ro"
        const val LOCKS = "/locks"

        /** Shared by every pipeline process on the Docker host, so the limit is host-wide. */
        const val LOCKS_VOLUME = "lltas-agent-locks"
        private const val MAX_CHECKER_SLOTS = 64
        const val AGENT_NETWORK = "lltas-agents"
        const val PROXY_PORT = 8888
        const val LABEL_EGRESS = "egress"

        /** OpenCode inside the image; the host's `opencode` path means nothing there. */
        const val OPENCODE = "opencode"

        /**
         * Gradle runs `--offline` against the read-only shared home. The
         * wrapper writes lock files next to its distribution, so the one this
         * build uses is copied into the container's own Gradle home first,
         * without the zip (the wrapper needs only the unpacked distribution
         * and its `.ok` marker). Copied to a temporary name and renamed, so
         * an interrupted copy is never mistaken for an installed one.
         */
        val WRAPPER_PRELUDE = """
            lltas_props="${'$'}SCRIPT_DIR/gradle/wrapper/gradle-wrapper.properties"
            if [ -f "${'$'}lltas_props" ]; then
              lltas_dist="${'$'}(sed -n 's/^distributionUrl=//p' "${'$'}lltas_props" | tr -d '\r' | sed 's#.*/##; s#\.zip${'$'}##')"
              lltas_dists="${'$'}GRADLE_USER_HOME/wrapper/dists"
              if [ -n "${'$'}lltas_dist" ] && [ -d "$GRADLE_RO/wrapper/dists/${'$'}lltas_dist" ] && [ ! -d "${'$'}lltas_dists/${'$'}lltas_dist" ]; then
                mkdir -p "${'$'}lltas_dists/.copy.${'$'}${'$'}"
                tar -C "$GRADLE_RO/wrapper/dists" --exclude='*.zip' --exclude='*.lck' -cf - "${'$'}lltas_dist" | tar -C "${'$'}lltas_dists/.copy.${'$'}${'$'}" -xf - \
                  && mv "${'$'}lltas_dists/.copy.${'$'}${'$'}/${'$'}lltas_dist" "${'$'}lltas_dists/" 2>/dev/null
                rm -rf "${'$'}lltas_dists/.copy.${'$'}${'$'}"
              fi
            fi
        """.trimIndent()

        /**
         * How many agent containers' memory limits fit the Docker host at once,
         * and so how many of the agents' checker runs (a 4 GB heap each, the one
         * large consumer in an agent container) may overlap. At least one.
         */
        internal fun checkerSlots(vmBytes: Long?, agentLimit: Long): Int =
            if (vmBytes == null || agentLimit <= 0) 1 else (vmBytes / agentLimit).coerceIn(1, MAX_CHECKER_SLOTS.toLong()).toInt()

        /** Warning for agent containers that together could exceed the Docker host's memory, or null. */
        internal fun memoryWarning(vmBytes: Long?, agentLimit: Long, agents: Int, slots: Int): String? {
            if (vmBytes == null || agentLimit * agents <= vmBytes) return null
            return "concurrency.agents=$agents x execution.agent_memory (${agentLimit / DockerBackend.MIB} MiB) exceeds the Docker host's " +
                "${vmBytes / DockerBackend.MIB} MiB. At most $slots agent-side checker run(s) will run at once; further run-checker.sh " +
                "calls wait, which counts against the agent's session timeout. Use --agent-jobs to lower the number of agents, " +
                "or give Docker more memory."
        }

        /**
         * Shell lines that take one of [slots] host-wide checker slots before a
         * checker run. A slot is an exclusive `flock` on a file in a volume every
         * agent container mounts read-only, so an agent can neither remove a lock
         * file nor, once its container is gone, keep the lock. Descriptor 9 is
         * inherited by the Gradle client, so the slot is held until the checker
         * finishes (the JVM closes it in the daemon it starts). The run is
         * counted against the budget only after the slot is taken, so an agent
         * whose tool call times out while waiting loses nothing.
         */
        internal fun checkerSlotPrelude(slots: Int, dir: String = LOCKS): String = """
            lltas_waiting=
            while [ -r "$dir/slot-0" ]; do
              for ((lltas_i = 0; lltas_i < $slots; lltas_i++)); do
                [ -r "$dir/slot-${'$'}lltas_i" ] || continue
                exec 9<"$dir/slot-${'$'}lltas_i"
                flock -n 9 && break 2
              done
              if [ -z "${'$'}lltas_waiting" ]; then
                echo "waiting for another checker run to finish (this does not use up your budget)" >&2
                lltas_waiting=1
              fi
              sleep 1
            done
        """.trimIndent()

        /** tinyproxy filter lines: each allowed host exactly, case-insensitive (the filter is). */
        internal fun egressFilter(hosts: List<String>): List<String> =
            hosts.map { "^" + it.lowercase().replace(".", "\\.") + "$" }

        /** `opencode v2.3.2` or `2.3.2` to `2.3.2`. */
        internal fun parseOpenCodeVersion(output: String): String? =
            Regex("""(\d+\.\d+\.\d+\S*)""").find(output)?.groupValues?.get(1)

        /**
         * Startup checks and shared infrastructure for agent containers
         * (plan section 3.11), run before any run is created:
         *
         * - the image has OpenCode, at the host's version: each session's
         *   database is seeded from the host's global OpenCode database
         *   (schema, migrations, credentials), which only the same version reads;
         * - under `repair.internet_access: false`, the internal agent network
         *   exists and this process's egress proxy is listening on it.
         */
        fun create(config: ProjectConfig, backend: DockerBackend, hostOpenCode: String = "opencode"): DockerAgentSandbox {
            // Mounted into every agent container. A blank path would resolve to the
            // working directory, which is the project root with all pipeline state.
            val checkerHome = config.environment.checkerFrameworkHome
            check(checkerHome.isNotBlank() && File(checkerHome).isDirectory) {
                "environment.checker_framework_home '$checkerHome' is not a directory; agent containers mount it read-only"
            }
            val image = backend.image
            val imageVersion = image.opencodeVersion
                ?: throw IllegalStateException(
                    "runtime image ${config.execution.image} (${image.id}) has no OpenCode (label ${RuntimeImage.LABEL_OPENCODE}); " +
                        "rebuild it with:\n  docker build -f docker/runtime.Dockerfile -t ${config.execution.image} docker"
                )
            val hostOutput = runCatching { Processes.run(listOf(hostOpenCode, "--version"), File("."), timeoutSeconds = 60) }.getOrNull()
            val hostVersion = hostOutput?.takeIf { it.exitCode == 0 }?.let { parseOpenCodeVersion(it.stdout + it.stderr) }
                ?: throw IllegalStateException(
                    "execution.backend is docker, but the host's OpenCode version is unknown " +
                        "(`$hostOpenCode --version`: ${hostOutput?.output?.trim() ?: "not found"}). " +
                        "Agent databases are seeded from the host's OpenCode database, so it must be installed."
                )
            check(hostVersion == imageVersion) {
                "OpenCode on the host is $hostVersion but the runtime image has $imageVersion. Agent databases are " +
                    "seeded from the host's database, whose schema only the same version reads; install OpenCode " +
                    "$imageVersion on the host or rebuild the image with OPENCODE_VERSION=$hostVersion."
            }
            val vmBytes = backend.vmMemoryBytes
            val limit = DockerBackend.parseMemory(config.execution.agentMemory)
            check(vmBytes == null || limit <= vmBytes) {
                "execution.agent_memory ${config.execution.agentMemory} exceeds the Docker VM's memory (${vmBytes!! / DockerBackend.MIB} MiB)"
            }
            val slots = checkerSlots(vmBytes, limit)
            memoryWarning(vmBytes, limit, config.concurrency.agents, slots)?.let { logger.warn { it } }
            prepareCheckerSlots(backend)
            val network = if (config.repair.internetAccess) {
                logger.warn { "repair.internet_access is true: agent containers use the default bridge network, with no egress filter" }
                AgentNetwork.Open
            } else {
                startEgressProxy(config, backend)
            }
            logger.info { "Agent containers: OpenCode $imageVersion, memory ${config.execution.agentMemory}, checker slots $slots, network $network" }
            return DockerAgentSandbox(backend, File(checkerHome), network, config.execution.agentMemory, slots)
        }

        /** Creates the slot files, owned by root, in the volume agent containers mount read-only. */
        private fun prepareCheckerSlots(backend: DockerBackend) {
            val volume = backend.docker("volume", "create", LOCKS_VOLUME)
            check(volume.exitCode == 0) { "cannot create Docker volume $LOCKS_VOLUME: ${volume.output.trim()}" }
            val created = backend.docker(
                "run", "--rm", "--network", "none", "--user", "0:0", *backend.labelArgs("setup").toTypedArray(),
                "--mount", "type=volume,source=$LOCKS_VOLUME,target=$LOCKS", backend.image.id,
                "bash", "-c", "cd $LOCKS && touch slot-{0..${MAX_CHECKER_SLOTS - 1}} && chmod 644 slot-* && chmod 755 .",
            )
            check(created.exitCode == 0) { "cannot create the agents' checker slots: ${created.output.trim()}" }
        }

        private fun startEgressProxy(config: ProjectConfig, backend: DockerBackend): AgentNetwork.Proxied {
            fun dockerCmd(vararg args: String, timeout: Long = 60) = backend.docker(*args, timeout = timeout)

            if (dockerCmd("network", "inspect", AGENT_NETWORK).exitCode != 0) {
                val created = dockerCmd("network", "create", "--internal", "--label", "${DockerBackend.LABEL_KIND}=agent-network", AGENT_NETWORK)
                // Another pipeline process may have created it in the meantime.
                check(created.exitCode == 0 || dockerCmd("network", "inspect", AGENT_NETWORK).exitCode == 0) {
                    "cannot create the internal Docker network $AGENT_NETWORK: ${created.output.trim()}"
                }
            }
            val name = "lltas-egress-${backend.owner.pid}"
            // Only this process's own proxy, by owner label: another machine or PID
            // namespace on the same daemon can have a pipeline with the same PID.
            backend.removeOwnContainers(LABEL_EGRESS)
            val hosts = config.execution.agentEgressHosts
            val started = dockerCmd(
                "run", "--detach", "--rm", "--init", "--name", name,
                *backend.labelArgs(LABEL_EGRESS).toTypedArray(),
                "--memory", "256m", "--cpus", "1",
                backend.image.id, "lltas-egress-proxy", *egressFilter(hosts).toTypedArray(),
            )
            check(started.exitCode == 0) { "cannot start the agent egress proxy: ${started.output.trim()}" }
            val connected = dockerCmd("network", "connect", AGENT_NETWORK, name)
            check(connected.exitCode == 0) {
                dockerCmd("rm", "-f", name)
                "cannot attach the egress proxy to $AGENT_NETWORK: ${connected.output.trim()}"
            }
            val deadline = System.nanoTime() + 20_000_000_000L
            while (true) {
                val probe = dockerCmd("exec", name, "bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/$PROXY_PORT", timeout = 10)
                if (probe.exitCode == 0) break
                check(System.nanoTime() < deadline) {
                    val logs = dockerCmd("logs", name).output.trim().takeLast(2000)
                    dockerCmd("rm", "-f", name)
                    "the agent egress proxy did not start listening: $logs"
                }
                Thread.sleep(200)
            }
            logger.info { "Agent egress proxy $name allows ${hosts.joinToString()} on $AGENT_NETWORK" }
            return AgentNetwork.Proxied(AGENT_NETWORK, "http://$name:$PROXY_PORT")
        }
    }
}
