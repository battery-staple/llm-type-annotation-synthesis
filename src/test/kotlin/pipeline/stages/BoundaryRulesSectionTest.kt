package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.config.FeatureLevel

/**
 * The external-boundary-stub rules are appended after rendering, the same way the
 * polymorphic and certified-guard sections are. Nothing about the feature belongs
 * in the shared templates: when it is off, prompts must stay byte-identical.
 */
class BoundaryRulesSectionTest {
    private val synthesisTemplate = PromptTemplates.load("synthesis.md")
    private val applicationTemplate = PromptTemplates.load("application.md")

    private fun renderSynthesis(policy: EffectiveFreedomPolicy): String =
        PromptTemplates.renderStrict(
            synthesisTemplate,
            mapOf(
                "builtin_checker_policy_warning" to "",
                "benchmark_id" to "demo",
                "commit_hash" to "a".repeat(40),
                "parent_hash" to "b".repeat(40),
                "description" to "A demo bug",
                "commit_diff" to "a diff",
                "allowed_checkers" to "all",
                "custom_processor" to "example.CustomChecker",
                "builtin_checker" to "example.BuiltinChecker",
                "builtin_checker_name" to "Built-in",
                "polymorphic_rules" to policy.promptVariables().getValue("polymorphic_rules"),
            ) + policy.promptVariables(),
        ) + polymorphicRulesSection(policy) + guardTemplateRulesSection(policy) + boundaryRulesSection(policy)

    private fun renderApplication(policy: EffectiveFreedomPolicy): String {
        val freedom = policy.promptVariables()
        val enabledContracts = BuiltinCheckerCatalog.enabledContractAnnotationNames(policy)
        val enabledDependent = BuiltinCheckerCatalog.enabledDependentQualifierNames(policy)
        return PromptTemplates.renderStrict(
            applicationTemplate,
            freedom + mapOf(
                "placement_guide" to "test placement guide",
                "checker_mode_note" to "test checker mode",
                "qualifier_names" to "@A, @B",
                "qualifier_import_prefixes" to "example.quals",
                "custom_quals_jar_path" to ".agent-libs/custom-quals.jar",
                "max_checker_invocations" to "20",
                "non_triviality_requirement" to nonTrivialityRequirement(false),
                "production_globs" to "src/**",
                "test_globs" to "test/**",
                "enabled_contract_names" to simpleAnnotationNames(enabledContracts).ifEmpty { "none" },
                "enabled_dependent_qualifier_names" to simpleAnnotationNames(enabledDependent).ifEmpty { "none" },
                "forbidden_annotation_names" to simpleAnnotationNames(forbiddenAnnotationNames(policy)).ifEmpty { "none" },
                "polymorphic_rules" to freedom.getValue("polymorphic_rules"),
            ) + applicationMutationRules(policy),
        ) + polymorphicRulesSection(policy) + guardTemplateRulesSection(policy) + boundaryRulesSection(policy)
    }

    @Test
    fun `section is empty below L3 and when L3 explicitly disables the feature`() {
        listOf(FreedomLevel.LEVEL_0, FreedomLevel.LEVEL_1, FreedomLevel.LEVEL_2).forEach { level ->
            val policy = EffectiveFreedomPolicy(level, emptyMap())
            assertFalse(policy.enabled("external_boundary_astubs"), "feature must be off at $level")
            assertEquals("", boundaryRulesSection(policy), "no section at $level")
        }

        // A capability is enabled when the ceiling reaches its level, so an L3
        // ceiling needs an explicit disable (or a level above it) to turn it off.
        val disabled = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_3,
            mapOf("external_boundary_astubs" to FeatureLevel.DISABLED),
        )
        assertFalse(disabled.enabled("external_boundary_astubs"))
        assertEquals("", boundaryRulesSection(disabled))
        assertEquals("", disabled.promptVariables().getValue("boundary_rules"))
    }

    @Test
    fun `default L3 renders the pre-supplied stub rules in both prompts`() {
        val policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        assertTrue(policy.enabled("external_boundary_astubs"))
        val rules = policy.promptVariables().getValue("boundary_rules")
        assertTrue(rules.contains(".astub"), rules)
        assertTrue(rules.contains("Pre-supplied"), rules)

        val section = boundaryRulesSection(policy)
        assertEquals("\n\n## External boundary stubs\n\n" + rules + "\n", section)
        assertFalse("{{" in section, section)

        listOf(renderSynthesis(policy), renderApplication(policy)).forEach { prompt ->
            val normalized = prompt.replace(Regex("\\s+"), " ")
            assertTrue(prompt.contains("## External boundary stubs"), prompt)
            assertTrue(prompt.contains(".astub"), prompt)
            assertTrue(prompt.contains("Pre-supplied"), prompt)
            assertTrue(normalized.contains("MUST NOT create or edit `.astub` files"), prompt)
            // The rules explain that the build supplies `-Astubs=<paths>`; they
            // never direct the agent to author stubs or add that compiler flag.
            assertFalse(prompt.contains("create a `.astub`"), prompt)
            assertFalse(prompt.contains("write a `.astub`"), prompt)
            assertFalse(prompt.contains("stub syntax"), prompt)
            assertFalse(prompt.contains("add `-Astubs`"), prompt)
            assertFalse(prompt.contains("add `-Astubs=<paths>`"), prompt)
            assertFalse("{{" in prompt || "}}" in prompt, prompt)
        }
    }

    @Test
    fun `disabling the feature at L3 leaves both rendered prompts and templates unchanged`() {
        val enabled = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        val disabled = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_3,
            mapOf("external_boundary_astubs" to FeatureLevel.DISABLED),
        )

        val enabledSynthesis = renderSynthesis(enabled)
        val enabledApplication = renderApplication(enabled)
        val disabledSynthesis = renderSynthesis(disabled)
        val disabledApplication = renderApplication(disabled)

        assertTrue(enabledSynthesis.contains("## External boundary stubs"), enabledSynthesis)
        assertTrue(enabledApplication.contains("## External boundary stubs"), enabledApplication)
        listOf(disabledSynthesis, disabledApplication).forEach { prompt ->
            assertFalse(prompt.contains("## External boundary stubs"), prompt)
            assertFalse(prompt.contains("`-Astubs=<paths>`"), prompt)
            assertFalse(prompt.contains("MUST NOT create or edit"), prompt)
            assertFalse("{{" in prompt || "}}" in prompt, prompt)
        }

        // Disabling the feature also removes it from the capability-list suffix,
        // so only the shared template bytes are expected to match exactly.
        listOf(enabledSynthesis, disabledSynthesis).forEach {
            assertTrue(it.contains("- Capabilities enabled:"), it)
        }
        listOf(enabledApplication, disabledApplication).forEach {
            assertTrue(it.contains("Capabilities enabled:"), it)
        }
        assertEquals(synthesisTemplate, PromptTemplates.load("synthesis.md"))
        assertEquals(applicationTemplate, PromptTemplates.load("application.md"))
    }

    @Test
    fun `boundary rules come from the existing policy catalog with no new text`() {
        val policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        val ruleText = FeatureCatalog.require("external_boundary_astubs").ruleText
        assertEquals(ruleText, policy.promptVariables().getValue("boundary_rules"))
        assertTrue(boundaryRulesSection(policy).contains(ruleText))
    }
}
