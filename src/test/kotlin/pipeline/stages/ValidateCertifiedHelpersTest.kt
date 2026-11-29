package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureLevel
import pipeline.config.GuardTemplateCatalog

/**
 * Covers both halves of the level-4 guard contract: the declarative decision is
 * parsed/validated before emission, and the harness-owned validator admits only
 * byte-exact harness emissions (never agent-authored helper bodies).
 */
class ValidateCertifiedHelpersTest {

    private val level4 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap())
    private val level3Default = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
    private val disabledExplicit = EffectiveFreedomPolicy(
        FreedomLevel.LEVEL_4,
        mapOf("certified_guard_templates" to FeatureLevel.DISABLED),
    )

    // --- Guard decision parsing/validation (GuardDecisionTest-style) ---

    @Test
    fun `unknown template id is rejected`() {
        val decision = GuardDecisionParser.parseText(
            """{"templateId":"missing","literalArguments":["1"]}""",
        )
        val problems = GuardDecisionValidator.validate(decision)
        assertTrue(problems.any { "unknown guard template" in it }, problems.toString())
    }

    @Test
    fun `non-literal arguments are rejected`() {
        val decision = GuardDecisionParser.parseText(
            """{"templateId":"regex_matches","literalArguments":["System.exit(1)","\"abc\""]}""",
        )
        val problems = GuardDecisionValidator.validate(decision)
        assertTrue(problems.any { "must be Java literals" in it }, problems.toString())
    }

    @Test
    fun `empty arguments are rejected`() {
        val decision = GuardDecisionParser.parseText(
            """{"templateId":"regex_matches","literalArguments":[]}""",
        )
        val problems = GuardDecisionValidator.validate(decision)
        assertTrue(problems.any { "requires literal arguments" in it }, problems.toString())
    }

    @Test
    fun `more than one guard is rejected`() {
        val decision = GuardDecisionParser.parseText(
            """{"guards":[{"templateId":"regex_matches","literalArguments":["\"a\""]},""" +
                """{"templateId":"range_contains","literalArguments":["1","0","2"]}]}""",
        )
        val problems = GuardDecisionValidator.validate(decision)
        assertTrue(problems.any { "at most one is allowed" in it }, problems.toString())
        assertNull(decision.guard, "an ambiguous decision must not yield a selection")
    }

    @Test
    fun `absent decision file is ignored`() = withSources { sources ->
        val missing = sources.resolve(GuardDecision.FILE_NAME)
        assertTrue(!missing.isFile)
        assertNull(GuardDecisionParser.parse(missing))
        assertNull(GuardDecisionParser.parse(missing, level4))
    }

    @Test
    fun `decision file is ignored when the feature is disabled`() = withSources { sources ->
        val file = sources.resolve(GuardDecision.FILE_NAME)
        file.writeText("""{"templateId":"regex_matches","literalArguments":["\"abc\""]}""")
        assertTrue(GuardDecisionParser.parse(file, level4) != null)
        assertNull(GuardDecisionParser.parse(file, level3Default))
        assertNull(GuardDecisionParser.parse(file, disabledExplicit))
        // Even malformed content must not be parsed when the feature is off.
        file.writeText("this is not json")
        assertNull(GuardDecisionParser.parse(file, disabledExplicit))
    }

    // --- Harness-owned helper validation ---

    @Test
    fun `emitted source is accepted without a decision file`() = withSources { sources ->
        sources.resolve("CertifiedGuards.java").writeText(
            GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\"")),
        )
        assertTrue(QualifierValidator.validateCertifiedHelpers(sources, level4).isEmpty())
        assertEquals(1, QualifierValidator.certifiedHelperCount(sources, level4))
    }

    @Test
    fun `emitted source matching the decision is accepted`() = withSources { sources ->
        val source = GuardTemplateCatalog.emitJava("range_contains", listOf("5", "0", "10"))
        sources.resolve("CertifiedGuards.java").writeText(source)
        sources.resolveSibling(GuardDecision.FILE_NAME).writeText(
            """{"templateId":"range_contains","literalArguments":["5","0","10"]}""",
        )
        assertTrue(QualifierValidator.validateCertifiedHelpers(sources, level4).isEmpty())
    }

    @Test
    fun `one-byte mutation of an emitted source is rejected`() = withSources { sources ->
        val source = GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\""))
        sources.resolve("CertifiedGuards.java").writeText(
            source.replace("input.matches(pattern)", "input.matches(patterN)"),
        )
        val problems = QualifierValidator.validateCertifiedHelpers(sources, level4)
        assertTrue(problems.any { "byte-exact harness-emitted" in it }, problems.toString())
    }

    @Test
    fun `decision pins exact bytes so a different emission is rejected`() = withSources { sources ->
        sources.resolve("CertifiedGuards.java").writeText(
            GuardTemplateCatalog.emitJava("regex_matches", listOf("\"[a-z]+\"", "\"abc\"")),
        )
        sources.resolveSibling(GuardDecision.FILE_NAME).writeText(
            """{"templateId":"regex_matches","literalArguments":["\"[a-z]+\"","\"xyz\""]}""",
        )
        val problems = QualifierValidator.validateCertifiedHelpers(sources, level4)
        assertTrue(problems.any { "byte-exact harness-emitted" in it }, problems.toString())
    }

    @Test
    fun `agent-authored CertifiedGuards is rejected`() = withSources { sources ->
        sources.resolve("CertifiedGuards.java").writeText(
            """
            package demo.guards;
            public final class CertifiedGuards {
              public static boolean leak(String value) { return value.equals("secret"); }
            }
            """.trimIndent(),
        )
        val problems = QualifierValidator.validateCertifiedHelpers(sources, level4)
        assertTrue(problems.any { "byte-exact harness-emitted" in it }, problems.toString())
    }

    @Test
    fun `decision requires the harness-emitted helper to be present`() = withSources { sources ->
        sources.resolveSibling(GuardDecision.FILE_NAME).writeText(
            """{"templateId":"regex_matches","literalArguments":["\"abc\""]}""",
        )
        val problems = QualifierValidator.validateCertifiedHelpers(sources, level4)
        assertTrue(problems.any { "requires the harness-emitted" in it }, problems.toString())
    }

    @Test
    fun `disabled feature leaves helper validation unchanged`() = withSources { sources ->
        sources.resolve("CertifiedGuards.java").writeText("this is not valid Java")
        assertEquals(emptyList(), QualifierValidator.validateCertifiedHelpers(sources, level3Default))
        assertEquals(emptyList(), QualifierValidator.validateCertifiedHelpers(sources, disabledExplicit))
        assertEquals(0, QualifierValidator.certifiedHelperCount(sources, disabledExplicit))
    }

    private inline fun withSources(block: (File) -> Unit) {
        val root = Files.createTempDirectory("validate-certified-helpers-test").toFile()
        val sources = root.resolve("custom_quals_src").also { it.mkdirs() }
        try {
            block(sources)
        } finally {
            pipeline.util.FileOps.deleteRecursively(root)
        }
    }
}
