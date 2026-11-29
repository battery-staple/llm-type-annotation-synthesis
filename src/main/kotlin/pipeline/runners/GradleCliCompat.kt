package pipeline.runners

import java.io.File
import pipeline.stages.PreflightSupport

/**
 * Fits the harness command line to the project's Gradle version.
 *
 * Gradle rejects an unknown option before doing anything else ("Unknown
 * command-line option '--no-watch-fs'"), so an option the harness passes for
 * newer builds would fail every build of an older one; those options are dropped.
 *
 * Before Gradle 7.0 the build also runs without a daemon. The harness passes its
 * parameters (CHECKERFRAMEWORK_HOME, CF_*, LLTAS_PREFLIGHT_*) as environment
 * variables, and a reused daemon takes on the client's environment only through
 * Gradle's native integration, which older Gradle lacks on arm64 (Gradle 4.6 on
 * arm64 macOS logs "Unable able to set daemon's environment variables to match the
 * client" and keeps the environment of the build that started it). The bound is
 * conservative: it costs old builds daemon reuse, never correctness.
 *
 * Without a daemon the build runs in the wrapper's own JVM, which old `gradlew`
 * scripts cap at -Xmx64m (DEFAULT_JVM_OPTS) and which runs out of memory compiling
 * a real project. [environment] therefore gives that JVM the heap the version's
 * daemon would have had by default: 1 GiB before Gradle 5.0, 512 MiB with a
 * 256 MiB metaspace from 5.0. A project's own org.gradle.jvmargs still applies:
 * Gradle then starts a single-use daemon with them.
 *
 * The condition is the wrapper's Gradle version, never the repository; without a
 * readable wrapper version the command line is unchanged.
 *
 * Agent helper scripts (run-compile.sh, run-checker.sh) call Gradle themselves,
 * not through the harness, so they apply the same rules when they are written:
 * [filter] on their extra arguments and [noDaemonHeap] in their GRADLE_OPTS.
 */
internal object GradleCliCompat {
    /** Harness option to the first Gradle version (major, minor) that accepts it. */
    private val INTRODUCED: Map<String, Pair<Int, Int>> = mapOf(
        // File system watching options: Gradle 6.5.
        "--no-watch-fs" to (6 to 5),
        "--watch-fs" to (6 to 5),
        // Configuration cache on/off options: Gradle 6.6 (6.5 had only a preview property).
        "--no-configuration-cache" to (6 to 6),
        "--configuration-cache" to (6 to 6),
    )

    /** Below this Gradle version (major, minor) every build runs with --no-daemon. */
    private val DAEMON_ENV_RELIABLE: Pair<Int, Int> = 7 to 0

    fun filter(args: List<String>, gradleVersion: String?): List<String> {
        if (gradleVersion == null) return args
        val kept = args.filter { arg ->
            val since = INTRODUCED[arg] ?: return@filter true
            PreflightSupport.versionAtLeast(gradleVersion, since.first, since.second)
        }
        val daemonOk = PreflightSupport.versionAtLeast(gradleVersion, DAEMON_ENV_RELIABLE.first, DAEMON_ENV_RELIABLE.second)
        return if (daemonOk || "--no-daemon" in kept || "--daemon" in kept) kept else kept + "--no-daemon"
    }

    /**
     * The build environment for [args] after [filter]: when the build runs without a
     * daemon on a Gradle before 7.0, GRADLE_OPTS starts with the default daemon heap,
     * ahead of [inheritedGradleOpts] so a caller's own setting still wins.
     */
    fun environment(
        gradleVersion: String?,
        args: List<String>,
        env: Map<String, String>,
        inheritedGradleOpts: String?
    ): Map<String, String> {
        if ("--no-daemon" !in args) return env
        val heap = noDaemonHeap(gradleVersion) ?: return env
        val existing = (env["GRADLE_OPTS"] ?: inheritedGradleOpts)?.takeIf { it.isNotBlank() }
        return env + ("GRADLE_OPTS" to listOfNotNull(heap, existing).joinToString(" "))
    }

    /**
     * The default daemon heap for a [gradleVersion] build that [filter] runs
     * without a daemon (any Gradle before 7.0), or null for a Gradle that keeps
     * its daemon or an unknown version.
     */
    fun noDaemonHeap(gradleVersion: String?): String? {
        if (gradleVersion == null) return null
        if (PreflightSupport.versionAtLeast(gradleVersion, DAEMON_ENV_RELIABLE.first, DAEMON_ENV_RELIABLE.second)) return null
        return if (PreflightSupport.versionAtLeast(gradleVersion, 5, 0)) "-Xmx512m -XX:MaxMetaspaceSize=256m" else "-Xmx1024m"
    }

    /** [filter] with the version read from [worktreeDir]'s Gradle wrapper. */
    fun filterFor(worktreeDir: File, args: List<String>): List<String> =
        filter(args, PreflightSupport.wrapperGradleVersion(worktreeDir))
}
