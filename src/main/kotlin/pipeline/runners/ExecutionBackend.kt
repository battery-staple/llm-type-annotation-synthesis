package pipeline.runners

import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import mu.KotlinLogging
import org.slf4j.MDC
import pipeline.config.ExecutionBackendKind
import pipeline.config.ExecutionSection
import pipeline.config.ProjectConfig
import pipeline.ports.ExecSpec
import pipeline.ports.ExecutionBackend
import pipeline.ports.ExecutionHandle
import pipeline.ports.Mount
import pipeline.util.Env
import pipeline.util.LocalProcessHandle
import pipeline.util.Processes

private val logger = KotlinLogging.logger {}

/** Today's behavior: a host process with the pipeline's environment plus [ExecSpec.environment]. */
class LocalBackend : ExecutionBackend {
    override val name: String = ExecutionBackendKind.LOCAL.identifier
    override val imageIdentity: String? = null

    override fun start(spec: ExecSpec): ExecutionHandle {
        val builder = ProcessBuilder(spec.command).directory(spec.cwd)
        builder.environment().apply {
            putAll(spec.environment)
            Env.applyTo(this)
            // Tools that resolve paths from PWD would otherwise target the pipeline checkout.
            this["PWD"] = spec.cwd.absolutePath
        }
        return LocalProcessHandle(builder.start())
    }
}

/**
 * Facts about the runtime image, read from its labels at startup so the code
 * does not hard-code the image's layout (docker/runtime.Dockerfile sets them).
 */
data class RuntimeImage(
    /** `docker image inspect` ID (`sha256:...`); containers are started from it, not from the tag. */
    val id: String,
    /** JDK feature version to its home in the image. */
    val jdks: Map<String, String>,
    /** Where the shared Gradle home volume is mounted. */
    val gradleHome: String,
    /** `HOME` for the container user. */
    val home: String,
    /** OpenCode version installed for agent containers; null in a build-only image. */
    val opencodeVersion: String? = null,
) {
    fun jdkHome(version: String): String = jdks[version]
        ?: throw IllegalArgumentException(
            "runtime_jdk '$version' is not in the runtime image $id (it has ${jdks.keys.joinToString()})"
        )

    companion object {
        const val LABEL_JDKS = "lltas.jdks"
        const val LABEL_JDK_ROOT = "lltas.jdk_root"
        const val LABEL_GRADLE_HOME = "lltas.gradle_home"
        const val LABEL_HOME = "lltas.home"
        const val LABEL_OPENCODE = "lltas.opencode"

        /** Parses the `|`-separated output of [DockerBackend.INSPECT_FORMAT]. */
        fun parseInspect(output: String): RuntimeImage {
            val parts = output.trim().split('|')
            require(parts.size == 6) { "unexpected docker image inspect output: '$output'" }
            fun label(i: Int, name: String): String = parts[i].trim().takeUnless { it.isEmpty() || it == "<no value>" }
                ?: throw IllegalStateException("runtime image ${parts[0]} has no '$name' label; rebuild it from docker/runtime.Dockerfile")
            val root = label(2, LABEL_JDK_ROOT).trimEnd('/')
            val versions = label(1, LABEL_JDKS).split(',').map { it.trim() }.filter { it.isNotEmpty() }
            return RuntimeImage(
                id = parts[0].trim(),
                jdks = versions.associateWith { "$root/$it" },
                gradleHome = label(3, LABEL_GRADLE_HOME),
                home = label(4, LABEL_HOME),
                opencodeVersion = parts[5].trim().takeUnless { it.isEmpty() || it == "<no value>" },
            )
        }
    }
}

/**
 * Runs each invocation in its own `docker run --rm --init` container
 * (Dockerization plan, sections 3.2-3.4). Host paths are mounted at the same
 * path, so worktree `.git` files, harness paths in the environment, and file
 * names in checker diagnostics need no translation; nothing else of the host
 * is visible. Killing one is `docker rm -f`, because killing the `docker` client
 * leaves the container running.
 */
class DockerBackend(
    val image: RuntimeImage,
    private val memory: String,
    private val cpus: Double,
    private val docker: String = "docker",
    val owner: ContainerOwner = ContainerOwner.current(),
    /** The host user on a native Linux engine; null uses the image's user. */
    val user: ContainerUser? = null,
    /** Memory of the Docker host or VM, when known. */
    val vmMemoryBytes: Long? = null,
) : ExecutionBackend {
    /** Set once the process is exiting; see [shutdown]. */
    @Volatile
    private var closing = false

    /** `docker run` clients that have not exited. */
    private val clients = java.util.concurrent.ConcurrentHashMap.newKeySet<Process>()

    /**
     * The shared Gradle home. Per user on Linux, where the files belong to
     * whoever ran the build, so users of one machine do not fight over them.
     */
    val gradleHomeVolume: String get() = user?.let { "$GRADLE_HOME_VOLUME-${it.uid}" } ?: GRADLE_HOME_VOLUME

    override val name: String = ExecutionBackendKind.DOCKER.identifier
    override val imageIdentity: String get() = image.id

    /**
     * Gradle arguments for every invocation in the image: toolchains come only
     * from the image's JDKs and are never downloaded, so a build that needs a
     * JDK the image lacks fails visibly instead of depending on the network.
     */
    val toolchainArgs: List<String>
        get() = listOf(
            "-Porg.gradle.java.installations.auto-detect=false",
            "-Porg.gradle.java.installations.auto-download=false",
            "-Porg.gradle.java.installations.paths=" + image.jdks.values.joinToString(","),
        )

    /** Serializes containers that mount [gradleHomeVolume] read-write so Gradle cache locks do not contend across PID namespaces. */
    private val gradleHomeLock = java.util.concurrent.locks.ReentrantLock()

    /**
     * Like the default, but a container that never started (`docker run`
     * exits 125 and reports a daemon error: the image was removed, a mount
     * source is missing, the daemon stopped) throws instead of returning a
     * result. Otherwise it would read as a failed build and be recorded as a
     * fact about the repository.
     */
    override fun run(spec: ExecSpec, timeoutSeconds: Long, stdin: String?): pipeline.util.ProcResult {
        val result = if (spec.container.gradleHomeReadOnlyAt == null) {
            gradleHomeLock.lock()
            try {
                Processes.collect(start(spec), timeoutSeconds, stdin)
            } finally {
                gradleHomeLock.unlock()
            }
        } else {
            Processes.collect(start(spec), timeoutSeconds, stdin)
        }
        if (isInfrastructureFailure(result)) {
            throw ExecutionInfrastructureException(
                "build container did not start (docker exit ${result.exitCode}): ${result.stderr.trim().take(2000)}"
            )
        }
        return result
    }

    override fun start(spec: ExecSpec): ExecutionHandle {
        if (closing) awaitExit()
        val name = containerName(spec.kind)
        val args = runArgs(spec, name, MDC.get("run_id"))
        // The docker client keeps the pipeline's environment (DOCKER_HOST,
        // config); only the explicit -e entries reach the container.
        val process = ProcessBuilder(args).directory(spec.cwd).start()
        clients += process
        process.onExit().thenRun { clients -= process }
        return DockerHandle(process, name, docker, ::holdIfClosing)
    }

    /**
     * Keeps a container's exit from being read as a result when the process is
     * exiting. On Ctrl+C the container dies from the same signal, or because
     * [shutdown] removed it; returning its exit code would let the stage record
     * a failed build or a finished agent session that never happened. The
     * calling thread stops here instead, and the JVM ends with it. An exit code
     * that looks like a signal waits a moment for the shutdown hook, which the
     * terminal starts at the same time.
     */
    private fun holdIfClosing(exitCode: Int) {
        if (exitCode in SIGNAL_EXITS) {
            val deadline = System.nanoTime() + SIGNAL_GRACE_NANOS
            while (!closing && System.nanoTime() < deadline) Thread.sleep(20)
        }
        if (closing) awaitExit()
    }

    /** Blocks until the JVM halts; it does not wait for application threads once its hooks are done. */
    private fun awaitExit(): Nothing {
        while (true) Thread.sleep(1_000)
    }

    private fun containerName(kind: String): String =
        "lltas-$kind-${owner.pid}-${UUID.randomUUID().toString().take(8)}"

    /** The full `docker run` command line; pure, so tests can check it. */
    fun runArgs(spec: ExecSpec, name: String, runId: String? = null): List<String> = buildList {
        val options = spec.container
        add(docker); add("run"); add("--rm"); add("--init")
        if (options.interactive) add("--interactive")
        add("--name"); add(name)
        addAll(labelArgs(spec.kind, runId))
        user?.let { add("--user"); add("${it.uid}:${it.gid}") }
        add("--memory"); add(options.memory ?: memory)
        add("--cpus"); add(cpus.toString())
        options.network?.let { add("--network"); add(it) }
        add("--mount"); add(
            options.gradleHomeReadOnlyAt
                ?.let { "type=volume,source=$gradleHomeVolume,target=$it,readonly" }
                ?: "type=volume,source=$gradleHomeVolume,target=${image.gradleHome}"
        )
        options.readOnlyVolumes.toSortedMap().forEach { (volume, target) ->
            add("--mount"); add("type=volume,source=$volume,target=$target,readonly")
        }
        user?.let {
            add("--mount"); add(bindMountSpec(Mount(it.passwd.absoluteFile, readOnly = true, target = "/etc/passwd")))
            add("--mount"); add(bindMountSpec(Mount(it.group.absoluteFile, readOnly = true, target = "/etc/group")))
        }
        val (samePath, targeted) = spec.mounts.partition { it.target == null }
        (normalizeMounts(samePath) + targeted.sortedBy { it.target }).forEach { mount ->
            add("--mount"); add(bindMountSpec(mount))
        }
        add("--workdir"); add(options.workdir ?: spec.cwd.absoluteFile.toPath().normalize().toString())
        spec.environment.toSortedMap().forEach { (key, value) ->
            require(key.isNotBlank() && '=' !in key) { "invalid environment variable name '$key'" }
            add("--env"); add("$key=$value")
        }
        add(image.id)
        addAll(spec.command)
    }

    /** Labels naming the owner process, the container kind, and the run, if one is active. */
    fun labelArgs(kind: String, runId: String? = null): List<String> =
        (owner.labels + (LABEL_KIND to kind) + (runId?.takeIf { it.isNotBlank() }?.let { mapOf(LABEL_RUN_ID to it) } ?: emptyMap()))
            .flatMap { (key, value) -> listOf("--label", "$key=$value") }

    /** Runs a docker command that is not a container's lifetime (inspect, rm, ...). */
    internal fun docker(vararg args: String, timeout: Long = 60): pipeline.util.ProcResult =
        Processes.run(listOf(docker) + args.toList(), File("."), timeoutSeconds = timeout)

    /** IDs of this process's containers, created ones included; null when the daemon does not answer. */
    private fun ownContainers(kind: String? = null): List<String>? {
        val filters = owner.labels.flatMap { (key, value) -> listOf("--filter", "label=$key=$value") } +
            (kind?.let { listOf("--filter", "label=$LABEL_KIND=$it") } ?: emptyList())
        val result = runCatching { docker("ps", "-aq", *filters.toTypedArray(), timeout = 15) }.getOrNull()
        if (result == null || result.exitCode != 0) return null
        return result.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Removes this process's containers of one [kind]. */
    fun removeOwnContainers(kind: String) {
        val ids = ownContainers(kind).orEmpty()
        if (ids.isNotEmpty()) docker("rm", "-f", *ids.toTypedArray())
    }

    /**
     * Stops every container of this process, for the JVM shutdown hook (normal
     * exit, Ctrl+C, SIGTERM). Other threads are still running then, so no new
     * container may start, and one whose `docker run` was cut off may appear
     * after the first listing. The loop therefore ends only when every client
     * has exited and two listings in a row are empty. A second Ctrl+C reaches
     * the `docker rm` child too; the loop simply retries it.
     */
    fun shutdown(timeoutSeconds: Long = 45) {
        closing = true
        val deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L
        var empty = 0
        while (empty < 2 && System.nanoTime() < deadline) {
            val ids = ownContainers()
            if (ids != null && ids.isNotEmpty()) runCatching { docker("rm", "-f", *ids.toTypedArray(), timeout = 30) }
            clients.forEach { it.destroy() }
            empty = if (ids != null && ids.isEmpty() && clients.none { it.isAlive }) empty + 1 else 0
            if (empty < 2) Thread.sleep(250)
        }
        if (empty < 2) {
            System.err.println(
                "Could not confirm that all containers were removed. The next Docker-mode start removes them, or run:\n" +
                    "  docker rm -f \$(docker ps -aq --filter label=${ContainerOwner.LABEL_PID}=${owner.pid})"
            )
        }
    }

    /**
     * Removes containers whose owner process is dead: a pipeline killed with
     * SIGKILL or by a crash never ran its shutdown hook. Covers build and agent
     * containers and the process's egress proxy, which all carry the owner
     * labels. Returns the names removed.
     */
    fun removeOrphans(): List<String> {
        val listing = docker(
            "ps", "-a", "--filter", "label=${ContainerOwner.LABEL_PID}", "--format",
            listOf("{{.ID}}", "{{.Names}}", "{{.Label \"${ContainerOwner.LABEL_PID}\"}}",
                "{{.Label \"${ContainerOwner.LABEL_START}\"}}", "{{.Label \"${ContainerOwner.LABEL_SCOPE}\"}}").joinToString("|")
        )
        if (listing.exitCode != 0) return emptyList()
        val orphans = listing.stdout.lines().map { it.trim().split('|') }.filter { it.size == 5 }.filter { (_, _, pid, start, scope) ->
            val number = pid.toLongOrNull() ?: return@filter false
            ContainerOwner.isDead(number, start.ifBlank { null }, scope.ifBlank { null }, owner.scope)
        }
        if (orphans.isEmpty()) return emptyList()
        docker("rm", "-f", *orphans.map { it[0] }.toTypedArray())
        return orphans.map { it[1] }
    }

    /**
     * Makes sure the container user can write to the shared Gradle home. The
     * image's directory is world-writable, and a new volume starts with its
     * mode; a volume of an older image, or one first mounted elsewhere, may
     * belong to root or another user and is handed over.
     */
    internal fun prepareGradleHome() {
        val volume = docker("volume", "create", gradleHomeVolume)
        check(volume.exitCode == 0) { "cannot create Docker volume $gradleHomeVolume: ${volume.output.trim()}" }
        val mount = "type=volume,source=$gradleHomeVolume,target=${image.gradleHome}"
        val userArgs = user?.let { arrayOf("--user", "${it.uid}:${it.gid}") } ?: emptyArray()
        fun helper(vararg rest: String) = docker(
            "run", "--rm", "--network", "none", *labelArgs("setup").toTypedArray(), "--mount", mount, *rest, timeout = 600
        )
        // Nested directories too: an old volume can be writable at the top and not below.
        val probe = "for d in \"\$0\" \"\$0\"/caches \"\$0\"/wrapper \"\$0\"/wrapper/dists; do [ ! -e \"\$d\" ] || [ -w \"\$d\" ] || exit 3; done"
        val writable = helper(*userArgs, image.id, "sh", "-c", probe, image.gradleHome)
        if (writable.exitCode == 0) return
        check(writable.exitCode == 3) { "cannot check Docker volume $gradleHomeVolume: ${writable.output.trim()}" }
        val ids = user?.let { "${it.uid}:${it.gid}" }
            ?: helper(image.id, "sh", "-c", "echo \$(id -u):\$(id -g)").stdout.trim()
        logger.info { "Giving Docker volume $gradleHomeVolume to the container user $ids" }
        val handed = helper("--user", "0:0", image.id, "chown", "-R", ids, image.gradleHome)
        check(handed.exitCode == 0) { "cannot give Docker volume $gradleHomeVolume to user $ids: ${handed.output.trim()}" }
    }

    companion object {
        const val GRADLE_HOME_VOLUME = "lltas-gradle-home"
        const val LABEL_KIND = "lltas.kind"
        const val LABEL_RUN_ID = "lltas.run_id"

        /** 128 + SIGINT, SIGKILL, SIGTERM. */
        private val SIGNAL_EXITS = setOf(130, 137, 143)
        private const val SIGNAL_GRACE_NANOS = 1_500_000_000L
        const val INSPECT_FORMAT =
            "{{.Id}}|{{index .Config.Labels \"${RuntimeImage.LABEL_JDKS}\"}}" +
                "|{{index .Config.Labels \"${RuntimeImage.LABEL_JDK_ROOT}\"}}" +
                "|{{index .Config.Labels \"${RuntimeImage.LABEL_GRADLE_HOME}\"}}" +
                "|{{index .Config.Labels \"${RuntimeImage.LABEL_HOME}\"}}" +
                "|{{index .Config.Labels \"${RuntimeImage.LABEL_OPENCODE}\"}}"

        /**
         * Absolute, normalized, de-duplicated mounts. A path requested both
         * read-only and writable is writable (writable mounts are explicit
         * requests), and a mount inside another one with the same mode is
         * dropped. A read-only mount inside a writable one is kept, since it
         * narrows access.
         */
        fun normalizeMounts(mounts: List<Mount>): List<Mount> {
            val byPath = linkedMapOf<java.nio.file.Path, Boolean>()
            mounts.forEach { m ->
                val path = m.path.absoluteFile.toPath().normalize()
                byPath[path] = (byPath[path] ?: true) && m.readOnly
            }
            return byPath.entries
                .filter { (path, readOnly) ->
                    byPath.none { (other, otherReadOnly) -> other != path && path.startsWith(other) && otherReadOnly == readOnly }
                }
                .sortedBy { it.key.toString() }
                .map { Mount(it.key.toFile(), it.value) }
        }

        /** `--mount` value; fields containing a comma or quote are CSV-quoted, as docker parses them. */
        internal fun bindMountSpec(mount: Mount): String {
            val source = mount.path.path
            fun field(name: String, value: String) = "$name=$value".let { f ->
                if (',' in f || '"' in f) "\"" + f.replace("\"", "\"\"") + "\"" else f
            }
            return listOf("type=bind", field("source", source), field("target", mount.target ?: source)).joinToString(",") +
                if (mount.readOnly) ",readonly" else ""
        }

        /**
         * Startup checks (plan section 3.11): the daemon answers, the image
         * exists and carries the expected labels, the configured ID (if any)
         * matches, and the Gradle home volume exists. Any failure stops the
         * pipeline before a run is created.
         */
        fun connect(config: ProjectConfig, docker: String = "docker"): DockerBackend {
            val section: ExecutionSection = config.execution
            fun dockerCmd(vararg args: String, timeout: Long = 60) =
                Processes.run(listOf(docker) + args.toList(), File("."), timeoutSeconds = timeout)

            val version = runCatching { dockerCmd("version", "--format", "{{.Server.Version}}") }.getOrNull()
            check(version != null && version.exitCode == 0) {
                "execution.backend is docker, but the Docker daemon is not reachable: ${version?.output?.trim() ?: "docker not found"}"
            }
            val inspect = dockerCmd("image", "inspect", "--format", INSPECT_FORMAT, section.image)
            check(inspect.exitCode == 0) {
                "runtime image '${section.image}' not found. Build it with:\n" +
                    "  docker build -f docker/runtime.Dockerfile -t ${section.image} docker"
            }
            val image = RuntimeImage.parseInspect(inspect.stdout)
            check(section.imageId.isBlank() || section.imageId == image.id) {
                "execution.image '${section.image}' is ${image.id}, but execution.image_id pins ${section.imageId}"
            }
            val info = dockerCmd("info", "--format", "{{.MemTotal}}|{{.OperatingSystem}}|{{json .SecurityOptions}}").stdout.trim().split('|', limit = 3)
            val vmBytes = info.getOrNull(0)?.toLongOrNull()?.takeIf { it > 0 }
            val limit = parseMemory(section.buildMemory)
            if (vmBytes != null) {
                check(limit <= vmBytes) {
                    "execution.build_memory ${section.buildMemory} exceeds the Docker VM's memory (${vmBytes / MIB} MiB)"
                }
                if (limit * config.concurrency.builds > vmBytes) {
                    logger.warn {
                        "concurrency.builds=${config.concurrency.builds} x execution.build_memory=${section.buildMemory} " +
                            "exceeds the Docker VM's ${vmBytes / MIB} MiB; concurrent checker runs may be killed for memory. " +
                            "Use --build-jobs 1 or give the Docker VM more memory."
                    }
                }
            }
            val osName = System.getProperty("os.name").orEmpty()
            val user = if (!osName.startsWith("Linux")) null else {
                ContainerUser.idsFor(osName, info.getOrElse(1) { "" }, info.getOrElse(2) { "" }, hostId("-u"), hostId("-g"))
                    ?.let { (uid, gid) -> ContainerUser.create(uid, gid, image.home) }
            }
            val backend = DockerBackend(image, section.buildMemory, section.cpus, docker, user = user, vmMemoryBytes = vmBytes)
            // Before anything new starts: leftovers hold memory that this run needs.
            backend.removeOrphans().takeIf { it.isNotEmpty() }?.let { names ->
                logger.warn { "Removed ${names.size} container(s) left by pipeline processes that no longer run: ${names.joinToString()}" }
            }
            backend.prepareGradleHome()
            logger.info {
                "Docker backend: server ${version.stdout.trim()}, image ${section.image} = ${image.id}, JDKs ${image.jdks.keys}" +
                    (user?.let { ", user ${it.uid}:${it.gid}" } ?: "")
            }
            return backend
        }

        private fun hostId(flag: String): Long =
            Processes.run(listOf("id", flag), File("."), timeoutSeconds = 10).stdout.trim().toLongOrNull()
                ?: error("cannot determine the host user: `id $flag` printed nothing")

        internal const val MIB = 1024L * 1024L

        /** `docker run` uses exit code 125 for errors of the daemon or client, before the command runs. */
        internal fun isInfrastructureFailure(result: pipeline.util.ProcResult): Boolean =
            !result.timedOut && result.exitCode == 125 &&
                result.stderr.lineSequence().any { it.startsWith("docker: ") || it.startsWith("Error response from daemon") }

        internal fun parseMemory(raw: String): Long {
            val m = Regex("""(\d+)([bkmg]?)""", RegexOption.IGNORE_CASE).matchEntire(raw.trim())
                ?: throw IllegalArgumentException("invalid memory size '$raw'")
            val n = m.groupValues[1].toLong()
            return when (m.groupValues[2].lowercase()) {
                "", "b" -> n
                "k" -> n * 1024
                "m" -> n * MIB
                else -> n * 1024 * MIB
            }
        }
    }
}

/** The execution environment failed, not the command; never a result about the repository. */
class ExecutionInfrastructureException(message: String) : RuntimeException(message)

/** The `docker run` client plus the container it started. */
private class DockerHandle(
    private val client: Process,
    private val containerName: String,
    private val docker: String,
    /** Called with the exit code before it is returned; does not return while the process is exiting. */
    private val onExit: (Int) -> Unit,
) : ExecutionHandle {
    override val stdout: java.io.InputStream get() = client.inputStream
    override val stderr: java.io.InputStream get() = client.errorStream
    override val stdin: java.io.OutputStream get() = client.outputStream
    override fun isAlive(): Boolean = client.isAlive
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = client.waitFor(timeout, unit)
    override fun exitValue(): Int = client.exitValue().also(onExit)

    override fun kill() {
        runCatching { Processes.run(listOf(docker, "rm", "-f", containerName), File("."), timeoutSeconds = 60) }
            .onFailure { logger.warn(it) { "docker rm -f $containerName failed" } }
        Processes.terminateTree(client)
    }
}

/** Builds the configured backend; Docker mode runs its startup checks here. */
object ExecutionBackends {
    fun create(config: ProjectConfig): Pair<ProjectConfig, ExecutionBackend> = when (config.execution.backend) {
        ExecutionBackendKind.LOCAL -> config to LocalBackend()
        ExecutionBackendKind.DOCKER -> {
            val backend = DockerBackend.connect(config)
            Runtime.getRuntime().addShutdownHook(Thread({ backend.shutdown() }, "remove-own-containers"))
            // Record the resolved ID so the run's config snapshot names the exact image.
            config.copy(execution = config.execution.copy(imageId = backend.image.id)) to backend
        }
    }
}
