package pipeline.stages

import java.nio.file.Files
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import pipeline.util.Git
import pipeline.ports.CheckerResult

class RepairStageTest {

    @Test
    fun `zero checker errors do not establish convergence when checker did not complete`() {
        val diagnostics = File.createTempFile("incomplete-checker", ".log")
        try {
            val incomplete = CheckerResult(false, 1, true, 0, 0, emptyList(), diagnostics)
            assertEquals(0, incomplete.errorCount)
            assertFalse(checkerCompletedSuccessfully(incomplete))
            assertFalse(checkerCompletedSuccessfully(
                CheckerResult(false, 1, false, 0, 0, emptyList(), diagnostics)
            ))
            assertTrue(checkerCompletedSuccessfully(
                CheckerResult(true, 0, true, 0, 0, emptyList(), diagnostics)
            ))
        } finally {
            diagnostics.delete()
        }
    }

    @Test
    fun `annotated baseline commit disables configured signing`() {
        val worktree = Files.createTempDirectory("annotated-baseline-test").toFile()
        try {
            assertEquals(0, Git.run(worktree, "init").exitCode)
            assertEquals(0, Git.run(worktree, "config", "user.name", "Test").exitCode)
            assertEquals(0, Git.run(worktree, "config", "user.email", "test@example.com").exitCode)
            assertEquals(0, Git.run(worktree, "config", "commit.gpgsign", "false").exitCode)

            worktree.resolve("Example.java").writeText("class Example {}\n")
            assertEquals(0, Git.run(worktree, "add", "-A").exitCode)
            assertEquals(0, Git.run(worktree, "commit", "-m", "baseline").exitCode)

            assertEquals(0, Git.run(worktree, "config", "commit.gpgsign", "true").exitCode)
            assertEquals(
                0,
                Git.run(worktree, "config", "gpg.program", "__pipeline_test_missing_signer__").exitCode,
            )
            worktree.resolve("Example.java").appendText("// annotated\n")

            commitAnnotatedBaseline(worktree)

            assertEquals("annotated baseline", Git.metadata(worktree, "HEAD").message)
            assertTrue(Git.statusPorcelain(worktree).isBlank())
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `diagnostic canonicalization redacts paths but keeps severity file and line`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = "error: [nullness] ${worktree.absolutePath}/src/Foo.java:42: [cast] invalid cast\n"
            val redacted = sanitizeCheckerLogPaths(worktree, raw)
            assertTrue(!redacted.contains(worktree.absolutePath), "absolute worktree path must be removed")
            assertTrue(redacted.contains("error: [nullness]"), "severity and checker category must survive")
            assertTrue(redacted.contains("src/Foo.java:42"), "file and line must survive")
            assertTrue(redacted.contains("[cast]"), "error category must survive")
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `diagnostic canonicalization withholds contract expressions and bound literals`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [value] src/Foo.java:7: incompatible bounds
                  found: @IntRange(from = 7, to = 42) on String s
                  required: @Regex("^secret-[0-9]+$") and @KeyFor("usersTable")
                  contract: @RequiresQualifier(expression = "s.startsWith(\"secret\")", qualifier = Foo.class)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("42"), "numeric bound must be withheld")
            assertFalse(redacted.contains("secret-[0-9]+"), "regex pattern must be withheld")
            assertFalse(redacted.contains("usersTable"), "map name must be withheld")
            assertFalse(redacted.contains("startsWith"), "contract expression must be withheld")
            assertTrue(redacted.contains("@IntRange("), "annotation category must survive")
            assertTrue(redacted.contains("@Regex("), "annotation category must survive")
            assertTrue(redacted.contains("@KeyFor("), "annotation category must survive")
            assertTrue(redacted.contains("@RequiresQualifier("), "contract category must survive")
            assertTrue(redacted.contains("error: [value] src/Foo.java:7"), "location and category must survive")
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `canonicalization leaves text without known annotations untouched`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = "warning: [nullness] src/Bar.java:3: dereference of possibly-null value on line 3"
            assertEquals(raw, sanitizeCheckerLogPaths(worktree, raw))
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `whitespace after at-sign and non-literal arguments are redacted`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [value] src/Foo.java:1: incompatible bounds
                  found: @ org.checkerframework.common.value.qual.IntRange(from = LOWER_BOUND, to = UPPER_BOUND) on String s
                  required: @KeyFor ( MAP_NAME ) and @MinLen(min = MIN_LENGTH)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("LOWER_BOUND"), "identifier bound must be withheld")
            assertFalse(redacted.contains("UPPER_BOUND"), "identifier bound must be withheld")
            assertFalse(redacted.contains("MAP_NAME"), "non-literal map name must be withheld")
            assertFalse(redacted.contains("MIN_LENGTH"), "identifier bound must be withheld")
            assertTrue(redacted.contains("@ org.checkerframework.common.value.qual.IntRange("))
            assertTrue(redacted.contains("@KeyFor"))
            assertTrue(redacted.contains("@MinLen"))
            assertEquals(3, redacted.count { it == '<' }, "each sensitive argument list must be replaced")
            assertTrue(redacted.contains("error: [value] src/Foo.java:1"), "location and category must survive")
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `character literals do not terminate annotation argument scanning`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [regex] src/Foo.java:2: bad pattern
                  found: @Regex(pattern = ')') and @RequiresQualifier(expression = "leakMe", qualifier = Foo.class)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("leakMe"), "contract after a char literal must still be redacted")
            assertTrue(redacted.contains("<bound redacted>"))
            assertTrue(redacted.contains("<contract redacted>"))
            assertTrue(redacted.contains("@RequiresQualifier("))
        } finally {
            worktree.deleteRecursively()
        }
    }

    @Test
    fun `nested executable expressions in contracts are fully redacted`() {
        val worktree = Files.createTempDirectory("repair-redaction").toFile()
        try {
            val raw = """
                error: [nullness] src/Foo.java:3: unmatched contract
                  found: @RequiresQualifier(expression = compute("secret", other(42)), qualifier = Foo.class)
            """.trimIndent()
            val redacted = sanitizeCheckerLogPaths(worktree, raw)

            assertFalse(redacted.contains("secret"))
            assertFalse(redacted.contains("compute"))
            assertFalse(redacted.contains("other"))
            assertFalse(redacted.contains("42"))
            assertTrue(redacted.contains("<contract redacted>"))
            assertTrue(redacted.contains("error: [nullness] src/Foo.java:3"))
        } finally {
            worktree.deleteRecursively()
        }
    }
}
