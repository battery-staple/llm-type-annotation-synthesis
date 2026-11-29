package pipeline.stages

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.ProjectConfig
import pipeline.config.RepairSection

/** The repair prompt is rendered from the two runtime repair policies. */
class RepairPromptTest {

    /** Render through the same values builder the stage uses, so config plumbing is covered. */
    private fun render(local: LocalAnnotationPolicy, cast: CastPolicy): String {
        val config = ProjectConfig().copy(
            repair = RepairSection(localVariableAnnotations = local, castPolicy = cast),
        )
        val checker = CheckerConfig(
            File("/nonexistent/prompt-test-quals.jar"),
            "demo.DemoChecker",
            CheckerCategory.BUILTIN_CHECKER,
            listOf(Fqcn("demo.qual.Demo")),
        )
        return PromptTemplates.render(
            PromptTemplates.load("repair.md"),
            repairPromptValues(config, checker, "error: [demo] example", listOf("@Demo"), listOf("src/main")),
        )
    }

    private val frozenLocalRule = "NEVER add, remove, move, or rewrite a type-use qualifier annotation on a declaration or its parts: fields, parameters, return types, local-variable types"
    private val scopedLocalTypeArgs = "the type arguments or nested types of a declaration"
    private val unscopedLocalTypeArgs = "type arguments, or nested types."
    private val blanketQualifierBan = "a type-use qualifier annotation, including"
    private val allowedLocalRule = "type-use qualifiers on local-variable types"
    private val castRuleOwnsCastQualifiers = "Qualifiers on cast expressions inside method bodies are governed by the cast rule below."
    private val frozenCastRule = "NEVER add a type-annotated cast"
    private val allowedCastRule = "Casts are a last resort: first change method-body logic so the qualifier"

    /** Collapse wrapping and indentation so prose checks survive harmless reformatting. */
    private fun String.normalized(): String = replace(Regex("\\s+"), " ")

    @Test
    fun `template leaves both policy clauses to the renderer`() {
        val template = PromptTemplates.load("repair.md")
        assertTrue("{{local_variable_rule}}" in template)
        assertTrue("{{cast_rule}}" in template)
        assertFalse("castNonNull" in template, "the cast ban must not be hard-coded in the template")
        assertFalse("local-variable types" in template, "the local rule must not be hard-coded in the template")
    }

    @Test
    fun `prompt states that the workspace is real code, not a benchmark`() {
        val prompt = render(LocalAnnotationPolicy.FROZEN, CastPolicy.FROZEN).normalized()
        assertTrue("This is real code, not a benchmark" in prompt, prompt)
        assertTrue("not as a benchmark, exercise, or evaluation fixture" in prompt, prompt)
        assertTrue("intended solution" in prompt, prompt)
        assertTrue("not an oracle" in prompt, prompt)
        assertTrue("genuinely satisfy the qualifiers" in prompt, prompt)
        listOf("harness", "pipeline", "application stage", "original bug").forEach { leak ->
            assertFalse(leak in prompt, "benchmark framing leaked into the prompt: $leak")
        }
    }

    @Test
    fun `template does not equate zero checker errors with a fix`() {
        val template = PromptTemplates.load("repair.md")
        assertTrue("Zero checker errors alone is not success" in template.normalized(), template)
        assertFalse("When the checker reports zero errors, stop." in template.normalized(), template)
    }

    @Test
    fun `frozen local and frozen cast keep both bans`() {
        val prompt = render(LocalAnnotationPolicy.FROZEN, CastPolicy.FROZEN)
        assertTrue(frozenLocalRule in prompt.normalized(), prompt)
        assertTrue("local-variable types" in prompt.normalized(), prompt)
        assertTrue(scopedLocalTypeArgs in prompt.normalized(), prompt)
        assertTrue(castRuleOwnsCastQualifiers in prompt.normalized(), prompt)
        assertTrue(frozenCastRule in prompt, prompt)
        assertTrue("castNonNull" in prompt, prompt)
        assertTrue("NullnessUtil" in prompt, prompt)
        assertTrue("guard rejects added `castNonNull`/`NullnessUtil` calls and method references." in prompt.normalized(), prompt)
        assertFalse(allowedLocalRule in prompt, prompt)
        assertFalse(allowedCastRule in prompt, prompt)
    }

    @Test
    fun `frozen local and allowed cast relax only the cast clause`() {
        val prompt = render(LocalAnnotationPolicy.FROZEN, CastPolicy.ALLOWED)
        assertTrue(frozenLocalRule in prompt.normalized(), prompt)
        assertTrue("local-variable types" in prompt.normalized(), prompt)
        assertTrue(castRuleOwnsCastQualifiers in prompt.normalized(), prompt)
        assertTrue(allowedCastRule in prompt, prompt)
        assertFalse(frozenCastRule in prompt, prompt)
        assertFalse("castNonNull" in prompt, prompt)
        assertFalse("NullnessUtil" in prompt, prompt)
        assertFalse("guard rejects added `castNonNull`/`NullnessUtil` calls" in prompt.normalized(), prompt)
        assertFalse(allowedLocalRule in prompt, prompt)
        // The frozen local rule is scoped to declarations; it must not re-ban a
        // type-use qualifier on a cast that the cast rule explicitly permits.
        assertFalse(blanketQualifierBan in prompt, prompt)
    }

    @Test
    fun `allowed cast rule requires an established fact and a stop rule`() {
        val prompt = render(LocalAnnotationPolicy.ALLOWED, CastPolicy.ALLOWED)
        assertTrue("not evidence that the qualifier is true" in prompt.normalized(), prompt)
        assertTrue("unchecked assertion, not a repair" in prompt.normalized(), prompt)
        assertTrue("several call sites" in prompt.normalized(), prompt)
        assertTrue("`cast.unsafe`" in prompt, prompt)
    }

    @Test
    fun `allowed local and frozen cast relax only the local clause`() {
        val prompt = render(LocalAnnotationPolicy.ALLOWED, CastPolicy.FROZEN)
        assertTrue(allowedLocalRule in prompt, prompt)
        assertTrue("declarations, signatures, fields, and headers stay frozen" in prompt, prompt)
        assertTrue(scopedLocalTypeArgs in prompt.normalized(), prompt)
        assertFalse(unscopedLocalTypeArgs in prompt, prompt)
        assertTrue(castRuleOwnsCastQualifiers in prompt.normalized(), prompt)
        assertTrue(frozenCastRule in prompt, prompt)
        assertTrue("castNonNull" in prompt, prompt)
        assertFalse(frozenLocalRule in prompt.normalized(), prompt)
        assertFalse(allowedCastRule in prompt, prompt)
    }

    @Test
    fun `allowed local and allowed cast relax both clauses but not the other rules`() {
        val prompt = render(LocalAnnotationPolicy.ALLOWED, CastPolicy.ALLOWED)
        assertTrue(allowedLocalRule in prompt, prompt)
        assertTrue(allowedCastRule in prompt, prompt)
        assertTrue(scopedLocalTypeArgs in prompt.normalized(), prompt)
        assertFalse(unscopedLocalTypeArgs in prompt, prompt)
        assertFalse(frozenLocalRule in prompt.normalized(), prompt)
        assertFalse(frozenCastRule in prompt, prompt)
        assertFalse("castNonNull" in prompt, prompt)
        assertFalse("NullnessUtil" in prompt, prompt)

        assertTrue("NEVER change signatures, declarations" in prompt, prompt)
        assertTrue("field declarations, field initializers" in prompt, prompt)
        assertTrue("NEVER add `@SuppressWarnings`, `@AssumeAssertion`, or any suppression." in prompt, prompt)
        assertTrue("NEVER modify tests, build scripts" in prompt, prompt)
        assertTrue("edits to declarations, tests, or build files remain forbidden." in prompt.normalized(), prompt)
    }

    @Test
    fun `all four combinations fully substitute the placeholders`() {
        for (local in LocalAnnotationPolicy.entries) {
            for (cast in CastPolicy.entries) {
                val prompt = render(local, cast)
                assertFalse("{{" in prompt, "unsubstituted placeholder for $local/$cast: $prompt")
                assertFalse("}}" in prompt, "unsubstituted placeholder for $local/$cast: $prompt")
                assertTrue(repairLocalVariableRule(local) in prompt, "local rule missing for $local/$cast")
                assertTrue(repairCastRule(cast) in prompt, "cast rule missing for $local/$cast")
                assertTrue(castRuleOwnsCastQualifiers in prompt.normalized(), "cast qualifiers must defer to the cast rule for $local/$cast")
                assertTrue(scopedLocalTypeArgs in prompt.normalized(), "local rule must scope type args to declarations for $local/$cast")
                assertFalse(unscopedLocalTypeArgs in prompt, "unscoped type-argument ban for $local/$cast: $prompt")
                assertFalse(blanketQualifierBan in prompt, "blanket qualifier ban for $local/$cast: $prompt")
            }
        }
    }

    @Test
    fun `prompt states the narrowed sanitization promise without an absolute claim`() {
        val prompt = render(LocalAnnotationPolicy.FROZEN, CastPolicy.FROZEN).normalized()
        assertTrue("Diagnostics distributed through this workspace by the tooling are sanitized." in prompt, prompt)
        assertTrue("found:" in prompt && "required:" in prompt, prompt)
        assertTrue("literal comparison arguments" in prompt, prompt)
        assertTrue("[REDACTED]" in prompt, prompt)
        assertTrue("polymorphic qualifier fully-qualified names" in prompt, prompt)
        assertTrue("line and column numbers" in prompt, prompt)
        assertTrue("checker categories are" in prompt, prompt)
        assertTrue("bypasses `run-checker.sh`" in prompt, prompt)
        assertTrue("untrusted input" in prompt, prompt)
        assertTrue("Workspace source files are not rewritten" in prompt, prompt)
        assertFalse("values are withheld" in prompt, "no absolute withholding promise: $prompt")
        assertFalse("Do not ask for the withheld values" in prompt, prompt)
    }

    @Test
    fun `certified guard calls are frozen with enabled and disabled wording`() {
        val template = PromptTemplates.load("repair.md")
        assertTrue("frozen baseline" in template.normalized(), template)
        assertTrue("CertifiedGuards" in template)

        for (local in LocalAnnotationPolicy.entries) {
            for (cast in CastPolicy.entries) {
                val prompt = render(local, cast)
                assertTrue("part of the frozen baseline" in prompt.normalized(), prompt)
                assertTrue("never add, remove, rename, or change its literal arguments" in prompt.normalized(), prompt)
                // Covers both policy arms without needing a new render variable.
                assertTrue("If certified guards are not enabled for this run" in prompt.normalized(), prompt)
                assertFalse("{{" in prompt, "unsubstituted placeholder for $local/$cast: $prompt")
            }
        }
    }
}
