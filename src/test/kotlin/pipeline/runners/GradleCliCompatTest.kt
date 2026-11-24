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
            "--no-build-cache", "--init-script", "/h/checker.init.gradle", "--no-daemon"
        )
        assertEquals(expected, GradleCliCompat.filter(harnessArgs, "4.2.1"))
        assertEquals(expected, GradleCliCompat.filter(harnessArgs, "6.4.1"))
    }

    @Test
    fun `each option starts at the version that added it`() {
        assertEquals(harnessArgs - "--no-configuration-cache" + "--no-daemon", GradleCliCompat.filter(harnessArgs, "6.5"))
        assertEquals(harnessArgs + "--no-daemon", GradleCliCompat.filter(harnessArgs, "6.6"))
        assertEquals(harnessArgs + "--no-daemon", GradleCliCompat.filter(harnessArgs, "6.9.4"))
        assertEquals(harnessArgs, GradleCliCompat.filter(harnessArgs, "7.0"))
        assertEquals(harnessArgs, GradleCliCompat.filter(harnessArgs, "8.10.2"))
        assertEquals(harnessArgs, GradleCliCompat.filter(harnessArgs, "9.4.0-rc-1"))
    }

    /**
     * Gradle 4.6 on arm64 cannot pass a new environment to a reused daemon, so the
     * harness's CHECKERFRAMEWORK_HOME never reached it (old-Gradle CMSX preflight).
     */
    @Test
    fun `before Gradle 7 builds run without a daemon unless the caller chose`() {
        assertEquals(true, "--no-daemon" in GradleCliCompat.filter(listOf("./gradlew", "help"), "4.6"))
        assertEquals(listOf("./gradlew", "help", "--daemon"),
            GradleCliCompat.filter(listOf("./gradlew", "help", "--daemon"), "4.6"))
        assertEquals(listOf("./gradlew", "help"), GradleCliCompat.filter(listOf("./gradlew", "help"), "8.10.2"))
    }

    /** Gradle 4.6 without a daemon ran out of memory in gradlew's -Xmx64m JVM. */
    @Test
    fun `a build without a daemon gets the default daemon heap`() {
        val noDaemon = listOf("./gradlew", "help", "--no-daemon")
        assertEquals("-Xmx1024m", GradleCliCompat.environment("4.6", noDaemon, emptyMap(), null)["GRADLE_OPTS"])
        assertEquals("-Xmx512m -XX:MaxMetaspaceSize=256m",
            GradleCliCompat.environment("6.9.4", noDaemon, emptyMap(), null)["GRADLE_OPTS"])
        assertEquals("-Xmx1024m -Xmx2g",
            GradleCliCompat.environment("4.2.1", noDaemon, emptyMap(), "-Xmx2g")["GRADLE_OPTS"])
        assertEquals("-Xmx1024m -Dx=1",
            GradleCliCompat.environment("4.2.1", noDaemon, mapOf("GRADLE_OPTS" to "-Dx=1"), "-Xmx2g")["GRADLE_OPTS"])
        assertEquals(emptyMap(), GradleCliCompat.environment("8.10.2", noDaemon, emptyMap(), null))
        assertEquals(emptyMap(), GradleCliCompat.environment("4.6", listOf("./gradlew", "help", "--daemon"), emptyMap(), null))
        assertEquals(emptyMap(), GradleCliCompat.environment(null, noDaemon, emptyMap(), null))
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
