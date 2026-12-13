package pipeline.validators

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import pipeline.cas.ChangedPath
import pipeline.config.EffectiveFreedomPolicy
import pipeline.stages.BuiltinCheckerCatalog
import pipeline.stages.CheckerCategory
import pipeline.stages.Fqcn
import pipeline.stages.FreedomLevel
import pipeline.stages.GuardrailViolationCategory
import pipeline.stages.SynthesizedLattice

/**
 * Covers the semantic contract check in [AstGuard]: contradictory contracts
 * for one target. Contracts naming the lattice bottom are accepted. Grammar, parameter-index,
 * result-type and field-resolution problems remain the Checker Framework's job
 * and must not produce AST-guard violations.
 */
class AstGuardContractTest {

    private val fooPath = "src/main/java/com/example/Foo.java"

    private val baselineFoo = """
        package com.example;

        public class Foo {
            public String greet(String name) {
                return "hello " + name;
            }
        }
    """.trimIndent()

    /**
     * A contract may name the lattice bottom. In a single-child lattice the
     * child is the bottom and the only refined qualifier; rejecting it made the
     * contracts a synthesized design called for impossible to apply.
     */
    @Test
    fun `bottom qualifier contracts of every kind are accepted`() {
        listOf(
            """@RequiresQualifier(expression = "name", qualifier = IdentityBottom.class)""",
            """@EnsuresQualifier(expression = "name", qualifier = IdentityBottom.class)""",
            """@EnsuresQualifierIf(result = true, expression = "name", qualifier = IdentityBottom.class)""",
        ).forEach { contract ->
            withRepo { dir, artifacts ->
                write(dir, """
                    package com.example;

                    import com.example.qual.IdentityBottom;
                    import org.checkerframework.framework.qual.EnsuresQualifier;
                    import org.checkerframework.framework.qual.EnsuresQualifierIf;
                    import org.checkerframework.framework.qual.RequiresQualifier;

                    public class Foo {
                        $contract
                        public String greet(String name) {
                            return "hello " + name;
                        }
                    }
                """.trimIndent())

                val result = AstGuard.validate(
                    dir, listOf(ChangedPath("M", fooPath)), lattice(artifacts),
                    policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())
                )

                assertTrue(result.valid, "$contract must be accepted, got: ${result.violations}")
            }
        }
    }

    @Test
    fun `conflicting requires contracts on the same expression are rejected`() {
        withRepo { dir, artifacts ->
            write(dir, """
                package com.example;

                import com.example.qual.Anonymous;
                import com.example.qual.Authenticated;
                import org.checkerframework.framework.qual.RequiresQualifier;

                public class Foo {
                    @RequiresQualifier(expression = "name", qualifier = Authenticated.class)
                    @RequiresQualifier(expression = "name", qualifier = Anonymous.class)
                    public String greet(String name) {
                        return "hello " + name;
                    }
                }
            """.trimIndent())

            val result = AstGuard.validate(
                dir, listOf(ChangedPath("M", fooPath)), lattice(artifacts),
                policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())
            )

            assertTrue(!result.valid, "contradictory contracts must be rejected: ${result.violations}")
            val conflicts = result.violations.filter {
                it.message.contains("Conflicting contracts for expression 'name'")
            }
            assertEquals(1, conflicts.size, "one message per contradiction, got: ${result.violations}")
            assertTrue(
                conflicts.single().message.contains("@Authenticated") &&
                    conflicts.single().message.contains("@Anonymous") &&
                    conflicts.single().category == GuardrailViolationCategory.SIGNATURE_TAMPERING,
                "unexpected conflict message: ${conflicts.single()}"
            )
        }
    }

    @Test
    fun `redundant ancestor and descendant contracts are accepted`() {
        withRepo { dir, artifacts ->
            write(dir, """
                package com.example;

                import com.example.qual.Authorized;
                import com.example.qual.Identity;
                import org.checkerframework.framework.qual.RequiresQualifier;

                public class Foo {
                    @RequiresQualifier(expression = "name", qualifier = Identity.class)
                    @RequiresQualifier(expression = "name", qualifier = Authorized.class)
                    public String greet(String name) {
                        return "hello " + name;
                    }
                }
            """.trimIndent())

            val result = AstGuard.validate(
                dir, listOf(ChangedPath("M", fooPath)), lattice(artifacts),
                policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())
            )

            assertTrue(
                result.valid,
                "@Identity is an ancestor of @Authorized, so the pair is consistent: ${result.violations}"
            )
        }
    }

    @Test
    fun `a single contract on an inner qualifier is accepted`() {
        withRepo { dir, artifacts ->
            write(dir, """
                package com.example;

                import com.example.qual.Authenticated;
                import org.checkerframework.framework.qual.RequiresQualifier;

                public class Foo {
                    @RequiresQualifier(expression = "name", qualifier = Authenticated.class)
                    public String greet(String name) {
                        return "hello " + name;
                    }
                }
            """.trimIndent())

            val result = AstGuard.validate(
                dir, listOf(ChangedPath("M", fooPath)), lattice(artifacts),
                policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())
            )

            assertTrue(result.valid, "a normal contract must be accepted, got: ${result.violations}")
        }
    }

    @Test
    fun `grammar and index errors are left to the checker framework`() {
        withRepo { dir, artifacts ->
            write(dir, """
                package com.example;

                import com.example.qual.Authenticated;
                import org.checkerframework.framework.qual.RequiresQualifier;

                public class Foo {
                    @RequiresQualifier(expression = "#9", qualifier = Authenticated.class)
                    public String greet(String name) {
                        return "hello " + name;
                    }
                }
            """.trimIndent())

            val result = AstGuard.validate(
                dir, listOf(ChangedPath("M", fooPath)), lattice(artifacts),
                policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())
            )

            // Out-of-range parameter indices are Checker Framework diagnostics;
            // this lint must stay silent so the two layers do not duplicate.
            assertTrue(result.valid, "index-range checks must not be duplicated here: ${result.violations}")
        }
    }

    @Test
    fun `builtin lattice without custom sources does not report contract conflicts`() {
        withRepo { dir, artifacts ->
            write(dir, """
                package com.example;

                import org.checkerframework.checker.nullness.qual.NonNull;
                import org.checkerframework.checker.nullness.qual.Nullable;
                import org.checkerframework.framework.qual.RequiresQualifier;

                public class Foo {
                    @RequiresQualifier(expression = "name", qualifier = NonNull.class)
                    @RequiresQualifier(expression = "name", qualifier = Nullable.class)
                    public String greet(String name) {
                        return "hello " + name;
                    }
                }
            """.trimIndent())

            val result = AstGuard.validate(
                dir, listOf(ChangedPath("M", fooPath)), builtinLattice(artifacts),
                policy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_1, emptyMap())
            )

            // Built-in qualifier relations live in compiled sources; without a
            // discovered custom hierarchy this lint must not guess a conflict.
            assertTrue(result.valid, "built-in lattice must not trigger the lint: ${result.violations}")
        }
    }

    private fun write(dir: File, text: String) {
        val target = dir.resolve(fooPath)
        target.parentFile.mkdirs()
        target.writeText(text)
    }

    private fun lattice(artifacts: File) = SynthesizedLattice(
        customQualsJar = artifacts.resolve("custom-quals.jar"),
        placementGuideFile = artifacts.resolve("placement_guide.md"),
        customQualsSrcDir = artifacts.resolve("src"),
        qualifierClassNames = listOf(
            Fqcn("com.example.qual.Identity"),
            Fqcn("com.example.qual.Authenticated"),
            Fqcn("com.example.qual.Authorized"),
            Fqcn("com.example.qual.Anonymous"),
            Fqcn("com.example.qual.AnonymousBottom"),
            Fqcn("com.example.qual.IdentityBottom")
        ),
        qualifiersCount = 6,
        processor = "org.checkerframework.checker.nullness.NullnessChecker",
        checkerCategory = CheckerCategory.CUSTOM_QUALIFIER_HIERARCHY
    )

    private fun builtinLattice(artifacts: File) = SynthesizedLattice(
        customQualsJar = artifacts.resolve("custom-quals.jar"),
        placementGuideFile = artifacts.resolve("placement_guide.md"),
        customQualsSrcDir = artifacts.resolve("absent-src"),
        qualifierClassNames = emptyList(),
        qualifiersCount = 0,
        processor = BuiltinCheckerCatalog.nullness.processor,
        checkerCategory = CheckerCategory.BUILTIN_CHECKER
    )

    private fun withRepo(block: (File, File) -> Unit) {
        val dir = GitRepos.tempDir("astguard-contract")
        try {
            GitRepos.init(dir, mapOf(fooPath to baselineFoo))
            val artifacts = Files.createTempDirectory("astguard-contract-artifacts").toFile()
            try {
                writeQualifierSources(artifacts.resolve("src").apply { mkdirs() })
                block(dir, artifacts)
            } finally {
                artifacts.deleteRecursively()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * Identity is the root. Authenticated and Anonymous are incomparable
     * siblings; IdentityBottom and AnonymousBottom are the only leaves, so
     * `QualifierDiscovery` reports them as bottom.
     */
    private fun writeQualifierSources(dir: File) {
        qualifier(dir, "Identity", "@SubtypeOf({})", "@DefaultQualifierInHierarchy")
        qualifier(dir, "Authenticated", "@SubtypeOf(Identity.class)")
        qualifier(dir, "Authorized", "@SubtypeOf(Authenticated.class)")
        qualifier(dir, "Anonymous", "@SubtypeOf(Identity.class)")
        qualifier(dir, "AnonymousBottom", "@SubtypeOf(Anonymous.class)")
        qualifier(dir, "IdentityBottom", "@SubtypeOf(Authorized.class)")
    }

    private fun qualifier(dir: File, name: String, vararg meta: String) {
        dir.resolve("$name.java").writeText(
            buildString {
                append("package com.example.qual;\n")
                append("import java.lang.annotation.*;\n")
                append("import org.checkerframework.framework.qual.*;\n")
                meta.forEach { append(it).append('\n') }
                append("@Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})\n")
                append("@Retention(RetentionPolicy.RUNTIME)\n")
                append("public @interface $name {}\n")
            }
        )
    }
}
