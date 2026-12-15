package pipeline.runners

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import pipeline.config.BuildSection
import pipeline.config.ProjectConfig
import pipeline.ports.ExecSpec
import pipeline.ports.Mount
import pipeline.stages.CheckerCategory
import pipeline.stages.CheckerConfig
import pipeline.stages.Fqcn
import pipeline.stages.GuardrailsMode
import pipeline.util.FileOps
import pipeline.util.Git

/**
 * `docker run` command construction (a pure function, Dockerization plan
 * section 5 "Testing approach") and the build runner's use of it, with a fake
 * `docker` executable that records its arguments. No Docker daemon needed.
 */
class DockerBackendTest {

    private val image = RuntimeImage(
        id = "sha256:abc",
        jdks = mapOf("8" to "/opt/java/8", "21" to "/opt/java/21", "25" to "/opt/java/25"),
        gradleHome = "/gradle-home",
        home = "/home/lltas",
    )

    private fun tempDir(prefix: String): File = Files.createTempDirectory(prefix).toFile()

    @Test
    fun `run arguments isolate the container and pin the image by ID`() {
        val backend = DockerBackend(image, memory = "6g", cpus = 2.0, docker = "docker", owner = ContainerOwner(42, "t", "scope"))
        val args = backend.runArgs(
            ExecSpec(
                command = listOf("./gradlew", ":compileJava"),
                cwd = File("/work/tree"),
                environment = mapOf("Z_VAR" to "z", "JAVA_HOME" to "/opt/java/21"),
                mounts = listOf(Mount(File("/work/tree"), readOnly = false), Mount(File("/harness/init.gradle"))),
            ),
            name = "lltas-build-42-x",
        )
        assertEquals(listOf("docker", "run", "--rm", "--init"), args.take(4))
        assertTrue(args.containsAll(listOf("--name", "lltas-build-42-x", "--memory", "6g", "--cpus", "2.0")), "$args")
        assertTrue(args.containsAll(listOf("lltas.owner_pid=42", "lltas.owner_start=t", "lltas.owner_scope=scope")), "owner labels: $args")
        assertFalse(args.any { it.startsWith("lltas.run_id") }, "no run ID outside a run: $args")
        assertFalse("--user" in args, "the image's user, unless the host needs its own: $args")
        assertTrue("type=volume,source=lltas-gradle-home,target=/gradle-home" in args, "$args")
        assertTrue("type=bind,source=/work/tree,target=/work/tree" in args, "worktree is writable: $args")
        assertTrue("type=bind,source=/harness/init.gradle,target=/harness/init.gradle,readonly" in args, "$args")
        assertEquals("/work/tree", args[args.indexOf("--workdir") + 1])
        // Environment is explicit and sorted; nothing is inherited by name.
        val envs = args.withIndex().filter { it.value == "--env" }.map { args[it.index + 1] }
        assertEquals(listOf("JAVA_HOME=/opt/java/21", "Z_VAR=z"), envs)
        assertEquals(listOf("sha256:abc", "./gradlew", ":compileJava"), args.takeLast(3))
    }

    @Test
    fun `containers of a run carry its ID`() {
        val backend = DockerBackend(image, "6g", 2.0)
        val args = backend.runArgs(ExecSpec(listOf("true"), File("/w")), "n", runId = "run-1")
        assertEquals("--label", args[args.indexOf("lltas.run_id=run-1") - 1])
    }

    @Test
    fun `on a native Linux engine containers run as the host user, with a passwd entry and a Gradle home of their own`() {
        val user = ContainerUser.create(1234, 1235, "/home/lltas")
        val backend = DockerBackend(image, "6g", 2.0, user = user)
        val args = backend.runArgs(ExecSpec(listOf("true"), File("/w")), "n")
        assertEquals("1234:1235", args[args.indexOf("--user") + 1])
        assertTrue("type=volume,source=lltas-gradle-home-1234,target=/gradle-home" in args, "$args")
        assertTrue("type=bind,source=${user.passwd.absolutePath},target=/etc/passwd,readonly" in args, "$args")
        assertTrue("lltas:x:1234:1235::/home/lltas:/bin/bash" in user.passwd.readLines())
        assertTrue("lltas:x:1235:" in user.group.readLines())
    }

    @Test
    fun `the host user is used only on a native Linux engine, and never as root`() {
        fun ids(os: String, engine: String = "Ubuntu 24.04", security: String = "[\"name=seccomp,profile=builtin\"]", uid: Long = 1000) =
            ContainerUser.idsFor(os, engine, security, uid, 1000)
        assertEquals(null, ids("Mac OS X", engine = "Docker Desktop", uid = 501), "Docker Desktop on macOS maps ownership")
        assertEquals(1000L to 1000L, ids("Linux"))
        listOf<() -> Unit>(
            { ids("Linux", engine = "Docker Desktop") },
            { ids("Linux", security = "[\"name=rootless\"]") },
            { ids("Linux", security = "[\"name=userns\"]") },
            { ids("Linux", uid = 0) },
        ).forEach { assertFailsWith<IllegalStateException> { it() } }
    }

    @Test
    fun `only containers of dead owners on this machine are orphans`() {
        val root = tempDir("docker-orphans")
        val sleeper = ProcessBuilder("sleep", "60").start()
        try {
            val here = ContainerOwner.current()
            val alive = sleeper.pid()
            val dead = ProcessBuilder("true").start().also { it.waitFor() }.pid()
            val fake = FakeDocker(root.resolve("bin"), psOutputs = listOf(listOf(
                "c1|dead-owner|$dead|1|${here.scope}",
                "c2|live-owner|$alive|${ContainerOwner.startTokenOf(alive)}|${here.scope}",
                "c3|reused-pid|$alive|12345|${here.scope}",
                "c4|other-machine|$dead|1|ffffffffffff",
                "c5|before-scopes|$dead||",
                "c6|own|${here.pid}|${here.startToken}|${here.scope}",
            )))
            val removed = DockerBackend(image, "6g", 4.0, docker = fake.executable.path).removeOrphans()
            assertEquals(listOf("dead-owner", "reused-pid"), removed)
            assertEquals(listOf(listOf("rm", "-f", "c1", "c3")), fake.calls().filter { it.first() == "rm" })
        } finally {
            sleeper.destroyForcibly()
            FileOps.deleteRecursively(root)
        }
    }

    /** Ctrl+C kills containers too; their exit must not be recorded as a build result. */
    @Test
    fun `after shutdown a killed build never returns and no new container starts`() {
        val root = tempDir("docker-shutdown")
        try {
            val fake = FakeDocker(root.resolve("bin"), runSeconds = 30)
            val backend = DockerBackend(image, "6g", 4.0, docker = fake.executable.path)
            val returned = java.util.concurrent.atomic.AtomicInteger()
            fun build() = Thread {
                runCatching { backend.run(ExecSpec(listOf("./gradlew"), root), timeoutSeconds = 60) }
                returned.incrementAndGet()
            }.apply { isDaemon = true; start() }
            val running = build()
            val deadline = System.nanoTime() + 10_000_000_000L
            while (fake.calls().none { it.first() == "run" } && System.nanoTime() < deadline) Thread.sleep(20)

            backend.shutdown()

            val late = build()
            running.join(1_500); late.join(500)
            assertEquals(0, returned.get(), "a thread whose container was killed at shutdown must not continue")
            assertEquals(1, fake.calls().count { it.first() == "run" }, "no container starts after shutdown: ${fake.calls()}")
            val filter = fake.calls().first { it.first() == "ps" }
            assertTrue("label=lltas.owner_scope=${ContainerOwner.current().scope}" in filter, "only this process's containers: $filter")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /** `docker run` was cut off between asking the daemon to create the container and starting it. */
    @Test
    fun `shutdown also removes a container that appears after the first listing`() {
        val root = tempDir("docker-late")
        try {
            val fake = FakeDocker(root.resolve("bin"), psOutputs = listOf(listOf(), listOf("late"), listOf()))
            DockerBackend(image, "6g", 4.0, docker = fake.executable.path).shutdown()
            assertEquals(listOf(listOf("rm", "-f", "late")), fake.calls().filter { it.first() == "rm" })
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `mounts are normalized, merged, and nested duplicates dropped`() {
        val mounts = DockerBackend.normalizeMounts(
            listOf(
                Mount(File("/a/b/../b"), readOnly = true),
                Mount(File("/a/b"), readOnly = false),
                Mount(File("/a/b/c.jar"), readOnly = false),
                Mount(File("/a/b/ro.jar"), readOnly = true),
                Mount(File("/m/repo.git"), readOnly = true),
                Mount(File("/m/repo.git/worktrees/x"), readOnly = true),
            )
        )
        assertEquals(
            listOf(
                Mount(File("/a/b"), readOnly = false),
                Mount(File("/a/b/ro.jar"), readOnly = true),
                Mount(File("/m/repo.git"), readOnly = true),
            ),
            mounts,
        )
    }

    @Test
    fun `mount fields with commas are quoted the way docker parses them`() {
        assertEquals(
            "type=bind,\"source=/x,y\",\"target=/x,y\",readonly",
            DockerBackend.bindMountSpec(Mount(File("/x,y"))),
        )
    }

    @Test
    fun `image labels describe the JDKs and an unknown runtime JDK fails`() {
        val parsed = RuntimeImage.parseInspect("sha256:1|8,21|/opt/java/|/gradle-home|/home/lltas|2.3.2\n")
        assertEquals(mapOf("8" to "/opt/java/8", "21" to "/opt/java/21"), parsed.jdks)
        assertEquals("/opt/java/21", parsed.jdkHome("21"))
        assertEquals("2.3.2", parsed.opencodeVersion)
        assertFailsWith<IllegalArgumentException> { parsed.jdkHome("17") }
        assertFailsWith<IllegalStateException> { RuntimeImage.parseInspect("sha256:1|<no value>|/opt/java|/g|/h|2.3.2") }
        // A build-only image (Phase 1) still parses; agent containers refuse it at startup.
        assertEquals(null, RuntimeImage.parseInspect("sha256:1|21|/opt/java|/g|/h|<no value>").opencodeVersion)
    }

    @Test
    fun `container options select network, workdir, memory, a read-only Gradle home, and fixed targets`() {
        val backend = DockerBackend(image, memory = "6g", cpus = 2.0, docker = "docker", owner = ContainerOwner(42, "t", "scope"))
        val args = backend.runArgs(
            ExecSpec(
                command = listOf("opencode", "run"),
                cwd = File("/scratch/run_1/repair_1"),
                mounts = listOf(
                    Mount(File("/scratch/run_1/repair_1"), readOnly = false, target = "/workspace"),
                    Mount(File("/scratch/run_1/.pipeline-init"), readOnly = true, target = "/harness"),
                ),
                kind = "agent",
                container = pipeline.ports.ContainerOptions(
                    network = "lltas-agents", workdir = "/workspace", memory = "3g",
                    gradleHomeReadOnlyAt = "/gradle-ro", interactive = true,
                ),
            ),
            name = "lltas-agent-42-x",
        )
        assertTrue("--interactive" in args, "$args")
        assertEquals("lltas-agents", args[args.indexOf("--network") + 1])
        assertEquals("3g", args[args.indexOf("--memory") + 1])
        assertEquals("/workspace", args[args.indexOf("--workdir") + 1])
        assertTrue("type=volume,source=lltas-gradle-home,target=/gradle-ro,readonly" in args, "$args")
        assertFalse(args.any { it.endsWith("target=/gradle-home") }, "the shared Gradle home is not writable: $args")
        assertTrue("type=bind,source=/scratch/run_1/repair_1,target=/workspace" in args, "$args")
        assertTrue("type=bind,source=/scratch/run_1/.pipeline-init,target=/harness,readonly" in args, "$args")
        assertTrue("lltas.kind=agent" in args, "$args")
    }

    @Test
    fun `memory sizes parse like docker's`() {
        assertEquals(6L * 1024 * 1024 * 1024, DockerBackend.parseMemory("6g"))
        assertEquals(512L * 1024 * 1024, DockerBackend.parseMemory("512M"))
        assertFailsWith<IllegalArgumentException> { DockerBackend.parseMemory("6 GB") }
    }

    @Test
    fun `a Gradle build in docker mode gets image paths, toolchain flags, and narrow mounts`() = runBlocking {
        val root = tempDir("docker-runner")
        try {
            val fake = FakeDocker(root.resolve("bin"))
            val worktree = root.resolve("run/worktree").apply { mkdirs() }
            val cfHome = root.resolve("vendor/cf").apply { mkdirs() }
            val jar = root.resolve("cache/bundle/custom_quals.jar").apply { parentFile.mkdirs(); writeText("jar") }
            val config = ProjectConfig().let {
                it.copy(environment = it.environment.copy(javaHome = "/host/jdk", gradleUserHome = "/host/gradle", checkerFrameworkHome = cfHome.path))
            }
            val runner = GradleBuildRunner(
                config, BuildSection(runtimeJdk = "25"), "17", "17",
                backend = DockerBackend(image, "6g", 4.0, docker = fake.executable.path, owner = ContainerOwner(7, "t", "scope")),
            )
            val checker = CheckerConfig(jar, "org.example.Checker", CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY, listOf(Fqcn("q.Top")))
            val result = runner.compile(worktree, checker)
            assertTrue(result.success, result.output)

            val args = fake.calls().single()
            val envs = args.withIndex().filter { it.value == "--env" }.map { args[it.index + 1] }.toSet()
            assertTrue("JAVA_HOME=/opt/java/25" in envs, "runtime_jdk selects the image JDK: $envs")
            assertTrue("GRADLE_USER_HOME=/gradle-home" in envs, "$envs")
            assertFalse(envs.any { it.contains("/host/") }, "host JAVA_HOME / GRADLE_USER_HOME must not reach the container: $envs")
            assertTrue("CUSTOM_QUAL_JAR_PATH=/lltas-harness/quals/custom_quals.jar" in envs, "harness jar uses container path: $envs")
            assertTrue("CHECKERFRAMEWORK_HOME=/lltas-harness/checker-framework" in envs, "CF home uses container path: $envs")
            assertEquals("/workspace", args[args.indexOf("--workdir") + 1])

            val mounts = args.withIndex().filter { it.value == "--mount" }.map { args[it.index + 1] }
            assertTrue("type=bind,source=${worktree.absolutePath},target=/workspace" in mounts, "$mounts")
            assertTrue("type=bind,source=${jar.absolutePath},target=/lltas-harness/quals/custom_quals.jar,readonly" in mounts, "$mounts")
            assertTrue("type=bind,source=${cfHome.absolutePath},target=/lltas-harness/checker-framework,readonly" in mounts, "$mounts")
            val initScript = root.resolve("run/.pipeline-init/checker.init.gradle").absolutePath
            assertTrue("type=bind,source=$initScript,target=/lltas-harness/init-0/checker.init.gradle,readonly" in mounts, "$mounts")
            assertFalse(mounts.any { it.contains("source=${root.resolve("cache").absolutePath},") }, "only the jar, not its directory: $mounts")

            val initArgIndex = args.indexOf("--init-script")
            assertTrue(initArgIndex >= 0, "expected --init-script in $args")
            assertEquals("/lltas-harness/init-0/checker.init.gradle", args[initArgIndex + 1])

            assertTrue("-Porg.gradle.java.installations.auto-download=false" in args, "$args")
            assertTrue("-Porg.gradle.java.installations.auto-detect=false" in args, "$args")
            assertTrue("-Porg.gradle.java.installations.paths=/opt/java/8,/opt/java/21,/opt/java/25" in args, "$args")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `spaces in worktree and harness paths are hidden from Gradle inside docker while external git dirs stay at host paths`() = runBlocking {
        val root = tempDir("docker-spaces").canonicalFile
        try {
            val spacedBase = root.resolve("CS 6158/project dir").apply { mkdirs() }
            val fake = FakeDocker(root.resolve("bin"))

            val seed = root.resolve("seed").apply { mkdirs(); resolve("A.java").writeText("class A {}") }
            fun git(dir: File, vararg args: String) = Git.requireOk(Git.run(dir, *args), args.joinToString(" "))
            git(seed, "init", "-q")
            git(seed, "add", ".")
            git(seed, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "c")
            val mirror = spacedBase.resolve("eval-repos/repo.git")
            git(root, "clone", "-q", "--mirror", seed.path, mirror.path)
            val worktree = spacedBase.resolve(".worktrees/run 1/repo")
            git(mirror, "worktree", "add", "-q", "--detach", worktree.path, "HEAD")

            val cfHome = spacedBase.resolve("vendor/checker framework").apply { mkdirs() }
            val jar = spacedBase.resolve("cache dir/my quals.jar").apply { parentFile.mkdirs(); writeText("jar") }
            val extraJar1 = spacedBase.resolve("extra libs/dep one.jar").apply { parentFile.mkdirs(); writeText("j1") }
            val extraJar2 = spacedBase.resolve("extra libs/dep two.jar").apply { parentFile.mkdirs(); writeText("j2") }
            val stub1 = spacedBase.resolve("stub dir/first stub.astub").apply { parentFile.mkdirs(); writeText("") }
            val stub2 = spacedBase.resolve("stub dir/second.astub").apply { parentFile.mkdirs(); writeText("") }
            val probeInit = spacedBase.resolve("preflight harness/probe.init.gradle").apply { parentFile.mkdirs(); writeText("") }
            val writableDir = probeInit.parentFile
            val reportFile = writableDir.resolve("probe-report.json")

            val config = ProjectConfig().let {
                it.copy(environment = it.environment.copy(checkerFrameworkHome = cfHome.path))
            }
            val runner = GradleBuildRunner(
                config, BuildSection(runtimeJdk = "21"), "17", "17",
                backend = DockerBackend(image, "6g", 4.0, docker = fake.executable.path, owner = ContainerOwner(8, "t", "scope")),
            )

            // Also verify buildDockerExecSpec handles CF_EXTRA_CLASSPATH and CF_ASTUBS together.
            val envWithAll = runner.checkerEnv(
                processor = "org.example.Checker",
                quals = listOf(Fqcn("q.Top")),
                checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
                guardrailsMode = GuardrailsMode.LENIENT,
                customQualsJar = jar,
                extraClasspath = listOf(extraJar1, extraJar2),
                astubs = listOf(stub1, stub2),
            ) + mapOf(
                "LLTAS_PREFLIGHT_REPORT" to reportFile.absolutePath,
                "LLTAS_PREFLIGHT_PROJECT" to ":",
            )
            val built = buildDockerExecSpec(
                worktreeDir = worktree,
                command = listOf("./gradlew", ":help", "--init-script", probeInit.absolutePath),
                env = envWithAll,
                writableDirs = listOf(writableDir),
            )
            val fullArgs = DockerBackend(image, "6g", 4.0, docker = "docker", owner = ContainerOwner(8, "t", "scope"))
                .runArgs(built.spec, "n")

            assertEquals("/workspace", fullArgs[fullArgs.indexOf("--workdir") + 1])
            val mounts = fullArgs.withIndex().filter { it.value == "--mount" }.map { fullArgs[it.index + 1] }
            assertTrue("type=bind,source=${worktree.absolutePath},target=/workspace" in mounts, "$mounts")
            assertTrue("type=bind,source=${mirror.absolutePath},target=${mirror.absolutePath},readonly" in mounts, "external git dir must stay at host path: $mounts")
            assertTrue("type=bind,source=${writableDir.absolutePath},target=/lltas-harness/writable-0" in mounts, "$mounts")
            assertTrue("type=bind,source=${probeInit.absolutePath},target=/lltas-harness/init-0/probe.init.gradle,readonly" in mounts, "$mounts")

            // Every non-git mount target must be space-free.
            val nonGitTargets = mounts.filterNot { "source=${mirror.absolutePath}," in it }
                .map { it.substringAfter("target=").substringBefore(",") }
            assertTrue(nonGitTargets.all { ' ' !in it }, "expected no spaces in container mount targets: $nonGitTargets")

            val envs = fullArgs.withIndex().filter { it.value == "--env" }.map { fullArgs[it.index + 1] }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            assertEquals("/lltas-harness/checker-framework", envs["CHECKERFRAMEWORK_HOME"])
            assertEquals("/lltas-harness/quals/my_quals.jar", envs["CUSTOM_QUAL_JAR_PATH"])
            assertEquals("/lltas-harness/classpath-0/dep_one.jar:/lltas-harness/classpath-1/dep_two.jar", envs["CF_EXTRA_CLASSPATH"])
            assertEquals("/lltas-harness/astubs-0/first_stub.astub:/lltas-harness/astubs-1/second.astub", envs["CF_ASTUBS"])
            assertEquals("/lltas-harness/writable-0/probe-report.json", envs["LLTAS_PREFLIGHT_REPORT"])
            assertEquals(":", envs["LLTAS_PREFLIGHT_PROJECT"])
            assertTrue(envs.values.none { ' ' in it }, "expected no spaces in container env values: $envs")

            // Run via GradleBuildRunner.runTasks as well to verify end-to-end Docker execution args.
            val checker = CheckerConfig(jar, "org.example.Checker", CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY, listOf(Fqcn("q.Top")))
            val taskResult = runner.runTasks(
                worktreeDir = worktree,
                tasks = listOf("help"),
                checker = checker,
                extraInitScripts = listOf(probeInit),
                extraEnv = mapOf("LLTAS_PREFLIGHT_REPORT" to reportFile.absolutePath),
                writableDirs = listOf(writableDir),
            )
            assertTrue(taskResult.success, taskResult.output)
            val runCmdArgs = fake.calls().single()
            assertEquals("/workspace", runCmdArgs[runCmdArgs.indexOf("--workdir") + 1])
            val gradleCmdStart = runCmdArgs.indexOf(image.id) + 1
            val gradleArgs = runCmdArgs.subList(gradleCmdStart, runCmdArgs.size)
            assertTrue(gradleArgs.none { ' ' in it }, "Gradle args inside container must have no spaces: $gradleArgs")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `docker build output remaps container worktree paths back to host paths for diagnostics and logs`() = runBlocking {
        val root = tempDir("docker-remap").canonicalFile
        try {
            val worktree = root.resolve("CS 6158/.worktrees/run_1/wt").apply { mkdirs() }
            val cfHome = root.resolve("CS 6158/cf").apply { mkdirs() }
            val jar = root.resolve("CS 6158/quals.jar").apply { writeText("jar") }
            val dockerStdout = listOf(
                "> Task :checkerPass FAILED",
                "/workspace/src/main/java/A.java:12: error: [argument] incompatible argument",
                "/workspace/src/main/java/workspace/B.java:5: warning: [cast] redundant cast",
                "file:///workspace/build/reports/tests/test/index.html",
                "/workspace2/unrelated/C.java:3: error: [nullness] untouched",
                "checkerPass failed with exit code 1",
            ).joinToString("\n")
            val fake = FakeDocker(root.resolve("bin"), runExit = 1, runStdout = dockerStdout)
            val config = ProjectConfig().let {
                it.copy(environment = it.environment.copy(checkerFrameworkHome = cfHome.path))
            }
            val runner = GradleBuildRunner(
                config, BuildSection(runtimeJdk = "21"), "17", "17",
                backend = DockerBackend(image, "6g", 4.0, docker = fake.executable.path, owner = ContainerOwner(11, "t", "scope")),
            )

            val checkerResult = runner.runChecker(
                worktreeDir = worktree,
                checkerHome = cfHome,
                customQualsJar = jar,
                processor = "org.example.Checker",
                quals = listOf(Fqcn("q.Top")),
                checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY,
                guardrailsMode = GuardrailsMode.LENIENT,
            )
            assertTrue(checkerResult.success, "checker-reported errors must count as completed: ${checkerResult.diagnosticsLog.readText()}")
            assertEquals(2, checkerResult.errorCount)
            assertEquals(1, checkerResult.warningCount)
            assertEquals(
                listOf("src/main/java/A.java", "src/main/java/workspace/B.java", "/workspace2/unrelated/C.java"),
                checkerResult.diagnostics.map { it.filePath },
            )

            val logText = checkerResult.diagnosticsLog.readText()
            assertTrue("${worktree.absolutePath}/src/main/java/A.java:12: error:" in logText, logText)
            assertTrue("${worktree.absolutePath}/src/main/java/workspace/B.java:5: warning:" in logText, logText)
            assertTrue("file://${worktree.absolutePath}/build/reports/tests/test/index.html" in logText, logText)
            assertTrue("/workspace2/unrelated/C.java:3: error:" in logText, logText)
            assertFalse("/workspace/src/" in logText, "container /workspace prefix must be remapped: $logText")

            // DeclarationValidity key normalization works directly on the resulting diagnostics.
            assertEquals("src/main/java/A.java", checkerResult.diagnostics[0].key(worktree).filePath)
            assertEquals("src/main/java/workspace/B.java", checkerResult.diagnostics[1].key(worktree).filePath)
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `a runtime JDK the image lacks fails before any build`() {
        assertFailsWith<IllegalArgumentException> {
            GradleBuildRunner(ProjectConfig(), BuildSection(runtimeJdk = "17"), "17", "17",
                backend = DockerBackend(image, "6g", 4.0, docker = "docker"))
        }
    }

    @Test
    fun `a timeout removes the container, not only the docker client`() {
        val root = tempDir("docker-timeout")
        try {
            val fake = FakeDocker(root.resolve("bin"), runSeconds = 30)
            val backend = DockerBackend(image, "6g", 4.0, docker = fake.executable.path, owner = ContainerOwner(9, "t", "scope"))
            val result = backend.run(ExecSpec(listOf("sleep", "30"), root), timeoutSeconds = 1)
            assertTrue(result.timedOut)
            val calls = fake.calls()
            val name = calls.first().let { it[it.indexOf("--name") + 1] }
            assertTrue(name.startsWith("lltas-build-9-"), name)
            assertTrue(calls.any { it == listOf("rm", "-f", name) }, "expected docker rm -f $name: $calls")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `a container that never started is an infrastructure error, not a build result`() {
        val root = tempDir("docker-125")
        try {
            val fake = FakeDocker(root.resolve("bin"), runExit = 125,
                runStderr = "docker: Error response from daemon: No such image: sha256:abc")
            val backend = DockerBackend(image, "6g", 4.0, docker = fake.executable.path)
            assertFailsWith<ExecutionInfrastructureException> {
                backend.run(ExecSpec(listOf("./gradlew"), root), timeoutSeconds = 30)
            }
            // A command that itself exits 125 inside the container is an ordinary result.
            val plain = FakeDocker(root.resolve("bin2"), runExit = 125, runStderr = "build failed")
            val result = DockerBackend(image, "6g", 4.0, docker = plain.executable.path)
                .run(ExecSpec(listOf("./gradlew"), root), timeoutSeconds = 30)
            assertEquals(125, result.exitCode)
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `a linked worktree needs its repository's Git directory`() {
        val root = tempDir("git-dirs").canonicalFile
        try {
            val repo = root.resolve("repo").apply { mkdirs() }
            fun git(dir: File, vararg args: String) = Git.requireOk(Git.run(dir, *args), args.joinToString(" "))
            git(repo, "init", "-q")
            repo.resolve("f.txt").writeText("x")
            git(repo, "add", ".")
            git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "c")
            val mirror = root.resolve("mirror.git")
            git(root, "clone", "-q", "--mirror", repo.path, mirror.path)
            val worktree = root.resolve("wt")
            git(mirror, "worktree", "add", "-q", "--detach", worktree.path, "HEAD")

            assertEquals(listOf(mirror), Git.externalGitDirs(worktree))
            assertEquals(emptyList(), Git.externalGitDirs(repo), "a repository's own .git is inside the mount")

            mirror.resolve("objects/info").mkdirs()
            mirror.resolve("objects/info/alternates").writeText(repo.resolve(".git/objects").path + "\n")
            assertEquals(listOf(mirror, repo.resolve(".git/objects")), Git.externalGitDirs(worktree))
        } finally {
            FileOps.deleteRecursively(root)
        }
    }
}

/** Records each invocation's arguments (one call per file); `run` sleeps [runSeconds], prints [runStdout]/[runStderr], exits [runExit]. */
private class FakeDocker(
    dir: File,
    runSeconds: Int = 0,
    runExit: Int = 0,
    runStdout: String = "",
    runStderr: String = "",
    /** Output of each successive `ps`; the last one repeats. */
    psOutputs: List<List<String>> = listOf(emptyList()),
) {
    private val log = dir.resolve("calls").apply { mkdirs() }
    private val stdoutFile = dir.resolve("run-stdout").apply {
        parentFile.mkdirs()
        writeText(if (runStdout.isEmpty() || runStdout.endsWith("\n")) runStdout else "$runStdout\n")
    }

    init {
        psOutputs.forEachIndexed { i, lines -> dir.resolve("ps-output-$i").writeText(lines.joinToString("") { it + "\n" }) }
    }

    val executable: File = dir.resolve("docker").apply {
        writeText(
            """
            #!/usr/bin/env bash
            n=${'$'}(ls "${log.absolutePath}" | wc -l | tr -d ' ')
            f="${log.absolutePath}/${'$'}(printf '%05d' "${'$'}n")"
            printf '%s\n' "${'$'}@" > "${'$'}f"
            if [ "${'$'}1" = "run" ]; then
              sleep $runSeconds
              [ -s "${stdoutFile.absolutePath}" ] && cat "${stdoutFile.absolutePath}"
              [ -n "$runStderr" ] && echo "$runStderr" >&2
              exit $runExit
            fi
            if [ "${'$'}1" = "ps" ]; then
              i=${'$'}(grep -lx ps "${log.absolutePath}"/* | wc -l | tr -d ' ')
              [ "${'$'}i" -gt ${psOutputs.size} ] && i=${psOutputs.size}
              cat "${dir.absolutePath}/ps-output-${'$'}((i - 1))"
            fi
            exit 0
            """.trimIndent() + "\n"
        )
        setExecutable(true)
    }

    fun calls(): List<List<String>> =
        log.listFiles().orEmpty().sortedBy { it.name }.map { f -> f.readLines().filter { it.isNotEmpty() } }
}
