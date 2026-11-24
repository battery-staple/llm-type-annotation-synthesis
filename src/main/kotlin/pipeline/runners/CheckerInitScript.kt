package pipeline.runners

import java.io.File
import pipeline.config.BuildSection

/**
 * The one checker init script, shared by every harness Gradle invocation and by
 * the repair agent's `run-checker.sh`. Keeping a single source prevents the
 * agent-side checker from drifting from the harness checker that scores it.
 */
object CheckerInitScript {
    const val RESOURCE = "/templates/checker.init.gradle"
    const val FILE_NAME = "checker.init.gradle"

    /**
     * The argument providers, applied by the init script on Gradle 4.6 and later
     * from the directory it was loaded from. They implement an interface older
     * Gradle versions lack, so they cannot live in the init script itself.
     */
    const val PROVIDERS_RESOURCE = "/templates/checker-providers.gradle"
    const val PROVIDERS_FILE_NAME = "checker-providers.gradle"

    fun template(): String = resource(RESOURCE)

    fun providersTemplate(): String = resource(PROVIDERS_RESOURCE)

    /** Both files' contents, for cache keys: a change to either changes the checker's behavior. */
    fun fingerprintSource(): String = template() + "\n// ---- $PROVIDERS_FILE_NAME ----\n" + providersTemplate()

    /** Writes the bundled template to `<dir>/checker.init.gradle`, with its providers beside it, and returns it. */
    fun writeTo(dir: File): File {
        dir.mkdirs()
        dir.resolve(PROVIDERS_FILE_NAME).writeText(providersTemplate())
        return dir.resolve(FILE_NAME).also { it.writeText(template()) }
    }

    private fun resource(path: String): String =
        CheckerInitScript::class.java.getResourceAsStream(path)?.bufferedReader()?.use { it.readText() }
            ?: error("$path template not found on classpath")
}

/**
 * Project-qualifies [task]. An empty subproject means exactly the root project,
 * so `test` does not fan out to unrelated subprojects (CMSX includes
 * `:regression`, where a `--tests` filter matches no tests and fails the whole
 * invocation).
 */
internal fun qualifiedTask(build: BuildSection, task: String): String {
    val sub = build.subproject.trim().trim(':')
    return if (sub.isEmpty()) ":$task" else ":$sub:$task"
}
