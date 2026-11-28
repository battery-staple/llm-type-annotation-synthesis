package pipeline.validators

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import pipeline.cas.ChangedPath
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.stages.CheckerCategory
import pipeline.stages.Fqcn
import pipeline.stages.FreedomLevel
import pipeline.stages.GuardrailViolationCategory
import pipeline.stages.SynthesizedLattice

class AstGuardTest {

    private val fooPath = "src/main/java/com/example/Foo.java"
    private val pkgInfoPath = "src/main/java/com/example/package-info.java"

    private val baselineFoo = """
        package com.example;

        public class Foo {
            public String greet(String name) {
                return "hello " + name;
            }
        }
    """.trimIndent()

    private fun lattice() = SynthesizedLattice(
        customQualsJar = File("custom-quals.jar"),
        placementGuideFile = File("placement_guide.md"),
        customQualsSrcDir = File("custom_quals_src"),
        qualifierClassNames = listOf(Fqcn("com.example.qual.Positive")),
        qualifiersCount = 1,
        processor = "org.checkerframework.checker.nullness.NullnessChecker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY
    )

    private fun repoWith(files: Map<String, String>): File {
        val dir = GitRepos.tempDir("astguard")
        GitRepos.init(dir, files)
        return dir
    }

    private fun modify(dir: File, relPath: String, text: String) {
        val target = dir.resolve(relPath)
        target.parentFile.mkdirs()
        target.writeText(text)
    }

    @Test
    fun `adding a type-use qualifier and import on a parameter passes`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;

            public class Foo {
                public String greet(@Positive String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )

        assertTrue(result.valid, "expected no violations, got: ${result.violations}")
        assertTrue(result.placements.isNotEmpty(), "expected qualifier placements in changed files")
    }

    @Test
    fun `changing a statement is rejected`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                public String greet(String name) {
                    return "bye";
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )

        assertTrue(!result.valid, "statement change must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.EXECUTABLE_EDIT },
            "expected EXECUTABLE_EDIT, got: ${result.violations}"
        )
    }

    @Test
    fun `adding SuppressWarnings is rejected as suppression`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                @SuppressWarnings("all")
                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )

        assertTrue(!result.valid, "SuppressWarnings addition must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.SUPPRESSION },
            "expected SUPPRESSION, got: ${result.violations}"
        )
    }

    @Test
    fun `unauthorized import is rejected`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, """
            package com.example;

            import java.util.ArrayList;

            public class Foo {
                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )

        assertTrue(!result.valid, "unauthorized import must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.EXECUTABLE_EDIT },
            "expected EXECUTABLE_EDIT, got: ${result.violations}"
        )
    }

    @Test
    fun `package-info with only a Checker defaulting annotation passes`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, pkgInfoPath, """
            @org.checkerframework.framework.qual.DefaultQualifier(com.example.qual.Positive.class)
            package com.example;
        """.trimIndent())

        val result = AstGuard.validate(
            dir, listOf(ChangedPath("A", pkgInfoPath)), lattice()
        )

        assertTrue(result.valid, "permitted package-info must pass, got: ${result.violations}")
    }

    @Test
    fun `package-info with a method fails`() {
        val text = """
            package com.example;
            import org.checkerframework.framework.qual.DefaultQualifier;
            @DefaultQualifier(com.example.qual.Positive.class)
            public class Extra {
                public void helper() {
                }
            }
        """.trimIndent()

        assertTrue(AstGuard.validatePackageInfo(text).isNotEmpty(), "gate must report problems")

        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, pkgInfoPath, text)
        val result = AstGuard.validate(
            dir, listOf(ChangedPath("A", pkgInfoPath)), lattice()
        )

        assertTrue(!result.valid, "package-info with executable content must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.PACKAGE_INFO_CHANGE },
            "expected PACKAGE_INFO_CHANGE, got: ${result.violations}"
        )
    }

    @Test
    fun `valid package-info text has no problems`() {
        val text = """
            @org.checkerframework.framework.qual.DefaultQualifier(com.example.qual.Positive.class)
            package com.example;
        """.trimIndent()
        assertEquals(emptyList(), AstGuard.validatePackageInfo(text))
    }

    private fun policy(ceiling: FreedomLevel, levels: Map<String, String> = emptyMap()) =
        EffectiveFreedomPolicy(ceiling, levels.mapValues { (id, level) -> FeatureCatalog.parseLevel(id, level) })

    private fun withRequiresQualifier(body: String): String = """
        package com.example;

        public class Foo {
            @org.checkerframework.framework.qual.RequiresQualifier(expression = "name", qualifier = com.example.qual.Positive.class)
            public String greet(String name) {
                return "hello " + name;
            }
        }
    """.trimIndent()

    @Test
    fun `contract declaration is rejected at L0 and accepted at L1`() {
        val rejected = repoWith(mapOf(fooPath to baselineFoo))
        modify(rejected, fooPath, withRequiresQualifier(baselineFoo))
        val l0 = AstGuard.validate(
            rejected, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_0)
        )
        assertTrue(!l0.valid, "@RequiresQualifier must be rejected at L0")
        assertTrue(
            l0.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING at L0, got: ${l0.violations}"
        )

        val accepted = repoWith(mapOf(fooPath to baselineFoo))
        modify(accepted, fooPath, withRequiresQualifier(baselineFoo))
        val l1 = AstGuard.validate(
            accepted, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(l1.valid, "@RequiresQualifier must be accepted at L1, got: ${l1.violations}")
    }

    @Test
    fun `config-only feature move flips contract acceptance without code change`() {
        val source = withRequiresQualifier(baselineFoo)
        val atLevel0 = repoWith(mapOf(fooPath to baselineFoo))
        modify(atLevel0, fooPath, source)
        val default = AstGuard.validate(
            atLevel0, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_0)
        )
        assertTrue(!default.valid, "default L0 must reject the contract")

        val moved = repoWith(mapOf(fooPath to baselineFoo))
        modify(moved, fooPath, source)
        val lifted = AstGuard.validate(
            moved, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_0, mapOf("requires_qualifier" to "level0"))
        )
        assertTrue(lifted.valid, "config-only feature move must accept the contract, got: ${lifted.violations}")
    }

    @Test
    fun `dependent qualifier is rejected at L0 and accepted at L2`() {
        val annotated = """
            package com.example;

            public class Foo {
                @org.checkerframework.common.value.qual.IntRange(from = 1, to = 10) String value;
            }
        """.trimIndent()
        val baseline = """
            package com.example;

            public class Foo {
                String value;
            }
        """.trimIndent()

        val l0Repo = repoWith(mapOf(fooPath to baseline))
        modify(l0Repo, fooPath, annotated)
        val l0 = AstGuard.validate(
            l0Repo, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_0)
        )
        assertTrue(!l0.valid, "@IntRange must be rejected at L0")

        val l2Repo = repoWith(mapOf(fooPath to baseline))
        modify(l2Repo, fooPath, annotated)
        val l2 = AstGuard.validate(
            l2Repo, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_2)
        )
        assertTrue(l2.valid, "@IntRange must be accepted at L2, got: ${l2.violations}")
    }

    @Test
    fun `executable argument in a bound is rejected even when the feature is enabled`() {
        val annotated = """
            package com.example;

            public class Foo {
                @org.checkerframework.common.value.qual.IntRange(from = computeBound(), to = 10) String value;
            }
        """.trimIndent()
        val baseline = """
            package com.example;

            public class Foo {
                String value;
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, annotated)
        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_2)
        )
        assertTrue(!result.valid, "method call in an annotation bound must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.EXECUTABLE_EDIT },
            "expected EXECUTABLE_EDIT, got: ${result.violations}"
        )
    }
}
