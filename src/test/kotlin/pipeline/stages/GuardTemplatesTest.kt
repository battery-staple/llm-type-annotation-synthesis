package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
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
    fun `catalog digest is stable and emitted sources are pure`() {
        assertEquals(GuardTemplateCatalog.digest(), GuardTemplateCatalog.digest())
        val source = GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\""))
        assertTrue(source.contains("@Pure"))
        assertTrue(source.contains("@SideEffectFree"))
        assertTrue(source.contains("input.matches(pattern)"))
        assertNotEquals(source, GuardTemplateCatalog.emitJava("range_contains", listOf("1", "0", "2")))
        assertFailsWith<IllegalArgumentException> { GuardTemplateCatalog.emitJava("missing", emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            GuardTemplateCatalog.emitJava("regex_matches", listOf("System.exit(1)", "\"x\""))
        }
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
        assertTrue(bodyProblems.any { "not an instantiated certified template" in it }, bodyProblems.toString())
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
