package pipeline.runners

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import mu.KotlinLogging
import org.w3c.dom.Element
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.ports.BuildResult
import pipeline.ports.BuildRunner
import pipeline.ports.CheckerDiagnostic
import pipeline.ports.CheckerResult
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.Fqcn
import pipeline.stages.GuardrailsMode
import pipeline.stages.TestCoordinate
import pipeline.ports.ExecSpec
import pipeline.ports.ExecutionBackend
import pipeline.ports.Mount
import pipeline.util.Git

/**
 * Executes `./gradlew` in the target worktree. Checker runs use a dedicated
 * `checkerPass` task injected via `--init-script`; the processor is never
 * attached to normal `compileJava`/`test` passes.
 */
class GradleBuildRunner(
    private val config: ProjectConfig,
    private val build: BuildSection,
    private val sourceCompatibility: String,
    private val targetCompatibility: String,
    private val concurrency: Semaphore = Semaphore(2),
    /**
     * Arguments added to every invocation. Preflight passes
     * `-Porg.gradle.java.installations.auto-download=false` so a missing
     * toolchain fails instead of being downloaded into the Gradle home.
     */
    private val extraGradleArgs: List<String> = emptyList(),
    /** Where Gradle runs: on the host, or in a build container (plan section 3.1). */
    private val backend: ExecutionBackend = LocalBackend()
) : BuildRunner, pipeline.ports.GradleTaskRunner {

    init {
        // Fail at construction, before any run starts, on a JDK the image lacks.
        (backend as? DockerBackend)?.image?.jdkHome(build.runtimeJdk)
    }

    override suspend fun runTasks(
        worktreeDir: File,
        tasks: List<String>,
        checker: CheckerConfig?,
        extraInitScripts: List<File>,
        extraEnv: Map<String, String>,
        writableDirs: List<File>
    ): BuildResult {
        val env = baseEnv().toMutableMap()
        val args = mutableListOf(build.wrapperExecutable)
        args += tasks
        args += listOf("--console=plain", "--stacktrace", "--no-watch-fs")
        extraInitScripts.forEach { args += listOf("--init-script", it.absolutePath) }
        if (checker != null) addCheckerInit(worktreeDir, checker, emptyList(), args, env)
        env.putAll(extraEnv)
        val result = runGradle(worktreeDir, args, env, writableDirs)
        return BuildResult(
            success = result.exitCode == 0 && !result.timedOut,
            exitCode = result.exitCode,
            output = result.output,
            timedOut = result.timedOut
        )
    }

    private val logger = KotlinLogging.logger {}

    override suspend fun compile(
        worktreeDir: File,
        checker: CheckerConfig?,
        extraClasspath: List<File>
    ): BuildResult {
        val env = baseEnv().toMutableMap()
        val args = mutableListOf(
            build.wrapperExecutable,
            prefixed(build.compileTask),
            "--console=plain", "--stacktrace", "--no-watch-fs"
        )
        if (checker != null) addCheckerInit(worktreeDir, checker, extraClasspath, args, env)
        val result = runGradle(worktreeDir, args, env)
        return BuildResult(
            success = result.exitCode == 0 && !result.timedOut,
            exitCode = result.exitCode,
            output = result.output,
            timedOut = result.timedOut
        )
    }

    override suspend fun compileTests(worktreeDir: File, checker: CheckerConfig?): BuildResult {
        val env = baseEnv().toMutableMap()
        val args = mutableListOf(
            build.wrapperExecutable,
            prefixed(build.testCompileTask),
            "--console=plain", "--stacktrace", "--no-watch-fs"
        )
        if (checker != null) addCheckerInit(worktreeDir, checker, emptyList(), args, env)
        val result = runGradle(worktreeDir, args, env)
        return BuildResult(
            success = result.exitCode == 0 && !result.timedOut,
            exitCode = result.exitCode,
            output = result.output,
            timedOut = result.timedOut
        )
    }

    override suspend fun runTests(
        worktreeDir: File,
        testFilter: TestCoordinate?,
        checker: CheckerConfig?,
        extraClasspath: List<File>
    ): TestRunResult {
        val env = baseEnv().toMutableMap()
        val cleanTask = "clean" + build.testTask.replaceFirstChar { it.uppercaseChar() }
        val args = mutableListOf(
            build.wrapperExecutable,
            prefixed(cleanTask),
            prefixed(build.testTask),
            "--console=plain", "--stacktrace", "--no-watch-fs"
        )
        if (testFilter != null) {
            args += "--tests"
            args += testFilter.gradleFilter
        } else {
            env.putAll(excludedTestsEnv(build.excludedTests))
        }
        // Test execution must never restore FROM-CACHE (see
        // buildcache-guard.init.gradle); compile tasks feeding it still can.
        args += listOf("--init-script", renderGuardInitScript(worktreeDir).absolutePath)
        if (checker != null) addCheckerInit(worktreeDir, checker, extraClasspath, args, env)
        val result = runGradle(worktreeDir, args, env)
        val output = result.output
        val xmlFiles = findTestXml(worktreeDir)
        val outcomes = xmlFiles.flatMap { parseTestXml(it) }
        val testsFound = outcomes.size
        val compileFailed = isTestCompileFailure(result.exitCode, xmlFiles.isEmpty(), output)
        return TestRunResult(
            success = result.exitCode == 0 && !result.timedOut && xmlFiles.isNotEmpty(),
            exitCode = result.exitCode,
            outcomes = outcomes,
            xmlPaths = xmlFiles,
            compileFailed = compileFailed,
            testsFound = testsFound,
            output = output,
            timedOut = result.timedOut
        )
    }

    override suspend fun runChecker(
        worktreeDir: File,
        checkerHome: File,
        customQualsJar: File,
        processor: String,
        quals: List<Fqcn>,
        checkerCategory: CheckerCategory,
        guardrailsMode: GuardrailsMode
    ): CheckerResult {
        val script = renderInitScript(worktreeDir)
        val env = baseEnv().toMutableMap()
        // checkerHome is recorded for provenance; the init script resolves the
        // framework jars from CHECKERFRAMEWORK_HOME.
        env.putAll(
            checkerEnv(
                processor = processor,
                quals = quals,
                checkerCategory = checkerCategory,
                guardrailsMode = guardrailsMode,
                customQualsJar = customQualsJar,
                extraClasspath = emptyList(),
                checkerHome = checkerHome
            )
        )
        val args = listOf(
            build.wrapperExecutable,
            prefixed(build.checkerTask),
            "--init-script", script.absolutePath,
            "--console=plain", "--stacktrace", "--no-watch-fs"
        )
        val result = runGradle(worktreeDir, args, env)
        val output = result.output
        val logDir = worktreeDir.absoluteFile.parentFile?.resolve(".pipeline-logs") ?: worktreeDir.resolve(".pipeline-logs")
        logDir.mkdirs()
        val diagnosticsLog = File(logDir, "checker-${System.currentTimeMillis()}.log")
        runCatching { diagnosticsLog.writeText(output) }

        val diagnostics = parseCheckerDiagnostics(output, worktreeDir)
        val errorCount = diagnostics.count { it.severity == "error" }
        val warningCount = diagnostics.count { it.severity == "warning" }
        val hasBracketCategory = diagnostics.any { it.errorCategory.isNotBlank() }
        val checkerTaskRan = outputMentionsCheckerTask(output, build.checkerTask)
        val simpleName = processor.substringAfterLast('.')
        val outputMentionsProcessor = output.contains(simpleName) || output.contains("Checker Framework")
        val checkerInvoked = hasBracketCategory || checkerTaskRan || outputMentionsProcessor
        // A crashed checker (e.g. a malformed qualifier hierarchy) prints no
        // file diagnostics, so without this it would look like a clean run with
        // zero errors.
        val crashed = outputShowsCheckerCrash(output)
        // Non-zero exit is expected when the checker reports type errors: the
        // wrapper task throws after replaying diagnostics. Anything else with a
        // non-zero exit (Gradle configuration/init failure, missing task, crash
        // before javac, or the wrapper failing without parseable checker
        // diagnostics) did not complete and must not look like a clean run.
        val checkerReportedErrors = result.exitCode != 0 &&
            output.contains(CHECKER_WRAPPER_FAILURE_PREFIX) &&
            diagnostics.isNotEmpty() && errorCount > 0
        val completed = !result.timedOut && checkerInvoked && !crashed &&
            (result.exitCode == 0 || checkerReportedErrors)
        return CheckerResult(
            success = completed,
            exitCode = result.exitCode,
            checkerInvoked = checkerInvoked,
            errorCount = errorCount,
            warningCount = warningCount,
            diagnostics = diagnostics,
            diagnosticsLog = diagnosticsLog,
            timedOut = result.timedOut
        )
    }

    // --- Helpers ---------------------------------------------------------

    private fun prefixed(task: String): String = qualifiedTask(build, task)

    /**
     * Injects the init script for a compile/test invocation. The env carries the
     * synthesized lattice, not a static config value: the init script registers
     * `checkerPass` in every such build, and plugins that eagerly realize all
     * `JavaCompile` tasks (JavaCC's `JavaToJavaccDependencyAction`) configure it
     * even when only `compileJava` or `test` was requested.
     */
    private fun addCheckerInit(
        worktreeDir: File,
        checker: CheckerConfig,
        extraClasspath: List<File>,
        args: MutableList<String>,
        env: MutableMap<String, String>,
        astubs: List<File> = emptyList()
    ) {
        val script = renderInitScript(worktreeDir)
        args += listOf("--init-script", script.absolutePath)
        env.putAll(
            checkerEnv(
                processor = checker.processor,
                quals = checker.qualifierClassNames,
                checkerCategory = checker.checkerCategory,
                guardrailsMode = config.guardrails.mode,
                customQualsJar = checker.customQualsJar,
                extraClasspath = extraClasspath,
                astubs = astubs
            )
        )
    }

    /**
     * The JDK and Gradle home. On the host they come from the configuration or
     * the inherited environment; in a container they come from the image, and
     * the host paths in `environment.*` are ignored (plan section 3.2).
     */
    private fun baseEnv(): Map<String, String> = when (val b = backend) {
        is DockerBackend -> mapOf(
            "JAVA_HOME" to b.image.jdkHome(build.runtimeJdk),
            "GRADLE_USER_HOME" to b.image.gradleHome,
            "HOME" to b.image.home,
        )
        else -> buildMap {
            if (config.environment.javaHome.isNotBlank()) put("JAVA_HOME", config.environment.javaHome)
            if (config.environment.gradleUserHome.isNotBlank()) put("GRADLE_USER_HOME", config.environment.gradleUserHome)
        }
    }

    /** Internal so tests can assert the exact harness env, including astub plumbing. */
    internal fun checkerEnv(
        processor: String,
        quals: List<Fqcn>,
        checkerCategory: CheckerCategory,
        guardrailsMode: GuardrailsMode,
        customQualsJar: File,
        extraClasspath: List<File>,
        checkerHome: File? = null,
        astubs: List<File> = emptyList()
    ): Map<String, String> {
        val categoryId = when (checkerCategory) {
            CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY -> "custom_qualifier_hierarchy"
            CheckerCategory.BUILTIN_CHECKER -> "builtin_checker"
        }
        return buildMap {
            put("CHECKERFRAMEWORK_HOME", (checkerHome ?: File(config.environment.checkerFrameworkHome)).absolutePath)
            put("CUSTOM_QUAL_JAR_PATH", customQualsJar.absolutePath)
            put("CF_PROCESSOR", processor)
            put("CF_AQUALS", quals.joinToString(",") { it.value })
            put("CF_CHECKER_CATEGORY", categoryId)
            put("CF_SOURCE_COMPATIBILITY", sourceCompatibility)
            put("CF_TARGET_COMPATIBILITY", targetCompatibility)
            put("GUARDRAILS_MODE", guardrailsMode.name.lowercase())
            if (extraClasspath.isNotEmpty()) {
                put("CF_EXTRA_CLASSPATH", extraClasspath.joinToString(File.pathSeparator) { it.absolutePath })
            }
            if (astubs.isNotEmpty()) {
                put("CF_ASTUBS", astubs.joinToString(File.pathSeparator) { it.absolutePath })
            }
        }
    }

    /** Copies the bundled init script outside the worktree so it is never part of a diff. */
    private fun renderInitScript(worktreeDir: File): File {
        val anchor = worktreeDir.absoluteFile.parentFile ?: worktreeDir.absoluteFile
        return CheckerInitScript.writeTo(anchor.resolve(".pipeline-init"))
    }

    /** Copies the build-cache guard outside the worktree, next to the checker init script. */
    private fun renderGuardInitScript(worktreeDir: File): File {
        val anchor = worktreeDir.absoluteFile.parentFile ?: worktreeDir.absoluteFile
        return CheckerInitScript.writeGuardTo(anchor.resolve(".pipeline-init"))
    }

    private suspend fun runGradle(
        worktreeDir: File,
        args: List<String>,
        env: Map<String, String>,
        writableDirs: List<File> = emptyList()
    ): pipeline.util.ProcResult = concurrency.withPermit { withContext(Dispatchers.IO) {
        // Application/repair/verification run `git clean -fdx` before their
        // builds, which deletes the ignored stub. Re-establish it immediately
        // before every Gradle invocation (compile, test, checker) so the target
        // wrapper never walks up to the harness settings file. Best-effort: a
        // failure here must not break an otherwise unrelated build.
        runCatching {
            Git.ensureGradleSettingsIsolation(worktreeDir, File(build.wrapperExecutable).name)
        }.onFailure { logger.warn(it) { "Cannot prepare Gradle settings isolation for $worktreeDir" } }
        val timeoutSeconds = maxOf(60L, config.agent.timeoutMs / 1000L)
        val backendArgs = (backend as? DockerBackend)?.toolchainArgs.orEmpty()
        // Build cache on by default: stages run in fresh worktrees, so project-local
        // incremental state never survives, but identical compile inputs (same C-1
        // sources across ingestion/triage/repair/verification) restore FROM-CACHE
        // from the shared Gradle home instead of recompiling. Cacheability is
        // per-task: checkerPass (checker.init.gradle) and Test tasks
        // (buildcache-guard.init.gradle) are cacheIf=false, so diagnostics and
        // test execution are never restored. A caller that already chose a cache
        // flag (preflight passes --no-build-cache via extraGradleArgs) wins, so
        // the two flags never appear together.
        val cacheArgs = if ("--no-build-cache" in extraGradleArgs || "--build-cache" in extraGradleArgs ||
            "--no-build-cache" in args || "--build-cache" in args
        ) emptyList() else listOf("--build-cache")
        // Ephemeral Docker containers cannot reuse daemons across container
        // namespaces and would otherwise contend on /gradle-home/daemon and
        // journal locks; host builds still reuse a short-lived daemon.
        val daemonArg = if (backend is DockerBackend) "--no-daemon" else "-Dorg.gradle.daemon.idletimeout=180000"
        val fullCommand = args + cacheArgs + daemonArg + extraGradleArgs + backendArgs
        if (backend is DockerBackend) {
            val mapped = buildDockerExecSpec(worktreeDir, fullCommand, env, writableDirs)
            val raw = backend.run(mapped.spec, timeoutSeconds)
            raw.copy(
                stdout = remapContainerPaths(raw.stdout, mapped.containerToHost),
                stderr = remapContainerPaths(raw.stderr, mapped.containerToHost),
            )
        } else {
            val spec = ExecSpec(
                command = fullCommand,
                cwd = worktreeDir.absoluteFile,
                environment = env,
                mounts = buildMounts(worktreeDir, args, env, writableDirs),
            )
            backend.run(spec, timeoutSeconds)
        }
    } }
}

internal const val DOCKER_BUILD_WORKSPACE = "/workspace"
internal const val DOCKER_BUILD_HARNESS_ROOT = "/lltas-harness"

/** Environment variables that name harness files a build reads (single paths). */
private val HARNESS_PATH_VARIABLES = listOf("CHECKERFRAMEWORK_HOME", "CUSTOM_QUAL_JAR_PATH")

internal data class DockerBuildSpec(
    val spec: ExecSpec,
    val containerToHost: List<Pair<String, String>>,
)

/**
 * Translates a Gradle invocation into space-free container paths for Docker
 * builds: [worktreeDir] is mounted at [DOCKER_BUILD_WORKSPACE] (with `--workdir`
 * set to it), `--init-script` and harness path variables are mounted under
 * [DOCKER_BUILD_HARNESS_ROOT], and `Git.externalGitDirs(worktreeDir)` stay at
 * their original paths so the worktree's `.git` `gitdir:` pointer resolves.
 */
internal fun buildDockerExecSpec(
    worktreeDir: File,
    command: List<String>,
    env: Map<String, String>,
    writableDirs: List<File> = emptyList(),
): DockerBuildSpec {
    val hostWorktreeFile = worktreeDir.absoluteFile
    val hostWorktreePath = hostWorktreeFile.toPath().normalize()
    val canonicalWorktreePath = runCatching { worktreeDir.canonicalFile.toPath() }.getOrNull()

    val mounts = mutableListOf<Mount>()
    mounts += Mount(hostWorktreePath.toFile(), readOnly = false, target = DOCKER_BUILD_WORKSPACE)
    Git.externalGitDirs(worktreeDir).forEach { mounts += Mount(it, readOnly = true) }

    val roMounts = linkedMapOf<java.nio.file.Path, String>()
    val rwMounts = linkedMapOf<java.nio.file.Path, String>()
    val usedTargets = mutableSetOf(DOCKER_BUILD_WORKSPACE)
    val containerToHost = mutableListOf(DOCKER_BUILD_WORKSPACE to worktreeDir.absolutePath)

    fun uniqueTarget(base: String): String {
        if (usedTargets.add(base)) return base
        var suffix = 2
        while (!usedTargets.add("$base-$suffix")) suffix++
        return "$base-$suffix"
    }

    fun mountReadOnly(hostFile: File, subdir: String, preserveName: Boolean): String {
        val abs = hostFile.absoluteFile
        val norm = abs.toPath().normalize()
        roMounts[norm]?.let { return it }
        val candidate = if (preserveName) {
            "$DOCKER_BUILD_HARNESS_ROOT/$subdir/${sanitizeContainerSegment(norm.fileName?.toString().orEmpty())}"
        } else {
            "$DOCKER_BUILD_HARNESS_ROOT/$subdir"
        }
        val target = uniqueTarget(candidate)
        roMounts[norm] = target
        mounts += Mount(norm.toFile(), readOnly = true, target = target)
        containerToHost += target to abs.path
        return target
    }

    var writableIdx = 0
    writableDirs.forEach { dir ->
        val abs = dir.absoluteFile
        val norm = abs.toPath().normalize()
        if (norm == hostWorktreePath) return@forEach
        if (norm !in rwMounts) {
            val target = uniqueTarget("$DOCKER_BUILD_HARNESS_ROOT/writable-${writableIdx++}")
            rwMounts[norm] = target
            mounts += Mount(norm.toFile(), readOnly = false, target = target)
            containerToHost += target to abs.path
        }
    }

    var initIdx = 0
    val rewrittenCommand = mutableListOf<String>()
    var i = 0
    while (i < command.size) {
        val arg = command[i]
        when {
            arg == "--init-script" && i + 1 < command.size -> {
                val rawPath = command[i + 1]
                rewrittenCommand += arg
                rewrittenCommand += if (rawPath.isNotBlank()) {
                    mountReadOnly(File(rawPath), "init-${initIdx++}", preserveName = true)
                } else {
                    rawPath
                }
                i += 2
            }
            arg.startsWith("--init-script=") -> {
                val rawPath = arg.removePrefix("--init-script=")
                val mapped = if (rawPath.isNotBlank()) {
                    mountReadOnly(File(rawPath), "init-${initIdx++}", preserveName = true)
                } else {
                    rawPath
                }
                rewrittenCommand += "--init-script=$mapped"
                i += 1
            }
            else -> {
                rewrittenCommand += arg
                i += 1
            }
        }
    }

    val hostToContainerPrefixes: List<Pair<java.nio.file.Path, String>> = buildList {
        rwMounts.forEach { (hostPath, target) -> add(hostPath to target) }
        add(hostWorktreePath to DOCKER_BUILD_WORKSPACE)
        if (canonicalWorktreePath != null && canonicalWorktreePath != hostWorktreePath) {
            add(canonicalWorktreePath to DOCKER_BUILD_WORKSPACE)
        }
    }.sortedByDescending { it.first.toString().length }

    fun rewriteHostPathIfMapped(value: String): String {
        if (!value.startsWith("/")) return value
        val norm = runCatching { File(value).toPath().normalize() }.getOrNull() ?: return value
        val (prefix, containerPrefix) = hostToContainerPrefixes.firstOrNull { (prefix, _) ->
            norm.startsWith(prefix)
        } ?: return value
        val rel = prefix.relativize(norm).toString().replace('\\', '/')
        return if (rel.isEmpty()) containerPrefix else "$containerPrefix/$rel"
    }

    var cpIdx = 0
    var stubIdx = 0
    val rewrittenEnv = linkedMapOf<String, String>()
    env.forEach { (key, value) ->
        rewrittenEnv[key] = when (key) {
            "CHECKERFRAMEWORK_HOME" ->
                if (value.isBlank()) value else mountReadOnly(File(value), "checker-framework", preserveName = false)
            "CUSTOM_QUAL_JAR_PATH" ->
                if (value.isBlank()) value else mountReadOnly(File(value), "quals", preserveName = true)
            "CF_EXTRA_CLASSPATH" ->
                value.split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .joinToString(File.pathSeparator) { entry ->
                        mountReadOnly(File(entry), "classpath-${cpIdx++}", preserveName = true)
                    }
            "CF_ASTUBS" ->
                value.split(File.pathSeparator)
                    .filter { it.isNotBlank() }
                    .joinToString(File.pathSeparator) { entry ->
                        mountReadOnly(File(entry), "astubs-${stubIdx++}", preserveName = true)
                    }
            else -> rewriteHostPathIfMapped(value)
        }
    }

    val spec = ExecSpec(
        command = rewrittenCommand,
        cwd = hostWorktreeFile,
        environment = rewrittenEnv,
        mounts = mounts,
        container = pipeline.ports.ContainerOptions(workdir = DOCKER_BUILD_WORKSPACE),
    )
    return DockerBuildSpec(spec = spec, containerToHost = containerToHost)
}

private fun sanitizeContainerSegment(name: String): String {
    val cleaned = name.map { ch ->
        if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_'
    }.joinToString("").trim('.')
    return cleaned.ifEmpty { "item" }
}

private fun isPathTokenChar(ch: Char): Boolean =
    ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.'

private fun isContainerPathBoundary(text: String, start: Int, end: Int): Boolean {
    if (start > 0) {
        val prev = text[start - 1]
        if (isPathTokenChar(prev)) return false
        // Reject `/foo/workspace` (nested dir), but allow `file:///workspace`.
        if (prev == '/' && !(start >= 2 && text[start - 2] == '/')) return false
    }
    if (end < text.length) {
        val next = text[end]
        if (next != '/' && isPathTokenChar(next)) return false
    }
    return true
}

/**
 * Rewrites container path prefixes (such as `/workspace/...` and
 * `/lltas-harness/...`) in tool output back to their host paths so diagnostic
 * normalization, relative-path resolution, and logs behave identically to local
 * builds.
 */
internal fun remapContainerPaths(text: String, containerToHost: List<Pair<String, String>>): String {
    if (text.isEmpty() || containerToHost.isEmpty()) return text
    val sorted = containerToHost.sortedByDescending { it.first.length }
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val slash = text.indexOf('/', i)
        if (slash < 0) {
            out.append(text, i, text.length)
            break
        }
        out.append(text, i, slash)
        val match = sorted.firstOrNull { (prefix, _) ->
            text.startsWith(prefix, startIndex = slash) && isContainerPathBoundary(text, slash, slash + prefix.length)
        }
        if (match != null) {
            out.append(match.second)
            i = slash + match.first.length
        } else {
            out.append('/')
            i = slash + 1
        }
    }
    return out.toString()
}

/**
 * What a build container sees (plan section 3.2): the worktree, writable; the
 * Git directories its `.git` file points to, read-only, so build scripts that
 * call `git` work; and each harness file at its own path, read-only: the init
 * scripts passed on the command line, the Checker Framework, the qualifier jar,
 * `CF_EXTRA_CLASSPATH` entries, and `CF_ASTUBS` boundary stubs. [writableDirs]
 * are output directories a
 * caller asked for. Nothing else of the host, in particular not the project
 * root, `data/`, `.cache/` as a whole, or `.env`.
 */
internal fun buildMounts(
    worktreeDir: File,
    args: List<String>,
    env: Map<String, String>,
    writableDirs: List<File> = emptyList()
): List<Mount> = buildList {
    add(Mount(worktreeDir.absoluteFile, readOnly = false))
    Git.externalGitDirs(worktreeDir).forEach { add(Mount(it, readOnly = true)) }
    // Mount defaults to readOnly=true, but spell it out on every harness file:
    // a future change to that default must not silently make a harness input
    // writable from inside the build container.
    args.zipWithNext().filter { it.first == "--init-script" }
        .forEach { add(Mount(File(it.second).absoluteFile, readOnly = true)) }
    HARNESS_PATH_VARIABLES.mapNotNull { env[it] }.filter { it.isNotBlank() }
        .forEach { add(Mount(File(it).absoluteFile, readOnly = true)) }
    env["CF_EXTRA_CLASSPATH"]?.split(File.pathSeparator)?.filter { it.isNotBlank() }
        ?.forEach { add(Mount(File(it).absoluteFile, readOnly = true)) }
    env["CF_ASTUBS"]?.split(File.pathSeparator)?.filter { it.isNotBlank() }
        ?.forEach { add(Mount(File(it).absoluteFile, readOnly = true)) }
    writableDirs.forEach { add(Mount(it.absoluteFile, readOnly = false)) }
}

internal fun excludedTestsEnv(excludedTests: List<String>): Map<String, String> {
    val patterns = excludedTests
        .map { it.trim().replace('#', '.') }
        .filter { it.isNotEmpty() }
    return if (patterns.isEmpty()) emptyMap() else mapOf("LLTAS_EXCLUDED_TESTS" to patterns.joinToString("\n"))
}

private const val CHECKER_WRAPPER_FAILURE_PREFIX = "checkerPass failed with exit code"

/**
 * True when Gradle's plain-console output shows the requested checker task
 * itself ran. Match the whole task name in a task line, not a substring: a
 * dependency such as `checkerPassCached` must not make a failed `checkerPass`
 * look invoked.
 */
internal fun outputMentionsCheckerTask(output: String, checkerTask: String): Boolean {
    val taskName = checkerTask.substringAfterLast(':')
    return output.lineSequence().any { rawLine ->
        val line = rawLine.trim()
        if (!line.startsWith("> Task ")) return@any false
        val descriptor = line.removePrefix("> Task ").trim()
        val path = descriptor.substringBefore(' ').trim()
        path.substringAfterLast(':') == taskName
    }
}

private val checkerCrashPattern =
    Regex("""TypeSystemError|BugInCF|The Checker Framework crashed|\bUserError\b|directSuperMap""")

/** True when the Checker Framework itself failed, as opposed to reporting type errors. */
internal fun outputShowsCheckerCrash(output: String): Boolean = checkerCrashPattern.containsMatchIn(output)

/**
 * True when a failed test invocation failed because the sources did not compile.
 *
 * Explicit compile-failure markers always win: a failed compile stops the test
 * task before it can run. Without them, missing JUnit XML usually means the
 * build broke before any test ran, except when Gradle reports that the
 * `--tests` filter matched nothing (for example a coordinate naming an
 * abstract class). That is a no-tests-found outcome, which callers detect from
 * `testsFound == 0`; calling it a compile failure would mislabel the discard.
 */
internal fun isTestCompileFailure(exitCode: Int, noXml: Boolean, output: String): Boolean {
    if (exitCode == 0) return false
    val mentionsCompileFailure = output.contains("compileTestJava FAILED") ||
        output.contains("Compilation failed") ||
        output.contains("cannot find symbol")
    if (mentionsCompileFailure) return true
    if (output.contains("No tests found for given includes")) return false
    return noXml
}

internal fun findTestXml(worktreeDir: File): List<File> =
    worktreeDir.walkTopDown()
        .filter { it.isFile && it.extension == "xml" && it.absolutePath.contains("test-results") }
        .sortedBy { it.absolutePath }
        .toList()

internal fun parseTestXml(file: File): List<TestOutcome> {
    val outcomes = mutableListOf<TestOutcome>()
    val doc = runCatching {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.newDocumentBuilder().parse(file)
    }.getOrNull() ?: return emptyList()
    val cases = doc.getElementsByTagName("testcase")
    for (i in 0 until cases.length) {
        val node = cases.item(i) as? Element ?: continue
        val suiteName = (node.parentNode as? Element)?.getAttribute("name").orEmpty()
        val className = node.getAttribute("classname").ifEmpty { suiteName }
        val method = node.getAttribute("name")
        if (className.isBlank() || method.isBlank()) continue
        val fqcn = runCatching { Fqcn(className) }.getOrNull() ?: continue
        val timeMs = node.getAttribute("time").toDoubleOrNull()?.let { (it * 1000).toLong() } ?: 0L
        var status = TestStatus.PASSED
        var failureMessage: String? = null
        var failureType: String? = null
        val children = node.childNodes
        for (j in 0 until children.length) {
            val child = children.item(j) as? Element ?: continue
            when (child.tagName) {
                "failure" -> {
                    status = TestStatus.FAILED
                    failureMessage = child.getAttribute("message").ifEmpty { child.textContent.trim() }
                    failureType = child.getAttribute("type").ifEmpty { null }
                }
                "error" -> {
                    status = TestStatus.ERROR
                    failureMessage = child.getAttribute("message").ifEmpty { child.textContent.trim() }
                    failureType = child.getAttribute("type").ifEmpty { null }
                }
                "skipped" -> status = TestStatus.SKIPPED
            }
        }
        outcomes.add(
            TestOutcome(
                testClass = fqcn,
                testMethod = method,
                status = status,
                durationMs = timeMs,
                failureMessage = failureMessage?.take(4000),
                failureType = failureType?.take(400)
            )
        )
    }
    return outcomes
}

private val checkerLinePattern =
    Regex("""^(.+\.java):(\d+):\s*(error|warning):\s*(?:\[([^\]]+)\]\s*)?(.*)$""")

/**
 * Parses Checker diagnostics into a worktree-relative form.
 *
 * [worktreeRoot] is optional so callers that only inspect an already-normalized
 * log keep working, but checker runs must pass it: the same diagnostic is
 * otherwise spelled with a different absolute path in every stage worktree,
 * which silently defeats the C-1 baseline subtraction.
 */
internal fun parseCheckerDiagnostics(output: String, worktreeRoot: File? = null): List<CheckerDiagnostic> {
    val diagnostics = mutableListOf<CheckerDiagnostic>()
    output.lineSequence().forEach { rawLine ->
        val line = rawLine.trim()
        val match = checkerLinePattern.matchEntire(line) ?: return@forEach
        val (path, row, severity, category, message) = match.destructured
        diagnostics.add(
            CheckerDiagnostic(
                filePath = worktreeRelative(path, worktreeRoot),
                lineNumber = row.toIntOrNull() ?: 0,
                columnNumber = null,
                severity = severity,
                errorCategory = category,
                message = message.trim()
            )
        )
    }
    // Gradle echoes failing diagnostics in the task summary and again in the
    // build failure section; count each unique diagnostic once.
    return diagnostics.distinctBy {
        listOf(it.filePath, it.lineNumber, it.severity, it.errorCategory, it.message)
    }
}

/**
 * Rewrites an absolute checker path relative to [root]. Relative paths and
 * paths outside the root are left untouched; a mis-normalized path is worse
 * than an absolute one because it would compare equal across unrelated files.
 */
private fun worktreeRelative(path: String, root: File?): String {
    if (root == null) return path
    val file = runCatching { File(path) }.getOrNull() ?: return path
    if (!file.isAbsolute) return path
    return runCatching {
        val relative = file.canonicalFile.relativeTo(root.canonicalFile).invariantSeparatorsPath
        // A path outside the worktree must not collide with a real relative
        // path after normalization; keep its absolute form instead.
        if (relative == ".." || relative.startsWith("../")) path else relative
    }.getOrDefault(path)
}
