package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Fake-JDK tests for the inverted pass criterion of the contract canary. */
class ContractCanaryTest {
    private val processor = "org.checkerframework.common.subtyping.SubtypingChecker"
    private val root = Fqcn("demo.qual.Root")
    private val bottom = Fqcn("demo.qual.Bottom")
    private val qualifierList = listOf(root, bottom)

    private class FakeJdk(root: File, script: String) {
        val home: File = root.resolve("fake-jdk").also { it.resolve("bin").mkdirs() }
        val argsFile: File = root.resolve("java-args.txt")
        private val diagnosticsFile: File = root.resolve("java-diagnostics.txt")

        init {
            diagnosticsFile.writeText("")
            home.resolve("bin/java").apply {
                writeText(
                    buildString {
                        append("#!/bin/sh\n")
                        append("for arg in \"\$@\"; do\n")
                        append("  printf '%s\\n' \"\$arg\" >> '").append(argsFile.absolutePath).append("'\n")
                        append("done\n")
                        append("cat '").append(diagnosticsFile.absolutePath).append("'\n")
                        append(script).append('\n')
                    },
                )
                setExecutable(true)
            }
        }

        fun setDiagnostics(text: String) {
            diagnosticsFile.writeText(text)
        }
    }

    private class Fixture(
        val root: File,
        val home: File,
        val customJar: File,
        val qualJar: File,
        val fakeJdk: FakeJdk,
    )

    private fun contractDiagnostics(without: String? = null): String = buildString {
        if (without != "contracts.precondition") {
            append("SynthesisCheckerCanaryContracts.java:5: error: [contracts.precondition] contract\n")
        }
        if (without != "contracts.postcondition") {
            append("SynthesisCheckerCanaryContracts.java:8: error: [contracts.postcondition] contract\n")
        }
        if (without != "contracts.conditional.postcondition") {
            append("SynthesisCheckerCanaryContracts.java:11: error: [contracts.conditional.postcondition] contract\n")
        }
    }

    private fun runContractCanary(
        fixture: Fixture,
        javaHome: String = fixture.fakeJdk.home.absolutePath,
    ): CheckerCanaryResult = CheckerCanary.runContractsCanary(
        checkerHome = fixture.home,
        customQualsJar = fixture.customJar,
        checkerQualJar = fixture.qualJar,
        processor = processor,
        qualifiers = qualifierList,
        rootQualifier = root,
        bottomQualifier = bottom,
        javaHome = javaHome,
    )

    @Test
    fun `all three contract categories with nonzero exit pass`() = withFakeChecker(
        diagnostics = contractDiagnostics(),
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertTrue(result.invoked, result.problem ?: result.output)
        assertFalse(result.harnessFailure)
        assertEquals(1, result.exitCode)
        assertNull(result.problem, "a passing contract canary must not report a problem")
        assertTrue(result.passed, result.problem ?: result.output)
        val args = fixture.fakeJdk.argsFile.readLines()
        assertTrue(args.contains("-Aquals=${root.value},${bottom.value}"), args.toString())
        assertTrue(args.contains("-processor"), args.toString())
        assertTrue(args.contains("-jar"), args.toString())
        assertTrue(args.contains("-cp"), args.toString())
    }

    @Test
    fun `zero output fails because no category is present`() = withFakeChecker { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("contracts.precondition"), result.problem)
        assertTrue(result.problem.contains("contracts.postcondition"), result.problem)
        assertTrue(result.problem.contains("contracts.conditional.postcondition"), result.problem)
    }

    @Test
    fun `crash marker fails even when all categories are present`() = withFakeChecker(
        diagnostics = contractDiagnostics() + "org.checkerframework.javacutil.TypeSystemError: broken hierarchy\n",
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("crashed"), result.problem)
        assertFalse(result.harnessFailure)
    }

    @Test
    fun `missing one category fails`() = withFakeChecker(
        diagnostics = contractDiagnostics(without = "contracts.postcondition"),
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("contracts.postcondition"), result.problem)
        assertFalse(result.problem.contains("missing diagnostic categories: contracts.precondition"), result.problem)
    }

    @Test
    fun `ordinary compile error fails`() = withFakeChecker(
        diagnostics = contractDiagnostics() + "Foo.java:2: error: cannot find symbol\n",
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("compile error"), result.problem)
    }

    @Test
    fun `warning severity contract diagnostics also satisfy the canary`() = withFakeChecker(
        diagnostics = buildString {
            append("SynthesisCheckerCanaryContracts.java:5: warning: [contracts.precondition] contract\n")
            append("SynthesisCheckerCanaryContracts.java:8: warning: [contracts.postcondition] contract\n")
            append("SynthesisCheckerCanaryContracts.java:11: warning: [contracts.conditional.postcondition] contract\n")
        },
        exitCode = 0,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertTrue(result.passed, result.problem ?: result.output)
        assertNull(result.problem)
    }

    @Test
    fun `category echoed outside a diagnostic line does not satisfy the canary`() = withFakeChecker(
        diagnostics = buildString {
            append("Note: [contracts.precondition] and [contracts.postcondition] were discussed.\n")
            append("SynthesisCheckerCanaryContracts.java:11: error: [contracts.conditional.postcondition] contract\n")
        },
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("missing diagnostic categories"), result.problem)
        val diagnosis = result.problem.substringBefore("; output:")
        assertTrue(diagnosis.contains("contracts.precondition"), diagnosis)
        assertTrue(diagnosis.contains("contracts.postcondition"), diagnosis)
        assertFalse(diagnosis.contains("contracts.conditional.postcondition"), diagnosis)
    }

    @Test
    fun `error line that merely mentions a category is a compile error`() = withFakeChecker(
        diagnostics = buildString {
            append(contractDiagnostics())
            append("error: cannot resolve [contracts.precondition] annotation on this path\n")
        },
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("compile error"), result.problem)
        assertFalse(result.problem.contains("missing diagnostic categories"), result.problem)
    }

    @Test
    fun `a structured non-contract diagnostic is still a compile error`() = withFakeChecker(
        diagnostics = contractDiagnostics() +
            "SynthesisCheckerCanaryContracts.java:12: error: [assignment] incompatible types\n",
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("compile error"), result.problem)
    }

    @Test
    fun `launcher failure is a harness failure`() = withFakeChecker(
        diagnostics = "Error: Unable to access jarfile /path with space/checker.jar\n",
        exitCode = 1,
    ) { fixture ->
        val result = runContractCanary(fixture)
        assertFalse(result.passed)
        assertTrue(result.harnessFailure)
        assertFalse(result.invoked)
        assertNotNull(result.problem)
        assertTrue(result.problem.contains("could not start"), result.problem)
    }

    private inline fun withFakeChecker(
        diagnostics: String = "",
        exitCode: Int = 0,
        block: (Fixture) -> Unit,
    ) {
        withTempDir { dir ->
            val home = dir.resolve("checker-home")
            home.resolve("checker/dist").mkdirs()
            home.resolve("checker/dist/checker.jar").writeBytes(byteArrayOf())
            val fakeJdk = FakeJdk(dir, "exit $exitCode")
            fakeJdk.setDiagnostics(diagnostics)
            val customJar = dir.resolve("quals.jar").also { it.writeBytes(byteArrayOf()) }
            val qualJar = home.resolve("checker/dist/checker-qual.jar").also { it.writeBytes(byteArrayOf()) }
            block(Fixture(dir, home, customJar, qualJar, fakeJdk))
        }
    }

    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("contract-canary-test").toFile()
        try {
            block(dir)
        } finally {
            pipeline.util.FileOps.deleteRecursively(dir)
        }
    }
}
