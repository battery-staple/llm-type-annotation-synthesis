package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import pipeline.ports.TestOutcome
import pipeline.ports.TestRunResult
import pipeline.ports.TestStatus
import pipeline.runners.parseTestXml
import pipeline.util.Git
import pipeline.validators.SourceRoots

/** Focused coverage for the derived support patch and linkage-evidence rules. */
class SupportPatchAndEvidenceTest {

    private fun diff(path: String, body: String = "+change\n") = """
        diff --git a/$path b/$path
        --- a/$path
        +++ b/$path
        @@ -1 +1 @@
        $body
    """.trimIndent()

    @Test
    fun `full diff is split into disjoint test support and production patches`() {
        val full = listOf(
            diff("src/test/java/com/example/AppTest.java"),
            diff("build.gradle"),
            diff("src/main/java/com/example/App.java"),
            diff("settings.gradle.kts"),
        ).joinToString("\n")
        val split = TestPatchSupport.split(full, SourceRoots.DEFAULT_TEST_ROOTS)

        assertTrue(split.testPatch.contains("AppTest.java"))
        assertFalse(split.testPatch.contains("build.gradle"))
        assertTrue(split.supportPatch.contains("build.gradle"))
        assertTrue(split.supportPatch.contains("settings.gradle.kts"))
        assertFalse(split.supportPatch.contains("App.java"))
        assertFalse(split.supportPatch.contains("AppTest.java"))
        assertTrue(split.productionPatch.contains("App.java"))
        assertFalse(split.productionPatch.contains("build.gradle"))
    }

    @Test
    fun `split preserves a trailing blank context line at the end of a hunk`() {
        // A hunk whose last context line is blank (" \n") must survive the split:
        // stripping it makes git apply fail with "corrupt patch".
        fun testBlock(name: String): String =
            "diff --git a/src/test/java/com/example/$name b/src/test/java/com/example/$name\n" +
                "--- a/src/test/java/com/example/$name\n" +
                "+++ b/src/test/java/com/example/$name\n" +
                "@@ -1,3 +1,3 @@\n" +
                " ctx\n" +
                "-change\n" +
                "+change\n" +
                " \n"
        val split = TestPatchSupport.split(
            listOf(testBlock("AppTest.java"), testBlock("OtherTest.java")).joinToString(""),
            SourceRoots.DEFAULT_TEST_ROOTS,
        )
        assertTrue(split.testPatch.contains("\n \ndiff --git"), "mid-patch blank context lost:\n${split.testPatch}")
        assertTrue(split.testPatch.endsWith(" \n"), "final blank context lost:\n${split.testPatch}")
    }

    @Test
    fun `mixed and unsafe blocks are dropped rather than leaking between patches`() {
        val mixed = """
            diff --git a/build.gradle b/src/test/java/com/example/AppTest.java
            --- a/build.gradle
            +++ b/src/test/java/com/example/AppTest.java
            @@ -1 +1 @@
            +change
        """.trimIndent()
        val unsafe = """
            diff --git a/../build.gradle b/../build.gradle
            --- a/../build.gradle
            +++ b/../build.gradle
            @@ -1 +1 @@
            +change
        """.trimIndent()
        val split = TestPatchSupport.split(listOf(mixed, unsafe).joinToString("\n"), SourceRoots.DEFAULT_TEST_ROOTS)
        assertEquals("", split.testPatch)
        assertEquals("", split.supportPatch)
        assertEquals("", split.productionPatch)
    }

    @Test
    fun `support patch audit accepts only build config paths`() {
        val accepted = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "pom.xml", "gradle.properties", "sub/build.gradle.kts")
        accepted.forEach { path ->
            val audit = ManifestTriageStage.auditTestSupportPatch(diff(path))
            assertTrue(audit.valid, "$path should be allowed: ${audit.reason}")
        }
        listOf("src/main/java/com/example/App.java", "src/test/java/com/example/AppTest.java", "/etc/build.gradle", "../build.gradle").forEach { path ->
            assertFalse(ManifestTriageStage.auditTestSupportPatch(diff(path)).valid, "$path must be rejected")
        }
    }

    @Test
    fun `test patch audit still rejects build files and support audit rejects sources`() {
        assertFalse(ManifestTriageStage.auditTestPatch(diff("build.gradle")).valid)
        assertFalse(ManifestTriageStage.auditTestSupportPatch(diff("src/main/java/com/example/App.java")).valid)
        assertFalse(ManifestTriageStage.auditTestPatch(diff("../src/test/java/AppTest.java")).valid)
    }

    private fun result(message: String?): TestRunResult = TestRunResult(
        success = false,
        exitCode = 1,
        outcomes = listOf(
            TestOutcome(Fqcn("com.example.AppTest"), "testFix", TestStatus.ERROR, 1L, message)
        ),
        xmlPaths = listOf(kotlin.io.path.createTempFile("support-report", ".xml").toFile()),
        compileFailed = false,
        testsFound = 1,
        output = "",
    )

    @Test
    fun `linkage errors are detected in failure messages and raw output`() {
        listOf(
            "java.lang.NoClassDefFoundError: jakarta/ws/rs/ClientErrorException",
            "java.lang.ClassNotFoundException: com.example.Missing",
            "java.lang.UnsatisfiedLinkError: native",
            "java.lang.ExceptionInInitializerError",
            "java.lang.NoSuchMethodError: foo()V",
            "java.lang.NoSuchFieldError: field",
            "java.lang.AbstractMethodError",
            "java.lang.IncompatibleClassChangeError",
            "java.lang.LinkageError",
        ).forEach { message ->
            assertTrue(TestPatchSupport.isLinkageFailure(message), message)
            assertTrue(TestPatchSupport.hasLinkageFailure(result(message)), message)
        }
        assertFalse(TestPatchSupport.isLinkageFailure("expected:<true> but was:<false>"))
        assertFalse(TestPatchSupport.hasLinkageFailure(result("expected:<true> but was:<false>")))
        assertTrue(TestPatchSupport.isLinkageFailure("Caused by: java.lang.NoClassDefFoundError: x"))
    }

    @Test
    fun `linkage failures are missing evidence while assertion failures still count`() {
        val linkage = result("java.lang.NoClassDefFoundError: jakarta/ws/rs/ClientErrorException")
        // A real report exists, so the ordinary rule accepts it as a failure;
        // the linkage rule alone must demote it to missing evidence.
        assertFalse(VerificationStage.regressionEvidenceMissing(linkage))
        val effectiveMissing = VerificationStage.regressionEvidenceMissing(linkage) ||
            TestPatchSupport.hasLinkageFailure(linkage)
        assertTrue(effectiveMissing)
        assertEquals(
            EvalVerdict.VERIFICATION_MISSING,
            VerificationStage.decideVerdict(
                checkerMissing = false,
                regEvidenceMissing = effectiveMissing,
                suiteReportMissing = false,
                remainingCheckerErrors = 0,
                suiteFailed = 0,
                suiteExecuted = 0,
                regPassed = false,
                scope = VerificationScope.FULL_SUITE,
            )
        )
        val assertion = result("expected:<true> but was:<false>")
        assertFalse(TestPatchSupport.hasLinkageFailure(assertion))
        assertEquals(
            EvalVerdict.TYPE_SUCCESS_RUNTIME_FAIL,
            VerificationStage.decideVerdict(
                checkerMissing = false,
                regEvidenceMissing = false,
                suiteReportMissing = false,
                remainingCheckerErrors = 0,
                suiteFailed = 0,
                suiteExecuted = 0,
                regPassed = false,
                scope = VerificationScope.FULL_SUITE,
            )
        )
    }

    @Test
    fun `JUnit failure type is parsed and classified as linkage evidence`() {
        val dir = Files.createTempDirectory("linkage-type-xml").toFile()
        val xml = File(dir, "TEST-AppTest.xml")
        xml.writeText(
            """
            <testsuite name="com.example.AppTest">
              <testcase classname="com.example.AppTest" name="testFix" time="0.1">
                <failure type="java.lang.NoClassDefFoundError" message="could not initialize test class"/>
              </testcase>
            </testsuite>
            """.trimIndent()
        )
        val outcome = parseTestXml(xml).single()
        assertEquals("java.lang.NoClassDefFoundError", outcome.failureType)
        assertTrue(TestPatchSupport.hasLinkageFailure(listOf(outcome)))
        xml.deleteRecursively()
    }

    @Test
    fun `raw output with an assertion message mentioning a linkage error is not demoted`() {
        val result = TestRunResult(
            success = false,
            exitCode = 1,
            outcomes = listOf(
                TestOutcome(Fqcn("com.example.AppTest"), "testLinkage", TestStatus.FAILED, 1L, "expected:<true> but was:<false>")
            ),
            xmlPaths = emptyList(),
            compileFailed = false,
            testsFound = 1,
            output = "stdout: LinkageError: expected",
        )
        assertFalse(TestPatchSupport.hasLinkageFailure(result))
    }

    @Test
    fun `production tree test file is not derived into the test patch`() {
        val path = "src/main/java/com/example/FooTest.java"
        assertEquals(TestPatchSupport.PathClass.PRODUCTION, TestPatchSupport.classifyPath(path, SourceRoots.DEFAULT_TEST_ROOTS))
        val split = TestPatchSupport.split(diff(path), SourceRoots.DEFAULT_TEST_ROOTS)
        assertEquals("", split.testPatch)
        assertTrue(split.productionPatch.contains("FooTest.java"))
    }

    @Test
    fun `real Gradle script and wrapper config paths are classified as support`() {
        val paths = listOf(
            "deps.gradle", "gradle/wrapper/gradle-wrapper.properties",
            "gradle/libs.versions.toml", "buildSrc/build.gradle", "build.gradle.kts"
        )
        paths.forEach { path ->
            assertEquals(TestPatchSupport.PathClass.SUPPORT, TestPatchSupport.classifyPath(path, SourceRoots.DEFAULT_TEST_ROOTS), path)
            assertTrue(ManifestTriageStage.auditTestSupportPatch(diff(path)).valid, path)
        }
        // Build logic under buildSrc stays build config; Java sources do not.
        assertEquals(
            TestPatchSupport.PathClass.PRODUCTION,
            TestPatchSupport.classifyPath("buildSrc/src/main/java/Helper.java", SourceRoots.DEFAULT_TEST_ROOTS)
        )
    }

    @Test
    fun `quoted paths with spaces keep build config in the support patch`() {
        val quoted = """
            diff --git "a/my build.gradle" "b/my build.gradle"
            --- "a/my build.gradle"
            +++ "b/my build.gradle"
            @@ -1 +1 @@
            +dependency
        """.trimIndent()
        val split = TestPatchSupport.split(quoted, SourceRoots.DEFAULT_TEST_ROOTS)
        assertTrue(split.supportPatch.contains("my build.gradle"), split.supportPatch)
        assertFalse(split.productionPatch.contains("my build.gradle"))
        assertTrue(ManifestTriageStage.auditTestSupportPatch(quoted).valid)
    }

    @Test
    fun `mode-only patches are real changes`() {
        val modeOnly = """
            diff --git a/build.gradle b/build.gradle
            old mode 100644
            new mode 100755
        """.trimIndent()
        assertTrue(TestPatchSupport.hasChanges(modeOnly))
        assertFalse(TestPatchSupport.hasChanges("diff --git a/build.gradle b/build.gradle\n"))
    }

    @Test
    fun `split patches are the commit diff byte for byte and apply to the parent`() {
        val repo = Files.createTempDirectory("split-roundtrip").toFile()
        try {
            fun git(vararg args: String) = Git.run(repo, *args).also {
                assertEquals(0, it.exitCode, "git ${args.joinToString(" ")}: ${it.output}")
            }
            git("init", "-q")
            git("config", "core.autocrlf", "false")
            val app = repo.resolve("src/main/java/App.java").apply { parentFile.mkdirs() }
            val appTest = repo.resolve("src/test/java/AppTest.java").apply { parentFile.mkdirs() }
            // The change to `b` gets three lines of trailing context, and the
            // last of them is blank: a hunk line that is a single space.
            app.writeText("class App {\n    int a;\n    int b;\n    int d;\n    int e;\n\n    void m() {}\n}\n")
            appTest.writeText("class AppTest {\n    String s = \"old\";\n}\n")
            fun commit(message: String) {
                git("add", "-A")
                git("-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false", "commit", "-q", "-m", message)
            }
            commit("parent")
            val parent = git("rev-parse", "HEAD").stdout.trim()
            app.writeText(app.readText().replace("int b;", "int c;"))
            // A changed line whose text contains a block header.
            appTest.writeText(appTest.readText().replace("\"old\"", "\"see diff --git a/x b/x\""))
            commit("fix")

            val full = Git.diffBetween(repo, parent, "HEAD")
            assertTrue(full.contains("\n \n"), "fixture must end a hunk with a blank context line:\n$full")
            val split = TestPatchSupport.split(full, SourceRoots.DEFAULT_TEST_ROOTS)
            assertEquals(2, TestPatchSupport.diffBlocks(full).size)
            assertEquals(full, split.productionPatch + split.testPatch)

            git("checkout", "-q", parent)
            listOf("production" to split.productionPatch, "test" to split.testPatch).forEach { (label, text) ->
                val patch = File.createTempFile("split-$label", ".patch").apply { writeText(text) }
                try {
                    git("apply", "--check", patch.absolutePath)
                } finally {
                    patch.delete()
                }
            }
        } finally {
            repo.deleteRecursively()
        }
    }
}
