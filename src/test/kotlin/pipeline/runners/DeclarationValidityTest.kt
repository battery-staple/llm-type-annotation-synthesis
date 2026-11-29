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
            // Method references resolve to a declaration, so the qualifier
            // disagreement lives there.
            "methodref.return",
        )
        keys.forEach { assertTrue(DeclarationValidity.isMalformedDeclaration(it), it) }

        val repairOwned = listOf(
            "contracts.precondition",
            "flowexpr.parameter.not.final",
            "return",
            "argument",
            "assignment",
            "type.argument",
            "purity.not.sideeffectfree.call",
        )
        repairOwned.forEach { assertFalse(DeclarationValidity.isMalformedDeclaration(it), it) }

        // New grammar subkeys are still declaration-owned; the same defect can
        // surface as `flowexpr.parse.error` or `.postcondition`.
        assertTrue(DeclarationValidity.isMalformedDeclaration("flowexpr.parse.error.precondition"))
        assertTrue(DeclarationValidity.isMalformedDeclaration("expression.unparsable.precondition"))
        assertTrue(DeclarationValidity.isMalformedDeclaration("contracts.precondition.override"))
    }

    @Test
    fun `every pinned malformed key is classified as declaration owned`() {
        DeclarationValidity.MALFORMED_DECLARATION_KEYS.forEach { key ->
            assertTrue(DeclarationValidity.isMalformedDeclaration(key), key)
            assertTrue(DeclarationValidity.isDeclarationOwned(key), key)
        }
        // Prefix families have no fixed membership: any current or future subkey
        // describes the same declaration placement.
        listOf(
            "nullness.on.receiver",
            "field.invariant.not.final",
            "guardsatisfied.parameters.must.match",
        ).forEach { assertTrue(DeclarationValidity.isMalformedDeclaration(it), it) }
    }

    @Test
    fun `declaration-owned keys are not malformed but repair cannot remove them`() {
        DeclarationValidity.DECLARATION_OWNED_KEYS.forEach { key ->
            assertFalse(DeclarationValidity.isMalformedDeclaration(key), key)
            assertTrue(DeclarationValidity.isDeclarationOwned(key), key)
        }
        // Pinned: false postconditions are proof obligations, not syntax errors.
        assertFalse(DeclarationValidity.isMalformedDeclaration("contracts.postcondition"))
        assertTrue(DeclarationValidity.isDeclarationOwned("contracts.postcondition"))
        assertFalse(DeclarationValidity.isMalformedDeclaration("contracts.conditional.postcondition"))
        assertTrue(DeclarationValidity.isDeclarationOwned("contracts.conditional.postcondition"))
        // Preconditions stay body-repairable.
        assertFalse(DeclarationValidity.isDeclarationOwned("contracts.precondition"))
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
        // Line drift does not change the fingerprint of the same defect.
        assertEquals(
            DeclarationValidity.fingerprint(listOf(a)),
            DeclarationValidity.fingerprint(listOf(a.copy(lineNumber = 99))),
        )
    }

    @Test
    fun `declaration-owned collection keeps errors only and subtracts the baseline`() {
        val root = File("/work/run/application")
        val existing = diagnostic(
            path = "/work/run/application/src/Old.java",
            line = 5,
            key = "contracts.postcondition",
        )
        val fresh = diagnostic(
            path = "/work/run/application/src/New.java",
            line = 9,
            key = "contracts.conditional.postcondition",
        )
        val warning = diagnostic(key = "contracts.postcondition", severity = "warning")
        val bodyOwned = diagnostic(key = "contracts.precondition")
        val baseline = DeclarationValidity.declarationOwned(listOf(existing), root)

        assertEquals(listOf("src/Old.java"), baseline.map { it.filePath })
        assertEquals(
            emptyList(),
            DeclarationValidity.newDeclarationOwned(listOf(existing), root, baseline),
        )
        assertEquals(
            listOf("src/New.java"),
            DeclarationValidity.newDeclarationOwned(
                listOf(existing, fresh, warning, bodyOwned),
                root,
                baseline,
            ).map { it.filePath },
        )
    }

    @Test
    fun `baseline subtraction ignores line drift from added imports`() {
        val root = File("/work/run/application")
        val before = diagnostic(path = "/work/run/application/src/Old.java", line = 5)
        val after = diagnostic(path = "/work/run/application/src/Old.java", line = 12)
        val baseline = DeclarationValidity.malformed(listOf(before), root)

        assertEquals(before.key(root).copy(lineNumber = 12).stableKey(), after.key(root).stableKey())
        assertEquals(
            emptyList(),
            DeclarationValidity.newMalformed(listOf(after), root, baseline),
            "an import block moved the baseline defect; it is not new",
        )

        val ownedBaseline = DeclarationValidity.declarationOwned(
            listOf(diagnostic(line = 5, key = "contracts.postcondition")),
            root,
        )
        assertEquals(
            emptyList(),
            DeclarationValidity.newDeclarationOwned(
                listOf(diagnostic(line = 12, key = "contracts.postcondition")),
                root,
                ownedBaseline,
            ),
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
        val missing =
            (DeclarationValidity.MALFORMED_DECLARATION_KEYS + DeclarationValidity.DECLARATION_OWNED_KEYS) - known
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
    fun `declaration-owned feedback explains the proof obligation`() {
        val feedback = DeclarationValidity.feedback(
            malformed = emptyList(),
            owned = listOf(
                CheckerDiagnosticKey(
                    "src/cms/Maybe.java", 88, "contracts.postcondition",
                    "@EnsuresQualifier expression is not satisfied",
                )
            ),
        )
        assertTrue(feedback.contains("src/cms/Maybe.java:88"))
        assertTrue(feedback.contains("contracts.postcondition"))
        assertTrue(feedback.contains("proof obligation"))
        assertTrue(feedback.contains("#1"))
        assertTrue(feedback.contains("@EnsuresQualifier"))
        assertTrue(feedback.contains("@EnsuresQualifierIf"))
        assertTrue(feedback.contains("cannot remove or weaken"))
        // A declaration-owned diagnostic is not described as malformed.
        assertFalse(feedback.contains("malformed declarations"))
    }

    @Test
    fun `feedback never mixes the aggregate error count into contract guidance`() {
        val key = CheckerDiagnosticKey(
            "src/cms/Sequence.java", 41, "contracts.conditional.postcondition",
            "@EnsuresQualifierIf not satisfied on the true branch",
        )
        val feedback = DeclarationValidity.feedback(emptyList(), listOf(key))
        assertTrue(feedback.contains("src/cms/Sequence.java:41"))
        assertFalse(feedback.contains("429"))
        assertFalse(feedback.contains("error(s)"))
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
