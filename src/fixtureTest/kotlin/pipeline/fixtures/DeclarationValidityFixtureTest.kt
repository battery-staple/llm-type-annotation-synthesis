package pipeline.fixtures

import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import pipeline.runners.DeclarationValidity
import pipeline.runners.parseCheckerDiagnostics
import pipeline.util.Processes

/**
 * Pins the motivating failure to the vendored Checker Framework.
 *
 * The classifier is intentionally key-based, so this fixture proves that the
 * real Checker (not a hand-written parser) produces `flowexpr.parse.error` for
 * `@EnsuresQualifier(expression = "result")`, and that a syntactically valid
 * formal-parameter expression does not. If a framework upgrade changes the
 * key, this fails before the key-table canary can silently misclassify.
 */
class DeclarationValidityFixtureTest {

    private val checkerHome = File("vendor/checker-framework-3.42.0")
    private val checkerJavac = File(checkerHome, "checker/bin/javac")
    private val checkerQual = File(checkerHome, "checker/dist/checker-qual.jar")

    @Test
    fun `result is rejected by the real checker and a formal parameter is accepted`() {
        if (!checkerJavac.isFile || !checkerQual.isFile) return
        val root = Files.createTempDirectory("declaration-validity-fixture").toFile()
        try {
            val qualifierJar = buildQualifierJar(root)
            val bad = compileSample(root, qualifierJar, "Bad", "result")
            assertNotEquals(0, bad.exitCode, "the Checker must reject the annotation")
            val badDiagnostics = parseCheckerDiagnostics(bad.output, root)
            val malformed = DeclarationValidity.malformed(badDiagnostics, root)
            assertTrue(
                malformed.any { it.errorCategory.startsWith("flowexpr.parse.error") },
                "expected flowexpr.parse.error, parsed=${badDiagnostics.map { it.errorCategory }}, " +
                    "exit=${bad.exitCode}, output=${bad.output.take(2000)}",
            )

            val good = compileSample(root, qualifierJar, "Good", "#1")
            val goodMalformed = DeclarationValidity.malformed(
                parseCheckerDiagnostics(good.output, root), root,
            )
            assertEquals(emptyList(), goodMalformed, "a formal-parameter expression is well formed")
        } finally {
            root.deleteRecursively()
        }
    }

    private fun buildQualifierJar(root: File): File {
        val qualifier = root.resolve("demo/quals/MyQual.java")
        qualifier.parentFile.mkdirs()
        qualifier.writeText(
            """
            package demo.quals;

            import java.lang.annotation.ElementType;
            import java.lang.annotation.Retention;
            import java.lang.annotation.RetentionPolicy;
            import java.lang.annotation.Target;
            import org.checkerframework.framework.qual.DefaultQualifierInHierarchy;
            import org.checkerframework.framework.qual.SubtypeOf;

            @DefaultQualifierInHierarchy
            @SubtypeOf({})
            @Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})
            @Retention(RetentionPolicy.RUNTIME)
            public @interface MyQual {}
            """.trimIndent(),
        )
        val classes = root.resolve("qualifier-classes").apply { mkdirs() }
        val compiler = ToolProvider.getSystemJavaCompiler()
        val code = compiler.run(
            null, null, null,
            "-cp", checkerQual.absolutePath,
            "-d", classes.absolutePath,
            qualifier.absolutePath,
        )
        assertEquals(0, code, "qualifier source did not compile")
        val jar = root.resolve("custom-quals.jar")
        JarOutputStream(jar.outputStream().buffered()).use { out ->
            classes.walkTopDown().filter { it.isFile }.forEach { file ->
                val name = file.relativeTo(classes).invariantSeparatorsPath
                out.putNextEntry(JarEntry(name))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return jar
    }

    private fun compileSample(root: File, qualifierJar: File, name: String, expression: String) =
        Processes.run(
            listOf(
                // The vendored bin/javac re-evaluates its own directory, so a
                // relative launcher avoids the project path's spaces.
                checkerJavac.path,
                "-cp", listOf(qualifierJar.absolutePath, checkerQual.absolutePath).joinToString(File.pathSeparator),
                "-processor", "org.checkerframework.common.subtyping.SubtypingChecker",
                "-Aquals=demo.quals.MyQual",
                "-d", root.resolve("out-$name").apply { mkdirs() }.absolutePath,
                // Written inline so the fixture has no generated-source drift.
                writeSample(root, name, expression).absolutePath,
            ),
            File(".").absoluteFile,
            timeoutSeconds = 180,
        )

    private fun writeSample(root: File, name: String, expression: String): File {
        val source = root.resolve("$name.java")
        source.writeText(
            """
            import demo.quals.MyQual;
            import org.checkerframework.framework.qual.EnsuresQualifier;

            final class $name {
                @EnsuresQualifier(expression = "$expression", qualifier = MyQual.class)
                static Object make(Object value) { return value; }
            }
            """.trimIndent(),
        )
        return source
    }
}
