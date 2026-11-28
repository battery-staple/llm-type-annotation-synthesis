package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.config.FreedomPolicy
import pipeline.config.SynthesisSection

class ApplicationPromptTest {

    private fun variables(policy: EffectiveFreedomPolicy = FreedomPolicy.from(SynthesisSection())): Map<String, String> {
        val freedom = policy.promptVariables()
        val enabledContracts = BuiltinCheckerCatalog.enabledContractAnnotationNames(policy)
        val enabledDependent = BuiltinCheckerCatalog.enabledDependentQualifierNames(policy)
        val allFrameworkNames = FeatureCatalog.features.filter { it.nameHints.isNotEmpty() }
            .flatMap { it.nameHints }.toSet()
        fun simpleNames(names: Collection<String>): String =
            names.map { "@" + it.substringAfterLast('.') }.sorted().joinToString(", ")
        return freedom + mapOf(
            "placement_guide" to "test placement guide",
            "checker_mode_note" to "test checker mode",
            "qualifier_names" to "@A, @B",
            "qualifier_import_prefixes" to "example.quals",
            "custom_quals_jar_path" to ".agent-libs/custom-quals.jar",
            "production_globs" to "src/**",
            "test_globs" to "test/**",
            "enabled_contract_names" to simpleNames(enabledContracts),
            "enabled_dependent_qualifier_names" to simpleNames(enabledDependent),
            "forbidden_annotation_names" to simpleNames(allFrameworkNames - enabledContracts - enabledDependent),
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
}
