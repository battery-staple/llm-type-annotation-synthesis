package pipeline.util

import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import pipeline.validators.SourceRoots

// --- Process execution -------------------------------------------------------

data class ProcResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false
) {
    val output: String get() = buildString {
        if (stdout.isNotEmpty()) append(stdout)
        if (stderr.isNotEmpty()) {
            if (isNotEmpty()) append('\n')
            append(stderr)
        }
    }
}

object Processes {
    fun run(
        command: List<String>,
        cwd: File,
        environment: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 600,
        stdin: String? = null
    ): ProcResult {
        val builder = ProcessBuilder(command).directory(cwd)
        builder.environment().apply {
            putAll(environment)
            Env.applyTo(this)
            // Keep PWD consistent with the actual working directory; tools that
            // resolve paths from PWD would otherwise target the pipeline checkout.
            this["PWD"] = cwd.absolutePath
        }
        return collect(LocalProcessHandle(builder.start()), timeoutSeconds, stdin)
    }

    /**
     * Drains [handle]'s output, feeds [stdin] (or closes it), and waits up to
     * [timeoutSeconds]; on timeout the whole invocation is killed through the
     * handle, which for a container also removes the container.
     */
    fun collect(handle: pipeline.ports.ExecutionHandle, timeoutSeconds: Long, stdin: String? = null): ProcResult {
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val outThread = Thread {
            runCatching { handle.stdout.bufferedReader().useLines { lines -> lines.forEach { stdout.appendLine(it) } } }
        }
        val errThread = Thread {
            runCatching { handle.stderr.bufferedReader().useLines { lines -> lines.forEach { stderr.appendLine(it) } } }
        }
        outThread.isDaemon = true
        errThread.isDaemon = true
        outThread.start()
        errThread.start()
        if (stdin != null) {
            runCatching {
                handle.stdin.bufferedWriter().use { it.write(stdin) }
            }
        } else {
            runCatching { handle.stdin.close() }
        }
        val finished = handle.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            handle.kill()
        }
        outThread.join(5_000)
        errThread.join(5_000)
        return ProcResult(
            exitCode = if (finished) handle.exitValue() else -1,
            stdout = stdout.toString(),
            stderr = stderr.toString(),
            timedOut = !finished
        )
    }

    fun terminateTree(process: Process) {
        val descendants = runCatching { process.toHandle().descendants().toList() }.getOrDefault(emptyList())
        runCatching { process.destroy() }
        descendants.forEach { runCatching { it.destroy() } }
        if (!process.waitFor(3, TimeUnit.SECONDS)) {
            runCatching { process.destroyForcibly() }
            descendants.forEach { runCatching { it.destroyForcibly() } }
            process.waitFor(5, TimeUnit.SECONDS)
        }
    }
}

/** A host process; [kill] terminates it and its descendants. */
class LocalProcessHandle(val process: Process) : pipeline.ports.ExecutionHandle {
    override val stdout: java.io.InputStream get() = process.inputStream
    override val stderr: java.io.InputStream get() = process.errorStream
    override val stdin: java.io.OutputStream get() = process.outputStream
    override fun isAlive(): Boolean = process.isAlive
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = process.waitFor(timeout, unit)
    override fun exitValue(): Int = process.exitValue()
    override fun kill() = Processes.terminateTree(process)
}

// --- Hashing -----------------------------------------------------------------

object Hashing {
    fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun sha256(text: String): String = sha256Bytes(text.toByteArray(Charsets.UTF_8))

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Canonical, length-prefixed field encoding. Field names are sorted so call
     * sites cannot accidentally rely on argument order, and each field is
     * prefixed with its name, a type tag, and its byte length to make
     * ("ab", "c") / ("a", "bc") style collisions impossible.
     */
    fun canonicalFields(fields: Map<String, Any?>): String {
        val sb = StringBuilder()
        fields.toSortedMap().forEach { (key, value) ->
            val (tag, encoded) = encode(value)
            sb.append(key.length).append(':').append(key)
            sb.append(tag)
            val bytes = encoded.toByteArray(Charsets.UTF_8)
            sb.append(bytes.size).append(':').append(encoded)
            sb.append(';')
        }
        return sb.toString()
    }

    fun canonicalHash(fields: Map<String, Any?>): String = sha256(canonicalFields(fields))

    private fun encode(value: Any?): Pair<String, String> = when (value) {
        null -> "N" to ""
        is Boolean -> "B" to value.toString()
        is Byte, is Short, is Int, is Long -> "I" to value.toString()
        is Float, is Double -> "F" to value.toString()
        is File -> "F" to value.absolutePath
        is String -> "S" to value
        is Map<*, *> -> "M" to canonicalFields(value.entries.associate { it.key.toString() to it.value })
        is Iterable<*> -> "L" to value.joinToString(",") { v ->
            val (t, e) = encode(v)
            "$t${e.toByteArray(Charsets.UTF_8).size}:$e"
        }
        is ByteArray -> "Y" to sha256Bytes(value)
        else -> "S" to value.toString()
    }
}

// --- Filesystem --------------------------------------------------------------

object FileOps {
    /** Harness-owned Checker Framework boundary stubs are never exposed to agents. */
    const val ASTUB_SUFFIX = ".astub"

    val DEFAULT_EXCLUDED_DIRS = setOf(
        ".git", ".gradle", "build", "target", "out", ".cache", "logs", "data",
        "eval-repos", "eval-fixtures", ".worktrees", ".scratch", ".idea", "node_modules",
        ".venv", "__pycache__"
    )

    /**
     * Agent instruction and configuration files, excluded at any depth. Target
     * repositories ship them for their own contributors' agents (RoaringBitmap,
     * caffeine, and wiremock have `AGENTS.md`; caffeine and wiremock have
     * `CLAUDE.md`), and OpenCode reads them as instructions. A project-level
     * OpenCode config could also override the harness's permission config. The
     * rule is about file names, not about any repository.
     */
    val AGENT_CONFIG_NAMES = setOf(
        "AGENTS.md", "CLAUDE.md", "opencode.json", "opencode.jsonc", ".opencode", ".claude"
    )

    val DEFAULT_EXCLUDED_FILE_SUFFIXES = listOf(
        ".patch", ".diff", "test_patch.diff", "triage_metadata.json",
        "test_results.xml", "suite_results.xml", "repair.patch", "annotations.patch",
        ASTUB_SUFFIX
    )

    /**
     * Deletes [file] and everything below it, and returns the paths that could
     * not be deleted.
     *
     * Symbolic links are removed, never followed. Agents and the code they write
     * own the trees this deletes, and a link they leave behind resolves on the
     * host: following it would delete whatever it names (`File.walk` and
     * `File.deleteRecursively` both do). Read-only directories, such as the
     * repair workspace's test tree, are made writable before their children are
     * deleted.
     */
    fun deleteRecursively(file: File): List<Path> {
        val root = file.toPath()
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val failed = mutableListOf<Path>()
        fun delete(path: Path) {
            // add(), not +=: a Path is also an Iterable of its name elements.
            runCatching { Files.deleteIfExists(path) }.onFailure { failed.add(path) }
        }
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val f = dir.toFile()
                if (!f.canWrite() || !f.canExecute() || !f.canRead()) {
                    f.setReadable(true, true); f.setWritable(true, true); f.setExecutable(true, true)
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                delete(path)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(path: Path, exc: java.io.IOException): FileVisitResult {
                // A directory without read permission fails before preVisitDirectory.
                val f = path.toFile()
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) && !(f.canRead() && f.canExecute()) &&
                    f.setReadable(true, true) && f.setExecutable(true, true)
                ) failed.addAll(deleteRecursively(f)) else delete(path)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: java.io.IOException?): FileVisitResult {
                delete(dir)
                return FileVisitResult.CONTINUE
            }
        })
        return failed
    }

    /**
     * Removes every symbolic link below [root] and returns their paths. The host
     * reads and writes agent workspaces after a session; in a container a link
     * can only name container paths, but on the host the same link resolves
     * against the host's files. Exported workspaces contain no links, so any
     * link found here was created by the agent.
     */
    fun removeSymlinks(root: File): List<Path> {
        if (!Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val links = mutableListOf<Path>()
        Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) links.add(path)
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(path: Path, exc: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        return links.filter { link -> runCatching { Files.deleteIfExists(link) }.isSuccess }
    }

    fun isWithin(child: File, parent: File): Boolean {
        val parentPath = parent.canonicalFile.toPath().normalize()
        val childPath = child.canonicalFile.toPath().normalize()
        return childPath.startsWith(parentPath)
    }

    /**
     * Copies a repository tree into a sanitized agent workspace. Symlinks are
     * skipped, VCS metadata and pipeline-owned directories are excluded, and
     * patch/report artifacts are never copied.
     *
     * Test roots are benchmark-configurable; the default preserves the legacy
     * `src/test` layout.
     */
    fun exportSanitized(
        sourceRoot: File,
        destination: File,
        excludeTests: Boolean = false,
        testReadOnly: Boolean = false,
        testRoots: List<String> = SourceRoots.DEFAULT_TEST_ROOTS,
        excludedRelativePaths: Set<String> = emptySet(),
    ) {
        deleteRecursively(destination)
        destination.mkdirs()
        val sourcePath = sourceRoot.canonicalFile.toPath()
        Files.walk(sourcePath).use { stream ->
            stream.forEach { path ->
                if (path == sourcePath) return@forEach
                val relative = sourcePath.relativize(path)
                val relativeStr = relative.toString().replace('\\', '/')
                val first = relative.getName(0).toString()
                if (Files.isSymbolicLink(path)) return@forEach
                if (first in DEFAULT_EXCLUDED_DIRS) return@forEach
                if (isCompiledTestOutput(relativeStr)) return@forEach
                if (relative.any { it.toString() in AGENT_CONFIG_NAMES }) return@forEach
                if (relativeStr in excludedRelativePaths) return@forEach
                if (excludeTests && isUnderTestRoots(relativeStr, testRoots)) {
                    return@forEach
                }
                val target = destination.toPath().resolve(relative)
                if (path.isDirectory()) {
                    Files.createDirectories(target)
                } else if (path.isRegularFile()) {
                    val name = relative.fileName.toString()
                    if (DEFAULT_EXCLUDED_FILE_SUFFIXES.any { name.endsWith(it) }) return@forEach
                    Files.createDirectories(target.parent)
                    Files.copy(path, target, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
        makeGradleWrapperExecutable(destination)
        if (testReadOnly) makeTestsReadOnly(destination, testRoots)
    }

    fun copyTree(sourceRoot: File, destination: File, excludeNames: Set<String> = emptySet()) {
        deleteRecursively(destination)
        destination.mkdirs()
        val sourcePath = sourceRoot.canonicalFile.toPath()
        Files.walk(sourcePath).use { stream ->
            stream.forEach { path ->
                if (path == sourcePath) return@forEach
                val relative = sourcePath.relativize(path)
                if (relative.any { it.toString() in excludeNames }) return@forEach
                if (Files.isSymbolicLink(path)) return@forEach
                val target = destination.toPath().resolve(relative)
                if (path.isDirectory()) Files.createDirectories(target)
                else if (path.isRegularFile()) {
                    Files.createDirectories(target.parent)
                    Files.copy(path, target, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
        makeGradleWrapperExecutable(destination)
    }

    /**
     * True for build output compiled or copied from test sources, at any depth:
     * `<sub>/build/classes/<lang>/<testSet>`, `build/resources/<testSet>`,
     * `build/test-results`, `build/reports`, `build/tmp/<compileTest...>`,
     * `build/kotlin/<compileTest...>`, test sets in `build/generated/...` (sources/<kind>/<lang>/<set>,
     * source/kapt/<set>, src/<set>)
     * and Maven's `target/test-classes`, `target/surefire-reports`,
     * `target/generated-test-sources`. The harness compiles the unredacted C-1
     * tests in the worktree (the repair compile gate runs `testClasses`), so
     * these files would show an agent the tests the test-view redactor hides.
     * Everything else under a nested `build/` stays, notably `build/checker-cache`
     * and main classes. A top-level `build/` is already dropped whole, and a
     * `build` directory below a `src` segment is a source package, never output.
     */
    internal fun isCompiledTestOutput(relative: String): Boolean {
        val segments = relative.replace('\\', '/').split('/')
        fun testish(index: Int) = index < segments.size && segments[index].contains("test", ignoreCase = true)
        for ((i, segment) in segments.withIndex()) {
            // A `build` or `target` package inside a source tree is source, not output.
            if (segment == "src") return false
            val next = segments.getOrNull(i + 1) ?: continue
            when (segment) {
                "build" -> when (next) {
                    "classes" -> if (testish(i + 3)) return true
                    "resources", "tmp", "kotlin" -> if (testish(i + 2)) return true
                    "test-results", "reports" -> return true
                    "generated" -> if ((i + 2..i + 5).any { testish(it) }) return true
                }
                "target" -> if (next in setOf("test-classes", "surefire-reports", "generated-test-sources")) return true
            }
        }
        return false
    }

    fun mirrorTreeInto(sourceRoot: File, destinationRoot: File, excludedRelativePaths: Set<String> = emptySet()) {
        val sourcePath = sourceRoot.canonicalFile.toPath()
        Files.walk(sourcePath).use { stream ->
            stream.forEach { path ->
                if (path == sourcePath) return@forEach
                val relative = sourcePath.relativize(path).toString().replace('\\', '/')
                if (excludedRelativePaths.any { relative == it || relative.startsWith("$it/") }) return@forEach
                if (relative.endsWith(ASTUB_SUFFIX)) return@forEach
                if (Files.isSymbolicLink(path)) return@forEach
                if (relative.split('/').any { it in setOf(".gradle", "build", "target", "out", ".git") }) return@forEach
                val target = destinationRoot.toPath().resolve(relative)
                if (path.isDirectory()) Files.createDirectories(target)
                else if (path.isRegularFile()) {
                    Files.createDirectories(target.parent)
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                }
            }
        }
    }

    fun makeGradleWrapperExecutable(root: File) {
        listOf(root.resolve("gradlew")).forEach { wrapper ->
            if (wrapper.isFile) wrapper.setExecutable(true)
        }
    }

    /**
     * Matches a relative path against directory-anchored test roots
     * ([SourceRoots.isTestDir]). Single-segment roots are anchored at the
     * repository root, so CMSX production helpers nested under a `test`-named
     * segment are not mistaken for tests; multi-segment roots preserve the
     * legacy multi-module `module/src/test` behavior.
     */
    private fun isUnderTestRoots(relative: String, testRoots: List<String>): Boolean =
        SourceRoots.isTestDir(relative.replace('\\', '/'), testRoots)

    fun makeTestsReadOnly(
        root: File,
        testRoots: List<String> = SourceRoots.DEFAULT_TEST_ROOTS
    ) {
        val testDirs = mutableListOf<File>()
        root.walkTopDown().forEach { file ->
            if (!file.isDirectory) return@forEach
            val relative = file.relativeTo(root).invariantSeparatorsPath
            if (relative.isEmpty()) return@forEach
            if (isUnderTestRoots(relative, testRoots)) testDirs += file
        }
        testDirs.forEach { dir ->
            dir.walkBottomUp().forEach { f ->
                if (f.isFile) f.setWritable(false, false)
                if (f.isDirectory) f.setWritable(false, false)
            }
        }
    }

    fun readText(file: File): String = file.readText()

    fun writeText(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }
}

fun Path.hasName(name: String): Boolean = fileName?.toString() == name
