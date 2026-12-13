package pipeline.validators

import com.github.javaparser.JavaParser
import com.github.javaparser.ParserConfiguration
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import pipeline.util.FileOps

class TestViewRedactorTest {

    private fun parseJava(source: String) =
        JavaParser(ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21).setTabSize(1))
            .parse(source)

    @Test
    fun `pure new test file yields empty redactions`() {
        val diff = """
            diff --git a/src/test/java/demo/NewTest.java b/src/test/java/demo/NewTest.java
            new file mode 100644
            --- /dev/null
            +++ b/src/test/java/demo/NewTest.java
            @@ -0,0 +1,8 @@
            +package demo;
            +import org.junit.jupiter.api.Test;
            +class NewTest {
            +    @Test
            +    void testBug() {
            +    }
            +}
        """.trimIndent()

        val result = TestViewRedactor.derive(diff, readParent = { null })
        assertTrue(result.isEmpty)
    }

    @Test
    fun `pure addition of new test method and imports leaves existing tests intact`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;

            class AppTest {
                @Test
                void existingTest() {
                    int x = 1;
                }
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -3,6 +3,7 @@ package demo;
             import org.junit.jupiter.api.Test;
            +import static org.junit.jupiter.api.Assertions.assertTrue;
             
             class AppTest {
                 @Test
                 void existingTest() {
                     int x = 1;
                 }
            +
            +    @Test
            +    void newRegressionTest() {
            +        assertTrue(true);
            +    }
             }
        """.trimIndent()

        val result = TestViewRedactor.derive(diff, readParent = { c1 })
        assertTrue(result.isEmpty, "expected empty redactions, got $result")
    }

    @Test
    fun `in-place edit of one test method strips only that method including javadoc and stacked comments`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertEquals;

            class AppTest {
                @Test
                void untouchedTest() {
                    assertEquals(1, 1);
                }

                /**
                 * Verifies the buggy behavior.
                 */
                // TODO: remove once fixed
                @Test
                void buggyTest() {
                    assertEquals(1, 2);
                }

                @Test
                void anotherUntouchedTest() {
                    assertEquals(3, 3);
                }
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -15,7 +15,7 @@ class AppTest {
                 // TODO: remove once fixed
                 @Test
                 void buggyTest() {
            -        assertEquals(1, 2);
            +        assertEquals(2, 2);
                 }
             
                 @Test
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertTrue(redactions.omittedFiles.isEmpty())
        assertEquals(
            setOf(RedactedMethod("AppTest", "buggyTest", 0)),
            redactions.strippedMethods["src/test/java/demo/AppTest.java"],
        )

        val stripped = TestViewRedactor.stripMethodsFromSource(
            c1,
            redactions.strippedMethods.getValue("src/test/java/demo/AppTest.java"),
        )
        assertNotNull(stripped)
        assertTrue(parseJava(stripped).isSuccessful, "stripped Java must parse:\n$stripped")
        assertTrue("untouchedTest" in stripped)
        assertTrue("anotherUntouchedTest" in stripped)
        assertFalse("buggyTest" in stripped, stripped)
        assertFalse("Verifies the buggy behavior" in stripped, stripped)
        assertFalse("TODO: remove once fixed" in stripped, stripped)
    }

    @Test
    fun `javadoc-only edit on a test method strips both javadoc and method`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;

            class AppTest {
                /**
                 * Old buggy expectation.
                 */
                @Test
                void buggyTest() {
                    int a = 1;
                }

                @Test
                void keepMe() {
                    int b = 2;
                }
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -6,7 +6,7 @@ class AppTest {
                 /**
            -     * Old buggy expectation.
            +     * New fixed expectation.
                  */
                 @Test
                 void buggyTest() {
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertTrue(redactions.omittedFiles.isEmpty())
        assertEquals(
            setOf(RedactedMethod("AppTest", "buggyTest", 0)),
            redactions.strippedMethods["src/test/java/demo/AppTest.java"],
        )
    }

    @Test
    fun `class-level javadoc edit triggers whole-file omission`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;

            /**
             * Tests buggy class behavior.
             */
            class AppTest {
                @Test
                void testOne() {}
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -5,7 +5,7 @@ import org.junit.jupiter.api.Test;
             /**
            - * Tests buggy class behavior.
            + * Tests fixed class behavior.
              */
             class AppTest {
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertEquals(setOf("src/test/java/demo/AppTest.java"), redactions.omittedFiles)
        assertTrue(redactions.strippedMethods.isEmpty())
    }

    @Test
    fun `plus-only insertion inside existing test method strips that method`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;

            class AppTest {
                @Test
                void testCheck() {
                    int x = 1;
                }
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -6,4 +6,5 @@ class AppTest {
                 @Test
                 void testCheck() {
                     int x = 1;
            +        int y = 2;
                 }
             }
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertEquals(
            setOf(RedactedMethod("AppTest", "testCheck", 0)),
            redactions.strippedMethods["src/test/java/demo/AppTest.java"],
        )
    }

    @Test
    fun `deleted test method is stripped while sibling remains`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;

            class AppTest {
                @Test
                void deletedBuggyTest() {
                    int x = 1;
                }

                @Test
                void survivingTest() {
                    int y = 2;
                }
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -6,10 +6,6 @@ class AppTest {
            -    @Test
            -    void deletedBuggyTest() {
            -        int x = 1;
            -    }
            -
                 @Test
                 void survivingTest() {
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertEquals(
            setOf(RedactedMethod("AppTest", "deletedBuggyTest", 0)),
            redactions.strippedMethods["src/test/java/demo/AppTest.java"],
        )
    }

    @Test
    fun `parameterized, nested, and junit3 test methods are recognized`() {
        val c1Nested = """
            package demo;

            import org.junit.jupiter.api.Nested;
            import org.junit.jupiter.params.ParameterizedTest;
            import org.junit.jupiter.params.provider.ValueSource;

            class OuterTest {
                @Nested
                class Inner {
                    @ParameterizedTest
                    @ValueSource(strings = {"a"})
                    void paramTest(String s) {
                        int x = 1;
                    }
                }
            }
        """.trimIndent() + "\n"

        val diffNested = """
            diff --git a/src/test/java/demo/OuterTest.java b/src/test/java/demo/OuterTest.java
            --- a/src/test/java/demo/OuterTest.java
            +++ b/src/test/java/demo/OuterTest.java
            @@ -10,4 +10,4 @@ class OuterTest {
                     @ParameterizedTest
            -        @ValueSource(strings = {"a"})
            +        @ValueSource(strings = {"a", "b"})
                     void paramTest(String s) {
        """.trimIndent()

        val rNested = TestViewRedactor.derive(diffNested, readParent = { c1Nested })
        assertEquals(
            setOf(RedactedMethod("OuterTest.Inner", "paramTest", 1)),
            rNested.strippedMethods["src/test/java/demo/OuterTest.java"],
        )

        val c1Junit3 = """
            package demo;

            public class LegacyTest {
                public void testBuggy() {
                    int x = 1;
                }
                public void testGood() {
                    int y = 2;
                }
            }
        """.trimIndent() + "\n"

        val diffJunit3 = """
            diff --git a/src/test/java/demo/LegacyTest.java b/src/test/java/demo/LegacyTest.java
            --- a/src/test/java/demo/LegacyTest.java
            +++ b/src/test/java/demo/LegacyTest.java
            @@ -4,3 +4,3 @@ public class LegacyTest {
                 public void testBuggy() {
            -        int x = 1;
            +        int x = 2;
                 }
        """.trimIndent()

        val rJunit3 = TestViewRedactor.derive(diffJunit3, readParent = { c1Junit3 })
        assertEquals(
            setOf(RedactedMethod("LegacyTest", "testBuggy", 0)),
            rJunit3.strippedMethods["src/test/java/demo/LegacyTest.java"],
        )
    }

    @Test
    fun `import edit alongside modified test strips only the test method`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;
            import static org.junit.jupiter.api.Assertions.assertTrue;

            class AppTest {
                @Test
                void buggyTest() {
                    assertTrue(false);
                }
                @Test
                void okTest() {
                    assertTrue(true);
                }
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -3,7 +3,7 @@ package demo;
             import org.junit.jupiter.api.Test;
            -import static org.junit.jupiter.api.Assertions.assertTrue;
            +import static org.junit.jupiter.api.Assertions.assertFalse;
             
             class AppTest {
                 @Test
                 void buggyTest() {
            -        assertTrue(false);
            +        assertFalse(false);
                 }
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertTrue(redactions.omittedFiles.isEmpty())
        assertEquals(
            setOf(RedactedMethod("AppTest", "buggyTest", 0)),
            redactions.strippedMethods["src/test/java/demo/AppTest.java"],
        )
    }

    @Test
    fun `file-header copyright bump and closing-brace churn yield empty redactions`() {
        val c1 = """
            /*
             * Copyright (C) 2016-2025 Example Corp
             */
            package demo;

            import org.junit.jupiter.api.Test;

            public class AppTest {
                @Test
                void existing() {}
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/AppTest.java b/src/test/java/demo/AppTest.java
            --- a/src/test/java/demo/AppTest.java
            +++ b/src/test/java/demo/AppTest.java
            @@ -1,4 +1,4 @@
             /*
            - * Copyright (C) 2016-2025 Example Corp
            + * Copyright (C) 2016-2026 Example Corp
              */
             package demo;
            @@ -9,3 +9,6 @@ public class AppTest {
                 @Test
                 void existing() {}
            -}
            +    @Test
            +    void added() {}
            +}
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertTrue(redactions.isEmpty, "copyright/closing-brace noise must not redact: $redactions")
    }

    @Test
    fun `modifier-only visibility cleanup yields empty redactions`() {
        val c1 = """
            package demo;

            import org.junit.jupiter.api.Test;

            public class Int2ObjectHashMapTest {
                public Int2ObjectHashMapTest() {}

                @Test
                public void shouldDoPutAndThenGet() {
                    int x = 1;
                }
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/Int2ObjectHashMapTest.java b/src/test/java/demo/Int2ObjectHashMapTest.java
            --- a/src/test/java/demo/Int2ObjectHashMapTest.java
            +++ b/src/test/java/demo/Int2ObjectHashMapTest.java
            @@ -5,8 +5,12 @@ import org.junit.jupiter.api.Test;
            -public class Int2ObjectHashMapTest {
            -    public Int2ObjectHashMapTest() {}
            +class Int2ObjectHashMapTest {
            +    Int2ObjectHashMapTest() {}
             
                 @Test
            -    public void shouldDoPutAndThenGet() {
            +    void shouldDoPutAndThenGet() {
                     int x = 1;
                 }
            +    @Test
            +    void newRegression() {}
             }
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { c1 })
        assertTrue(redactions.isEmpty, "modifier-only cleanup must not redact: $redactions")
    }

    @Test
    fun `helper method edit, non-java resource edit, and unparseable java fall back to file omission`() {
        val c1Helper = """
            package demo;

            import org.junit.jupiter.api.Test;

            class HelperTest {
                private int expected() {
                    return 1;
                }
                @Test
                void testOne() {}
            }
        """.trimIndent() + "\n"

        val diff = """
            diff --git a/src/test/java/demo/HelperTest.java b/src/test/java/demo/HelperTest.java
            --- a/src/test/java/demo/HelperTest.java
            +++ b/src/test/java/demo/HelperTest.java
            @@ -6,3 +6,3 @@ class HelperTest {
                 private int expected() {
            -        return 1;
            +        return 2;
                 }
            diff --git a/src/test/resources/expected.bash b/src/test/resources/expected.bash
            --- a/src/test/resources/expected.bash
            +++ b/src/test/resources/expected.bash
            @@ -1,1 +1,1 @@
            -old output
            +new output
            diff --git a/src/test/java/demo/Broken.java b/src/test/java/demo/Broken.java
            --- a/src/test/java/demo/Broken.java
            +++ b/src/test/java/demo/Broken.java
            @@ -1,1 +1,1 @@
            -not valid java {{{
            +still not valid
        """.trimIndent()

        val files = mapOf(
            "src/test/java/demo/HelperTest.java" to c1Helper,
            "src/test/resources/expected.bash" to "old output\n",
            "src/test/java/demo/Broken.java" to "not valid java {{{\n",
        )
        val redactions = TestViewRedactor.derive(diff, readParent = { files[it] })
        assertEquals(
            setOf(
                "src/test/java/demo/HelperTest.java",
                "src/test/resources/expected.bash",
                "src/test/java/demo/Broken.java",
            ),
            redactions.omittedFiles,
        )
        assertTrue(redactions.strippedMethods.isEmpty())
    }

    @Test
    fun `tab indentation, single-line class, and line-shift resilience work cleanly`() {
        val tabSource = "package demo;\nimport org.junit.jupiter.api.Test;\nclass T {\n\t@Test\n\tvoid a() { int x = 1; }\n\t@Test\n\tvoid b() { int y = 2; }\n}\n"
        val strippedTab = TestViewRedactor.stripMethodsFromSource(tabSource, setOf(RedactedMethod("T", "a", 0)))
        assertNotNull(strippedTab)
        assertTrue(parseJava(strippedTab).isSuccessful, strippedTab)
        assertFalse("void a()" in strippedTab)
        assertTrue("void b()" in strippedTab)

        val singleLine = "package demo; class T { @org.junit.jupiter.api.Test void a() {} @org.junit.jupiter.api.Test void b() {} }\n"
        val strippedSingle = TestViewRedactor.stripMethodsFromSource(singleLine, setOf(RedactedMethod("T", "a", 0)))
        assertNotNull(strippedSingle)
        assertTrue(parseJava(strippedSingle).isSuccessful, strippedSingle)
        assertFalse("void a()" in strippedSingle)
        assertTrue("void b()" in strippedSingle)

        // Line-shift resilience: extra imports added before stripping in RepairStage.
        val shifted = "package demo;\nimport java.util.List;\nimport java.util.Map;\nimport org.junit.jupiter.api.Test;\nclass T {\n\t@Test\n\tvoid a() { int x = 1; }\n\t@Test\n\tvoid b() { int y = 2; }\n}\n"
        val strippedShifted = TestViewRedactor.stripMethodsFromSource(shifted, setOf(RedactedMethod("T", "a", 0)))
        assertNotNull(strippedShifted)
        assertTrue(parseJava(strippedShifted).isSuccessful, strippedShifted)
        assertFalse("void a()" in strippedShifted)
        assertTrue("void b()" in strippedShifted)
    }

    @Test
    fun `production paths in a patch are never redacted`() {
        val prodSource = "package demo;\nclass App { void run() { int x = 1; } }\n"
        val diff = """
            diff --git a/src/main/java/demo/App.java b/src/main/java/demo/App.java
            --- a/src/main/java/demo/App.java
            +++ b/src/main/java/demo/App.java
            @@ -1,2 +1,2 @@
             package demo;
            -class App { void run() { int x = 1; } }
            +class App { void run() { int x = 2; } }
        """.trimIndent()

        val redactions = TestViewRedactor.derive(diff, readParent = { prodSource })
        assertTrue(redactions.isEmpty)
    }

    @Test
    fun `applyToWorkspace omits files, strips methods read-only, and detects tampering`() {
        val dir = Files.createTempDirectory("redactor-ws").toFile()
        try {
            val testFile = dir.resolve("src/test/java/demo/AppTest.java").apply {
                parentFile.mkdirs()
                writeText(
                    """
                    package demo;
                    import org.junit.jupiter.api.Test;
                    class AppTest {
                        @Test
                        void buggy() {}
                        @Test
                        void good() {}
                    }
                    """.trimIndent() + "\n"
                )
            }
            val omittedFile = dir.resolve("src/test/resources/out.bash").apply {
                parentFile.mkdirs()
                writeText("buggy output\n")
            }

            val redactions = TestViewRedactions(
                omittedFiles = setOf("src/test/resources/out.bash"),
                strippedMethods = mapOf("src/test/java/demo/AppTest.java" to setOf(RedactedMethod("AppTest", "buggy", 0))),
            )
            val snapshots = TestViewRedactor.applyToWorkspace(dir, redactions)

            assertFalse(omittedFile.exists(), "omitted file must be removed")
            assertTrue(testFile.isFile)
            assertFalse("buggy" in testFile.readText())
            assertTrue("good" in testFile.readText())
            assertFalse(testFile.canWrite(), "stripped test file must be read-only")
            assertEquals(setOf("src/test/java/demo/AppTest.java"), TestViewRedactor.unchangedRedactedPaths(dir, snapshots))

            // Simulate agent tampering: chmod +w and edit.
            testFile.setWritable(true, false)
            testFile.appendText("// tampered\n")
            assertTrue(
                TestViewRedactor.unchangedRedactedPaths(dir, snapshots).isEmpty(),
                "tampered file must no longer be treated as unchanged",
            )
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }
}
