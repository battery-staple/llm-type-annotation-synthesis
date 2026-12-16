package pipeline.validators

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import pipeline.cas.ChangedPath
import pipeline.stages.CastPolicy
import pipeline.stages.DeclarationAnnotationPolicy
import pipeline.stages.GuardrailViolationCategory
import pipeline.stages.LocalAnnotationPolicy

class DiffAwareAstGuardTest {

    private val fooPath = "src/main/java/com/example/Foo.java"
    private val testPath = "src/test/java/com/example/FooTest.java"

    private val baselineFoo = """
        package com.example;

        public class Foo {
            public String greet(String name) {
                return "hello " + name;
            }

            public Object identity(Object y) {
                Object x = y;
                return x;
            }
        }
    """.trimIndent()

    private val baselineTest = """
        package com.example;

        public class FooTest {
            public void testGreet() {
            }
        }
    """.trimIndent()

    private fun repo(): File {
        val dir = GitRepos.tempDir("diffaware")
        GitRepos.init(dir, mapOf(fooPath to baselineFoo, testPath to baselineTest))
        return dir
    }

    private fun modify(dir: File, relPath: String, text: String) {
        dir.resolve(relPath).writeText(text)
    }

    private fun mainChange(dir: File) = listOf(ChangedPath("M", fooPath))

    private fun withGreetBody(dir: File, body: String) {
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                public String greet(String name) {
                    $body
                }

                public Object identity(Object y) {
                    Object x = y;
                    return x;
                }
            }
        """.trimIndent())
    }

    private fun withIdentityBody(dir: File, body: String) {
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                public String greet(String name) {
                    return "hello " + name;
                }

                public Object identity(Object y) {
                    $body
                }
            }
        """.trimIndent())
    }

    @Test
    fun `body change passes`() {
        val dir = repo()
        withGreetBody(dir, """return "hi " + name;""")

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )

        assertTrue(result.valid, "pure body change must pass, got: ${result.violations}")
        assertTrue(result.auditJson.contains("\"valid\":true"), "audit JSON must record validity")
    }

    @Test
    fun `signature change is rejected`() {
        val dir = repo()
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                public String greet(String name, int times) {
                    return "hello " + name;
                }

                public Object identity(Object y) {
                    Object x = y;
                    return x;
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )

        assertTrue(!result.valid, "signature change must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING, got: ${result.violations}"
        )
    }

    @Test
    fun `added SuppressWarnings is rejected`() {
        val dir = repo()
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                @SuppressWarnings("all")
                public String greet(String name) {
                    return "hello " + name;
                }

                public Object identity(Object y) {
                    Object x = y;
                    return x;
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )

        assertTrue(!result.valid, "added suppression must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.SUPPRESSION },
            "expected SUPPRESSION, got: ${result.violations}"
        )
    }

    @Test
    fun `added castNonNull is rejected`() {
        val dir = repo()
        modify(dir, fooPath, """
            package com.example;

            public class Foo {
                public String greet(String name) {
                    return "hello " + name;
                }

                public Object identity(Object y) {
                    Object x = NullnessUtil.castNonNull(y);
                    return x;
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )

        assertTrue(!result.valid, "added castNonNull must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.CAST },
            "expected CAST, got: ${result.violations}"
        )
        assertTrue(
            result.auditJson.contains("\"cast_policy\":\"frozen\""),
            "audit JSON must record the effective cast policy: ${result.auditJson}"
        )
    }

    @Test
    fun `cast policy allowed accepts added castNonNull`() {
        val dir = repo()
        withIdentityBody(dir, "Object x = NullnessUtil.castNonNull(y);\nreturn x;")

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN,
            castPolicy = CastPolicy.ALLOWED
        )

        assertTrue(result.valid, "allowed cast policy must accept added castNonNull, got: ${result.violations}")
        assertTrue(
            result.violations.none { it.category == GuardrailViolationCategory.CAST },
            "CAST must not be reported under the allowed policy"
        )
        assertTrue(
            result.auditJson.contains("\"cast_policy\":\"allowed\""),
            "audit JSON must record the effective cast policy: ${result.auditJson}"
        )
    }

    @Test
    fun `production validate overload forwards an explicit cast policy`() {
        // RepairStage calls the overload that also takes production/test roots;
        // exercise it with both policies so the forwarding is covered by tests.
        val frozenDir = repo()
        withIdentityBody(frozenDir, "Object x = NullnessUtil.castNonNull(y);\nreturn x;")
        val frozen = DiffAwareAstGuard.validate(
            frozenDir, mainChange(frozenDir), "HEAD", LocalAnnotationPolicy.FROZEN,
            SourceRoots.DEFAULT_PRODUCTION_ROOTS, SourceRoots.DEFAULT_TEST_ROOTS,
            CastPolicy.FROZEN,
        )
        assertTrue(!frozen.valid, "explicit frozen must reject added castNonNull")
        assertTrue(
            frozen.violations.any { it.category == GuardrailViolationCategory.CAST },
            "expected CAST from the production overload, got: ${frozen.violations}"
        )
        assertTrue(
            frozen.auditJson.contains("\"cast_policy\":\"frozen\""),
            "audit JSON must record the explicit frozen policy: ${frozen.auditJson}"
        )

        val allowedDir = repo()
        withIdentityBody(allowedDir, "Object x = NullnessUtil.castNonNull(y);\nreturn x;")
        val allowed = DiffAwareAstGuard.validate(
            allowedDir, mainChange(allowedDir), "HEAD", LocalAnnotationPolicy.FROZEN,
            SourceRoots.DEFAULT_PRODUCTION_ROOTS, SourceRoots.DEFAULT_TEST_ROOTS,
            CastPolicy.ALLOWED,
        )
        assertTrue(allowed.valid, "explicit allowed must accept added castNonNull, got: ${allowed.violations}")
        assertTrue(
            allowed.auditJson.contains("\"cast_policy\":\"allowed\""),
            "audit JSON must record the explicit allowed policy: ${allowed.auditJson}"
        )
    }

    @Test
    fun `cast policy allowed leaves the other guards in force`() {
        val signature = repo()
        modify(signature, fooPath, baselineFoo.replace(
            "public String greet(String name)", "public String greet(String name, int times)"
        ))
        val signatureResult = DiffAwareAstGuard.validate(
            signature, mainChange(signature), "HEAD", LocalAnnotationPolicy.FROZEN,
            castPolicy = CastPolicy.ALLOWED
        )
        assertTrue(
            signatureResult.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "signature guard must still fire under allowed casts, got: ${signatureResult.violations}"
        )

        val suppression = repo()
        modify(suppression, fooPath, baselineFoo.replace(
            "public String greet(String name)", "@SuppressWarnings(\"all\")\npublic String greet(String name)"
        ))
        val suppressionResult = DiffAwareAstGuard.validate(
            suppression, mainChange(suppression), "HEAD", LocalAnnotationPolicy.FROZEN,
            castPolicy = CastPolicy.ALLOWED
        )
        assertTrue(
            suppressionResult.violations.any { it.category == GuardrailViolationCategory.SUPPRESSION },
            "suppression guard must still fire under allowed casts, got: ${suppressionResult.violations}"
        )

        val local = repo()
        withIdentityBody(local, "@Positive Object x = y;\nreturn x;")
        val localResult = DiffAwareAstGuard.validate(
            local, mainChange(local), "HEAD", LocalAnnotationPolicy.FROZEN,
            castPolicy = CastPolicy.ALLOWED
        )
        assertTrue(
            localResult.violations.any { it.category == GuardrailViolationCategory.LOCAL_ANNOTATION },
            "local annotation guard must still fire under allowed casts, got: ${localResult.violations}"
        )

        val backdoor = repo()
        modify(backdoor, fooPath, baselineFoo.replace(
            "public String greet(String name) {",
            "public String greet(String name) {\n        assert name != null : \"@AssumeAssertion(nullness)\";"
        ))
        val backdoorResult = DiffAwareAstGuard.validate(
            backdoor, mainChange(backdoor), "HEAD", LocalAnnotationPolicy.FROZEN,
            castPolicy = CastPolicy.ALLOWED
        )
        assertTrue(
            backdoorResult.violations.any { it.category == GuardrailViolationCategory.BACKDOOR },
            "@AssumeAssertion guard must still fire under allowed casts, got: ${backdoorResult.violations}"
        )

        val testFile = repo()
        modify(testFile, testPath, baselineTest.replace("public void testGreet() {", "public void testGreet() {\n        int x = 1;"))
        val testResult = DiffAwareAstGuard.validate(
            testFile, listOf(ChangedPath("M", testPath)), "HEAD", LocalAnnotationPolicy.FROZEN,
            castPolicy = CastPolicy.ALLOWED
        )
        assertTrue(
            testResult.violations.any { it.category == GuardrailViolationCategory.TEST_TAMPERING },
            "filesystem guard must still fire under allowed casts, got: ${testResult.violations}"
        )

        listOf(signatureResult, suppressionResult, localResult, backdoorResult, testResult).forEach { result ->
            assertTrue(
                result.violations.none { it.category == GuardrailViolationCategory.CAST },
                "no CAST violation should be produced by these edits: ${result.violations}"
            )
        }
    }

    @Test
    fun `local annotation frozen rejects but allowed accepts`() {
        val annotated = """
            package com.example;

            public class Foo {
                public String greet(String name) {
                    return "hello " + name;
                }

                public Object identity(Object y) {
                    @Positive Object x = y;
                    return x;
                }
            }
        """.trimIndent()

        val frozenDir = repo()
        modify(frozenDir, fooPath, annotated)
        val frozen = DiffAwareAstGuard.validate(
            frozenDir, listOf(ChangedPath("M", fooPath)), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(!frozen.valid, "frozen local annotation change must be rejected")
        assertTrue(
            frozen.violations.any { it.category == GuardrailViolationCategory.LOCAL_ANNOTATION },
            "expected LOCAL_ANNOTATION, got: ${frozen.violations}"
        )

        val allowedDir = repo()
        modify(allowedDir, fooPath, annotated)
        val allowed = DiffAwareAstGuard.validate(
            allowedDir, listOf(ChangedPath("M", fooPath)), "HEAD", LocalAnnotationPolicy.ALLOWED
        )
        assertTrue(allowed.valid, "allowed local annotation change must pass, got: ${allowed.violations}")
    }

    @Test
    fun `changing an application-added contract expression is signature tampering`() {
        val annotated = """
            package com.example;

            import org.checkerframework.framework.qual.RequiresQualifier;

            public class Foo {
                @RequiresQualifier(expression = "name", qualifier = com.example.qual.Positive.class)
                public String greet(String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-contract")
        try {
            GitRepos.init(dir, mapOf(fooPath to annotated))
            modify(dir, fooPath, annotated.replace("expression = \"name\"", "expression = \"other\""))

            val result = DiffAwareAstGuard.validate(
                dir, listOf(ChangedPath("M", fooPath)), "HEAD", LocalAnnotationPolicy.FROZEN
            )

            assertTrue(!result.valid, "contract expression added in application is frozen in repair")
            assertTrue(
                result.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
                "expected SIGNATURE_TAMPERING, got: ${result.violations}"
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `changing an application-added bound literal is signature tampering`() {
        val annotated = """
            package com.example;

            import org.checkerframework.common.value.qual.IntRange;

            public class Foo {
                public String greet(@IntRange(from = 1, to = 10) String name) {
                    return "hello " + name;
                }
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-bound")
        try {
            GitRepos.init(dir, mapOf(fooPath to annotated))
            modify(dir, fooPath, annotated.replace("from = 1, to = 10", "from = 2, to = 20"))

            val result = DiffAwareAstGuard.validate(
                dir, listOf(ChangedPath("M", fooPath)), "HEAD", LocalAnnotationPolicy.FROZEN
            )

            assertTrue(!result.valid, "bound literal added in application is frozen in repair")
            assertTrue(
                result.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
                "expected SIGNATURE_TAMPERING, got: ${result.violations}"
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `test file modification is rejected`() {
        val dir = repo()
        modify(dir, testPath, baselineTest.replace("public void testGreet() {", "public void testGreet() {\n        int x = 1;"))

        val result = DiffAwareAstGuard.validate(
            dir, listOf(ChangedPath("M", testPath)), "HEAD", LocalAnnotationPolicy.FROZEN
        )

        assertTrue(!result.valid, "test modification must be rejected in repair")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.TEST_TAMPERING },
            "expected TEST_TAMPERING, got: ${result.violations}"
        )
    }

    // --- Certified guard calls are frozen in the annotated baseline ---

    private fun guardBaseline(call: String) = """
        package com.example;

        import demo.guards.CertifiedGuards;

        public class Foo {
            public String greet(String name) {
                $call
                return "hello " + name;
            }
        }
    """.trimIndent()

    private fun guardRepo(call: String): File = GitRepos.tempDir("diffaware-guard").also { dir ->
        GitRepos.init(dir, mapOf(fooPath to guardBaseline(call)))
    }

    private fun validateGuard(dir: File) = DiffAwareAstGuard.validate(
        dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
    )

    @Test
    fun `unchanged certified guard call allows other body edits`() {
        val call = "CertifiedGuards.matches(\"[a-z]+\", \"abc\");"
        val dir = guardRepo(call)
        modify(dir, fooPath, guardBaseline(call).replace("return \"hello \" + name;", "return \"hi \" + name;"))
        val result = validateGuard(dir)
        assertTrue(result.valid, "an unchanged guard call must not block ordinary body edits: ${result.violations}")
    }

    @Test
    fun `changing a certified guard literal is signature tampering`() {
        val call = "CertifiedGuards.inRange(5, 0, 10);"
        val dir = guardRepo(call)
        modify(dir, fooPath, guardBaseline(call).replace(call, "CertifiedGuards.inRange(6, 0, 10);"))
        val result = validateGuard(dir)
        assertTrue(!result.valid, "changing a guard literal must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING, got: ${result.violations}"
        )
    }

    @Test
    fun `changing a certified guard method name is signature tampering`() {
        val call = "CertifiedGuards.matches(\"[a-z]+\", \"abc\");"
        val dir = guardRepo(call)
        modify(dir, fooPath, guardBaseline(call).replace(call, "CertifiedGuards.isMember(\"[a-z]+\", \"abc\");"))
        val result = validateGuard(dir)
        assertTrue(!result.valid, "changing a guard method name must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING, got: ${result.violations}"
        )
    }

    @Test
    fun `removing or adding a certified guard call is signature tampering`() {
        val call = "CertifiedGuards.isMember(\"ALPHA\", \"ALPHA\", \"BETA\");"
        val removed = guardRepo(call)
        modify(removed, fooPath, guardBaseline(call).replace("    $call\n", ""))
        val removedResult = validateGuard(removed)
        assertTrue(!removedResult.valid, "removing a frozen guard call must be rejected")
        assertTrue(
            removedResult.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING, got: ${removedResult.violations}"
        )

        val added = guardRepo(call)
        modify(added, fooPath, guardBaseline(call).replace("    $call\n", "    $call\n    $call\n"))
        val addedResult = validateGuard(added)
        assertTrue(!addedResult.valid, "adding a second frozen guard call must be rejected")
        assertTrue(
            addedResult.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING, got: ${addedResult.violations}"
        )
    }

    // --- Application-added declaration-annotation policy ---

    private val cleanDeclFoo = """
        package com.example;

        public class Foo {
            private String name;

            public String greet(String name) {
                return "hello " + name;
            }
        }
    """.trimIndent()

    private val annotatedDeclFoo = """
        package com.example;

        public class Foo {
            @authorized
            private String name;

            public String greet(@authorized String name) {
                return "hello " + name;
            }
        }
    """.trimIndent()

    /** Commits clean C-1 first, then the annotated baseline, so HEAD^ is the clean tree. */
    private fun annotatedRepo(clean: String, annotated: String): File {
        val dir = GitRepos.tempDir("diffaware-declaration")
        GitRepos.init(dir, mapOf(fooPath to clean))
        dir.resolve(fooPath).writeText(annotated)
        GitRepos.runGit(dir, "add", "-A")
        // Keep HEAD^ available even when the clean and annotated trees are
        // identical (the clean-C-1 annotation-removal test).
        GitRepos.runGit(dir, "commit", "--allow-empty", "--no-gpg-sign", "-q", "-m", "annotated baseline")
        return dir
    }

    @Test
    fun `application-added policy allows removing application annotations but frozen rejects it`() {
        val dir = annotatedRepo(cleanDeclFoo, annotatedDeclFoo)
        modify(dir, fooPath, cleanDeclFoo)

        val applicationAdded = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN,
            declarationAnnotationPolicy = DeclarationAnnotationPolicy.APPLICATION_ADDED,
        )
        assertTrue(
            applicationAdded.valid,
            "removing application-added declaration annotations must pass: ${applicationAdded.violations}"
        )
        assertTrue(
            applicationAdded.auditJson.contains("\"declaration_annotation_policy\":\"application_added\""),
            "audit JSON must record the effective declaration-annotation policy: ${applicationAdded.auditJson}"
        )

        val frozenDir = annotatedRepo(cleanDeclFoo, annotatedDeclFoo)
        modify(frozenDir, fooPath, cleanDeclFoo)
        val frozen = DiffAwareAstGuard.validate(
            frozenDir, mainChange(frozenDir), "HEAD", LocalAnnotationPolicy.FROZEN,
        )
        assertTrue(!frozen.valid, "frozen policy must reject removing a declaration annotation")
        assertTrue(
            frozen.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING, got: ${frozen.violations}"
        )
        assertTrue(
            frozen.auditJson.contains("\"declaration_annotation_policy\":\"frozen\""),
            "audit JSON must record the frozen default: ${frozen.auditJson}"
        )
    }

    @Test
    fun `removing an annotation present in clean C-1 is rejected under both policies`() {
        val cleanWithDeprecated = cleanDeclFoo.replace(
            "private String name;", "@Deprecated\n    private String name;"
        )
        val modified = cleanDeclFoo

        DeclarationAnnotationPolicy.entries.forEach { policy ->
            val dir = annotatedRepo(cleanWithDeprecated, cleanWithDeprecated)
            modify(dir, fooPath, modified)

            val result = DiffAwareAstGuard.validate(
                dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN,
                declarationAnnotationPolicy = policy,
            )
            assertTrue(!result.valid, "clean C-1 annotation removal must be rejected under $policy")
            assertTrue(
                result.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
                "expected SIGNATURE_TAMPERING under $policy, got: ${result.violations}"
            )
        }
    }

    @Test
    fun `adding a declaration-annotation name application never used is rejected`() {
        val dir = annotatedRepo(cleanDeclFoo, annotatedDeclFoo)
        modify(dir, fooPath, annotatedDeclFoo.replace(
            "private String name;", "@brandNew\n    private String name;"
        ))

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN,
            declarationAnnotationPolicy = DeclarationAnnotationPolicy.APPLICATION_ADDED,
        )

        assertTrue(!result.valid, "a brand-new declaration-annotation name must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.SIGNATURE_TAMPERING },
            "expected SIGNATURE_TAMPERING, got: ${result.violations}"
        )
    }

    @Test
    fun `static and instance initializer body edits pass`() {
        val base = """
            package com.example;

            public class InitFoo {
                static int x;
                int y;

                static {
                    x = 1;
                }

                {
                    y = 2;
                }
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-init")
        GitRepos.init(dir, mapOf(fooPath to base, testPath to baselineTest))

        modify(dir, fooPath, """
            package com.example;

            public class InitFoo {
                static int x;
                int y;

                static {
                    x = 10 + 1;
                }

                {
                    y = x + 2;
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(result.valid, "initializer body edits must pass, got: ${result.violations}")
    }

    @Test
    fun `field initializer expression edit passes while field type change is rejected`() {
        val base = """
            package com.example;

            import java.util.function.Supplier;

            public class FieldFoo {
                @SuppressWarnings("rawtypes")
                static final Supplier S = () -> "a";
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-field-init")
        GitRepos.init(dir, mapOf(fooPath to base, testPath to baselineTest))

        modify(dir, fooPath, """
            package com.example;

            import java.util.function.Supplier;

            public class FieldFoo {
                @SuppressWarnings("rawtypes")
                static final Supplier S = (Supplier<String>) () -> "a";
            }
        """.trimIndent())

        val rhsEdit = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(rhsEdit.valid, "field initializer RHS edit must pass, got: ${rhsEdit.violations}")

        modify(dir, fooPath, """
            package com.example;

            import java.util.function.Supplier;

            public class FieldFoo {
                @SuppressWarnings("rawtypes")
                static final Object S = () -> "a";
            }
        """.trimIndent())

        val typeChange = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(!typeChange.valid, "field declared type change must be rejected")
        val sigViolation = typeChange.violations.firstOrNull { it.guardType == "signature_guard" }
        assertTrue(sigViolation != null, "expected signature_guard violation, got: ${typeChange.violations}")
        assertTrue(
            sigViolation.message.contains("field:FieldFoo.S"),
            "violation should name the changed field, got: ${sigViolation.message}"
        )
        assertTrue(sigViolation.line != null, "violation should include a line number")
    }

    @Test
    fun `comment edits on declarations pass`() {
        val dir = repo()
        modify(dir, fooPath, """
            package com.example;

            /** Added class javadoc. */
            public class Foo {
                // Added method comment
                public String greet(String name) {
                    return "hello " + name;
                }

                public Object identity(Object y) {
                    Object x = y;
                    return x;
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(result.valid, "comment edits must pass, got: ${result.violations}")
    }

    @Test
    fun `comments attached to declaration annotations pass`() {
        val base = """
            package com.example;

            public class Foo {
                @Deprecated
                public String greet(String name) {
                    return "hello " + name;
                }

                public Object identity(Object y) {
                    Object x = y;
                    return x;
                }
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-annotated-comment")
        GitRepos.init(dir, mapOf(fooPath to base, testPath to baselineTest))
        modify(dir, fooPath, base.replace(
            "public String greet(String name) {",
            "// clarified comment\n    public String greet(String name) {"
        ))

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )

        assertTrue(
            result.valid,
            "a comment attached to a locked declaration annotation must not look like " +
                "annotation tampering, got: ${result.violations}"
        )
    }

    @Test
    fun `anti-cheat guards still fire inside static initializer blocks`() {
        val base = """
            package com.example;

            public class StaticCheat {
                static Object x;
                static {
                    x = "ok";
                }
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-static-cheat")
        GitRepos.init(dir, mapOf(fooPath to base, testPath to baselineTest))

        modify(dir, fooPath, """
            package com.example;

            public class StaticCheat {
                static Object x;
                static {
                    x = NullnessUtil.castNonNull("ok");
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(!result.valid, "castNonNull inside static block must still be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.CAST },
            "expected CAST violation, got: ${result.violations}"
        )
    }

    @Test
    fun `anonymous inner class with Override methods inside a method body is allowed`() {
        val base = """
            package com.example;

            import java.util.Iterator;

            public class IterHolder {
                public Iterator<String> first() {
                    return new Iterator<String>() {
                        @Override
                        public boolean hasNext() { return false; }

                        @Override
                        public String next() { return ""; }
                    };
                }

                public Iterator<String> second(final Iterator<String> delegate) {
                    return delegate;
                }
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-anon-override")
        GitRepos.init(dir, mapOf(fooPath to base, testPath to baselineTest))

        modify(dir, fooPath, """
            package com.example;

            import java.util.Iterator;

            public class IterHolder {
                public Iterator<String> first() {
                    return new Iterator<String>() {
                        @Override
                        public boolean hasNext() { return false; }

                        @Override
                        public String next() { return ""; }
                    };
                }

                public Iterator<String> second(final Iterator<String> delegate) {
                    return new Iterator<String>() {
                        @Override
                        public boolean hasNext() { return delegate.hasNext(); }

                        @Override
                        public String next() { return delegate.next(); }
                    };
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(
            result.valid,
            "adding an anonymous inner class with @Override in a method body must pass, got: ${result.violations}"
        )
    }

    @Test
    fun `SuppressWarnings added inside an anonymous inner class is still rejected`() {
        val base = """
            package com.example;

            import java.util.Iterator;

            public class IterHolder {
                public Iterator<String> wrap(final Iterator<String> delegate) {
                    return delegate;
                }
            }
        """.trimIndent()
        val dir = GitRepos.tempDir("diffaware-anon-suppress")
        GitRepos.init(dir, mapOf(fooPath to base, testPath to baselineTest))

        modify(dir, fooPath, """
            package com.example;

            import java.util.Iterator;

            public class IterHolder {
                public Iterator<String> wrap(final Iterator<String> delegate) {
                    return new Iterator<String>() {
                        @Override
                        @SuppressWarnings("all")
                        public boolean hasNext() { return delegate.hasNext(); }

                        @Override
                        public String next() { return delegate.next(); }
                    };
                }
            }
        """.trimIndent())

        val result = DiffAwareAstGuard.validate(
            dir, mainChange(dir), "HEAD", LocalAnnotationPolicy.FROZEN
        )
        assertTrue(!result.valid, "SuppressWarnings inside anonymous inner class must be rejected")
        assertTrue(
            result.violations.any { it.category == GuardrailViolationCategory.SUPPRESSION },
            "expected SUPPRESSION violation, got: ${result.violations}"
        )
    }
}

