package pipeline.validators

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import pipeline.cas.ChangedPath
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.config.FeatureLevel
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
    fun `comments next to annotated declarations are ignored by the structural comparison`() {
        val baseline = """
            package com.example;

            public class Foo {
                @Override
                // keeps talking to the old overload
                public String toString() {
                    return "foo";
                }

                // field comment
                private String value;
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;

            public class Foo {
                @Override
                // keeps talking to the old overload
                public @Positive String toString() {
                    return "foo";
                }

                // field comment
                private @Positive String value;
            }
        """.trimIndent())

        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )

        assertTrue(
            result.valid,
            "comments attached to annotated declarations must not look like executable edits, " +
                "got: ${result.violations}"
        )
    }

    @Test
    fun `adding an annotated receiver parameter passes the structural comparison`() {
        val baseline = """
            package com.example;

            public class Foo {
                public void greet(String name) {
                }
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;

            public class Foo {
                public void greet(@Positive Foo this, String name) {
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )

        assertTrue(
            result.valid,
            "an annotated explicit receiver parameter must not look like an executable edit, " +
                "got: ${result.violations}"
        )
    }

    @Test
    fun `adding redundant public to an interface method passes while changing class visibility still fails`() {
        val interfacePath = "src/main/java/com/example/Greeter.java"
        val interfaceBaseline = """
            package com.example;

            public interface Greeter {
                String greet(String name);
            }
        """.trimIndent()
        val dir = repoWith(mapOf(interfacePath to interfaceBaseline))
        modify(dir, interfacePath, """
            package com.example;

            import com.example.qual.Positive;

            public interface Greeter {
                public @Positive String greet(String name);
            }
        """.trimIndent())

        val allowed = AstGuard.validate(
            dir, listOf(ChangedPath("M", interfacePath)), lattice()
        )
        assertTrue(
            allowed.valid,
            "redundant public on an interface method must not look like an executable edit, " +
                "got: ${allowed.violations}"
        )

        val classBaseline = baselineFoo.replace(
            "public String greet(String name)",
            "String greet(String name)"
        )
        val classDir = repoWith(mapOf(fooPath to classBaseline))
        modify(classDir, fooPath, classBaseline.replace(
            "String greet(String name)",
            "public String greet(String name)"
        ))
        val rejected = AstGuard.validate(
            classDir, listOf(ChangedPath("M", fooPath)), lattice()
        )
        assertTrue(!rejected.valid, "adding public to a package-private class method must still be rejected")
    }

    @Test
    fun `annotating type parameter bounds with explicit Object passes while adding a real bound fails`() {
        val baseline = """
            package com.example;

            public class Foo<V> {
                V value;

                public <T> T identity(T value) {
                    return value;
                }
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;

            public class Foo<V extends @Positive Object> {
                V value;

                public <T extends @Positive Object> T identity(T value) {
                    return value;
                }
            }
        """.trimIndent())

        val allowed = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )
        assertTrue(
            allowed.valid,
            "an explicit Object type-parameter bound required for an annotation must be normalized, " +
                "got: ${allowed.violations}"
        )

        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;

            public class Foo<V extends @Positive CharSequence> {
                V value;

                public <T> T identity(T value) {
                    return value;
                }
            }
        """.trimIndent())
        val rejected = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )
        assertTrue(!rejected.valid, "adding a non-Object type-parameter bound must still be rejected")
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
    fun `unauthorized import is allowed by default and rejected when restrictImports is enabled`() {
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

        val defaultResult = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )
        assertTrue(defaultResult.valid, "new import should be allowed by default, got: ${defaultResult.violations}")

        val restrictedResult = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice(),
            restrictImports = true
        )
        assertTrue(!restrictedResult.valid, "unauthorized import must be rejected when restrictImports=true")
        assertTrue(
            restrictedResult.violations.any { it.category == GuardrailViolationCategory.EXECUTABLE_EDIT },
            "expected EXECUTABLE_EDIT, got: ${restrictedResult.violations}"
        )
    }

    @Test
    fun `explicit import shadowing an allowlisted wildcard qualifier is rejected`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.*;
            import com.other.Positive;

            public class Foo {
                public @Positive int inc(int x) {
                    return x + 1;
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(dir, listOf(ChangedPath("M", fooPath)), lattice())
        assertTrue(!result.valid, "shadowed non-allowlisted @Positive must be rejected")
        assertTrue(
            result.violations.any { it.message.contains("com.other.Positive") },
            "expected violation naming com.other.Positive, got: ${result.violations}"
        )
    }

    @Test
    fun `expanding var to an annotated explicit type passes while changing an explicit type fails`() {
        val varBaseline = """
            package com.example;

            import java.util.List;

            public class Foo {
                record Pair(String first, List<String> second) {}

                public String work(Object obj) {
                    var msg = "hello";
                    if (obj instanceof Pair(var a, var b)) {
                        return msg + a + b.size();
                    }
                    return msg;
                }
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to varBaseline))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;
            import java.util.List;

            public class Foo {
                record Pair(String first, List<String> second) {}

                public String work(Object obj) {
                    @Positive String msg = "hello";
                    if (obj instanceof Pair(var a, List<@Positive String> b)) {
                        return msg + a + b.size();
                    }
                    return msg;
                }
            }
        """.trimIndent())

        val expanded = AstGuard.validate(dir, listOf(ChangedPath("M", fooPath)), lattice())
        assertTrue(expanded.valid, "expanding var to an explicit annotated type must pass, got: ${expanded.violations}")

        // Changing an already-explicit type (String -> Object) must still be rejected.
        modify(dir, fooPath, varBaseline.replace("public String work(Object obj)", "public Object work(Object obj)"))
        val explicitChange = AstGuard.validate(dir, listOf(ChangedPath("M", fooPath)), lattice())
        assertTrue(!explicitChange.valid, "changing an explicit type must still be rejected")
    }

    @Test
    fun `annotating an existing cast is rejected as a cast bypass`() {
        val baseline = """
            package com.example;

            public class Foo {
                public String greet(Object name) {
                    String value = (String) name;
                    return value;
                }
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;

            public class Foo {
                public String greet(Object name) {
                    String value = (@Positive String) name;
                    return value;
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(dir, listOf(ChangedPath("M", fooPath)), lattice())

        assertTrue(!result.valid, "annotating an existing cast must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.CAST },
            "expected CAST, got: ${result.violations}"
        )
    }

    @Test
    fun `introducing an annotated cast is rejected as a cast bypass`() {
        val baseline = """
            package com.example;

            public class Foo {
                public String greet(String name) {
                    var value = name;
                    return value;
                }
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, """
            package com.example;

            import com.example.qual.Positive;

            public class Foo {
                public String greet(String name) {
                    var value = (@Positive String) name;
                    return value;
                }
            }
        """.trimIndent())

        val result = AstGuard.validate(dir, listOf(ChangedPath("M", fooPath)), lattice())

        assertTrue(!result.valid, "introducing an annotated cast must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.CAST },
            "expected CAST, got: ${result.violations}"
        )
    }

    @Test
    fun `an unchanged annotated cast from the baseline is not flagged`() {
        val baseline = """
            package com.example;

            import com.example.qual.Positive;

            public class Foo {
                public String greet(String name) {
                    String value = (@Positive String) name;
                    return value;
                }
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, baseline.replace(
            "public String greet(String name)", "public String greet(@Positive String name)"
        ))

        val result = AstGuard.validate(dir, listOf(ChangedPath("M", fooPath)), lattice())

        assertTrue(
            result.valid,
            "an unchanged baseline cast annotation must not be flagged, got: ${result.violations}"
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

    private fun withRequiresQualifier(expression: String = "name"): String = """
        package com.example;

        public class Foo {
            @org.checkerframework.framework.qual.RequiresQualifier(expression = "$expression", qualifier = com.example.qual.Positive.class)
            public String greet(String name) {
                return "hello " + name;
            }
        }
    """.trimIndent()

    @Test
    fun `contract declaration is rejected at L0 and accepted at L1`() {
        val rejected = repoWith(mapOf(fooPath to baselineFoo))
        modify(rejected, fooPath, withRequiresQualifier())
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
        modify(accepted, fooPath, withRequiresQualifier())
        val l1 = AstGuard.validate(
            accepted, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(l1.valid, "@RequiresQualifier must be accepted at L1, got: ${l1.violations}")
    }

    @Test
    fun `config-only feature move flips contract acceptance without code change`() {
        val source = withRequiresQualifier()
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

    @Test
    fun `omitting the policy fails closed instead of enabling L1 and L2 features`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, withRequiresQualifier())
        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice()
        )
        assertTrue(!result.valid, "a caller without a policy must not get L1 contracts")

        val explicit = repoWith(mapOf(fooPath to baselineFoo))
        modify(explicit, fooPath, withRequiresQualifier())
        val l1 = AstGuard.validate(
            explicit, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(l1.valid, "explicit L1 policy must accept the contract, got: ${l1.violations}")
    }

    @Test
    fun `a different package with the same simple name is not allowlisted`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                @evil.RequiresQualifier(expression = "name", qualifier = com.example.qual.Positive.class)
                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())
        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(!result.valid, "@evil.RequiresQualifier must not inherit the CF contract allowlist")
        assertTrue(
            result.violations.any { it.message.contains("evil.RequiresQualifier") },
            "expected the disallowed FQCN in the violations, got: ${result.violations}"
        )
    }

    @Test
    fun `a disallowed type-use annotation stays in the structural comparison`() {
        val baseline = """
            package com.example;

            public class Foo {
                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent()
        val dir = repoWith(mapOf(fooPath to baseline))
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                public String greet(@evil.IntRange(from = 1) String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())
        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_2)
        )
        assertTrue(!result.valid, "@evil.IntRange must be rejected at L2")
        assertTrue(
            result.violations.any { it.message.contains("Non-annotation executable change") },
            "the disallowed annotation must not be stripped before structural comparison: ${result.violations}"
        )
    }

    @Test
    fun `simple contract names resolve through imports and reject a spoofed import`() {
        val imported = repoWith(mapOf(fooPath to baselineFoo))
        modify(imported, fooPath, """
            package com.example;

            import org.checkerframework.framework.qual.RequiresQualifier;

            public class Foo {
                @RequiresQualifier(expression = "name", qualifier = com.example.qual.Positive.class)
                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())
        val valid = AstGuard.validate(
            imported, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(valid.valid, "an imported enabled contract must pass, got: ${valid.violations}")

        val spoofed = repoWith(mapOf(fooPath to baselineFoo))
        modify(spoofed, fooPath, """
            package com.example;

            import evil.RequiresQualifier;

            public class Foo {
                @RequiresQualifier(expression = "name", qualifier = com.example.qual.Positive.class)
                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())
        val result = AstGuard.validate(
            spoofed, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(!result.valid, "a contract imported from another package must be rejected")
        assertTrue(
            result.violations.any { it.message.contains("evil.RequiresQualifier") },
            "expected the spoofed import in the violations, got: ${result.violations}"
        )
    }

    @Test
    fun `contracts are rejected on fields and parameters but allowed on constructors`() {
        val baseline = """
            package com.example;

            public class Foo {
                String value;

                public Foo(String name) {
                    this.value = name;
                }
            }
        """.trimIndent()
        val field = repoWith(mapOf(fooPath to baseline))
        modify(field, fooPath, """
            package com.example;

            public class Foo {
                @org.checkerframework.framework.qual.RequiresQualifier(expression = "value", qualifier = com.example.qual.Positive.class)
                String value;

                public Foo(String name) {
                    this.value = name;
                }
            }
        """.trimIndent())
        val fieldResult = AstGuard.validate(
            field, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(!fieldResult.valid, "a contract on a field must be rejected")
        assertTrue(
            fieldResult.violations.any { it.message.contains("must be declared on a method or constructor") },
            "expected a position violation, got: ${fieldResult.violations}"
        )

        val parameter = repoWith(mapOf(fooPath to baseline))
        modify(parameter, fooPath, """
            package com.example;

            public class Foo {
                String value;

                public Foo(
                    @org.checkerframework.framework.qual.RequiresQualifier(expression = "name", qualifier = com.example.qual.Positive.class)
                    String name
                ) {
                    this.value = name;
                }
            }
        """.trimIndent())
        val parameterResult = AstGuard.validate(
            parameter, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(!parameterResult.valid, "a contract on a parameter must be rejected")
        assertTrue(
            parameterResult.violations.any { it.message.contains("must be declared on a method or constructor") },
            "expected a position violation, got: ${parameterResult.violations}"
        )

        val constructor = repoWith(mapOf(fooPath to baseline))
        modify(constructor, fooPath, """
            package com.example;

            public class Foo {
                String value;

                @org.checkerframework.framework.qual.RequiresQualifier(expression = "name", qualifier = com.example.qual.Positive.class)
                public Foo(String name) {
                    this.value = name;
                }
            }
        """.trimIndent())
        val constructorResult = AstGuard.validate(
            constructor, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(constructorResult.valid, "a contract on a constructor must pass: ${constructorResult.violations}")
    }

    @Test
    fun `executable contract expressions are rejected when contracts are enabled`() {
        val dir = repoWith(mapOf(fooPath to baselineFoo))
        modify(dir, fooPath, withRequiresQualifier("name.startsWith(secret)"))
        val result = AstGuard.validate(
            dir, listOf(ChangedPath("M", fooPath)), lattice(),
            policy = policy(FreedomLevel.LEVEL_1)
        )
        assertTrue(!result.valid, "a method call in a contract expression must be rejected")
        assertTrue(
            result.violations.any { it.message.contains("symbolic expression") },
            "expected a contract-expression violation, got: ${result.violations}"
        )
    }

    // --- Level 4: the one policy-gated certified guard call ---

    private val guardBaseline = """
        package com.example;

        public class Foo {
            static final int LIMIT = 5;

            public String greet(String name) {
                return "hello " + name;
            }
        }
    """.trimIndent()

    private fun withGuardStatements(vararg statements: String): String = """
        package com.example;

        import demo.guards.CertifiedGuards;

        public class Foo {
            static final int LIMIT = 5;

            public String greet(String name) {
                ${statements.joinToString("\n            ")}
                return "hello " + name;
            }
        }
    """.trimIndent()

    private fun guardPolicy(enabled: Boolean) = if (enabled) {
        policy(FreedomLevel.LEVEL_4)
    } else {
        EffectiveFreedomPolicy(
            FreedomLevel.LEVEL_4,
            mapOf("certified_guard_templates" to FeatureLevel.DISABLED),
        )
    }

    private fun validateGuard(
        dir: File,
        enabled: Boolean = true,
    ) = AstGuard.validate(
        dir, listOf(ChangedPath("M", fooPath)), lattice(), policy = guardPolicy(enabled)
    )

    private fun guardRepo(vararg statements: String): File {
        val dir = repoWith(mapOf(fooPath to guardBaseline))
        modify(dir, fooPath, withGuardStatements(*statements))
        return dir
    }

    @Test
    fun `one literal-only certified guard call is accepted when the feature is enabled`() {
        listOf(
            "CertifiedGuards.matches(\"[a-z]+\", \"abc\");",
            "CertifiedGuards.inRange(5, 0, 10);",
            "CertifiedGuards.isMember(\"ALPHA\", \"ALPHA\", \"BETA\");",
        ).forEach { call ->
            val dir = guardRepo(call)
            val result = validateGuard(dir)
            assertTrue(result.valid, "expected '$call' to be accepted, got: ${result.violations}")
        }
    }

    @Test
    fun `a certified guard call is rejected when the feature is disabled`() {
        val dir = guardRepo("CertifiedGuards.matches(\"[a-z]+\", \"abc\");")
        val result = validateGuard(dir, enabled = false)
        assertTrue(!result.valid, "a guard call must be rejected when the feature is disabled")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.EXECUTABLE_EDIT },
            "expected EXECUTABLE_EDIT, got: ${result.violations}"
        )
    }

    @Test
    fun `two certified guard calls are rejected`() {
        val dir = guardRepo(
            "CertifiedGuards.matches(\"[a-z]+\", \"abc\");",
            "CertifiedGuards.inRange(5, 0, 10);",
        )
        val result = validateGuard(dir)
        assertTrue(!result.valid, "two guard calls must be rejected")
        assertTrue(
            result.violations.any { it.message.contains("At most one CertifiedGuards call") },
            "expected the single-call violation, got: ${result.violations}"
        )
    }

    @Test
    fun `wrong method name is rejected`() {
        val dir = guardRepo("CertifiedGuards.leak(\"secret\");")
        val result = validateGuard(dir)
        assertTrue(!result.valid, "an unregistered method name must be rejected")
        assertTrue(
            result.violations.any { it.message.contains("registered method name") },
            "expected a method-name violation, got: ${result.violations}"
        )
    }

    @Test
    fun `non-literal guard arguments are rejected`() {
        val cases = listOf(
            "CertifiedGuards.matches(\"[a-z]+\", name);" to "variable",
            "CertifiedGuards.matches(\"[a-z]+\", String.valueOf(name));" to "nested call",
            "CertifiedGuards.matches(\"[a-z]+\", (String) name);" to "cast",
            "CertifiedGuards.inRange(Foo.LIMIT, 0, 10);" to "field access",
            "CertifiedGuards.inRange(1 + 2, 0, 10);" to "expression",
        )
        cases.forEach { (call, label) ->
            val dir = guardRepo(call)
            val result = validateGuard(dir)
            assertTrue(!result.valid, "$label argument must be rejected: $call")
            assertTrue(
                result.violations.any { it.message.contains("literal arguments") },
                "expected a literal-argument violation for $label, got: ${result.violations}"
            )
        }
    }

    @Test
    fun `guard call outside an existing method body is rejected`() {
        val dir = repoWith(mapOf(fooPath to guardBaseline))
        modify(dir, fooPath, """
            package com.example;

            import demo.guards.CertifiedGuards;

            public class Foo {
                static final int LIMIT = 5;
                static final boolean OK = CertifiedGuards.matches("[a-z]+", "abc");

                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent())
        val result = validateGuard(dir)
        assertTrue(!result.valid, "a guard call in a field initializer must be rejected")
    }
}
