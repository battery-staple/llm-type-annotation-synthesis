package pipeline.runners

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.ports.Mount
import pipeline.util.FileOps

/**
 * checker.init.gradle applies checker-providers.gradle from its own directory
 * (on Gradle 4.6 and later), so a build container must see that file too.
 */
class BuildMountsTest {

    @Test
    fun `the init script's providers file is mounted read-only beside it`() {
        val root = Files.createTempDirectory("build-mounts").toFile()
        try {
            val worktree = root.resolve("worktree").apply { mkdirs() }
            val script = CheckerInitScript.writeTo(root.resolve(".pipeline-init"))
            val mounts = buildMounts(worktree, listOf("./gradlew", "checkerPass", "--init-script", script.path), emptyMap())

            assertTrue(Mount(script.absoluteFile) in mounts, "$mounts")
            val providers = script.resolveSibling(CheckerInitScript.PROVIDERS_FILE_NAME).absoluteFile
            assertTrue(Mount(providers, readOnly = true) in mounts, "$mounts")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }

    @Test
    fun `an init script without a providers file adds no extra mount`() {
        val root = Files.createTempDirectory("build-mounts-probe").toFile()
        try {
            val worktree = root.resolve("worktree").apply { mkdirs() }
            val probe = root.resolve("probe.init.gradle").apply { writeText("// probe\n") }
            val mounts = buildMounts(worktree, listOf("./gradlew", "help", "--init-script", probe.path), emptyMap())

            assertTrue(Mount(probe.absoluteFile) in mounts, "$mounts")
            assertFalse(mounts.any { it.path.name == CheckerInitScript.PROVIDERS_FILE_NAME }, "$mounts")
        } finally {
            FileOps.deleteRecursively(root)
        }
    }
}
