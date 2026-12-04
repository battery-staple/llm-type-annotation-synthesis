package pipeline.util

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The host deletes trees that agents and the code they write control. A link
 * left in one names a host path once the container is gone, so following it
 * would delete files that have nothing to do with the pipeline.
 */
class SafeDeletionTest {

    private val root: File = Files.createTempDirectory("safe-deletion").toFile()

    @AfterTest
    fun cleanup() {
        FileOps.deleteRecursively(root)
    }

    private fun link(at: File, to: File) = Files.createSymbolicLink(at.toPath(), to.toPath())

    @Test
    fun `deleting a tree removes its links and keeps what they point to`() {
        listOf<Pair<String, (File) -> Unit>>(
            "FileOps" to { FileOps.deleteRecursively(it) },
            "RuntimeCleanup" to { RuntimeCleanup.deleteTree(it) },
        ).forEach { (name, delete) ->
            val outside = root.resolve("$name/outside").apply { mkdirs(); resolve("keep.txt").writeText("keep") }
            val tree = root.resolve("$name/tree/src").apply { mkdirs(); resolve("A.java").writeText("x") }.parentFile
            link(tree.resolve("dir-link"), outside)
            link(tree.resolve("src/file-link"), outside.resolve("keep.txt"))
            link(tree.resolve("dangling"), root.resolve("nowhere"))

            delete(tree)

            assertFalse(tree.exists(), name)
            assertEquals("keep", outside.resolve("keep.txt").readText(), name)
        }
    }

    @Test
    fun `deleting a path that is itself a link removes only the link`() {
        val outside = root.resolve("outside").apply { mkdirs(); resolve("keep.txt").writeText("keep") }
        val link = root.resolve("workspace")
        link(link, outside)
        FileOps.deleteRecursively(link)
        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(outside.resolve("keep.txt").exists())
    }

    /** The repair export makes the test tree read-only, directories included. */
    @Test
    fun `read-only and unreadable directories are deleted`() {
        val tree = root.resolve("run/repair").apply { resolve("src/test/java/a").mkdirs() }
        tree.resolve("src/test/java/a/ATest.java").writeText("x")
        FileOps.makeTestsReadOnly(tree)
        val closed = tree.resolve("closed").apply { mkdirs(); resolve("f").writeText("x") }
        closed.setReadable(false, false); closed.setExecutable(false, false); closed.setWritable(false, false)

        assertEquals(emptyList(), FileOps.deleteRecursively(root.resolve("run")))
        assertFalse(root.resolve("run").exists())
    }

    @Test
    fun `links are scrubbed from an agent workspace without touching anything else`() {
        val outside = root.resolve("outside").apply { mkdirs(); resolve("keep.txt").writeText("keep") }
        val workspace = root.resolve("ws/custom_quals_src").apply { mkdirs(); resolve("Q.java").writeText("q") }.parentFile
        link(workspace.resolve("custom_quals_src/evil"), outside)
        link(workspace.resolve("loop"), workspace)

        assertEquals(2, FileOps.removeSymlinks(workspace).size)

        assertEquals("q", workspace.resolve("custom_quals_src/Q.java").readText())
        assertFalse(Files.exists(workspace.resolve("loop").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(outside.resolve("keep.txt").exists())
        assertEquals(emptyList(), FileOps.removeSymlinks(root.resolve("missing")))
    }

    @Test
    fun `session directories of dead pipeline processes are pruned`() {
        fun session(pid: Long) = root.resolve("${RuntimeCleanup.SESSION_DIR_PREFIX}$pid-1").apply { mkdirs(); resolve("opencode.db").writeText("credentials") }
        val live = session(ProcessHandle.current().pid())
        val dead = session(Long.MAX_VALUE / 2)
        val other = root.resolve("something-else").apply { mkdirs() }
        RuntimeCleanup.pruneAgentSessions(root)
        assertTrue(live.exists())
        assertFalse(dead.exists())
        assertTrue(other.exists())
    }
}
