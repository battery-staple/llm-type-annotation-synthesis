package pipeline.stages

import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.validators.SourceRoots

/**
 * Shared, deterministic classification of the C-1..C diff into the three
 * disjoint artifacts used by the pipeline:
 *
 * - test source (`test_patch.diff`),
 * - build/test configuration (`test_support.diff`), and
 * - production source (`production-only` diff for the positive control).
 *
 * Classification is per diff block (`diff --git`) and by path. A block whose
 * paths span more than one class is dropped instead of guessing: that keeps
 * build files out of the test patch and test/production source out of the
 * support patch even when a commit renames or mixes files.
 */
internal object TestPatchSupport {

    enum class PathClass { TEST, SUPPORT, PRODUCTION, UNSAFE }

    data class Split(val testPatch: String, val supportPatch: String, val productionPatch: String)

    private val windowsDrive = Regex("^[A-Za-z]:[\\\\/]")

    private val linkageMarkers = listOf(
        "NoClassDefFoundError",
        "ClassNotFoundException",
        "UnsatisfiedLinkError",
        "ExceptionInInitializerError",
        "NoSuchMethodError",
        "NoSuchFieldError",
        "AbstractMethodError",
        "IncompatibleClassChangeError",
        "LinkageError",
    )

    // Require an exception-shaped token (a colon or whitespace/line end after
    // the name) so a bare source-file listing such as AbstractMethodError.java
    // is not mistaken for a runtime failure.
    private val linkagePatterns = linkageMarkers.map { Regex("\\b${Regex.escape(it)}\\b(?=:|\\s|\\z)") }

    /**
     * True for a build-system/configuration path. The list is intentionally
     * based on path shape rather than a fixed filename enumeration: Gradle
     * projects routinely keep test dependencies in scripts other than
     * `build.gradle` (`deps.gradle`, `buildSrc`, version catalogs) and omitting
     * them from the support patch reproduces the original missing-dependency
     * failure. Only build metadata is accepted; Java/Kotlin sources under
     * `buildSrc` remain production source and are never reclassified here.
     */
    fun isBuildConfigPath(rawPath: String): Boolean {
        val path = rawPath.trim().trim('"').replace('\\', '/').removePrefix("a/").removePrefix("b/")
        if (path.startsWith("/") || windowsDrive.containsMatchIn(path) || path.split('/').any { it == ".." }) return false
        val name = path.substringAfterLast('/')
        return name == "pom.xml" ||
            name == "gradle.properties" ||
            name.endsWith(".gradle") ||
            name.startsWith("settings.gradle") ||
            name.endsWith(".gradle.kts") ||
            (path.startsWith("gradle/") && (name.endsWith(".toml") ||
                name == "gradle-wrapper.properties" || name == "gradle-wrapper.jar")) ||
            (path.startsWith("buildSrc/") && (name.endsWith(".gradle") ||
                name.endsWith(".gradle.kts") || name == "gradle.properties"))
    }

    fun classifyPath(path: String, testRoots: List<String>): PathClass = when {
        path.startsWith("/") || windowsDrive.containsMatchIn(path) || path.split('/').any { it == ".." } -> PathClass.UNSAFE
        isBuildConfigPath(path) -> PathClass.SUPPORT
        // Audit and derivation must use the same predicate. The legacy
        // `*Test.java` filename fallback is deliberately excluded here: a
        // production-tree FooTest.java used to be derived into test_patch.diff
        // and then rejected by the audit (which only accepts test roots).
        SourceRoots.isTestDir(path, testRoots) -> PathClass.TEST
        else -> PathClass.PRODUCTION
    }

    /**
     * Splits a full diff. Only blocks with at least one parseable path and a
     * single, unambiguous class are retained. Unsafe or mixed blocks are
     * skipped so no artifact can leak another class of file.
     */
    fun split(fullDiff: String, testRoots: List<String>): Split {
        val test = StringBuilder()
        val support = StringBuilder()
        val production = StringBuilder()
        diffBlocks(fullDiff).forEach { block ->
            val paths = ManifestTriageStage.extractPatchedPaths(block)
            if (paths.isEmpty()) return@forEach
            val classes = paths.map { classifyPath(it, testRoots) }.toSet()
            if (classes.size != 1) return@forEach
            when (classes.single()) {
                PathClass.TEST -> test.appendBlock(block)
                PathClass.SUPPORT -> support.appendBlock(block)
                PathClass.PRODUCTION -> production.appendBlock(block)
                PathClass.UNSAFE -> Unit
            }
        }
        return Split(test.text(), support.text(), production.text())
    }

    /**
     * True when a patch carries at least one actual change, not just headers.
     * Mode-only and rename-only blocks have no `@@` hunk but are still real
     * changes that `git apply` handles; skipping them would run triage and
     * verification on a tree different from the audited, hashed artifact.
     */
    fun hasChanges(text: String): Boolean = text.lineSequence().any { line ->
        line.startsWith("@@") || line.startsWith("GIT binary patch") ||
            line.startsWith("old mode ") || line.startsWith("new mode ") ||
            line.startsWith("new file mode ") || line.startsWith("deleted file mode ") ||
            line.startsWith("rename from ") || line.startsWith("rename to ") ||
            line.startsWith("copy from ") || line.startsWith("copy to ") ||
            line.startsWith("similarity index ") || line.startsWith("dissimilarity index ")
    }

    /**
     * The unified-diff blocks in [diff], in their original order and byte for
     * byte. A block starts only at a line that begins with `diff --git `: a
     * hunk line always begins with ` `, `+`, `-`, or `\`, so the text elsewhere
     * on a line never starts a block. Blocks are not trimmed. The last line of
     * a hunk can be an unchanged blank line, which a diff writes as a single
     * space, and dropping it makes the hunk shorter than its header says
     * (`git apply`: "corrupt patch").
     */
    fun diffBlocks(diff: String): List<String> =
        diff.split(blockStart).filter { it.startsWith("diff --git ") }

    private val blockStart = Regex("(?<=\n)(?=diff --git )")

    /**
     * A linkage/initialization error means the environment could not load the
     * test, not that the program under test failed an assertion. Such a
     * failure is never usable regression or suite evidence.
     */
    fun isLinkageFailure(text: String?): Boolean =
        !text.isNullOrBlank() && linkagePatterns.any { it.containsMatchIn(text) }

    /**
     * Evidence classification inspects the structured JUnit fields only: the
     * type and message of each failure. Raw Gradle output is deliberately not
     * scanned here — a test that prints `LinkageError: expected` is still a
     * valid assertion failure, not an unusable environment.
     */
    fun hasLinkageFailure(outcomes: List<TestOutcome>): Boolean =
        outcomes.any { isLinkageFailure(it.failureType) || isLinkageFailure(it.failureMessage) }

    fun hasLinkageFailure(result: TestRunResult): Boolean = hasLinkageFailure(result.outcomes)

    /** Appends [block] unchanged; only a missing final newline is added. */
    private fun StringBuilder.appendBlock(block: String) {
        append(block)
        if (!block.endsWith('\n')) append('\n')
    }

    private fun StringBuilder.text(): String = toString()
}
