package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureLevel
import pipeline.config.GuardTemplateCatalog

class GuardTemplatesTest {

    private fun level4() = EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap())
    private fun level2() = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())
    private fun level3Enabled() = EffectiveFreedomPolicy(
        FreedomLevel.LEVEL_3,
        mapOf("certified_guard_templates" to FeatureLevel.LEVEL_3),
    )

    @Test
    fun `emitJava is deterministic for a template and its literals`() {
        val first = GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\""))
        val second = GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\""))
        assertEquals(first, second)
        assertNotEquals(first, GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"xyz\"")))
        assertNotEquals(first, GuardTemplateCatalog.emitJava("range_contains", listOf("1", "0", "2")))
    }

    @Test
    fun `emitted header records the template id and encoded literals`() {
        val source = GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\""))
        assertTrue(source.contains("// certified-template: regex_matches"), source)
        // Java string literals keep their quotes, so the header JSON escapes them.
        assertTrue(source.contains("// literal-arguments: [\"\\\"[a-z]+\\\"\",\"\\\"abc\\\"\"]"), source)
        val numeric = GuardTemplateCatalog.emitJava("range_contains", listOf("5", "0", "10"))
        assertTrue(numeric.contains("// certified-template: range_contains"), numeric)
        assertTrue(numeric.contains("// literal-arguments: [\"5\",\"0\",\"10\"]"), numeric)
        assertTrue(source.contains("public final class CertifiedGuards"), source)
        assertTrue(source.contains("@Pure"), source)
        assertTrue(source.contains("@SideEffectFree"), source)
        assertTrue(source.contains("input.matches(pattern)"), source)
    }

    @Test
    fun `emitJava rejects unknown templates and non-literal arguments`() {
        assertFailsWith<IllegalArgumentException> {
            GuardTemplateCatalog.emitJava("missing", listOf("\"x\""))
        }
        assertFailsWith<IllegalArgumentException> {
            GuardTemplateCatalog.emitJava("regex_matches", emptyList())
        }
        assertFailsWith<IllegalArgumentException> {
            GuardTemplateCatalog.emitJava("regex_matches", listOf("System.exit(1)", "\"x\""))
        }
    }

    @Test
    fun `sourceDigest is stable and sensitive to bytes`() {
        val source = GuardTemplateCatalog.emitJava("range_contains", listOf("5", "0", "10"))
        val digest = GuardTemplateCatalog.sourceDigest(source)
        assertEquals(digest, GuardTemplateCatalog.sourceDigest(source))
        assertEquals(64, digest.length)
        assertTrue(digest.all { it in '0'..'9' || it in 'a'..'f' }, digest)
        assertNotEquals(digest, GuardTemplateCatalog.sourceDigest(source + "\n"))
    }

    @Test
    fun `catalog digest is stable and enumerates the certified templates`() {
        assertEquals(GuardTemplateCatalog.digest(), GuardTemplateCatalog.digest())
        assertEquals(64, GuardTemplateCatalog.digest().length)
        assertEquals(
            setOf("regex_matches", "range_contains", "enum_membership"),
            GuardTemplateCatalog.byId.keys,
        )
    }

    @Test
    fun `isJavaLiteral accepts only string and integer literals`() {
        assertTrue(GuardTemplateCatalog.isJavaLiteral("\"abc\""))
        assertTrue(GuardTemplateCatalog.isJavaLiteral("42"))
        assertTrue(GuardTemplateCatalog.isJavaLiteral("-7"))
        assertTrue(GuardTemplateCatalog.isJavaLiteral(" 5 "))
        assertFalse(GuardTemplateCatalog.isJavaLiteral("System.exit(1)"))
        assertFalse(GuardTemplateCatalog.isJavaLiteral("foo.bar"))
        assertFalse(GuardTemplateCatalog.isJavaLiteral("value + 1"))
        assertFalse(GuardTemplateCatalog.isJavaLiteral("\"unterminated"))
        assertFalse(GuardTemplateCatalog.isJavaLiteral("1.5"))
        assertFalse(GuardTemplateCatalog.isJavaLiteral(""))
    }

    @Test
    fun `decodeEmittedSource and isHarnessEmitted round-trip only exact emissions`() {
        val args = listOf("\"[a-z]+\"", "\"abc\"")
        val source = GuardTemplateCatalog.emitJava("regex_matches", args)
        val decoded = assertNotNull(GuardTemplateCatalog.decodeEmittedSource(source))
        assertEquals("regex_matches", decoded.templateId)
        assertEquals(args, decoded.literalArguments)
        assertTrue(GuardTemplateCatalog.isHarnessEmitted(source))

        // One-byte body mutation leaves the header intact but breaks byte-exactness.
        val mutated = source.replace("input.matches(pattern)", "input.matches(patterN)")
        assertNotEquals(source, mutated)
        val mutatedDecoded = assertNotNull(GuardTemplateCatalog.decodeEmittedSource(mutated))
        assertEquals(args, mutatedDecoded.literalArguments)
        assertFalse(GuardTemplateCatalog.isHarnessEmitted(mutated))

        val agentAuthored = """
            package demo.guards;
            public final class CertifiedGuards {
              public static boolean leak(String value) { return true; }
            }
        """.trimIndent()
        assertNull(GuardTemplateCatalog.decodeEmittedSource(agentAuthored))
        assertFalse(GuardTemplateCatalog.isHarnessEmitted(agentAuthored))
    }

    @Test
    fun `certified helper is accepted only with the feature enabled`() = withSources { dir ->
        val source = GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\""))
        dir.resolve("CertifiedGuards.java").writeText(source)
        assertTrue(QualifierValidator.validateCertifiedHelpers(dir, level4()).isEmpty())
        assertEquals(emptyList(), QualifierValidator.validateCertifiedHelpers(dir, level2()))
        assertTrue(QualifierValidator.validateCertifiedHelpers(dir, level3Enabled()).isEmpty())
        assertEquals(1, QualifierValidator.certifiedHelperCount(dir, level4()))
    }

    @Test
    fun `arbitrary helper bodies and class names are rejected at level4`() = withSources { dir ->
        dir.resolve("Helper.java").writeText(
            """
            package demo.guards;
            public final class Helper {
              public static boolean leak(String value) { return value.equals("secret"); }
            }
            """.trimIndent(),
        )
        val problems = QualifierValidator.validateCertifiedHelpers(dir, level4())
        assertTrue(problems.any { "not a certified guard template" in it }, problems.toString())

        dir.resolve("Helper.java").writeText(
            """
            package demo.guards;
            import org.checkerframework.dataflow.qual.Pure;
            import org.checkerframework.dataflow.qual.SideEffectFree;
            public final class CertifiedGuards {
              @Pure @SideEffectFree
              public static boolean leak(String value) { System.exit(1); return true; }
            }
            """.trimIndent(),
        )
        val bodyProblems = QualifierValidator.validateCertifiedHelpers(dir, level4())
        assertTrue(
            bodyProblems.any { "not a byte-exact harness-emitted certified template" in it },
            bodyProblems.toString(),
        )
    }

    @Test
    fun `config-only promotion from level4 to level3 flips helper validation`() = withSources { dir ->
        dir.resolve("CertifiedGuards.java").writeText(
            GuardTemplateCatalog.emitJava("range_contains", listOf("5", "0", "10")),
        )
        assertTrue(QualifierValidator.validateCertifiedHelpers(dir, level3Enabled()).isEmpty())
        assertTrue(QualifierValidator.validatePureMarkerSources(dir, level3Enabled()).isEmpty())
        assertTrue(
            QualifierValidator.validatePureMarkerSources(dir, level3Default()).any {
                "certified_guard_templates" in it
            },
        )
    }

    private fun level3Default() = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())

    private inline fun withSources(block: (File) -> Unit) {
        val sources = Files.createTempDirectory("guard-template-test").toFile()
        try {
            block(sources)
        } finally {
            pipeline.util.FileOps.deleteRecursively(sources)
        }
    }
}
