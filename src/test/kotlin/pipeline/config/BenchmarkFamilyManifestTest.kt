package pipeline.config

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BenchmarkFamilyManifestTest {

    private fun writeManifest(yaml: String): File {
        val dir = Files.createTempDirectory("family-manifest-test").toFile()
        return dir.resolve("benchmarks.yaml").apply { writeText(yaml) }
    }

    private fun baseBenchmarksYaml(): String = """
        benchmarks:
          - id: "alpha-1"
            repo_url: "eval-repos/alpha"
            commit_hash: "${"1".repeat(40)}"
            parent_hash: "${"2".repeat(40)}"
            regression_test_class: "a.Test1"
            regression_test_method: "m1"
          - id: "alpha-2"
            repo_url: "eval-repos/alpha"
            commit_hash: "${"3".repeat(40)}"
            parent_hash: "${"4".repeat(40)}"
            regression_test_class: "a.Test2"
            regression_test_method: "m2"
          - id: "beta-1"
            repo_url: "eval-repos/beta"
            commit_hash: "${"5".repeat(40)}"
            parent_hash: "${"6".repeat(40)}"
            regression_test_class: "b.Test1"
            regression_test_method: "m1"
    """.trimIndent()

    @Test
    fun `loads valid families with explicit source_benchmark and allows standalone or multi-family benchmarks`() {
        val file = writeManifest(
            baseBenchmarksYaml() + "\n" + """
                families:
                  - id: "fam-alpha"
                    description: "Alpha pair"
                    source_benchmark: "alpha-1"
                    benchmarks:
                      - "alpha-1"
                      - "alpha-2"
                  - id: "fam-cross"
                    description: "Cross-repo pair"
                    source_benchmark: "alpha-1"
                    benchmarks:
                      - "alpha-1"
                      - "beta-1"
            """.trimIndent()
        )
        val config = ProjectConfig()
        val entries = BenchmarkManifestLoader.load(file, config)
        val families = BenchmarkManifestLoader.loadFamilies(file, entries)

        assertEquals(2, families.size)
        val famAlpha = BenchmarkManifestLoader.resolveFamily(families, "fam-alpha")
        assertNotNull(famAlpha)
        assertEquals("alpha-1", famAlpha.sourceBenchmark.benchmarkId.canonical)
        assertEquals(listOf("alpha-2"), famAlpha.targetBenchmarks.map { it.benchmarkId.canonical })
        assertNull(BenchmarkManifestLoader.resolveFamily(families, "does-not-exist"))
    }

    @Test
    fun `rejects invalid family definitions`() {
        val config = ProjectConfig()

        // Unknown source_benchmark
        val unknownSource = writeManifest(
            baseBenchmarksYaml() + "\n" + """
                families:
                  - id: "bad-source"
                    source_benchmark: "missing-id"
                    benchmarks: ["alpha-1", "alpha-2"]
            """.trimIndent()
        )
        assertFailsWith<IllegalArgumentException> {
            BenchmarkManifestLoader.loadFamilies(unknownSource, BenchmarkManifestLoader.load(unknownSource, config))
        }

        // source_benchmark not in benchmarks
        val sourceNotMember = writeManifest(
            baseBenchmarksYaml() + "\n" + """
                families:
                  - id: "source-outside"
                    source_benchmark: "beta-1"
                    benchmarks: ["alpha-1", "alpha-2"]
            """.trimIndent()
        )
        assertFailsWith<IllegalArgumentException> {
            BenchmarkManifestLoader.loadFamilies(sourceNotMember, BenchmarkManifestLoader.load(sourceNotMember, config))
        }

        // Fewer than 2 benchmarks
        val singleton = writeManifest(
            baseBenchmarksYaml() + "\n" + """
                families:
                  - id: "singleton"
                    source_benchmark: "alpha-1"
                    benchmarks: ["alpha-1"]
            """.trimIndent()
        )
        assertFailsWith<IllegalArgumentException> {
            BenchmarkManifestLoader.loadFamilies(singleton, BenchmarkManifestLoader.load(singleton, config))
        }

        // Duplicate family id
        val duplicateFamily = writeManifest(
            baseBenchmarksYaml() + "\n" + """
                families:
                  - id: "dup"
                    source_benchmark: "alpha-1"
                    benchmarks: ["alpha-1", "alpha-2"]
                  - id: "dup"
                    source_benchmark: "alpha-1"
                    benchmarks: ["alpha-1", "beta-1"]
            """.trimIndent()
        )
        assertFailsWith<IllegalArgumentException> {
            BenchmarkManifestLoader.loadFamilies(duplicateFamily, BenchmarkManifestLoader.load(duplicateFamily, config))
        }

        // Duplicate member
        val duplicateMember = writeManifest(
            baseBenchmarksYaml() + "\n" + """
                families:
                  - id: "dup-member"
                    source_benchmark: "alpha-1"
                    benchmarks: ["alpha-1", "alpha-1"]
            """.trimIndent()
        )
        assertFailsWith<IllegalArgumentException> {
            BenchmarkManifestLoader.loadFamilies(duplicateMember, BenchmarkManifestLoader.load(duplicateMember, config))
        }
    }

    @Test
    fun `repository benchmarks yaml families all resolve cleanly`() {
        val repoManifest = File("benchmarks.yaml")
        assertTrue(repoManifest.isFile, "Expected benchmarks.yaml at repo root")
        val config = ProjectConfig()
        val entries = BenchmarkManifestLoader.load(repoManifest, config)
        val families = BenchmarkManifestLoader.loadFamilies(repoManifest, entries)
        assertTrue(families.isNotEmpty(), "Expected curated families in benchmarks.yaml")
        families.forEach { fam ->
            assertTrue(fam.targetBenchmarks.isNotEmpty(), "Family ${fam.id} must have at least one target benchmark")
        }

        val sourceIds = families.map { it.sourceBenchmark.benchmarkId.canonical }
        assertEquals(
            sourceIds.size,
            sourceIds.toSet().size,
            "Expected no duplicate source_benchmark among families: $sourceIds"
        )

        val combined = BenchmarkManifestLoader.resolveFamily(families, "owned-vs-shared-mutation")
        assertNotNull(combined, "Expected combined owned-vs-shared-mutation family")
        assertEquals("roaringbitmap-ornot-mutate-input", combined.sourceBenchmark.benchmarkId.canonical)
        assertEquals(
            setOf(
                "roaringbitmap-ornot-mutate-input",
                "resilience4j-bulkhead-from-mutation",
                "roaringbitmap-xor-shared-containers",
                "roaringbitmap-cow-shared-write",
                "roaringbitmap-cow-trim-shared",
                "roaringbitmap-cow-replace-shared",
                "roaringbitmap-self-inplace-op"
            ),
            (listOf(combined.sourceBenchmark) + combined.targetBenchmarks)
                .map { it.benchmarkId.canonical }
                .toSet()
        )
        assertEquals(6, combined.targetBenchmarks.size)
        assertNull(BenchmarkManifestLoader.resolveFamily(families, "roaringbitmap-owned-vs-shared-container"))
    }
}
