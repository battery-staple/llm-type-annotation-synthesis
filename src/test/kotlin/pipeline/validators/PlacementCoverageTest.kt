package pipeline.validators

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlacementCoverageTest {

    private val appSource = """
        class App {
            int keep() { return 0; }
            void buggy() { old(); }
            void deleted() {}
        }
    """.trimIndent()

    private val diff = """
        diff --git a/src/App.java b/src/App.java
        index 1111111..2222222 100644
        --- a/src/App.java
        +++ b/src/App.java
        @@ -3,1 +3,1 @@
        -    void buggy() { old(); }
        +    void buggy() { fixed(); }
        @@ -4,1 +4,0 @@
        -    void deleted() {}
        diff --git a/src/Added.java b/src/Added.java
        new file mode 100644
        --- /dev/null
        +++ b/src/Added.java
        @@ -0,0 +1,2 @@
        +class Added {}
        +
    """.trimIndent()

    @Test
    fun `only modified method hunks become targets`() {
        val targets = PlacementCoverage.deriveTargets(diff) { path ->
            if (path == "src/App.java") appSource else null
        }

        assertEquals(1, targets.size)
        assertEquals("src/App.java", targets.single().filePath)
        assertEquals("App", targets.single().typeName)
        assertEquals("buggy", targets.single().memberName)
        assertEquals(0, targets.single().parameterCount)
    }

    @Test
    fun `a qualifier inside the target method covers it`() {
        val root = createTempDirectory("coverage-covered").toFile()
        try {
            File(root, "src").mkdirs()
            File(root, "src/App.java").writeText(
                """
                class App {
                    int keep() { return 0; }
                    @synthesis.qual.CanonicalOrder
                    void buggy() { fixed(); }
                    void deleted() {}
                }
                """.trimIndent()
            )
            val target = CoverageTarget("src/App.java", "App", "buggy", 0)

            val evaluation = PlacementCoverage.evaluate(
                root,
                listOf("src/App.java"),
                listOf(target),
                setOf("CanonicalOrder"),
            )

            assertTrue(evaluation.passed)
            assertEquals(listOf(target), evaluation.covered)
            assertTrue(evaluation.uncovered.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a qualifier elsewhere in the file does not cover the target`() {
        val root = createTempDirectory("coverage-uncovered").toFile()
        try {
            File(root, "src").mkdirs()
            File(root, "src/App.java").writeText(
                """
                class App {
                    @synthesis.qual.CanonicalOrder
                    int keep() { return 0; }
                    void buggy() { fixed(); }
                    void deleted() {}
                }
                """.trimIndent()
            )
            val target = CoverageTarget("src/App.java", "App", "buggy", 0)

            val evaluation = PlacementCoverage.evaluate(
                root,
                listOf("src/App.java"),
                listOf(target),
                setOf("CanonicalOrder"),
            )

            assertFalse(evaluation.passed)
            assertTrue(evaluation.covered.isEmpty())
            assertEquals(listOf(target), evaluation.uncovered)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `an unmodified file is never counted as covered`() {
        val root = createTempDirectory("coverage-unchanged").toFile()
        try {
            File(root, "src").mkdirs()
            File(root, "src/App.java").writeText(
                "class App { @synthesis.qual.CanonicalOrder void buggy() {} }"
            )
            val target = CoverageTarget("src/App.java", "App", "buggy", 0)

            val evaluation = PlacementCoverage.evaluate(
                root,
                listOf("src/Other.java"),
                listOf(target),
                setOf("CanonicalOrder"),
            )

            assertFalse(evaluation.passed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `deriveTargets records parameter types so overloads stay distinct`() {
        val source = """
            class IntHashSet {
                boolean remove(Object value) { return remove((int)value); }
                boolean remove(int value) { old(); return true; }
                boolean retainAll(Collection<?> coll) { return false; }
                boolean retainAll(IntHashSet coll) { old(); return true; }
            }
        """.trimIndent()
        val diff = """
            diff --git a/src/IntHashSet.java b/src/IntHashSet.java
            --- a/src/IntHashSet.java
            +++ b/src/IntHashSet.java
            @@ -3,1 +3,1 @@
            -    boolean remove(int value) { old(); return true; }
            +    boolean remove(int value) { fixed(); return true; }
            @@ -5,1 +5,1 @@
            -    boolean retainAll(IntHashSet coll) { old(); return true; }
            +    boolean retainAll(IntHashSet coll) { fixed(); return true; }
        """.trimIndent()

        val targets = PlacementCoverage.deriveTargets(diff) { source }

        assertEquals(2, targets.size)
        assertEquals("remove", targets[0].memberName)
        assertEquals(listOf("int"), targets[0].parameterTypes)
        assertEquals("retainAll", targets[1].memberName)
        assertEquals(listOf("IntHashSet"), targets[1].parameterTypes)
        assertEquals(1, targets[0].parameterCount)
        assertTrue(targets[0].key != targets[1].key)
    }

    @Test
    fun `annotating the derived overload covers it despite an earlier unannotated overload`() {
        val parent = """
            class IntHashSet {
                boolean remove(Object value) { return remove((int)value); }
                boolean remove(int value) { old(); return true; }
                boolean retainAll(Collection<?> coll) { return false; }
                boolean retainAll(IntHashSet coll) { old(); return true; }
            }
        """.trimIndent()
        val diff = """
            diff --git a/src/IntHashSet.java b/src/IntHashSet.java
            --- a/src/IntHashSet.java
            +++ b/src/IntHashSet.java
            @@ -3,1 +3,1 @@
            -    boolean remove(int value) { old(); return true; }
            +    boolean remove(int value) { fixed(); return true; }
            @@ -5,1 +5,1 @@
            -    boolean retainAll(IntHashSet coll) { old(); return true; }
            +    boolean retainAll(IntHashSet coll) { fixed(); return true; }
        """.trimIndent()
        val root = createTempDirectory("coverage-overload").toFile()
        try {
            File(root, "src").mkdirs()
            File(root, "src/IntHashSet.java").writeText(
                """
                class IntHashSet {
                    boolean remove(Object value) { return false; }
                    boolean remove(final @synthesis.qual.MembershipValue int value) { fixed(); return true; }
                    boolean retainAll(Collection<?> coll) { return false; }
                    boolean retainAll(final @synthesis.qual.MembershipValue IntHashSet coll) { fixed(); return true; }
                }
                """.trimIndent()
            )
            val targets = PlacementCoverage.deriveTargets(diff) { parent }

            val evaluation = PlacementCoverage.evaluate(
                root,
                listOf("src/IntHashSet.java"),
                targets,
                setOf("MembershipValue"),
            )

            assertTrue(evaluation.passed)
            assertEquals(listOf("int"), targets[0].parameterTypes)
            assertEquals(listOf("IntHashSet"), targets[1].parameterTypes)
            assertEquals(targets, evaluation.covered)
            assertTrue(evaluation.uncovered.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `a comment mentioning a qualifier does not cover the target`() {
        val root = createTempDirectory("coverage-comment").toFile()
        try {
            File(root, "src").mkdirs()
            File(root, "src/App.java").writeText(
                """
                class App {
                    // CanonicalOrder.class is mentioned here only in a comment
                    @Other
                    void buggy() { fixed(); }
                }
                """.trimIndent()
            )
            val target = CoverageTarget("src/App.java", "App", "buggy", 0)

            val evaluation = PlacementCoverage.evaluate(
                root,
                listOf("src/App.java"),
                listOf(target),
                setOf("CanonicalOrder"),
            )

            assertFalse(evaluation.passed)
            assertTrue(evaluation.covered.isEmpty())
            assertEquals(listOf(target), evaluation.uncovered)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `annotating a sibling overload does not cover the target overload`() {
        val root = createTempDirectory("coverage-wrong-overload").toFile()
        try {
            File(root, "src").mkdirs()
            File(root, "src/IntHashSet.java").writeText(
                """
                class IntHashSet {
                    @synthesis.qual.MembershipValue
                    boolean remove(Object value) { return false; }
                    boolean remove(int value) { return true; }
                }
                """.trimIndent()
            )
            val target = CoverageTarget("src/IntHashSet.java", "IntHashSet", "remove", 1, parameterTypes = listOf("int"))

            val evaluation = PlacementCoverage.evaluate(
                root,
                listOf("src/IntHashSet.java"),
                listOf(target),
                setOf("MembershipValue"),
            )

            assertFalse(evaluation.passed)
            assertTrue(evaluation.covered.isEmpty())
            assertEquals(listOf(target), evaluation.uncovered)
        } finally {
            root.deleteRecursively()
        }
    }
}
