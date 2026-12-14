package pipeline.config

import pipeline.stages.BuiltinCheckerCatalog
import pipeline.stages.FreedomLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreedomPolicyTest {
    private fun enabledIds(policy: EffectiveFreedomPolicy): Set<String> =
        FeatureCatalog.features.filter { policy.enabled(it.id) }.map { it.id }.toSet()

    private val listedCapabilitiesL2 =
        "marker_lattice, default_qualifier, requires_qualifier, ensures_qualifier, ensures_qualifier_if, " +
            "value_range_qualifiers, regex_qualifiers, key_for_qualifiers"

    private fun lateSuffix(names: String): String =
        " (additional enabled features are detailed in the sections below: $names)"

    @Test
    fun `level0 enables the baseline lattice and source restriction`() {
        val policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap())

        assertEquals(
            setOf("marker_lattice", "default_qualifier", "default_qualifier_must_be_root", "annotation_only_sources"),
            enabledIds(policy)
        )
    }

    @Test
    fun `level1 adds method contract capabilities`() {
        val policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())

        assertEquals(
            setOf(
                "marker_lattice", "default_qualifier", "annotation_only_sources",
                "requires_qualifier", "ensures_qualifier", "ensures_qualifier_if"
            ),
            enabledIds(policy)
        )
        assertFalse(policy.enabled("default_qualifier_must_be_root"))
    }

    @Test
    fun `level2 adds dependent qualifier capabilities`() {
        val policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())

        assertEquals(
            setOf(
                "marker_lattice", "default_qualifier", "annotation_only_sources",
                "requires_qualifier", "ensures_qualifier", "ensures_qualifier_if",
                "value_range_qualifiers", "regex_qualifiers", "key_for_qualifiers"
            ),
            enabledIds(policy)
        )
    }

    @Test
    fun `restrictions have inverted polarity to capabilities`() {
        val level0 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap())
        val level1 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())

        assertTrue(level0.enabled("default_qualifier_must_be_root"))
        assertFalse(level1.enabled("default_qualifier_must_be_root"))

        assertFalse(level0.enabled("ensures_qualifier"))
        assertTrue(level1.enabled("ensures_qualifier"))

        val widened = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_1,
            mapOf("default_qualifier_must_be_root" to FeatureLevel.LEVEL_1)
        )
        assertTrue(widened.enabled("default_qualifier_must_be_root"))
    }

    @Test
    fun `disabled beats ceiling`() {
        val policy = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_2,
            mapOf(
                "value_range_qualifiers" to FeatureLevel.DISABLED,
                "requires_qualifier" to FeatureLevel.DISABLED
            )
        )

        assertFalse(policy.enabled("value_range_qualifiers"))
        assertFalse(policy.enabled("requires_qualifier"))
        assertTrue(policy.enabled("regex_qualifiers"))
        assertTrue(policy.promptVariables().getValue("capabilities_disabled").contains("value_range_qualifiers"))
    }

    @Test
    fun `restriction can be disabled at policy level`() {
        val policy = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_0,
            mapOf("default_qualifier_must_be_root" to FeatureLevel.DISABLED)
        )

        assertFalse(policy.enabled("default_qualifier_must_be_root"))
        assertTrue(policy.enabled("marker_lattice"))
        val variables = policy.promptVariables()
        assertFalse(variables.getValue("lattice_rules").contains("must also be the lattice root"))
        assertTrue(variables.getValue("restrictions_lifted").contains("default_qualifier_must_be_root"))
    }

    @Test
    fun `ranks are explicit rather than tied to enum ordinals`() {
        assertEquals(0, FeatureLevel.LEVEL_0.rank)
        assertEquals(1, FeatureLevel.LEVEL_1.rank)
        assertEquals(2, FeatureLevel.LEVEL_2.rank)
        assertEquals(3, FeatureLevel.LEVEL_3.rank)
        assertEquals(4, FeatureLevel.LEVEL_4.rank)
        assertTrue(FeatureLevel.LEVEL_0.rank < FeatureLevel.LEVEL_1.rank)
        assertTrue(FeatureLevel.LEVEL_1.rank < FeatureLevel.LEVEL_2.rank)
        assertTrue(FeatureLevel.LEVEL_2.rank < FeatureLevel.LEVEL_3.rank)
        assertTrue(FeatureLevel.LEVEL_3.rank < FeatureLevel.LEVEL_4.rank)
        assertTrue(FeatureLevel.LEVEL_4.rank < FeatureLevel.DISABLED.rank)
    }

    @Test
    fun `required features cannot be disabled`() {
        val marker = assertFailsWith<IllegalArgumentException> {
            EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, mapOf("marker_lattice" to FeatureLevel.DISABLED))
        }
        val source = assertFailsWith<IllegalArgumentException> {
            EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, mapOf("annotation_only_sources" to FeatureLevel.DISABLED))
        }

        assertTrue(marker.message.orEmpty().contains("required"))
        assertTrue(source.message.orEmpty().contains("annotation_only_sources"))
    }

    @Test
    fun `fingerprint is order independent and includes the ceiling`() {
        val first = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_1,
            linkedMapOf(
                "ensures_qualifier" to FeatureLevel.LEVEL_2,
                "value_range_qualifiers" to FeatureLevel.LEVEL_1
            )
        )
        val second = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_1,
            linkedMapOf(
                "value_range_qualifiers" to FeatureLevel.LEVEL_1,
                "ensures_qualifier" to FeatureLevel.LEVEL_2
            )
        )
        val explicitDefaults = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_1,
            mapOf("requires_qualifier" to FeatureLevel.LEVEL_1)
        )

        assertEquals(first.fingerprint(), second.fingerprint())
        assertEquals(EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap()).fingerprint(), explicitDefaults.fingerprint())
        assertTrue(first.fingerprint().startsWith("level1|"))
        assertTrue(first.fingerprint().contains("ensures_qualifier=level2"))
        assertFalse(first.fingerprint() == EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap()).fingerprint())
    }

    @Test
    fun `prompt variables carry catalog rule text for the effective features`() {
        val level0 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()).promptVariables()
        val level1 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap()).promptVariables()
        val level2 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap()).promptVariables()

        assertEquals(
            setOf(
                "freedom_level", "capabilities_enabled", "capabilities_disabled",
                "restrictions_enforced", "restrictions_lifted", "lattice_rules",
                "contract_rules", "dependent_qualifier_rules", "source_shape_rule",
                "polymorphic_rules", "boundary_rules", "guard_template_rules"
            ),
            level0.keys
        )
        assertEquals("level0", level0.getValue("freedom_level"))
        assertTrue(level0.getValue("lattice_rules").contains("@DefaultQualifierInHierarchy must also be the lattice root"))
        assertFalse(level1.getValue("lattice_rules").contains("must also be the lattice root"))
        assertTrue(
            level1.getValue("lattice_rules")
                .contains("may be any qualifier in the lattice (root or child), not necessarily the root."),
        )
        assertEquals("", level0.getValue("contract_rules"))
        assertTrue(level1.getValue("contract_rules").contains("@EnsuresQualifierIf"))
        assertEquals("", level1.getValue("dependent_qualifier_rules"))
        assertTrue(level2.getValue("dependent_qualifier_rules").contains("@IntRange"))
        assertTrue(level2.getValue("dependent_qualifier_rules").contains("@MinLen"))
        assertTrue(level2.getValue("dependent_qualifier_rules").contains("@Regex"))
        assertTrue(level2.getValue("dependent_qualifier_rules").contains("@KeyFor"))
        assertFalse(level2.getValue("dependent_qualifier_rules").contains("@Range"))
        assertFalse(level2.getValue("dependent_qualifier_rules").contains("@Pattern"))
        assertTrue(level0.getValue("source_shape_rule").contains("annotation declarations"))
    }

    @Test
    fun `application variables replace only the guide-writing rules`() {
        val policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())
        val synthesis = policy.promptVariables()
        val application = policy.applicationPromptVariables()

        assertEquals(synthesis.keys, application.keys)
        val rewritten = setOf("contract_rules", "dependent_qualifier_rules")
        (synthesis.keys - rewritten).forEach { key ->
            assertEquals(synthesis.getValue(key), application.getValue(key), "application changed $key")
        }
        rewritten.forEach { key ->
            assertTrue(synthesis.getValue(key).contains("placement_guide.md"), "synthesis $key lost the guide rule")
            assertFalse(application.getValue(key).contains("placement_guide.md"), "application $key: ${application.getValue(key)}")
            assertFalse(application.getValue(key).contains("synthesis_decision.json"), "application $key")
            assertFalse(application.getValue(key).contains("custom_quals_src"), "application $key")
        }
        listOf("@RequiresQualifier", "@EnsuresQualifier", "@EnsuresQualifierIf").forEach {
            assertTrue(application.getValue("contract_rules").contains(it), it)
        }
        listOf("@IntRange", "@MinLen", "@Regex", "@KeyFor").forEach {
            assertTrue(application.getValue("dependent_qualifier_rules").contains(it), it)
        }
        // Disabled features render nothing in either prompt.
        val level0 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()).applicationPromptVariables()
        assertEquals("", level0.getValue("contract_rules"))
        assertEquals("", level0.getValue("dependent_qualifier_rules"))
    }

    @Test
    fun `L0-L2 capability lists stay byte-identical while late features surface at L3-L4`() {
        val earlyEnabled = mapOf(
            FreedomLevel.LEVEL_0 to "marker_lattice, default_qualifier",
            FreedomLevel.LEVEL_1 to
                "marker_lattice, default_qualifier, requires_qualifier, ensures_qualifier, ensures_qualifier_if",
            FreedomLevel.LEVEL_2 to listedCapabilitiesL2,
        )
        earlyEnabled.forEach { (level, expected) ->
            val vars = EffectiveFreedomPolicy(level, emptyMap()).promptVariables()
            assertEquals(expected, vars.getValue("capabilities_enabled"), "capabilities_enabled at $level")
            assertFalse(vars.getValue("capabilities_enabled").contains("additional enabled features"), "$level")
        }

        val level3 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap()).promptVariables()
        assertEquals(
            listedCapabilitiesL2 + lateSuffix("polymorphic_qualifiers, external_boundary_astubs"),
            level3.getValue("capabilities_enabled")
        )
        val level4 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap()).promptVariables()
        assertEquals(
            listedCapabilitiesL2 +
                lateSuffix("polymorphic_qualifiers, external_boundary_astubs, certified_guard_templates"),
            level4.getValue("capabilities_enabled")
        )

        val earlyDisabled = mapOf(
            FreedomLevel.LEVEL_0 to "requires_qualifier, ensures_qualifier, ensures_qualifier_if, value_range_qualifiers, regex_qualifiers, key_for_qualifiers",
            FreedomLevel.LEVEL_1 to "value_range_qualifiers, regex_qualifiers, key_for_qualifiers",
            FreedomLevel.LEVEL_2 to "",
            FreedomLevel.LEVEL_3 to "",
            FreedomLevel.LEVEL_4 to "",
        )
        earlyDisabled.forEach { (level, expected) ->
            val vars = EffectiveFreedomPolicy(level, emptyMap()).promptVariables()
            assertEquals(expected, vars.getValue("capabilities_disabled"), "capabilities_disabled at $level")
            assertFalse(vars.getValue("capabilities_disabled").contains("additional enabled features"), "$level")
        }
    }

    @Test
    fun `capability suffix names exactly the late features enabled by override`() {
        val promoted = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_0,
            mapOf("polymorphic_qualifiers" to FeatureLevel.LEVEL_0)
        ).promptVariables()
        assertEquals(
            "marker_lattice, default_qualifier" + lateSuffix("polymorphic_qualifiers"),
            promoted.getValue("capabilities_enabled")
        )

        val partlyDisabled = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_4,
            mapOf("certified_guard_templates" to FeatureLevel.DISABLED)
        ).promptVariables()
        assertEquals(
            listedCapabilitiesL2 + lateSuffix("polymorphic_qualifiers, external_boundary_astubs"),
            partlyDisabled.getValue("capabilities_enabled")
        )

        val allDisabled = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_4,
            mapOf(
                "polymorphic_qualifiers" to FeatureLevel.DISABLED,
                "external_boundary_astubs" to FeatureLevel.DISABLED,
                "certified_guard_templates" to FeatureLevel.DISABLED
            )
        ).promptVariables()
        assertEquals(listedCapabilitiesL2, allDisabled.getValue("capabilities_enabled"))
        assertFalse(allDisabled.getValue("capabilities_enabled").contains("additional enabled features"))
        assertEquals("", allDisabled.getValue("capabilities_disabled"))
    }

    @Test
    fun `lifted restrictions render relaxed rule text while enforced ones render strict text`() {
        val level0 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()).promptVariables()
        assertTrue(level0.getValue("restrictions_enforced").contains("default_qualifier_must_be_root"))
        assertTrue(level0.getValue("restrictions_enforced").contains("annotation_only_sources"))
        assertEquals("", level0.getValue("restrictions_lifted"))
        assertTrue(
            level0.getValue("lattice_rules")
                .contains("must also be the lattice root (the one declared @SubtypeOf({}))"),
        )
        assertTrue(level0.getValue("source_shape_rule").contains("contain only annotation declarations"))

        // Both restrictions are lifted at their default levels from Level 1 on.
        val level1 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap()).promptVariables()
        assertTrue(level1.getValue("restrictions_lifted").contains("default_qualifier_must_be_root"))
        assertFalse(level1.getValue("restrictions_enforced").contains("default_qualifier_must_be_root"))
        assertTrue(
            level1.getValue("lattice_rules")
                .contains("may be any qualifier in the lattice (root or child), not necessarily the root."),
        )
        assertFalse(level1.getValue("lattice_rules").contains("must also be the lattice root"))

        // Lifting annotation_only_sources alone does not permit helpers: the
        // source-shape rule follows the validator and stays strict until the
        // certified_guard_templates capability is enabled too.
        val liftedSourceShape = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_2,
            mapOf("annotation_only_sources" to FeatureLevel.LEVEL_0),
        ).promptVariables()
        assertTrue(liftedSourceShape.getValue("restrictions_lifted").contains("annotation_only_sources"))
        assertFalse(liftedSourceShape.getValue("restrictions_enforced").contains("annotation_only_sources"))
        assertTrue(
            liftedSourceShape.getValue("source_shape_rule").contains("contain only annotation declarations"),
        )
        assertFalse(
            liftedSourceShape.getValue("source_shape_rule").contains("Helper classes, interfaces, enums, records"),
        )
        val guardedSourceShape = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_2,
            mapOf(
                "annotation_only_sources" to FeatureLevel.LEVEL_0,
                "certified_guard_templates" to FeatureLevel.LEVEL_2,
            ),
        ).promptVariables()
        assertTrue(
            guardedSourceShape.getValue("source_shape_rule").contains("Helper classes, interfaces, enums, records"),
        )
        assertTrue(
            guardedSourceShape.getValue("source_shape_rule")
                .contains("annotation-only sources are not required by the current policy"),
        )

        // Pinning the root-default restriction to Level 1 re-enforces its strict text.
        val enforcedRootDefault = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_1,
            mapOf("default_qualifier_must_be_root" to FeatureLevel.LEVEL_1),
        ).promptVariables()
        assertTrue(enforcedRootDefault.getValue("restrictions_enforced").contains("default_qualifier_must_be_root"))
        assertFalse(enforcedRootDefault.getValue("restrictions_lifted").contains("default_qualifier_must_be_root"))
        assertTrue(
            enforcedRootDefault.getValue("lattice_rules")
                .contains("must also be the lattice root (the one declared @SubtypeOf({}))"),
        )
        assertFalse(
            enforcedRootDefault.getValue("lattice_rules")
                .contains("may be any qualifier in the lattice (root or child)"),
        )
    }

    @Test
    fun `from synthesis section merges catalog defaults with overrides`() {
        val section = SynthesisSection(
            freedomLevel = FreedomLevel.LEVEL_2,
            featureLevels = mapOf("ensures_qualifier" to "level2", "regex_qualifiers" to "disabled")
        )

        val policy = EffectiveFreedomPolicy.from(section)

        assertEquals(FreedomLevel.LEVEL_2, policy.ceiling)
        assertTrue(policy.enabled("ensures_qualifier"))
        assertFalse(policy.enabled("regex_qualifiers"))
        assertTrue(policy.enabled("key_for_qualifiers"))
        assertEquals(
            EffectiveFreedomPolicy(
                FreedomLevel.LEVEL_2,
                mapOf(
                    "ensures_qualifier" to FeatureLevel.LEVEL_2,
                    "regex_qualifiers" to FeatureLevel.DISABLED
                )
            ).fingerprint(),
            policy.fingerprint()
        )
    }

    @Test
    fun `new capabilities are off through level2 and on at their default ceilings`() {
        val level2 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())
        assertFalse(level2.enabled("polymorphic_qualifiers"))
        assertFalse(level2.enabled("external_boundary_astubs"))
        assertFalse(level2.enabled("certified_guard_templates"))

        val level3 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        assertTrue(level3.enabled("polymorphic_qualifiers"))
        assertTrue(level3.enabled("external_boundary_astubs"))
        assertFalse(level3.enabled("certified_guard_templates"))

        val level4 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap())
        assertTrue(level4.enabled("polymorphic_qualifiers"))
        assertTrue(level4.enabled("external_boundary_astubs"))
        assertTrue(level4.enabled("certified_guard_templates"))
    }

    @Test
    fun `sensitiveNames are redaction metadata and never drive enablement`() {
        val polymorphic = FeatureCatalog.require("polymorphic_qualifiers")
        // Legitimate overlap: polymorphic qualifiers are both name hints and redaction targets.
        assertTrue(polymorphic.sensitiveNames.containsAll(polymorphic.nameHints))

        // The guard feature's sensitiveNames differ from its nameHints (which are
        // empty), so any influence on enablement would be observable here.
        val guard = FeatureCatalog.require("certified_guard_templates")
        assertTrue(guard.nameHints.isEmpty())
        assertEquals(
            setOf(
                "org.checkerframework.dataflow.qual.Pure",
                "org.checkerframework.dataflow.qual.SideEffectFree",
            ),
            guard.sensitiveNames.toSet(),
        )
        assertTrue(guard.sensitiveNames.none { it in FeatureCatalog.validIds })

        // At L4 the feature is enabled even though none of its sensitive names is
        // an id: enablement is keyed by feature id, not by the redaction metadata.
        val level4 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap())
        assertTrue(level4.enabled("certified_guard_templates"))
        guard.sensitiveNames.forEach { name -> assertFalse(level4.enabled(name)) }

        // Flipping only the id flips both enablement and the rendered rule. The
        // @Pure in that rule comes from ruleText, not from sensitiveNames.
        val lifted = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_3,
            mapOf("certified_guard_templates" to FeatureLevel.LEVEL_0),
        )
        assertTrue(lifted.enabled("certified_guard_templates"))
        assertTrue(lifted.promptVariables().getValue("guard_template_rules").contains("@Pure"))
        val off = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        assertFalse(off.enabled("certified_guard_templates"))
        assertEquals("", off.promptVariables().getValue("guard_template_rules"))
    }

    @Test
    fun `new group rules are always present and only render when enabled`() {
        val level2 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap()).promptVariables()
        assertEquals("", level2.getValue("polymorphic_rules"))
        assertEquals("", level2.getValue("boundary_rules"))
        assertEquals("", level2.getValue("guard_template_rules"))

        val level3 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap()).promptVariables()
        assertTrue(level3.getValue("polymorphic_rules").contains("@PolymorphicQualifier"))
        assertTrue(level3.getValue("boundary_rules").contains(".astub"))
        assertEquals("", level3.getValue("guard_template_rules"))

        val level4 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap()).promptVariables()
        assertTrue(level4.getValue("guard_template_rules").contains("@Pure"))
        assertTrue(level4.getValue("polymorphic_rules").contains("@SubtypeOf"))
        assertFalse(level4.getValue("polymorphic_rules").contains("@PolyQualifier"))
    }

    @Test
    fun `config-only overrides move new features between levels`() {
        val promoted = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_2,
            mapOf("polymorphic_qualifiers" to FeatureLevel.LEVEL_2)
        )
        assertTrue(promoted.enabled("polymorphic_qualifiers"))
        assertTrue(promoted.promptVariables().getValue("polymorphic_rules").contains("@PolymorphicQualifier"))

        val suppressed = EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_4,
            mapOf("certified_guard_templates" to FeatureLevel.DISABLED)
        )
        assertFalse(suppressed.enabled("certified_guard_templates"))
        assertEquals("", suppressed.promptVariables().getValue("guard_template_rules"))

        val fromConfig = EffectiveFreedomPolicy.from(
            SynthesisSection(
                freedomLevel = FreedomLevel.LEVEL_4,
                featureLevels = mapOf("external_boundary_astubs" to "level4")
            )
        )
        assertTrue(fromConfig.enabled("external_boundary_astubs"))
        assertEquals("level4", fromConfig.promptVariables().getValue("freedom_level"))
    }

    @Test
    fun `level3 default keeps the strict source-shape rule`() {
        val vars = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap()).promptVariables()
        assertTrue(vars.getValue("restrictions_lifted").contains("annotation_only_sources"))
        assertTrue(vars.getValue("source_shape_rule").contains("contain only annotation declarations"))
        assertFalse(vars.getValue("source_shape_rule").contains("Helper classes"))
    }

    @Test
    fun `contract rules are declarative placement instructions`() {
        val ids = listOf("requires_qualifier", "ensures_qualifier", "ensures_qualifier_if")
        ids.forEach { id ->
            val rule = FeatureCatalog.require(id).ruleText
            assertTrue(rule.contains("declarative"), "$id: $rule")
            assertTrue(rule.contains("placement_guide.md"), "$id: $rule")
            assertTrue(rule.contains("no repository symbols"), "$id: $rule")
            assertTrue(rule.contains("do not emit application source"), "$id: $rule")
            assertTrue(rule.contains("application stage applies"), "$id: $rule")
            assertTrue(rule.contains("signature"), "$id: $rule")
        }
        assertTrue(FeatureCatalog.require("requires_qualifier").ruleText.contains("parameter position"))

        val ensuresSpec = FeatureCatalog.require("ensures_qualifier")
        listOf(ensuresSpec.ruleText, checkNotNull(ensuresSpec.applicationRuleText)).forEach { text ->
            assertTrue(text.contains("field or parameter expression"), text)
            assertTrue(text.contains("NEVER the return value"), text)
            assertTrue(text.contains("flowexpr.parse.error"), text)
            assertTrue(text.contains("type-use annotations on the return type"), text)
        }

        val conditionalSpec = FeatureCatalog.require("ensures_qualifier_if")
        listOf(conditionalSpec.ruleText, checkNotNull(conditionalSpec.applicationRuleText)).forEach { text ->
            assertTrue(text.contains("valid ONLY on `boolean`-returning methods"), text)
            assertTrue(text.contains("constructors or non-boolean methods"), text)
            assertTrue(text.contains("field or parameter `expression`"), text)
            assertTrue(text.contains("never the return value"), text)
            assertFalse(text.contains("method or constructor signature"), text)
            assertFalse(text.contains("return-value position"), text)
        }
    }

    @Test
    fun `dependent rules declare type-use annotations with literal-only element values`() {
        val ids = listOf("value_range_qualifiers", "regex_qualifiers", "key_for_qualifiers")
        ids.forEach { id ->
            val rule = FeatureCatalog.require(id).ruleText
            assertTrue(rule.contains("TYPE_USE"), "$id: $rule")
            assertTrue(rule.contains("custom_quals_src"), "$id: $rule")
            assertTrue(rule.contains("placement_guide.md"), "$id: $rule")
            assertTrue(rule.contains("no method calls, field access, casts"), "$id: $rule")
            assertTrue(rule.contains("executable expressions"), "$id: $rule")
            assertTrue(rule.contains("literal"), "$id: $rule")
        }
        assertTrue(FeatureCatalog.require("value_range_qualifiers").ruleText.contains("literal bounds"))
        assertTrue(FeatureCatalog.require("regex_qualifiers").ruleText.contains("literal string"))
        assertTrue(FeatureCatalog.require("key_for_qualifiers").ruleText.contains("literal identifier"))
    }

    @Test
    fun `processor hints are generated from requiredProcessor metadata`() {
        val expectedProcessors = mapOf(
            "value_range_qualifiers" to BuiltinCheckerCatalog.value.processor,
            "regex_qualifiers" to BuiltinCheckerCatalog.regex.processor,
            "key_for_qualifiers" to BuiltinCheckerCatalog.nullness.processor,
        )
        FeatureCatalog.inGroup(FeatureCatalog.DEPENDENT_GROUP).forEach { spec ->
            val processor = checkNotNull(spec.requiredProcessor) { "${spec.id} has no requiredProcessor" }
            assertTrue(processor in BuiltinCheckerCatalog.all, "$processor is not a supported built-in checker")
            val rule = spec.ruleText
            assertTrue(rule.contains("The element values are enforced only by $processor"), rule)
            assertTrue(rule.contains("choose `builtin_checker` with $processor in synthesis_decision.json"), rule)
            assertTrue(rule.contains("including SubtypingChecker) these annotations are inert"), rule)
        }
        expectedProcessors.forEach { (id, processor) ->
            assertEquals(processor, FeatureCatalog.require(id).requiredProcessor)
            assertTrue(FeatureCatalog.require(id).ruleText.contains("only by $processor"), id)
        }
        val rendered = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())
            .promptVariables().getValue("dependent_qualifier_rules")
        expectedProcessors.values.forEach { processor ->
            assertTrue(rendered.contains("only by $processor"), processor)
        }
    }
}
