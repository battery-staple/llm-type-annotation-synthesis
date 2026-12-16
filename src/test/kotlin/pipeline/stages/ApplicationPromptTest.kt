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
        val freedom = policy.applicationPromptVariables()
        val enabledContracts = BuiltinCheckerCatalog.enabledContractAnnotationNames(policy)
        val enabledDependent = BuiltinCheckerCatalog.enabledDependentQualifierNames(policy)
        return freedom + mapOf(
            "placement_guide" to "test placement guide",
            "checker_mode_note" to "test checker mode",
            "qualifier_names" to "@A, @B",
            "qualifier_import_prefixes" to "example.quals",
            "custom_quals_jar_path" to ".agent-libs/custom-quals.jar",
            "max_checker_invocations" to "20",
            "production_globs" to "src/**",
            "test_globs" to "test/**",
            // Mirror ApplicationStage's rendering: an empty annotation list is
            // spelled "none" so the prompt never trails a bare colon with a period.
            "enabled_contract_names" to simpleAnnotationNames(enabledContracts).ifEmpty { "none" },
            "enabled_dependent_qualifier_names" to simpleAnnotationNames(enabledDependent).ifEmpty { "none" },
            "forbidden_annotation_names" to simpleAnnotationNames(forbiddenAnnotationNames(policy)).ifEmpty { "none" },
        ) + applicationMutationRules(policy)
    }

    private fun render(
        tell: Boolean,
        policy: EffectiveFreedomPolicy = FreedomPolicy.from(SynthesisSection()),
    ): String = PromptTemplates.render(
        PromptTemplates.load("application.md"),
        variables(policy) + ("non_triviality_requirement" to nonTrivialityRequirement(tell)),
    )

    @Test
    fun `prompt never asks the agent to write synthesis artifacts`() {
        // The guide arrives inside the prompt. An application agent told to
        // "record" rules in placement_guide.md wrote that file at the workspace
        // root, and the filesystem guard rejected the whole session.
        FreedomLevel.entries.forEach { level ->
            val prompt = render(false, EffectiveFreedomPolicy(level, emptyMap()))
            listOf("placement_guide.md", "synthesis_decision.json", "custom_quals_src").forEach { artifact ->
                assertFalse(prompt.contains(artifact), "$level application prompt mentions $artifact:\n$prompt")
            }
        }
        val l2 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap()))
        listOf("@RequiresQualifier", "@EnsuresQualifier", "@EnsuresQualifierIf", "@IntRange", "@Regex", "@KeyFor")
            .forEach { assertTrue(l2.contains(it), "L2 application prompt lost the $it rule:\n$l2") }
        assertTrue(l2.contains("it is not a file in the"), l2)
    }

    @Test
    fun `prompt states that the workspace is real code, not a benchmark`() {
        val prompt = render(false)
        assertTrue(prompt.contains("This is real code, not a benchmark"), prompt)
        assertTrue(
            prompt.replace(Regex("\\s+"), " ")
                .contains("not as a benchmark, exercise, or evaluation fixture"),
            prompt,
        )
        assertTrue(prompt.contains("intended solution"), prompt)
        assertTrue(prompt.contains("not an oracle"), prompt)
        assertTrue(prompt.contains("If you cannot justify an annotation"), prompt)
        listOf("this run", "downstream", "harness", "test patch", "pipeline").forEach { leak ->
            assertFalse(prompt.contains(leak), "benchmark framing leaked into the prompt: $leak")
        }
    }

    @Test
    fun `field qualifiers are semantic rather than merely provable`() {
        val prompt = render(false)
        val normalized = prompt.replace(Regex("\\s+"), " ")
        assertTrue(
            normalized.contains("Field types describe intent, not just what the code proves"),
            prompt,
        )
        assertTrue(
            normalized.contains("not from the weakest qualifier the current code happens to satisfy"),
            prompt,
        )
        assertTrue(
            normalized.contains("rather than weakening it to a \"provable\" type"),
            prompt,
        )
        assertTrue(
            normalized.contains("Do not weaken a field's semantic type to clear a flow diagnostic"),
            prompt,
        )
        // The self-check must not push the agent to silence a flow diagnostic
        // by weakening the field's correct semantic type.
        assertFalse(
            normalized.contains("Fix every diagnostic on a declaration you annotated"),
            prompt,
        )
    }

    @Test
    fun `non-triviality requirement is stated only when the ablation flag is set`() {
        val stated = nonTrivialityRequirement(true)
        assertTrue(stated.contains("must still reject at least one"))
        assertTrue(stated.contains("vacuous"))
        assertTrue(nonTrivialityRequirement(false).isEmpty())
    }

    @Test
    fun `rendered application prompt states the requirement only in the true arm`() {
        val renderedTrue = render(true)
        val renderedFalse = render(false)

        assertTrue(renderedTrue.contains("must still reject at least one"))
        assertTrue(renderedTrue.contains("vacuous"))
        assertFalse(renderedFalse.contains("must still reject at least one"))
        assertFalse(renderedFalse.contains("vacuous"))
        assertFalse(renderedTrue.contains("Non-triviality hint enabled"))
        assertFalse(renderedFalse.contains("Non-triviality hint enabled"))
        assertFalse(renderedTrue.contains("{{"), "every placeholder must be replaced")
        assertFalse(renderedFalse.contains("{{"), "every placeholder must be replaced")
    }

    /**
     * The body of the section that starts at [heading], stopping at the next
     * `## ` heading. Prompt assertions about one list must not accidentally
     * read the later sections that legitimately mention the same names.
     */
    private fun sectionAfter(prompt: String, heading: String): String =
        prompt.substringAfter(heading).substringBefore("\n## ")

    @Test
    fun `contracts are forbidden at L0 and allowed at L1`() {
        val l0 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))
        assertTrue(l0.contains("@RequiresQualifier"))
        assertTrue(
            sectionAfter(l0, "Do not add any of the following annotations")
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
            sectionAfter(l1, "Do not add any of the following annotations")
                .contains("@RequiresQualifier"),
            "L1 must not forbid @RequiresQualifier",
        )
    }

    @Test
    fun `dependent qualifiers are forbidden at L0 and allowed at L2`() {
        val l0 = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()))
        assertTrue(
            sectionAfter(l0, "Do not add any of the following annotations")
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
            sectionAfter(default, "Do not add any of the following annotations")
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
        val forbiddenSection = sectionAfter(
            l2,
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

    @Test
    fun `capability line names late features only while they are enabled`() {
        fun capabilityLine(policy: EffectiveFreedomPolicy): String =
            render(false, policy).lineSequence().first { it.startsWith("Capabilities enabled:") }

        val l3 = capabilityLine(EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap()))
        assertTrue(l3.contains("polymorphic_qualifiers"), l3)
        assertTrue(l3.contains("external_boundary_astubs"), l3)
        assertFalse(l3.contains("certified_guard_templates"), l3)

        val l4 = capabilityLine(EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap()))
        assertTrue(l4.contains("certified_guard_templates"), l4)

        // Enabling a late feature by override surfaces it in the capability line too.
        val overridden = capabilityLine(
            EffectiveFreedomPolicy(
                FreedomLevel.LEVEL_0,
                mapOf("polymorphic_qualifiers" to FeatureCatalog.parseLevel("polymorphic_qualifiers", "level0")),
            )
        )
        assertTrue(overridden.contains("polymorphic_qualifiers"), overridden)
        assertTrue(overridden.contains("additional enabled features are detailed in the sections below"), overridden)

        // Disabling every late feature removes the suffix without altering the listed names.
        val downgraded = capabilityLine(
            EffectiveFreedomPolicy(
                FreedomLevel.LEVEL_4,
                mapOf(
                    "polymorphic_qualifiers" to FeatureLevel.DISABLED,
                    "external_boundary_astubs" to FeatureLevel.DISABLED,
                    "certified_guard_templates" to FeatureLevel.DISABLED,
                ),
            )
        )
        assertEquals(
            "Capabilities enabled: marker_lattice, default_qualifier, requires_qualifier, " +
                "ensures_qualifier, ensures_qualifier_if, value_range_qualifiers, regex_qualifiers, key_for_qualifiers",
            downgraded,
        )
        assertFalse(downgraded.contains("additional enabled features are detailed in the sections below"), downgraded)
    }

    private val legacyAllowed =
        "- ONLY type-use qualifier annotations on declarations/types (fields, parameters,\n" +
            "  return types, type arguments, local types governed by the same lattice)."
    private val legacyImmutable =
        "- Never change executable statements, expressions, method bodies, signatures,\n" +
            "  declarations, initializers, or control flow."

    @Test
    fun `catalog-default L0-L2 mutation rules stay byte-identical`() {
        listOf(FreedomLevel.LEVEL_0, FreedomLevel.LEVEL_1, FreedomLevel.LEVEL_2).forEach { level ->
            val policy = EffectiveFreedomPolicy(level, emptyMap())
            assertEquals(
                mapOf(
                    "allowed_annotation_positions" to legacyAllowed,
                    "immutable_code_rule" to legacyImmutable,
                ),
                applicationMutationRules(policy),
                "mutation rules at $level",
            )
            val prompt = render(false, policy)
            assertTrue(prompt.contains(legacyAllowed), "legacy allowed bullet at $level")
            assertTrue(prompt.contains(legacyImmutable), "legacy immutable bullet at $level")
            assertFalse(prompt.contains("{{"), "every placeholder must be replaced at $level")
        }
    }

    @Test
    fun `poly override renders the qualified rules instead of the absolute signature ban`() {
        assertFalse(
            render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap()))
                .contains("Polymorphic qualifier annotations are also permitted"),
        )

        val l3 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        val enabled = render(false, l3)
        assertTrue(enabled.contains("Polymorphic qualifier annotations are also permitted"), enabled)
        assertTrue(
            enabled.contains("policy-authorized annotation placements, including polymorphic qualifiers"),
            enabled,
        )
        assertFalse(
            enabled.contains("Never change executable statements, expressions, method bodies, signatures,"),
            "signatures must not be listed as absolutely immutable when poly is enabled: $enabled",
        )

        // Enabling the capability by override works at any ceiling.
        val overridden = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_0,
            mapOf("polymorphic_qualifiers" to FeatureCatalog.parseLevel("polymorphic_qualifiers", "level0")),
        )
        assertTrue(
            render(false, overridden).contains("Polymorphic qualifier annotations are also permitted"),
        )

        // Disabling the capability by override at L3 restores the legacy bullets.
        val downgraded = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_3,
            mapOf("polymorphic_qualifiers" to FeatureLevel.DISABLED),
        )
        val restored = render(false, downgraded)
        assertTrue(restored.contains(legacyAllowed))
        assertTrue(restored.contains(legacyImmutable))
        assertFalse(restored.contains("Polymorphic qualifier annotations are also permitted"))
    }

    @Test
    fun `guard override permits exactly one literal-only call and forbids helpers`() {
        val l4 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap())
        val enabled = render(false, l4)
        assertTrue(enabled.contains("CertifiedGuards.<method>(literal, ...)"), enabled)
        assertTrue(enabled.contains("standalone statement"), enabled)
        assertTrue(enabled.contains("method body that already"), enabled)
        assertTrue(enabled.contains("`matches`, `inRange`, or `isMember`"), enabled)
        assertTrue(enabled.contains("variables, casts, nested calls, field"), enabled)
        assertTrue(enabled.contains("Do not declare helper"), enabled)
        assertTrue(enabled.contains("At most one such call"), enabled)
        assertFalse(
            enabled.contains("do not add helper declarations or calls to application code"),
            "the old absolute helper ban must be gone: $enabled",
        )
        assertFalse(
            enabled.contains("CertifiedGuards helper sources belong under custom_quals_src/ only"),
            enabled,
        )

        val overridden = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_2,
            mapOf("certified_guard_templates" to FeatureCatalog.parseLevel("certified_guard_templates", "level2")),
        )
        assertTrue(render(false, overridden).contains("CertifiedGuards.<method>(literal, ...)"))

        val downgraded = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_4,
            mapOf("certified_guard_templates" to FeatureLevel.DISABLED),
        )
        val downgradedPrompt = render(false, downgraded)
        assertTrue(downgradedPrompt.contains("Do not reference `CertifiedGuards`"), downgradedPrompt)
        assertFalse(downgradedPrompt.contains("CertifiedGuards.<method>"), downgradedPrompt)
    }

    @Test
    fun `poly-only override still forbids CertifiedGuards references`() {
        val prompt = render(false, EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap()))
        assertTrue(prompt.contains("Do not reference `CertifiedGuards`"), prompt)
    }

    @Test
    fun `checker self-check states the budget and contract argument rules`() {
        val prompt = render(false)
        val normalized = prompt.replace(Regex("\\s+"), " ")
        assertTrue(prompt.contains("## Checker self-check"), prompt)
        assertTrue(prompt.contains("./run-checker.sh"), prompt)
        assertTrue(prompt.contains("budget-limited to 20"), prompt)
        assertTrue(prompt.contains("`#1`, `#2`"), prompt)
        assertTrue(prompt.contains("this.field"), prompt)
        assertTrue(prompt.contains("proof obligation, not a cast"), prompt)
        assertTrue(normalized.contains("every path that returns the stated result"), prompt)
        assertFalse(prompt.contains("{{"), "every placeholder must be replaced")

        // Fix #2: result/#result is invalid in CF contracts; @EnsuresQualifierIf is only on boolean-returning methods.
        assertFalse(
            normalized.contains("result is valid only in a non-void method's postcondition"),
            prompt,
        )
        assertTrue(normalized.contains("`result`/`#result` is NOT a valid Checker Framework contract expression"), prompt)
        assertTrue(normalized.contains("place the type-use annotation directly on the method's return type"), prompt)
        assertTrue(normalized.contains("`@EnsuresQualifierIf` is valid ONLY on `boolean`-returning methods"), prompt)

        // Fix #6: flow/type errors are expected and required; only malformed/syntax/override errors must be fixed.
        assertTrue(normalized.contains("Flow/type errors"), prompt)
        assertTrue(normalized.contains("expected and required"), prompt)
        assertTrue(normalized.contains("NEVER remove or weaken annotations"), prompt)
        assertTrue(normalized.contains("pass with 0 errors"), prompt)
        assertTrue(normalized.contains("malformed-declaration / syntax / override-compatibility errors"), prompt)
        assertTrue(normalized.contains("contracts.conditional.postcondition.returntype"), prompt)

        assertTrue(
            PromptTemplates.load("application.md").contains("{{max_checker_invocations}}"),
            "the budget must come from agent.max_checker_invocations",
        )
    }

    @Test
    fun `policy-driven mutation rules introduce no unresolved placeholders`() {
        FreedomLevel.entries.forEach { level ->
            val prompt = render(false, EffectiveFreedomPolicy(level, emptyMap()))
            assertFalse(prompt.contains("{{"), "unresolved placeholder at $level")
        }
        assertTrue(PromptTemplates.load("application.md").contains("{{allowed_annotation_positions}}"))
        assertTrue(PromptTemplates.load("application.md").contains("{{immutable_code_rule}}"))
    }
}
