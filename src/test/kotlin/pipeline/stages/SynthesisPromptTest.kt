package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertTrue

class SynthesisPromptTest {
    private val template = PromptTemplates.load("synthesis.md")

    @Test
    fun `level 0 prompt keeps the original qualifier rule text`() {
        val prompt = PromptTemplates.render(
            template,
            mapOf("default_qualifier_rule" to defaultQualifierRule(FreedomLevel.LEVEL_0)),
        )
        assertTrue(
            prompt.contains(
                "   - An explicit `@SubtypeOf(...)` annotation on EVERY qualifier, root included.\n" +
                    "     The root (the one marked `@DefaultQualifierInHierarchy`) MUST be written as\n" +
                    "     `@SubtypeOf({})` so it registers an empty supertype edge. Omitting\n" +
                    "     `@SubtypeOf` on the root or relying on `@DefaultQualifierInHierarchy` alone\n" +
                    "     makes the Checker Framework crash with \"is not a key in the directSuperMap\".\n",
            ),
        )
        assertTrue("{{default_qualifier_rule}}" !in prompt)
    }

    @Test
    fun `level 1 prompt permits a default qualifier off the root`() {
        val prompt = PromptTemplates.render(
            template,
            mapOf("default_qualifier_rule" to defaultQualifierRule(FreedomLevel.LEVEL_1)),
        )
        assertTrue(
            prompt.contains(
                "Exactly one qualifier must carry\n" +
                    "     `@DefaultQualifierInHierarchy`, but at this level it may be any qualifier\n" +
                    "     in the lattice (root or child), not necessarily the root.",
            ),
        )
        assertTrue("{{default_qualifier_rule}}" !in prompt)
    }
}
