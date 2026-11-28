package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.config.ProjectConfig

class SynthesisPromptTest {
    private val template = PromptTemplates.load("synthesis.md")

    private fun render(config: ProjectConfig): String = PromptTemplates.render(
        template,
        mapOf(
            "benchmark_id" to "demo",
            "commit_hash" to "a".repeat(40),
            "parent_hash" to "b".repeat(40),
            "description" to "A demo bug",
            "commit_diff" to "a diff",
            "allowed_checkers" to "all",
            "custom_processor" to "example.CustomChecker",
            "builtin_checker" to "example.BuiltinChecker",
            "builtin_checker_name" to "Built-in",
        ) + config.effectiveFreedomPolicy().promptVariables(),
    )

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
        assertTrue(prompt.contains("- Freedom level: level0"))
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
            assertTrue(prompt.contains("- Prohibited features: default_qualifier_must_be_root"), prompt)
            assertTrue(prompt.contains("- Freedom level: ${if (level == FreedomLevel.LEVEL_1) "level1" else "level2"}"))
            assertFalse("{{" in prompt || "}}" in prompt, prompt)
        }
    }

    @Test
    fun `template is parameterized and contains no level-specific text`() {
        listOf(
            "freedom_level", "enabled_features", "prohibited_features", "lattice_rules",
            "contract_rules", "dependent_qualifier_rules", "source_shape_rule",
        ).forEach { key -> assertTrue("{{$key}}" in template, "template is missing {{$key}}") }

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
            assertTrue(defaultPrompt.contains("- Prohibited features: default_qualifier_must_be_root"), defaultPrompt)
            assertTrue(promotedPrompt.contains("- Enabled features: "), promotedPrompt)
            val promotedFeatures = promotedPrompt.lineSequence()
                .first { it.startsWith("- Enabled features: ") }
            assertTrue("default_qualifier_must_be_root" in promotedFeatures, promotedFeatures)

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
