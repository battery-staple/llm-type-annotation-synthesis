package pipeline.runners

import java.io.File
import pipeline.stages.PreflightSupport

/**
 * Drops harness command-line options that the project's Gradle does not know.
 *
 * Gradle rejects an unknown option before doing anything else ("Unknown
 * command-line option '--no-watch-fs'"), so an option the harness passes for
 * newer builds would fail every build of an older one. The condition is the
 * wrapper's Gradle version, never the repository; without a readable wrapper
 * version every option is kept.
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

    fun filter(args: List<String>, gradleVersion: String?): List<String> {
        if (gradleVersion == null) return args
        return args.filter { arg ->
            val since = INTRODUCED[arg] ?: return@filter true
            PreflightSupport.versionAtLeast(gradleVersion, since.first, since.second)
        }
    }

    /** [filter] with the version read from [worktreeDir]'s Gradle wrapper. */
    fun filterFor(worktreeDir: File, args: List<String>): List<String> =
        filter(args, PreflightSupport.wrapperGradleVersion(worktreeDir))
}
