package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.ProjectConfig

class SynthesisPromptTest {
    private val template = PromptTemplates.load("synthesis.md")

    private fun render(config: ProjectConfig): String = PromptTemplates.render(
        template,
        mapOf(
            "bug_input_section" to "## Abstract bug-class invariant\n\nA generic invariant.",
            "allowed_checkers" to "all",
            "custom_processor" to "example.CustomChecker",
            "builtin_checker" to "example.BuiltinChecker",
            "builtin_checker_name" to "Built-in",
            "builtin_checker_policy_warning" to "",
        ) + config.effectiveFreedomPolicy().promptVariables(),
    )

    @Test
    fun `synthesis prompt carries no benchmark identity or commit metadata`() {
        val base = ProjectConfig()
        val prompt = PromptTemplates.renderStrict(
            template,
            mapOf(
                "benchmark_id" to "CANARY_BENCHMARK",
                "commit_hash" to "CANARY_COMMIT",
                "parent_hash" to "CANARY_PARENT",
                "description" to "CANARY_DESCRIPTION",
                "bug_input_section" to "## Abstract bug-class invariant\n\nA generic invariant.",
                "allowed_checkers" to "all",
                "custom_processor" to "example.CustomChecker",
                "builtin_checker" to "example.BuiltinChecker",
                "builtin_checker_name" to "Built-in",
                "builtin_checker_policy_warning" to "",
            ) + base.effectiveFreedomPolicy().promptVariables(),
        )

        listOf("Benchmark:", "Fixed commit:", "Description:").forEach { label ->
            assertFalse(label in prompt, "synthesis prompt leaked '$label':\n$prompt")
        }
        listOf("CANARY_BENCHMARK", "CANARY_COMMIT", "CANARY_PARENT", "CANARY_DESCRIPTION").forEach { canary ->
            assertFalse(canary in prompt, "synthesis prompt leaked '$canary':\n$prompt")
        }
        listOf("benchmark_id", "commit_hash", "parent_hash", "description").forEach { key ->
            assertFalse("{{$key}}" in template, "synthesis template still renders {{$key}}")
        }
        assertFalse("{{" in prompt || "}}" in prompt, prompt)
    }

    @Test
    fun `level 0 prompt keeps the original qualifier rule text`() {
        val prompt = render(ProjectConfig())
        assertTrue(
            prompt.contains(
                "     An explicit `@SubtypeOf(...)` annotation is required on EVERY qualifier, root included.\n" +
                    "     The root MUST be written as `@SubtypeOf({})` so it registers an empty supertype edge.\n" +
                    "     Omitting `@SubtypeOf` on the root or relying on `@DefaultQualifierInHierarchy` alone\n" +
                    "     makes the Checker Framework crash with \"is not a key in the directSuperMap\".\n",
            ),
            prompt,
        )
        assertTrue(prompt.contains("- Capabilities enabled: marker_lattice, default_qualifier"), prompt)
        assertTrue(prompt.contains("- Capabilities disabled: "), prompt)
        assertTrue(
            prompt.contains("- Restrictions enforced: default_qualifier_must_be_root, annotation_only_sources"),
            prompt,
        )
        assertTrue(prompt.contains("- Restrictions lifted:"), prompt)
        assertTrue(prompt.contains("default_qualifier_must_be_root"))
        assertFalse("{{" in prompt || "}}" in prompt, prompt)
    }

    @Test
    fun `level 1 and level 2 prompts permit a default qualifier off the root`() {
        listOf(FreedomLevel.LEVEL_1, FreedomLevel.LEVEL_2).forEach { level ->
            val base = ProjectConfig()
            val prompt = render(base.copy(synthesis = base.synthesis.copy(freedomLevel = level)))
            assertTrue(
                prompt.contains("may be any qualifier in the lattice (root or child), not necessarily the root."),
                prompt,
            )
            assertTrue(prompt.contains("- Restrictions lifted: default_qualifier_must_be_root"), prompt)
            assertTrue(prompt.contains("- Restrictions enforced: annotation_only_sources"), prompt)
            assertTrue(prompt.contains("- Capabilities disabled: "), prompt)
            assertFalse("{{" in prompt || "}}" in prompt, prompt)
        }
    }

    @Test
    fun `template is parameterized and contains no level-specific text`() {
        listOf(
            "capabilities_enabled", "capabilities_disabled", "restrictions_enforced",
            "restrictions_lifted", "lattice_rules", "contract_rules", "dependent_qualifier_rules",
            "source_shape_rule", "builtin_checker_policy_warning",
        ).forEach { key -> assertTrue("{{$key}}" in template, "template is missing {{$key}}") }

        listOf("freedom_level", "enabled_features", "prohibited_features").forEach { key ->
            assertFalse("{{$key}}" in template, "template still contains removed {{$key}}")
        }

        listOf(
            "Level 0", "Level 1", "Level 2", "must stay Level 0", "ZERO classes",
            "The hierarchy root must be written literally", "default_qualifier_rule",
        ).forEach { forbidden -> assertFalse(forbidden in template, "template still contains '$forbidden'") }
    }

    @Test
    fun `feature_levels promotion flips prompt lists and validation while the template stays identical`() =
        withTempDir { dir ->
            val base = ProjectConfig()
            val ceiling = FreedomLevel.LEVEL_1
            val defaults = base.copy(synthesis = base.synthesis.copy(freedomLevel = ceiling))
            val promoted = base.copy(
                synthesis = base.synthesis.copy(
                    freedomLevel = ceiling,
                    featureLevels = mapOf("default_qualifier_must_be_root" to "level1"),
                ),
            )
            assertEquals(template, PromptTemplates.load("synthesis.md"))

            val defaultPrompt = render(defaults)
            val promotedPrompt = render(promoted)
            assertTrue(defaultPrompt.contains("- Restrictions lifted: default_qualifier_must_be_root"), defaultPrompt)
            assertFalse(defaultPrompt.contains("- Restrictions enforced: default_qualifier_must_be_root"), defaultPrompt)
            assertTrue(promotedPrompt.contains("- Restrictions enforced: "), promotedPrompt)
            val promotedRestrictions = promotedPrompt.lineSequence()
                .first { it.startsWith("- Restrictions enforced: ") }
            assertTrue("default_qualifier_must_be_root" in promotedRestrictions, promotedRestrictions)
            assertTrue(promotedPrompt.contains("must also be the lattice root"), promotedPrompt)

            writeDefaultOnChildSources(dir)
            assertTrue(
                QualifierValidator.validateTypeUseLattice(dir, defaults.effectiveFreedomPolicy()).isEmpty(),
                "default level-1 policy allows a non-root default",
            )
            assertTrue(
                QualifierValidator.validateTypeUseLattice(dir, promoted.effectiveFreedomPolicy())
                    .any { it.contains("@DefaultQualifierInHierarchy") },
                "promoted restriction rejects a non-root default",
            )
        }

    @Test
    fun `lifting annotation_only_sources alone keeps the strict source-shape rule`() {
        val base = ProjectConfig()
        val lifted = base.copy(
            synthesis = base.synthesis.copy(
                freedomLevel = FreedomLevel.LEVEL_2,
                featureLevels = mapOf("annotation_only_sources" to "level0"),
            ),
        )
        val prompt = render(lifted)

        val liftedRestrictions = prompt.lineSequence().first { it.startsWith("- Restrictions lifted: ") }
        assertTrue("annotation_only_sources" in liftedRestrictions, liftedRestrictions)
        assertFalse(
            prompt.lineSequence().any {
                it.startsWith("- Restrictions enforced: ") && "annotation_only_sources" in it
            },
            prompt,
        )
        assertTrue(prompt.contains("contain only annotation declarations"), prompt)
        assertFalse(prompt.contains("Helper classes, interfaces, enums, records"), prompt)

        // The structural lattice rules must still be present.
        assertTrue(prompt.contains("EXACTLY ONE bottom qualifier"), prompt)
        assertTrue(prompt.contains("Multiple bottoms found"), prompt)
        assertFalse("{{" in prompt || "}}" in prompt, prompt)
    }

    @Test
    fun `certified guard templates permit helpers in the source-shape rule`() {
        val base = ProjectConfig()
        val guarded = base.copy(
            synthesis = base.synthesis.copy(
                freedomLevel = FreedomLevel.LEVEL_2,
                featureLevels = mapOf(
                    "annotation_only_sources" to "level0",
                    "certified_guard_templates" to "level2",
                ),
            ),
        )
        val prompt = render(guarded)
        assertTrue(
            prompt.contains(
                "Helper classes, interfaces, enums, records, methods, fields, and other declarations " +
                    "are permitted in custom qualifier sources",
            ),
            prompt,
        )
        assertTrue(prompt.contains("annotation-only sources are not required by the current policy"), prompt)
        assertFalse(prompt.contains("contain only annotation declarations"), prompt)
    }

    @Test
    fun `polymorphic rules are absent at L0-L2 and appended only at L3`() {
        listOf(FreedomLevel.LEVEL_0, FreedomLevel.LEVEL_1, FreedomLevel.LEVEL_2).forEach { level ->
            val policy = EffectiveFreedomPolicy(level, emptyMap())
            val config = ProjectConfig().copy(synthesis = ProjectConfig().synthesis.copy(freedomLevel = level))
            val prompt = render(config) + polymorphicRulesSection(policy)
            assertEquals("", polymorphicRulesSection(policy), "no section at $level")
            assertFalse("{{polymorphic_rules}}" in prompt, prompt)
            assertFalse("@PolymorphicQualifier" in prompt, prompt)
            assertFalse("QualifierForLiterals" in prompt, prompt)
        }

        val l3 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
        val section = polymorphicRulesSection(l3)
        assertTrue(section.contains("## Polymorphic qualifiers"), section)
        assertTrue(section.contains("@PolymorphicQualifier"), section)
        assertTrue(section.contains("QualifierForLiterals"), section)
        assertFalse("{{" in section, section)
    }

    @Test
    fun `config-only ceiling move flips the prompt while template bytes stay fixed`() {
        val base = ProjectConfig()
        val l3 = base.copy(synthesis = base.synthesis.copy(freedomLevel = FreedomLevel.LEVEL_3))
        val l2 = base.copy(synthesis = base.synthesis.copy(freedomLevel = FreedomLevel.LEVEL_2))
        assertTrue("polymorphic_rules" in l3.effectiveFreedomPolicy().promptVariables())
        assertFalse("{{polymorphic_rules}}" in template)

        val enabledPrompt = render(l3) + polymorphicRulesSection(l3.effectiveFreedomPolicy())
        val disabledPrompt = render(l2) + polymorphicRulesSection(l2.effectiveFreedomPolicy())
        assertTrue("@PolymorphicQualifier" in enabledPrompt)
        assertFalse("@PolymorphicQualifier" in disabledPrompt)
        assertEquals(template, PromptTemplates.load("synthesis.md"))
    }

    @Test
    fun `noEnabledBuiltinQualifierWarning only warns when a checker is fully disabled`() {
        val level0 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap())
        val level2 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())

        val valueWarning = noEnabledBuiltinQualifierWarning(BuiltinCheckerCatalog.value.qualifierNames, level0)
        assertTrue(valueWarning.contains("no legal annotations"), valueWarning)
        // builtin_only runs reject a custom_qualifier_hierarchy decision, so the
        // warning must not advertise that category as an alternative.
        assertFalse("prefer" in valueWarning, valueWarning)
        assertFalse("custom_qualifier_hierarchy" in valueWarning, valueWarning)

        val nullnessWarning = noEnabledBuiltinQualifierWarning(BuiltinCheckerCatalog.nullness.qualifierNames, level0)
        assertTrue(nullnessWarning.isEmpty(), nullnessWarning)
        assertTrue(
            noEnabledBuiltinQualifierWarning(BuiltinCheckerCatalog.value.qualifierNames, level2).isEmpty(),
        )
        assertTrue(noEnabledBuiltinQualifierWarning(emptyList(), level0).isEmpty())
    }

    @Test
    fun `builtin qualifier warning stays valid under builtin_only`() {
        val level0 = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap())
        val warning = noEnabledBuiltinQualifierWarning(BuiltinCheckerCatalog.value.qualifierNames, level0)
        assertTrue(warning.contains("no legal annotations"), warning)
        assertFalse("prefer" in warning, warning)
        assertFalse("custom_qualifier_hierarchy" in warning, warning)
    }

    @Test
    fun `actionable rule text renders only at its level without stale text or placeholders`() {
        val base = ProjectConfig()
        fun config(level: FreedomLevel) = base.copy(synthesis = base.synthesis.copy(freedomLevel = level))

        val level0 = render(config(FreedomLevel.LEVEL_0))
        val level1 = render(config(FreedomLevel.LEVEL_1))
        val level2 = render(config(FreedomLevel.LEVEL_2))

        // Rules that are switched off stay empty rather than leaking into earlier levels.
        val level0Vars = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()).promptVariables()
        assertEquals("", level0Vars.getValue("contract_rules"))
        assertEquals("", level0Vars.getValue("dependent_qualifier_rules"))
        assertEquals(
            "",
            EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap()).promptVariables()
                .getValue("dependent_qualifier_rules"),
        )

        listOf(level0, level1, level2).forEach { prompt ->
            assertFalse("{{" in prompt || "}}" in prompt, prompt)
            assertFalse("Methods may declare" in prompt, prompt)
            assertFalse("attach contracts to qualifier declarations during synthesis. Do not" in prompt, prompt)
            assertFalse("these annotations are enforced under SubtypingChecker" in prompt, prompt)
        }

        assertFalse("@RequiresQualifier preconditions are declarative" in level0, level0)
        assertTrue(level1.contains("@RequiresQualifier preconditions are declarative"), level1)
        assertTrue(level1.contains("In `placement_guide.md`"), level1)
        assertTrue(level1.contains("do not emit application source"), level1)
        assertTrue(level1.contains("The application stage applies"), level1)
        assertTrue(level1.contains("NEVER the return value"), level1)
        assertTrue(level1.contains("valid ONLY on `boolean`-returning methods"), level1)
        assertFalse("return-value position" in level1, level1)
        assertFalse("Declare them as TYPE_USE" in level1, level1)

        assertTrue(level2.contains("Declare them as TYPE_USE"), level2)
        assertTrue(level2.contains("no method calls, field access, casts"), level2)
        assertTrue(level2.contains("placement_guide.md` as a literal"), level2)

        // Processor guidance is prompt guidance only, rendered with the dependent rules.
        assertFalse("enforced only by" in level0, level0)
        assertFalse("enforced only by" in level1, level1)
        assertTrue(level2.contains("The element values are enforced only by"), level2)
        listOf(
            "org.checkerframework.common.value.ValueChecker",
            "org.checkerframework.checker.regex.RegexChecker",
            "org.checkerframework.checker.nullness.NullnessChecker",
        ).forEach { processor ->
            assertTrue(level2.contains("enforced only by $processor"), processor)
            assertTrue(level2.contains("choose `builtin_checker` with $processor in synthesis_decision.json"), processor)
        }
        assertTrue(level2.contains("under any other processor (including SubtypingChecker) these annotations are inert"))
    }

    @Test
    fun `guard section is empty through L3 and lists only ids and signatures at L4`() {
        listOf(FreedomLevel.LEVEL_0, FreedomLevel.LEVEL_1, FreedomLevel.LEVEL_2, FreedomLevel.LEVEL_3)
            .forEach { level ->
                assertEquals("", guardTemplateRulesSection(EffectiveFreedomPolicy(level, emptyMap())))
            }

        val section = guardTemplateRulesSection(EffectiveFreedomPolicy(FreedomLevel.LEVEL_4, emptyMap()))
        assertTrue(section.contains("## Certified guard templates"), section)
        assertTrue(section.contains("guard-decision.json"), section)
        assertTrue(section.contains("templateId"), section)
        assertTrue(section.contains("literalArguments"), section)

        pipeline.config.GuardTemplateCatalog.templates.forEach { spec ->
            assertTrue(section.contains("`${spec.id}`"), "missing template id ${spec.id}: $section")
            assertTrue(section.contains("`${spec.signature}`"), "missing signature ${spec.id}: $section")
        }
        assertTrue(section.contains("`regex_matches`"), section)
        assertTrue(section.contains("`range_contains`"), section)
        assertTrue(section.contains("`enum_membership`"), section)

        // Both annotations are the tooling's job; the agent must not author them.
        assertTrue(section.contains("@Pure"), section)
        assertTrue(section.contains("@SideEffectFree"), section)
        assertTrue(section.contains("Both `@Pure` and `@SideEffectFree`"), section)
        assertTrue(section.contains("Do not write, edit, or include"), section)
        assertFalse(section.contains("`@Pure` or `@SideEffectFree`"), "the old 'either annotation' wording leaked: $section")

        // Template bodies must never reach the agent.
        pipeline.config.GuardTemplateCatalog.templates.forEach { spec ->
            assertFalse(section.contains(spec.body), "template body leaked for ${spec.id}: $section")
        }
        assertFalse("{{" in section, section)
    }

    private fun writeDefaultOnChildSources(dir: File) {
        dir.resolve("Root.java").writeText(
            """
            import org.checkerframework.framework.qual.*;
            import java.lang.annotation.*;
            @SubtypeOf({})
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            public @interface Root {}
            """.trimIndent(),
        )
        dir.resolve("Child.java").writeText(
            """
            import org.checkerframework.framework.qual.*;
            import java.lang.annotation.*;
            @DefaultQualifierInHierarchy
            @SubtypeOf(Root.class)
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            public @interface Child {}
            """.trimIndent(),
        )
    }

    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("synthesis-prompt-test").toFile()
        try {
            block(dir)
        } finally {
            pipeline.util.FileOps.deleteRecursively(dir)
        }
    }
}
