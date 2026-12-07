package pipeline.runners

import java.io.File
import java.net.InetAddress
import java.nio.file.Files
import pipeline.util.Hashing
import pipeline.util.Processes

/**
 * The pipeline process a container belongs to, written to its labels.
 *
 * A PID alone does not identify a process. It is reused after the process
 * exits, so [startToken] records when the process started, and it means
 * nothing on another machine or in another PID namespace that shares the
 * Docker daemon, so [scope] records where the PID is valid. Containers of
 * another scope are never touched: their owner would look dead from here while
 * its run is still going.
 */
data class ContainerOwner(val pid: Long, val startToken: String?, val scope: String) {

    val labels: Map<String, String>
        get() = buildMap {
            put(LABEL_PID, pid.toString())
            startToken?.let { put(LABEL_START, it) }
            put(LABEL_SCOPE, scope)
        }

    companion object {
        const val LABEL_PID = "lltas.owner_pid"
        const val LABEL_START = "lltas.owner_start"
        const val LABEL_SCOPE = "lltas.owner_scope"

        private val currentOwner: ContainerOwner by lazy {
            val pid = ProcessHandle.current().pid()
            ContainerOwner(pid, startTokenOf(pid), scopeOfThisMachine())
        }

        fun current(): ContainerOwner = currentOwner

        /**
         * When [pid] started, in a form that compares equal between processes.
         * On Linux the kernel's tick count since boot: `startInstant` there is
         * derived from the wall clock, so a clock step would make a live owner
         * look like a different process. Elsewhere, `startInstant`, which macOS
         * stores when the process is created.
         */
        internal fun startTokenOf(pid: Long): String? {
            val stat = File("/proc/$pid/stat")
            if (stat.isFile) {
                // Field 22 (starttime). The command name, field 2, may contain spaces; it ends at the last ')'.
                return runCatching { stat.readText().substringAfterLast(')').trim().split(' ')[19] }.getOrNull()
            }
            return ProcessHandle.of(pid).flatMap { it.info().startInstant() }.map { it.toEpochMilli().toString() }.orElse(null)
        }

        /** True only when the labelled owner certainly no longer runs. */
        internal fun isDead(pid: Long, startToken: String?, scope: String?, here: String = current().scope): Boolean {
            if (scope != here) return false
            if (ProcessHandle.of(pid).map { !it.isAlive }.orElse(true)) return true
            val actual = startTokenOf(pid)
            return startToken != null && actual != null && startToken != actual
        }

        /** A short hash of the machine's identity and, on Linux, the PID namespace. */
        private fun scopeOfThisMachine(): String {
            val machine = machineId() ?: runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("unknown")
            val namespace = runCatching { Files.readSymbolicLink(File("/proc/self/ns/pid").toPath()).toString() }.getOrDefault("")
            return Hashing.sha256("$machine|$namespace").take(12)
        }

        /** Stable across reboots and network changes, unlike the host name on macOS. */
        private fun machineId(): String? {
            val linux = File("/etc/machine-id").takeIf { it.isFile }?.readText()?.trim()
            if (!linux.isNullOrEmpty()) {
                // Containers may share a machine-id baked into their image, or the
                // host's through a mount; their host name tells them apart.
                return linux + "|" + runCatching { File("/proc/sys/kernel/hostname").readText().trim() }.getOrDefault("")
            }
            if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return null
            return runCatching {
                val out = Processes.run(listOf("/usr/sbin/ioreg", "-rd1", "-c", "IOPlatformExpertDevice"), File("."), timeoutSeconds = 10).stdout
                Regex("\"IOPlatformUUID\"\\s*=\\s*\"([^\"]+)\"").find(out)?.groupValues?.get(1)
            }.getOrNull()
        }
    }
}

/**
 * The host user as containers on a native Linux engine run it
 * (`--user uid:gid`), so files they create in bind mounts belong to the host
 * user and `git clean` can remove them. The uid usually has no passwd entry in
 * the image; without one, JDKs before 19 set `user.home` to `?` and builds
 * write into a directory of that name. [passwd] and [group] provide the entry.
 */
data class ContainerUser(val uid: Long, val gid: Long, val passwd: File, val group: File) {

    companion object {
        const val NAME = "lltas"

        /**
         * Whether containers need the host user, or why this engine is not supported.
         * Null: Docker Desktop on macOS maps ownership itself.
         */
        internal fun idsFor(osName: String, engine: String, securityOptions: String, uid: Long, gid: Long): Pair<Long, Long>? {
            if (!osName.startsWith("Linux")) return null
            val remapped = when {
                "Docker Desktop" in engine -> "Docker Desktop for Linux"
                "name=rootless" in securityOptions -> "rootless Docker"
                "name=userns" in securityOptions -> "Docker with userns-remap"
                else -> null
            }
            check(remapped == null) {
                "execution.backend is docker, but $remapped is not supported: there the host user is root inside containers, " +
                    "so agents would have to run as root. Use a native Docker engine, or execution.backend: local."
            }
            check(uid != 0L) {
                "execution.backend is docker, but the pipeline runs as root, so agents would run as root in their containers " +
                    "and could change the image's root-owned agent config. Run the pipeline as a normal user."
            }
            return uid to gid
        }

        /** Writes the passwd and group files to a temporary directory that is deleted at exit. */
        fun create(uid: Long, gid: Long, home: String): ContainerUser {
            val dir = Files.createTempDirectory("lltas-user-").toFile()
            val passwd = dir.resolve("passwd").apply {
                writeText("root:x:0:0:root:/root:/bin/bash\n$NAME:x:$uid:$gid::$home:/bin/bash\nnobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin\n")
            }
            val group = dir.resolve("group").apply { writeText("root:x:0:\n$NAME:x:$gid:\nnogroup:x:65534:\n") }
            dir.setReadable(true, false); dir.setExecutable(true, false)
            listOf(dir, passwd, group).forEach { it.deleteOnExit() }
            return ContainerUser(uid, gid, passwd, group)
        }
    }
}
