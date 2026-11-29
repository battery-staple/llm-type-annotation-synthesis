package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.config.FeatureLevel
import pipeline.config.FreedomPolicy
import pipeline.config.SynthesisSection

class ApplicationPromptTest {

    private fun variables(policy: EffectiveFreedomPolicy = FreedomPolicy.from(SynthesisSection())): Map<String, String> {
        val freedom = policy.promptVariables()
        val enabledContracts = BuiltinCheckerCatalog.enabledContractAnnotationNames(policy)
        val enabledDependent = BuiltinCheckerCatalog.enabledDependentQualifierNames(policy)
        return freedom + mapOf(
            "placement_guide" to "test placement guide",
            "checker_mode_note" to "test checker mode",
            "qualifier_names" to "@A, @B",
            "qualifier_import_prefixes" to "example.quals",
            "custom_quals_jar_path" to ".agent-libs/custom-quals.jar",
            "production_globs" to "src/**",
            "test_globs" to "test/**",
            // Mirror ApplicationStage's rendering: an empty annotation list is
            // spelled "none" so the prompt never trails a bare colon with a period.
            "enabled_contract_names" to simpleAnnotationNames(enabledContracts).ifEmpty { "none" },
            "enabled_dependent_qualifier_names" to simpleAnnotationNames(enabledDependent).ifEmpty { "none" },
            "forbidden_annotation_names" to simpleAnnotationNames(forbiddenAnnotationNames(policy)).ifEmpty { "none" },
        )
    }

    private fun render(
        tell: Boolean,
        policy: EffectiveFreedomPolicy = FreedomPolicy.from(SynthesisSection()),
    ): String = PromptTemplates.render(
        PromptTemplates.load("application.md"),
        variables(policy) + ("non_triviality_requirement" to nonTrivialityRequirement(tell)),
    )

    @Test
    fun `non-triviality requirement is stated only when the ablation flag is set`() {
        val stated = nonTrivialityRequirement(true)
        assertTrue(stated.contains("must report at least one"))
        assertTrue(stated.contains("vacuous"))
        assertTrue(nonTrivialityRequirement(false).isEmpty())
    }

    @Test
    fun `rendered application prompt states the requirement only in the true arm`() {
        val renderedTrue = render(true)
        val renderedFalse = render(false)

        assertTrue(renderedTrue.contains("must report at least one"))
        assertTrue(renderedTrue.contains("vacuous"))
        assertFalse(renderedFalse.contains("must report at least one"))
        assertFalse(renderedFalse.contains("vacuous"))
        assertFalse(renderedTrue.contains("Non-triviality hint enabled"))
        assertFalse(renderedFalse.contains("Non-triviality hint enabled"))
        assertFalse(renderedTrue.contains("{{"), "every placeholder must be replaced")
        assertFalse(renderedFalse.contains("{{"), "every placeholder must be replaced")
    }

    @Test
    fun `contracts are forbidden at L0 and allowed at L1`() {
        val l0 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))
        assertTrue(l0.contains("@RequiresQualifier"))
        assertTrue(
            l0.substringAfter("Do not add any of the following annotations")
                .contains("@RequiresQualifier"),
            "L0 must list @RequiresQualifier as forbidden",
        )

        val l1 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap()))
        assertTrue(
            l1.substringAfter("The only declaration-position annotations you may add are")
                .contains("@RequiresQualifier"),
            "L1 must permit @RequiresQualifier",
        )
        assertFalse(
            l1.substringAfter("Do not add any of the following annotations")
                .contains("@RequiresQualifier"),
            "L1 must not forbid @RequiresQualifier",
        )
    }

    @Test
    fun `dependent qualifiers are forbidden at L0 and allowed at L2`() {
        val l0 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))
        assertTrue(
            l0.substringAfter("Do not add any of the following annotations")
                .contains("@IntRange"),
        )

        val l2 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap()))
        val allowed = l2.substringAfter("The only parameterized dependent qualifiers you may use are")
        assertTrue(allowed.contains("@IntRange"))
        assertTrue(allowed.contains("@MinLen"))
        assertTrue(allowed.contains("@Regex"))
        assertTrue(allowed.contains("@KeyFor"))
    }

    @Test
    fun `config-only feature move flips prompt permission`() {
        val default = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))
        val lifted = render(
            false,
            EffectiveFreedomPolicy(
                FreedomLevel.LEVEL_0,
                mapOf("requires_qualifier" to FeatureCatalog.parseLevel("requires_qualifier", "level0")),
            ),
        )
        assertTrue(
            default.substringAfter("Do not add any of the following annotations")
                .contains("@RequiresQualifier"),
        )
        assertTrue(
            lifted.substringAfter("The only declaration-position annotations you may add are")
                .contains("@RequiresQualifier"),
        )
    }

    @Test
    fun `forbidden list is derived from the production policy helper`() {
        val l0 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap())
        val l1 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())
        val l2 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())

        val simpleOf = { names: Set<String> -> names.map { it.substringAfterLast('.') }.toSet() }
        val forbiddenAtL0 = simpleOf(forbiddenAnnotationNames(l0))
        assertTrue("RequiresQualifier" in forbiddenAtL0)
        assertTrue("IntRange" in forbiddenAtL0)

        val forbiddenAtL1 = simpleOf(forbiddenAnnotationNames(l1))
        assertFalse("RequiresQualifier" in forbiddenAtL1, "enabled contracts must not be forbidden")
        assertTrue("IntRange" in forbiddenAtL1)

        val forbiddenAtL2 = forbiddenAnnotationNames(l2)
        val enabledAtL2 = BuiltinCheckerCatalog.enabledContractAnnotationNames(l2) +
            BuiltinCheckerCatalog.enabledDependentQualifierNames(l2)
        val forbiddenSimple = forbiddenAtL2.map { "@" + it.substringAfterLast('.') }.toSet()
        val enabledSimple = enabledAtL2.map { "@" + it.substringAfterLast('.') }.toSet()
        assertTrue(
            forbiddenSimple.none { it in enabledSimple },
            "an annotation cannot be both enabled and forbidden: ${forbiddenSimple intersect enabledSimple}"
        )
    }

    @Test
    fun `lattice annotations are never forbidden while disabled features are`() {
        FreedomLevel.entries.forEach { level ->
            val forbidden = forbiddenAnnotationNames(EffectiveFreedomPolicy(level, emptyMap()))
                .map { it.substringAfterLast('.') }
                .toSet()
            assertFalse("SubtypeOf" in forbidden, "@SubtypeOf must be allowed at $level")
            assertFalse(
                "DefaultQualifierInHierarchy" in forbidden,
                "@DefaultQualifierInHierarchy must be allowed at $level",
            )
        }

        val forbiddenAtL0 = forbiddenAnnotationNames(EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))
            .map { "@" + it.substringAfterLast('.') }
            .toSet()
        assertTrue("@RequiresQualifier" in forbiddenAtL0)
        assertTrue("@IntRange" in forbiddenAtL0)
    }

    @Test
    fun `empty qualifier set produces an explicit prompt warning`() {
        val warning = noEnabledQualifiersWarning(emptyList())
        assertTrue(warning.contains("no annotations for the selected checker"))
        assertTrue(noEnabledQualifiersWarning(listOf("demo.qual.Positive")).isEmpty())

        val rendered = PromptTemplates.render(
            PromptTemplates.load("application.md"),
            variables(EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap())) + mapOf(
                "checker_mode_note" to "test checker mode" + warning,
                "non_triviality_requirement" to "",
            ),
        )
        assertTrue(rendered.contains("no annotations for the selected checker"))
        assertFalse(rendered.contains("{{"), "every placeholder must be replaced")
    }

    @Test
    fun `required features above the ceiling stay legal because validators still need them`() {
        // An override may raise a required capability above the ceiling, leaving
        // policy.enabled(...) false. QualifierValidator still requires @SubtypeOf
        // and @DefaultQualifierInHierarchy, so they must not be listed as forbidden.
        val policy = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_0,
            mapOf("marker_lattice" to FeatureLevel.LEVEL_2),
        )
        assertFalse(policy.enabled("marker_lattice"))
        assertTrue(policy.enabled("default_qualifier"))

        val forbidden = forbiddenAnnotationNames(policy)
            .map { it.substringAfterLast('.') }
            .toSet()
        assertFalse("SubtypeOf" in forbidden, "@SubtypeOf is required by the lattice validator")
        assertFalse(
            "DefaultQualifierInHierarchy" in forbidden,
            "@DefaultQualifierInHierarchy is required by the lattice validator",
        )
    }

    @Test
    fun `empty annotation lists render as none instead of an empty value`() {
        val l0 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))
        // The template wraps "the only" onto the preceding line; collapse
        // whitespace so the asserted sentence reads as it does to the agent.
        val normalized = l0.replace(Regex("\\s+"), " ")
        assertTrue(
            normalized.contains("the only declaration-position annotations you may add are: none."),
            "L0 enables no contracts, so the prompt must spell the empty list as 'none'",
        )

        val l2 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap()))
        val forbiddenSection = l2.substringAfter(
            "Do not add any of the following annotations under any name or package:",
        )
        assertTrue(
            forbiddenSection.startsWith("\nnone."),
            "an empty forbidden list must render as 'none': ${forbiddenSection.take(80)}",
        )
        assertFalse(
            forbiddenSection.startsWith("\n."),
            "the forbidden list must not render a bare colon followed by '.'",
        )
    }

    @Test
    fun `polymorphic rules are gated in the application prompt map and section`() {
        val template = PromptTemplates.load("application.md")
        assertFalse("{{polymorphic_rules}}" in template)
        listOf(FreedomLevel.LEVEL_0, FreedomLevel.LEVEL_1, FreedomLevel.LEVEL_2).forEach { level ->
            val policy = EffectiveFreedomPolicy(level, emptyMap())
            assertTrue(variables(policy).containsKey("polymorphic_rules"))
            val prompt = render(false, policy) + polymorphicRulesSection(policy)
            assertEquals("", polymorphicRulesSection(policy))
            assertFalse("@PolymorphicQualifier" in prompt, prompt)
            assertFalse("{{polymorphic_rules}}" in prompt, prompt)
        }

        val l3 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        val enabled = render(false, l3) + polymorphicRulesSection(l3)
        assertTrue(enabled.contains("## Polymorphic qualifiers"), enabled)
        assertTrue(enabled.contains("@PolymorphicQualifier"), enabled)
        assertEquals(template, PromptTemplates.load("application.md"))
    }

    @Test
    fun `L0-L2 policy lists stay byte-identical after the L3-L4 catalog extension`() {
        val expected = mapOf(
            FreedomLevel.LEVEL_0 to listOf(
                "marker_lattice, default_qualifier",
                "requires_qualifier, ensures_qualifier, ensures_qualifier_if, " +
                    "value_range_qualifiers, regex_qualifiers, key_for_qualifiers",
                "default_qualifier_must_be_root, annotation_only_sources",
                "",
            ),
            FreedomLevel.LEVEL_1 to listOf(
                "marker_lattice, default_qualifier, requires_qualifier, ensures_qualifier, ensures_qualifier_if",
                "value_range_qualifiers, regex_qualifiers, key_for_qualifiers",
                "annotation_only_sources",
                "default_qualifier_must_be_root",
            ),
            FreedomLevel.LEVEL_2 to listOf(
                "marker_lattice, default_qualifier, requires_qualifier, ensures_qualifier, ensures_qualifier_if, " +
                    "value_range_qualifiers, regex_qualifiers, key_for_qualifiers",
                "",
                "annotation_only_sources",
                "default_qualifier_must_be_root",
            ),
        )
        val keys = listOf(
            "capabilities_enabled", "capabilities_disabled",
            "restrictions_enforced", "restrictions_lifted",
        )
        expected.forEach { (level, values) ->
            val vars = EffectiveFreedomPolicy(level, emptyMap()).promptVariables()
            assertEquals(values, keys.map(vars::getValue), "policy lists at $level")
        }
    }
}
