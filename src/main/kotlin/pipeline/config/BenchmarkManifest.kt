package pipeline.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import pipeline.stages.BenchmarkEntry
import pipeline.stages.BenchmarkFamily
import pipeline.stages.BenchmarkId
import pipeline.stages.CommitHash
import pipeline.stages.Fqcn
import pipeline.stages.TestCoordinate

@Serializable
data class BenchmarkManifestEntry(
    val id: String,
    @SerialName("repo_url") val repoUrl: String,
    @SerialName("commit_hash") val commitHash: String,
    @SerialName("parent_hash") val parentHash: String,
    @SerialName("regression_test_class") val regressionTestClass: String,
    @SerialName("regression_test_method") val regressionTestMethod: String,
    @SerialName("test_patch") val testPatch: String? = null,
    val description: String = "",
    @SerialName("default_branch") val defaultBranch: String = "main",
    val build: BuildSection = BuildSection(),
    @SerialName("source_compatibility") val sourceCompatibility: String? = null,
    @SerialName("target_compatibility") val targetCompatibility: String? = null,
    @SerialName("production_roots") val productionRoots: List<String>? = null,
    @SerialName("test_roots") val testRoots: List<String>? = null,
    @SerialName("preflight_test_class") val preflightTestClass: String? = null,
    @SerialName("expected_preflight") val expectedPreflight: String? = null,
    @SerialName("expected_preflight_basis") val expectedPreflightBasis: String? = null
)

@Serializable
data class BenchmarkFamilyManifestEntry(
    val id: String,
    val description: String = "",
    @SerialName("source_benchmark") val sourceBenchmark: String,
    val benchmarks: List<String> = emptyList()
)

@Serializable
data class BenchmarkManifest(
    val benchmarks: List<BenchmarkManifestEntry> = emptyList(),
    val families: List<BenchmarkFamilyManifestEntry> = emptyList()
)

object BenchmarkManifestLoader {
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = false))

    /** The raw rows, including fields only tools read (`expected_preflight`). */
    fun rows(file: File): List<BenchmarkManifestEntry> {
        val absolute = file.absoluteFile
        require(absolute.isFile) { "Benchmark manifest not found: ${absolute.absolutePath}" }
        return yaml.decodeFromString(BenchmarkManifest.serializer(), absolute.readText()).benchmarks
    }

    fun load(file: File, config: ProjectConfig): List<BenchmarkEntry> {
        val absolute = file.absoluteFile
        require(absolute.isFile) { "Benchmark manifest not found: ${absolute.absolutePath}" }
        val manifest = yaml.decodeFromString(BenchmarkManifest.serializer(), absolute.readText())
        val base = absolute.parentFile
        val seen = mutableSetOf<String>()
        return manifest.benchmarks.map { row ->
            require(seen.add(row.id)) { "Duplicate benchmark id '${row.id}' in ${file.path}" }
            val repoUrl = row.repoUrl.let { raw ->
                if (raw.contains("://") || raw.startsWith("git@") || raw.startsWith("file:")) raw
                else File(raw).let { f -> if (f.isAbsolute) f else File(base, raw) }.toPath().normalize().toString()
            }
            val source = row.sourceCompatibility ?: config.environment.sourceCompatibility
            val target = row.targetCompatibility ?: row.sourceCompatibility ?: config.environment.effectiveTargetCompatibility
            BenchmarkEntry(
                benchmarkId = BenchmarkId.parse(row.id),
                repoUrl = repoUrl,
                commitHash = CommitHash(row.commitHash),
                parentHash = CommitHash(row.parentHash),
                regressionTest = TestCoordinate(Fqcn(row.regressionTestClass), row.regressionTestMethod),
                testPatchFile = row.testPatch?.let { File(it).let { f -> if (f.isAbsolute) f else File(base, it) } },
                description = row.description,
                repoIdentity = row.repoUrl,
                defaultBranch = row.defaultBranch,
                build = row.build,
                sourceCompatibility = source,
                targetCompatibility = target,
                productionRoots = pipeline.validators.SourceRoots.withDefaults(
                    row.productionRoots, pipeline.validators.SourceRoots.DEFAULT_PRODUCTION_ROOTS
                ),
                testRoots = pipeline.validators.SourceRoots.withDefaults(
                    row.testRoots, pipeline.validators.SourceRoots.DEFAULT_TEST_ROOTS
                ),
                preflightTestClass = row.preflightTestClass?.let { Fqcn(it) }
            )
        }
    }

    /**
     * Loads and validates the optional top-level `families:` section of [file]
     * against the already-loaded [entries].
     */
    fun loadFamilies(file: File, entries: List<BenchmarkEntry>): List<BenchmarkFamily> {
        val absolute = file.absoluteFile
        require(absolute.isFile) { "Benchmark manifest not found: ${absolute.absolutePath}" }
        val manifest = yaml.decodeFromString(BenchmarkManifest.serializer(), absolute.readText())
        val seenFamilies = mutableSetOf<String>()
        return manifest.families.map { row ->
            require(row.id.isNotBlank()) { "Family id must not be blank in ${file.path}" }
            require(seenFamilies.add(row.id)) { "Duplicate family id '${row.id}' in ${file.path}" }
            require(row.sourceBenchmark.isNotBlank()) {
                "Family '${row.id}' in ${file.path} must declare a non-blank source_benchmark"
            }
            val source = resolve(entries, row.sourceBenchmark)
                ?: throw IllegalArgumentException(
                    "Family '${row.id}' references unknown source_benchmark '${row.sourceBenchmark}' in ${file.path}"
                )
            val seenMembers = mutableSetOf<String>()
            val members = row.benchmarks.map { memberId ->
                val resolved = resolve(entries, memberId)
                    ?: throw IllegalArgumentException(
                        "Family '${row.id}' references unknown benchmark '$memberId' in ${file.path}"
                    )
                require(seenMembers.add(resolved.benchmarkId.canonical)) {
                    "Family '${row.id}' lists duplicate benchmark '${resolved.benchmarkId.canonical}' in ${file.path}"
                }
                resolved
            }
            require(members.size >= 2) {
                "Family '${row.id}' in ${file.path} must contain at least 2 benchmarks (found ${members.size})"
            }
            require(members.any { it.benchmarkId.canonical == source.benchmarkId.canonical }) {
                "Family '${row.id}' source_benchmark '${source.benchmarkId.canonical}' must be listed in its benchmarks in ${file.path}"
            }
            BenchmarkFamily(
                id = row.id,
                description = row.description,
                sourceBenchmark = source,
                benchmarks = members
            )
        }
    }

    fun resolveFamily(families: List<BenchmarkFamily>, rawId: String): BenchmarkFamily? =
        families.firstOrNull { it.id == rawId }

    fun resolve(entries: List<BenchmarkEntry>, rawId: String): BenchmarkEntry? {
        val parsed = BenchmarkId.parse(rawId)
        return entries.firstOrNull {
            it.benchmarkId.canonical == rawId ||
                it.benchmarkId.alias == rawId ||
                it.benchmarkId == parsed ||
                it.benchmarkId.canonical == parsed.canonical
        }
    }
}
