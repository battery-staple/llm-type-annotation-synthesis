package pipeline.runners

import java.io.File
import java.util.zip.ZipFile
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.ports.CheckerDiagnostic

class DeclarationValidityTest {

    private fun diagnostic(
        path: String = "/work/run/application/src/Foo.java",
        line: Int = 10,
        key: String = "flowexpr.parse.error",
        message: String = "cannot parse the expression 'result'",
        severity: String = "error",
    ) = CheckerDiagnostic(path, line, null, severity, key, message)

    @Test
    fun `malformed declarations are rejected and satisfiability errors are not`() {
        val keys = listOf(
            "flowexpr.parse.error",
            "flowexpr.parse.error.postcondition",
            "expression.unparsable",
            "expression.parameter.name",
            "contracts.postcondition.override",
            "contracts.precondition.methodref",
            "annotations.on.use",
            "type.invalid",
            // Annotations that make an override's signature contradict its
            // supertype. Body-only repair can never fix these.
            "override.param",
            "override.return",
            "override.receiver",
        )
        keys.forEach { assertTrue(DeclarationValidity.isMalformedDeclaration(it), it) }

        val repairOwned = listOf(
            "contracts.precondition",
            "contracts.postcondition",
            "contracts.conditional.postcondition",
            "flowexpr.parameter.not.final",
            "return",
            "argument",
            "assignment",
            "type.argument",
            "purity.not.sideeffectfree.call",
            "methodref.return",
        )
        repairOwned.forEach { assertFalse(DeclarationValidity.isMalformedDeclaration(it), it) }

        // New grammar subkeys are still declaration-owned; the same defect can
        // surface as `flowexpr.parse.error` or `.postcondition`.
        assertTrue(DeclarationValidity.isMalformedDeclaration("flowexpr.parse.error.precondition"))
        assertTrue(DeclarationValidity.isMalformedDeclaration("expression.unparsable.precondition"))
        assertTrue(DeclarationValidity.isMalformedDeclaration("contracts.precondition.override"))
    }

    @Test
    fun `only error severities count`() {
        val result = DeclarationValidity.malformed(
            listOf(
                diagnostic(key = "flowexpr.parse.error", severity = "warning"),
                diagnostic(key = "flowexpr.parse.error", severity = "error"),
            ),
            File("/work/run/application"),
        )
        assertEquals(1, result.size)
    }

    @Test
    fun `absolute paths are normalized to worktree-relative paths`() {
        val root = File("/work/run/application")
        val result = DeclarationValidity.malformed(
            listOf(diagnostic(path = "/work/run/application/src/cms/Maybe.java", line = 246)),
            root,
        )
        assertEquals("src/cms/Maybe.java", result.single().filePath)
        assertEquals(246, result.single().lineNumber)
    }

    @Test
    fun `baseline subtraction is a multiset`() {
        val root = File("/work/run/application")
        val existing = diagnostic(path = "/work/run/application/src/Old.java", line = 5)
        val fresh = diagnostic(path = "/work/run/application/src/New.java", line = 7)
        val baseline = DeclarationValidity.malformed(listOf(existing), root)

        assertEquals(emptyList(), DeclarationValidity.newMalformed(listOf(existing), root, baseline))
        assertEquals(
            listOf("src/New.java"),
            DeclarationValidity.newMalformed(listOf(existing, fresh), root, baseline).map { it.filePath },
        )
        assertEquals(
            listOf("src/Old.java"),
            DeclarationValidity.newMalformed(listOf(existing, existing), root, baseline).map { it.filePath },
            "a second identical diagnostic is new when the baseline has one",
        )
    }

    @Test
    fun `fingerprint is order independent and message sensitive`() {
        val a = CheckerDiagnosticKey("A.java", 1, "flowexpr.parse.error", "one")
        val b = CheckerDiagnosticKey("B.java", 2, "flowexpr.parse.error", "two")
        assertEquals(
            DeclarationValidity.fingerprint(listOf(a, b)),
            DeclarationValidity.fingerprint(listOf(b, a)),
        )
        assertFalse(
            DeclarationValidity.fingerprint(listOf(a)) ==
                DeclarationValidity.fingerprint(listOf(a.copy(message = "different"))),
        )
    }

    /**
     * The classifier is pinned to Checker Framework 3.42.0. If an upgrade
     * renames a key, this fails instead of silently moving a declaration
     * failure into the repair bucket.
     */
    @Test
    fun `every pinned key exists in the vendored checker messages`() {
        val jar = File("vendor/checker-framework-3.42.0/checker/dist/checker.jar")
        if (!jar.isFile) return
        val known = mutableSetOf<String>()
        ZipFile(jar).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.endsWith("messages.properties") }
                .forEach { entry ->
                    zip.getInputStream(entry).bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            val key = line.substringBefore('=').trim()
                            if (key.isNotEmpty() && !key.startsWith("#")) known += key
                        }
                    }
                }
        }
        val missing = DeclarationValidity.MALFORMED_DECLARATION_KEYS - known
        assertTrue(missing.isEmpty(), "keys not present in Checker 3.42.0: $missing")
    }

    @Test
    fun `feedback names the offending declaration and never repeats aggregate counts`() {
        val key = CheckerDiagnosticKey(
            "src/cms/Maybe.java", 246, "flowexpr.parse.error",
            "cannot parse the expression 'result' in the postcondition",
        )
        val feedback = DeclarationValidity.feedback(listOf(key))
        assertTrue(feedback.contains("src/cms/Maybe.java:246"))
        assertTrue(feedback.contains("flowexpr.parse.error"))
        assertFalse(feedback.contains("429"))
    }

    @Test
    fun `override feedback points at the signature, not the body`() {
        val feedback = DeclarationValidity.feedback(
            listOf(
                CheckerDiagnosticKey(
                    "src/cms/model/Group.java", 729, "override.param",
                    "Incompatible parameter type for g1.",
                )
            )
        )
        assertTrue(feedback.contains("override.param"))
        assertTrue(feedback.contains("signature"))
        assertTrue(feedback.contains("Comparator<"))
    }

    @Test
    fun `parser normalizes absolute diagnostics against the worktree`() {
        val root = createTempDirectory("declaration-validity").toFile()
        try {
            val output = """
                ${root.absolutePath}/src/Foo.java:12: error: [flowexpr.parse.error] cannot parse the expression 'result'
            """.trimIndent()
            val parsed = pipeline.runners.parseCheckerDiagnostics(output, root)
            assertEquals("src/Foo.java", parsed.single().filePath)
        } finally {
            root.deleteRecursively()
        }
    }
}
