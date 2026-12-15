package pipeline.util

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorkspaceExportTest {

    /**
     * RoaringBitmap, caffeine, and wiremock ship AGENTS.md; caffeine and wiremock
     * ship CLAUDE.md (caffeine under .claude/). OpenCode reads these as
     * instructions, and a project-level OpenCode config could re-enable tools.
     */
    @Test
    fun `export drops agent instruction and config files at any depth`() {
        val root = Files.createTempDirectory("export-agent-files").toFile()
        try {
            val source = root.resolve("repo")
            mapOf(
                "AGENTS.md" to "root instructions",
                "CLAUDE.md" to "root instructions",
                "opencode.json" to "{}",
                "opencode.jsonc" to "{}",
                ".opencode/agent/build.md" to "agent",
                ".claude/CLAUDE.md" to "nested",
                "module/AGENTS.md" to "module instructions",
                "src/main/java/App.java" to "class App {}",
                "docs/agents-guide.md" to "ordinary docs",
            ).forEach { (rel, text) ->
                source.resolve(rel).apply { parentFile.mkdirs() }.writeText(text)
            }
            val destination = root.resolve("workspace")
            FileOps.exportSanitized(source, destination)

            val exported = destination.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(destination).invariantSeparatorsPath }.toSet()
            assertEquals(setOf("src/main/java/App.java", "docs/agents-guide.md"), exported)
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /**
     * The repair compile gate runs `testClasses` on the unredacted C-1 tests in
     * the worktree. Their nested build output must not reach the agent, while
     * main classes and the checker cache (raw diagnostics, intentionally
     * visible) must.
     */
    @Test
    fun `export drops compiled test output in nested build dirs but keeps main classes and checker cache`() {
        val root = Files.createTempDirectory("export-test-output").toFile()
        try {
            val source = root.resolve("repo")
            val dropped = listOf(
                "agrona/build/classes/java/test/org/agrona/HiddenTest.class",
                "agrona/build/classes/kotlin/integrationTest/org/agrona/HiddenIT.class",
                "agrona/build/resources/test/testdata/hidden.bin",
                "agrona/build/test-results/test/TEST-org.agrona.HiddenTest.xml",
                "agrona/build/reports/tests/test/index.html",
                "agrona/build/tmp/compileTestJava/previous-compilation-data.bin",
                "agrona/build/kotlin/compileTestKotlin/cacheable/caches.bin",
                "agrona/build/generated/sources/annotationProcessor/java/test/Gen.java",
                "agrona/build/generated/source/kapt/test/Gen.java",
                "agrona/build/generated/src/test/java/Gen.java",
                "module/target/test-classes/HiddenTest.class",
                "module/target/surefire-reports/TEST-HiddenTest.xml",
            )
            val kept = listOf(
                "agrona/src/main/java/org/agrona/App.java",
                "agrona/build/classes/java/main/org/agrona/App.class",
                "agrona/build/classes/java/main/org/agrona/testing/TestUtil.class",
                "agrona/build/classes/java/generated/org/agrona/collections/IntArrayList.class",
                "agrona/build/checker-cache/diagnostics.txt",
                "agrona/build/generated-src/org/agrona/collections/IntArrayList.java",
                "agrona/build/generated/sources/annotationProcessor/java/main/Gen.java",
                "agrona/src/main/java/org/agrona/build/reports/Report.java",
                "buildSrc/src/main/java/org/agrona/build/test-results/Gen.java",
            )
            (dropped + kept).forEach { rel ->
                source.resolve(rel).apply { parentFile.mkdirs() }.writeText(rel)
            }
            val destination = root.resolve("workspace")
            FileOps.exportSanitized(source, destination)

            val exported = destination.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(destination).invariantSeparatorsPath }.toSet()
            assertEquals(kept.toSet(), exported)
            assertFalse(destination.resolve("agrona/build/test-results").exists())
            assertFalse(destination.resolve("agrona/build/classes/java/test").exists())
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `export and mirror drop harness-owned stub files at any depth`() {
        val root = Files.createTempDirectory("export-astubs").toFile()
        try {
            val source = root.resolve("repo")
            mapOf(
                "src/main/java/App.java" to "class App {}",
                "src/main/java/nested/boundary.astub" to "CANARY_STUB_TEXT",
                "config/other.astub" to "CANARY_STUB_TEXT",
            ).forEach { (rel, text) ->
                source.resolve(rel).apply { parentFile.mkdirs() }.writeText(text)
            }
            val exported = root.resolve("workspace")
            FileOps.exportSanitized(source, exported)
            val exportedFiles = exported.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(exported).invariantSeparatorsPath }.toSet()
            assertEquals(setOf("src/main/java/App.java"), exportedFiles)
            assertFalse(
                exported.walkTopDown().filter { it.isFile }
                    .any { it.readText().contains("CANARY_STUB_TEXT") }
            )

            val mirrored = root.resolve("mirror")
            mirrored.mkdirs()
            FileOps.mirrorTreeInto(source, mirrored)
            val mirroredFiles = mirrored.walkTopDown().filter { it.isFile }
                .map { it.relativeTo(mirrored).invariantSeparatorsPath }.toSet()
            assertEquals(setOf("src/main/java/App.java"), mirroredFiles)
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /**
     * JSqlParser's build calls `git describe` during configuration, so helpers
     * failed in a workspace without `.git`. The snapshot holds one commit with
     * the current files and no project history.
     */
    @Test
    fun `workspace snapshot is a one-commit repository of the current files`() {
        val root = Files.createTempDirectory("workspace-snapshot").toFile()
        try {
            val workspace = root.resolve("workspace")
            workspace.resolve("src/App.java").apply { parentFile.mkdirs() }.writeText("class App {}")
            workspace.resolve(".gitignore").writeText("src/\n")
            Git.initSnapshot(workspace)

            assertEquals("1", Git.requireOk(Git.run(workspace, "rev-list", "--all", "--count"), "rev-list"))
            val tracked = Git.requireOk(Git.run(workspace, "ls-files"), "ls-files").lines().toSet()
            assertTrue("src/App.java" in tracked, "ignored files must still be committed: $tracked")
            val status = Git.requireOk(Git.run(workspace, "status", "--porcelain"), "status")
            assertEquals("", status)
            val describe = Git.run(workspace, "describe", "--tags", "--always", "--dirty=-SNAPSHOT")
            assertEquals(0, describe.exitCode, describe.output)
            assertFalse(describe.stdout.contains("SNAPSHOT"))
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    /**
     * With a user-level `core.autocrlf=input`, the snapshot used to commit
     * synthetic-id-swap's CRLF `gradlew.bat` with LF endings. Git in the agent
     * container (no user config) then showed the untouched file as modified, and
     * the application guard rejected every session for editing it.
     */
    @Test
    fun `workspace snapshot keeps CRLF files byte-exact under a user autocrlf setting`() {
        val root = Files.createTempDirectory("workspace-snapshot-crlf").toFile()
        try {
            val userConfig = root.resolve("user.gitconfig").apply { writeText("[core]\n\tautocrlf = input\n") }
            val noConfig = root.resolve("empty.gitconfig").apply { writeText("") }
            val withUserConfig = mapOf("GIT_CONFIG_GLOBAL" to userConfig.absolutePath, "GIT_CONFIG_NOSYSTEM" to "1")
            val inContainer = mapOf("GIT_CONFIG_GLOBAL" to noConfig.absolutePath, "GIT_CONFIG_NOSYSTEM" to "1")
            val workspace = root.resolve("workspace")
            workspace.mkdirs()
            val crlf = "@rem line one\r\n@rem line two\r\n"
            workspace.resolve("gradlew.bat").writeText(crlf)

            Git.initSnapshot(workspace, env = withUserConfig)

            // Process output is read line by line, so compare the blob through
            // Git's own end-of-line report rather than its text.
            val eol = Git.requireOk(Git.run(workspace, "ls-files", "--eol", "gradlew.bat", env = inContainer), "ls-files")
            assertTrue(eol.startsWith("i/crlf"), "committed blob must keep CRLF: $eol")
            for (env in listOf(withUserConfig, inContainer)) {
                val status = Git.requireOk(Git.run(workspace, "status", "--porcelain", env = env), "status")
                assertEquals("", status, "env=$env")
            }
        } finally {
            FileOps.deleteRecursively(root)
        }
    }
}
