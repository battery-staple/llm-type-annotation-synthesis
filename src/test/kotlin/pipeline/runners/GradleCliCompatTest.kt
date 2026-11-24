package pipeline.runners

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import pipeline.util.FileOps

/**
 * Gradle 4.2.1 and 4.6 print "Unknown command-line option" for --no-watch-fs
 * and --no-configuration-cache and stop (checked with their `gradle --help`), so
 * the harness passes those options only to a Gradle that knows them.
 */
class GradleCliCompatTest {
    private val harnessArgs = listOf(
        "./gradlew", ":checkerPass", "--console=plain", "--stacktrace", "--no-watch-fs",
        "--no-configuration-cache", "--no-build-cache", "--init-script", "/h/checker.init.gradle"
    )

    @Test
    fun `old Gradle gets only the options it knows`() {
        val expected = listOf(
            "./gradlew", ":checkerPass", "--console=plain", "--stacktrace",
            "--no-build-cache", "--init-script", "/h/checker.init.gradle"
        )
        assertEquals(expected, GradleCliCompat.filter(harnessArgs, "4.2.1"))
        assertEquals(expected, GradleCliCompat.filter(harnessArgs, "6.4.1"))
    }

    @Test
    fun `each option starts at the version that added it`() {
        assertEquals(harnessArgs - "--no-configuration-cache", GradleCliCompat.filter(harnessArgs, "6.5"))
        assertEquals(harnessArgs, GradleCliCompat.filter(harnessArgs, "6.6"))
        assertEquals(harnessArgs, GradleCliCompat.filter(harnessArgs, "8.10.2"))
        assertEquals(harnessArgs, GradleCliCompat.filter(harnessArgs, "9.4.0-rc-1"))
    }

    @Test
    fun `without a wrapper version every option is kept`() {
        assertEquals(harnessArgs, GradleCliCompat.filter(harnessArgs, null))
        val dir = Files.createTempDirectory("no-wrapper").toFile()
        try {
            assertEquals(harnessArgs, GradleCliCompat.filterFor(dir, harnessArgs))
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }

    @Test
    fun `the version is read from the wrapper properties`() {
        val dir = Files.createTempDirectory("wrapper").toFile()
        try {
            dir.resolve("gradle/wrapper").mkdirs()
            dir.resolve("gradle/wrapper/gradle-wrapper.properties").writeText(
                "distributionUrl=https\\://services.gradle.org/distributions/gradle-4.6-all.zip\n"
            )
            assertEquals(false, "--no-watch-fs" in GradleCliCompat.filterFor(dir, harnessArgs))
        } finally {
            FileOps.deleteRecursively(dir)
        }
    }
}
