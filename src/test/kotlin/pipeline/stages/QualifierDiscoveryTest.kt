package pipeline.stages

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QualifierDiscoveryTest {

    @Test
    fun `regular qualifiers have empty polymorphism metadata`() = withSources { dir ->
        write(dir, "Root", "@SubtypeOf({})")
        val info = QualifierDiscovery.discover(dir).single()
        assertFalse(info.isPolymorphic)
        assertNull(info.polymorphicTarget)
        assertEquals("", info.qualifierForLiterals)
    }

    @Test
    fun `polymorphic qualifier metadata is discovered from meta annotations`() = withSources { dir ->
        write(
            dir, "PolyOne",
            "@PolymorphicQualifier(Root.class)",
            "@QualifierForLiterals(Root.class)",
            target = "@Target(ElementType.TYPE_USE)",
        )
        write(
            dir, "PolyTwo",
            "@PolymorphicQualifier(Root.class)",
            target = "@Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})",
        )
        write(dir, "Root", "@SubtypeOf({}) @DefaultQualifierInHierarchy")

        val discovered = QualifierDiscovery.discover(dir).associateBy { it.simpleName }
        val one = discovered.getValue("PolyOne")
        assertTrue(one.isPolymorphic)
        assertEquals("Root", one.polymorphicTarget)
        assertEquals("Root", one.qualifierForLiterals)
        val two = discovered.getValue("PolyTwo")
        assertTrue(two.isPolymorphic)
        assertEquals("Root", two.polymorphicTarget)
        assertEquals("", two.qualifierForLiterals)
        assertFalse(discovered.getValue("Root").isPolymorphic)
    }

    @Test
    fun `fully qualified meta annotations resolve and TYPE_PARAMETER is optional`() = withSources { dir ->
        write(
            dir, "PolyFqcn",
            "@org.checkerframework.framework.qual.PolymorphicQualifier(demo.qual.Root.class)",
            target = "@Target(ElementType.TYPE_USE)",
        )
        write(dir, "Root", "@SubtypeOf({}) @DefaultQualifierInHierarchy")
        val poly = QualifierDiscovery.discover(dir).single { it.isPolymorphic }
        assertEquals("demo.qual.Root", poly.polymorphicTarget)
        assertTrue(poly.typeUse)
    }

    @Test
    fun `comments do not change a qualifier's declared target`() = withSources { dir ->
        write(
            dir, "Commented",
            "@SubtypeOf({})",
            target = "// TYPE_USE\n@Target(ElementType.METHOD)",
        )

        val info = QualifierDiscovery.discover(dir).single()
        assertFalse(info.typeUse, "a comment must not make a METHOD-targeted qualifier type-use")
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
        val dir = Files.createTempDirectory("qualifier-discovery-test").toFile()
        try {
            block(dir)
        } finally {
            pipeline.util.FileOps.deleteRecursively(dir)
        }
    }
}
