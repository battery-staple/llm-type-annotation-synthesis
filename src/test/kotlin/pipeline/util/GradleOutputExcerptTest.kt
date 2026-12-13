package pipeline.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GradleOutputExcerptTest {

    /**
     * The shape of a checker log from a build container: a deprecation stack
     * trace longer than any prompt budget, warnings mixed in with the errors,
     * and Gradle's echo of the compiler output (indented, then repeated).
     */
    private val containerLog: String = buildString {
        appendLine("Starting a Gradle Daemon")
        appendLine("Specifying 'org.gradle.java.installations.auto-detect' as a project property is deprecated.")
        repeat(1200) {
            appendLine("\tat org.gradle.internal.service.DefaultServiceRegistry\$FactoryService.createServiceInstance(DefaultServiceRegistry.java:$it)")
        }
        appendLine("> Task :agrona:checkerPass FAILED")
        appendLine()
        appendLine("./agrona/src/main/java/org/agrona/BitUtil.java:109: warning: [inconsistent.constructor.type] Constructor type (@SignedValue) is a subtype of the top type")
        appendLine("    private BitUtil()")
        appendLine("            ^")
        appendLine("./agrona/src/main/java/org/agrona/io/DirectBufferDataInput.java:351: error: [assignment] incompatible types in assignment.")
        appendLine("            final @UnsignedValue int nextByte = readByte();")
        appendLine("                                                        ^")
        appendLine("  found   : @SignedValue int")
        appendLine("  required: @UnsignedValue int")
        appendLine("./agrona/src/main/java/org/agrona/PropertyAction.java:21: warning: [inconsistent.constructor.type] Constructor type (@SignedValue) is a subtype of the top type")
        appendLine("public enum PropertyAction")
        appendLine("       ^")
        appendLine("./agrona/src/main/java/org/agrona/collections/ObjectHashSet.java:899: error: [method.invocation] call to hashCode() not allowed on the given receiver.")
        appendLine("        final int hash = value.hashCode();")
        appendLine("                                       ^")
        appendLine("  found   : T extends @Signedness Object")
        appendLine("2 errors")
        appendLine("2 warnings")
        appendLine()
        appendLine("FAILURE: Build failed with an exception.")
        appendLine()
        appendLine("* What went wrong:")
        appendLine("Execution failed for task ':agrona:checkerPass'.")
        appendLine("> Compilation failed; see the compiler output below.")
        appendLine("  ./agrona/src/main/java/org/agrona/io/DirectBufferDataInput.java:351: error: [assignment] incompatible types in assignment.")
        appendLine("              final @UnsignedValue int nextByte = readByte();")
        appendLine()
        appendLine("./agrona/src/main/java/org/agrona/io/DirectBufferDataInput.java:351: error: [assignment] incompatible types in assignment.")
        appendLine("            final @UnsignedValue int nextByte = readByte();")
        appendLine("                                                        ^")
        appendLine("  found   : @SignedValue int")
        appendLine("  required: @UnsignedValue int")
        appendLine("BUILD FAILED in 12s")
    }

    @Test
    fun `the preamble trace no longer crowds out the diagnostics`() {
        assertTrue(containerLog.length > 60_000)
        val excerpt = GradleOutputExcerpt.diagnostics(containerLog, 60_000)
        assertFalse(excerpt.contains("DefaultServiceRegistry"))
        assertTrue(excerpt.contains("DirectBufferDataInput.java:351: error: [assignment]"))
        assertTrue(excerpt.contains("  required: @UnsignedValue int"))
    }

    @Test
    fun `errors come before warnings and each diagnostic appears once`() {
        val excerpt = GradleOutputExcerpt.diagnostics(containerLog, 60_000)
        val firstLines = excerpt.lines().filter { it.contains(".java:") && (": error:" in it || ": warning:" in it) }
        assertEquals(
            listOf("error", "error", "warning", "warning"),
            firstLines.map { if (": error:" in it) "error" else "warning" },
        )
        assertEquals(1, Regex("DirectBufferDataInput.java:351").findAll(excerpt).count())
        assertFalse(excerpt.contains("What went wrong"))
        assertFalse(excerpt.contains("BUILD FAILED"))
    }

    @Test
    fun `a small budget keeps whole errors and says what was left out`() {
        val excerpt = GradleOutputExcerpt.diagnostics(containerLog, 400)
        assertTrue(excerpt.startsWith("./agrona/src/main/java/org/agrona/io/DirectBufferDataInput.java:351: error:"))
        assertTrue(excerpt.contains("  required: @UnsignedValue int"))
        assertTrue(excerpt.endsWith("[1 more error(s) and 2 more warning(s) not shown]"), excerpt)
    }

    @Test
    fun `output without diagnostics falls back to the failure`() {
        val crash = buildString {
            appendLine("Specifying 'org.gradle.java.installations.auto-detect' as a project property is deprecated.")
            repeat(50) { appendLine("\tat org.gradle.Foo.bar(Foo.java:$it)") }
            appendLine("\t... 12 more")
            appendLine("> Task :agrona:checkerPass FAILED")
            appendLine("error: Could not find class file for 'signedness.quals.SignedValue'.")
            appendLine("BUILD FAILED in 3s")
        }
        assertEquals("", GradleOutputExcerpt.diagnostics(crash, 1000))
        val excerpt = GradleOutputExcerpt.checkerOutput(crash, 1000)
        assertTrue(excerpt.startsWith("> Task :agrona:checkerPass FAILED"), excerpt)
        assertTrue(excerpt.contains("Could not find class file"))
        assertFalse(excerpt.contains("Foo.bar"))
        assertFalse(excerpt.contains("12 more"))
    }

    @Test
    fun `a failure with no anchor keeps the end of the output`() {
        val output = (1..100).joinToString("\n") { "line $it" }
        assertEquals("line 99\nline 100", GradleOutputExcerpt.failure(output, 16))
    }
}
