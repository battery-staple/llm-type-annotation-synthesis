package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureLevel

/** Level 3 custom polymorphic qualifier validation, including L0-L2 parity. */
class QualifierValidatorPolymorphismTest {

    private fun level3() = EffectiveFreedomPolicy(FreedomLevel.LEVEL_3, emptyMap())
    private fun level2() = EffectiveFreedomPolicy(FreedomLevel.LEVEL_2, emptyMap())
    private fun level2Enabled() = EffectiveFreedomPolicy(
        FreedomLevel.LEVEL_2,
        mapOf("polymorphic_qualifiers" to FeatureLevel.LEVEL_2),
    )

    @Test
    fun `valid hierarchy with two polymorphic qualifiers passes`() = withSources { dir ->
        write(dir, "Root", "@SubtypeOf({})", "@DefaultQualifierInHierarchy")
        write(dir, "Bottom", "@SubtypeOf(Root.class)")
        write(dir, "PolyOne", "@PolymorphicQualifier(Root.class)", target = "@Target(ElementType.TYPE_USE)")
        write(
            dir, "PolyTwo", "@PolymorphicQualifier(Root.class)",
            "@QualifierForLiterals(Root.class)",
            target = "@Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})",
        )
        assertEquals(emptyList(), QualifierValidator.validateTypeUseLattice(dir, level3()))
    }

    @Test
    fun `polymorphic qualifier with SubtypeOf is rejected`() = withSources { dir ->
        validHierarchy(dir)
        write(dir, "BadPoly", "@SubtypeOf(Root.class)", "@PolymorphicQualifier(Root.class)")
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "must not declare @SubtypeOf" in it }, problems.toString())
    }

    @Test
    fun `polymorphic qualifier named in SubtypeOf is rejected`() = withSources { dir ->
        validHierarchy(dir)
        write(dir, "Child", "@SubtypeOf(PolyOne.class)")
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "must not be named in @SubtypeOf" in it }, problems.toString())
    }

    @Test
    fun `missing or non-declared polymorphic target is rejected`() = withSources { dir ->
        validHierarchy(dir)
        write(dir, "NoTarget", "@PolymorphicQualifier", "@QualifierForLiterals(Root.class)")
        write(dir, "MissingTarget", "@PolymorphicQualifier(NotDeclared.class)")
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "must name a qualifier" in it }, problems.toString())
        assertTrue(problems.any { "not a declared non-polymorphic qualifier" in it }, problems.toString())
    }

    @Test
    fun `polymorphic target must not be another polymorphic qualifier`() = withSources { dir ->
        validHierarchy(dir)
        write(dir, "PolyTwo", "@PolymorphicQualifier(PolyOne.class)")
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "targets another polymorphic qualifier" in it }, problems.toString())
    }

    @Test
    fun `polymorphic qualifier cannot be the default`() = withSources { dir ->
        write(dir, "Root", "@SubtypeOf({})", "@DefaultQualifierInHierarchy")
        write(dir, "Bottom", "@SubtypeOf(Root.class)")
        write(dir, "BadPoly", "@PolymorphicQualifier(Root.class)", "@DefaultQualifierInHierarchy")
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "must not be the default" in it }, problems.toString())
    }

    @Test
    fun `regular lattice still needs exactly one root even with poly qualifiers`() = withSources { dir ->
        write(dir, "Root", "@SubtypeOf({})", "@DefaultQualifierInHierarchy")
        write(dir, "Bottom", "@SubtypeOf(Root.class)")
        write(dir, "SecondRoot", "@SubtypeOf({})")
        write(dir, "PolyOne", "@PolymorphicQualifier(Root.class)")
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "multiple root qualifiers" in it }, problems.toString())
    }

    @Test
    fun `regular lattice still needs a root even with poly qualifiers`() = withSources { dir ->
        write(dir, "First", "@SubtypeOf(Second.class)", "@DefaultQualifierInHierarchy")
        write(dir, "Second", "@SubtypeOf(First.class)")
        write(dir, "PolyOne", "@PolymorphicQualifier(First.class)")
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "no root qualifier" in it }, problems.toString())
    }

    @Test
    fun `TYPE_USE is required on polymorphic qualifiers while TYPE_PARAMETER is optional`() =
        withSources { dir ->
            validHierarchy(dir)
            write(dir, "BadTarget", "@PolymorphicQualifier(Root.class)", target = "@Target(ElementType.FIELD)")
            val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
            assertTrue(
                problems.any { "BadTarget is missing @Target(ElementType.TYPE_USE)" in it },
                problems.toString(),
            )
        }

    @Test
    fun `duplicate qualifier names are rejected including polymorphic ones`() = withSources { dir ->
        validHierarchy(dir)
        dir.resolve("other").mkdirs()
        dir.resolve("other/PolyOne.java").writeText(
            """
            package other;
            import java.lang.annotation.*;
            import org.checkerframework.framework.qual.*;
            @PolymorphicQualifier(demo.qual.Root.class)
            @Target(ElementType.TYPE_USE)
            @Retention(RetentionPolicy.RUNTIME)
            public @interface PolyOne {}
            """.trimIndent(),
        )
        val problems = QualifierValidator.validateTypeUseLattice(dir, level3())
        assertTrue(problems.any { "duplicate qualifier simple name '@PolyOne'" in it }, problems.toString())
    }

    @Test
    fun `config-only ceiling move from level 3 to level 2 flips the validator`() = withSources { dir ->
        validHierarchy(dir)
        write(dir, "PolyOne", "@PolymorphicQualifier(Root.class)")
        assertTrue(QualifierValidator.validateTypeUseLattice(dir, level3()).isEmpty())
        // Template bytes are not touched by the policy move.
        assertTrue("{{polymorphic_rules}}" !in PromptTemplates.load("synthesis.md"))
        assertTrue("{{polymorphic_rules}}" !in PromptTemplates.load("application.md"))
        val disabled = QualifierValidator.validateTypeUseLattice(dir, level2())
        assertTrue(disabled.any { "missing @SubtypeOf" in it }, disabled.toString())
        assertTrue(QualifierValidator.validateTypeUseLattice(dir, level2Enabled()).isEmpty())
    }

    @Test
    fun `plain hierarchy is accepted at every ceiling with no poly qualifiers`() = withSources { dir ->
        write(dir, "Root", "@SubtypeOf({})", "@DefaultQualifierInHierarchy")
        write(dir, "Bottom", "@SubtypeOf(Root.class)")
        FreedomLevel.entries.forEach { level ->
            assertEquals(
                emptyList(),
                QualifierValidator.validateTypeUseLattice(dir, EffectiveFreedomPolicy(level, emptyMap())),
                "valid plain hierarchy at $level",
            )
        }
        write(dir, "NoSubtype", "@DefaultQualifierInHierarchy")
        val legacy = listOf(FreedomLevel.LEVEL_0, FreedomLevel.LEVEL_1, FreedomLevel.LEVEL_2)
            .associateWith { level ->
                QualifierValidator.validateTypeUseLattice(dir, EffectiveFreedomPolicy(level, emptyMap()))
            }
        val level0 = legacy.getValue(FreedomLevel.LEVEL_0)
        assertEquals(level0, legacy.getValue(FreedomLevel.LEVEL_1))
        assertEquals(level0, legacy.getValue(FreedomLevel.LEVEL_2))
        assertTrue(level0.any { "missing @SubtypeOf" in it }, level0.toString())
    }

    private fun validHierarchy(dir: File) {
        write(dir, "Root", "@SubtypeOf({})", "@DefaultQualifierInHierarchy")
        write(dir, "Bottom", "@SubtypeOf(Root.class)")
        write(dir, "PolyOne", "@PolymorphicQualifier(Root.class)", target = "@Target(ElementType.TYPE_USE)")
    }

    private fun write(
        dir: File,
        name: String,
        vararg annotations: String,
        target: String = "@Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})",
    ) {
        dir.resolve("$name.java").writeText(
            buildString {
                append("package demo.qual;\n")
                append("import java.lang.annotation.*;\n")
                append("import org.checkerframework.framework.qual.*;\n")
                annotations.forEach { append(it).append('\n') }
                append(target).append('\n')
                append("@Retention(RetentionPolicy.RUNTIME)\n")
                append("public @interface $name {}\n")
            },
        )
    }

    private inline fun withSources(block: (File) -> Unit) {
        val sources = Files.createTempDirectory("qualifier-validator-poly-test").toFile()
        try {
            block(sources)
        } finally {
            pipeline.util.FileOps.deleteRecursively(sources)
        }
    }
}
