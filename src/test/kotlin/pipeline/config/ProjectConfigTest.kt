package pipeline.config

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonObject
import pipeline.stages.CastPolicy
import pipeline.stages.DeclarationAnnotationPolicy
import pipeline.stages.FreedomLevel
import pipeline.stages.LocalAnnotationPolicy
import pipeline.util.PipelineJson

class ProjectConfigTest {
    @Test
    fun `concurrency defaults and validates positive limits`() {
        assertEquals(8, ConcurrencySection().agents)
        assertEquals(2, ConcurrencySection().builds)
        assertFailsWith<IllegalArgumentException> { ConcurrencySection(agents = 0) }
        assertFailsWith<IllegalArgumentException> { ConcurrencySection(builds = 0) }
    }
    @Test
    fun `retry defaults match the previous hard-coded limits and validate positives`() {
        assertEquals(3, StageRetrySection().attempts)
        assertEquals(1_000L, StageRetrySection().backoffMs)
        assertEquals(3, SynthesisSection().retrySessions)
        assertEquals(3, ApplicationSection().retrySessions)
        assertEquals(4, RepairSection().retryTurns)
        assertFailsWith<IllegalArgumentException> { StageRetrySection(attempts = 0) }
        assertFailsWith<IllegalArgumentException> { StageRetrySection(backoffMs = -1) }
        assertFailsWith<IllegalArgumentException> { SynthesisSection(retrySessions = 0) }
        assertFailsWith<IllegalArgumentException> { ApplicationSection(retrySessions = 0) }
        assertFailsWith<IllegalArgumentException> { RepairSection(retryTurns = 0) }
    }

    @Test
    fun `repair policies default to frozen and survive YAML and snapshot round trips`() {
        assertEquals(LocalAnnotationPolicy.FROZEN, RepairSection().localVariableAnnotations)
        assertEquals(CastPolicy.FROZEN, RepairSection().castPolicy)
        assertEquals(DeclarationAnnotationPolicy.FROZEN, RepairSection().declarationAnnotations)

        withTempConfig(
            """
            repair:
              local_variable_annotations: "allowed"
              cast_policy: "allowed"
              declaration_annotations: "application_added"
            """.trimIndent()
        ) { file ->
            val config = ProjectConfig.load(file)
            assertEquals(LocalAnnotationPolicy.ALLOWED, config.repair.localVariableAnnotations)
            assertEquals(CastPolicy.ALLOWED, config.repair.castPolicy)
            assertEquals(DeclarationAnnotationPolicy.APPLICATION_ADDED, config.repair.declarationAnnotations)

            val snapshot = PipelineJson.compact.encodeToString(ProjectConfig.serializer(), config)
            val repair = PipelineJson.compact.parseToJsonElement(snapshot).jsonObject.getValue("repair").jsonObject
            assertEquals("allowed", repair.getValue("local_variable_annotations").toString().trim('"'))
            assertEquals("allowed", repair.getValue("cast_policy").toString().trim('"'))
            assertEquals("application_added", repair.getValue("declaration_annotations").toString().trim('"'))
        }
    }

    @Test
    fun `diagnostic redaction defaults on and can be disabled in YAML`() {
        assertTrue(RepairSection().redactDiagnostics)

        withTempConfig(
            """
            repair:
              redact_diagnostics: false
            """.trimIndent()
        ) { file ->
            val config = ProjectConfig.load(file)
            assertFalse(config.repair.redactDiagnostics)
            val snapshot = PipelineJson.compact.encodeToString(ProjectConfig.serializer(), config)
            val repair = PipelineJson.compact.parseToJsonElement(snapshot).jsonObject.getValue("repair").jsonObject
            assertEquals("false", repair.getValue("redact_diagnostics").toString())
        }
    }

    @Test
    fun `omitted cast and declaration-annotation policies default to frozen`() = withTempConfig(
        """
        repair:
          retry_turns: 2
        """.trimIndent()
    ) { file ->
        val repair = ProjectConfig.load(file).repair
        assertEquals(CastPolicy.FROZEN, repair.castPolicy)
        assertEquals(DeclarationAnnotationPolicy.FROZEN, repair.declarationAnnotations)
    }

    @Test
    fun `loads retry overrides from YAML`() {
        val dir = Files.createTempDirectory("project-config-retry").toFile()
        try {
            val file = dir.resolve("project.yaml")
            file.writeText(
                """
                stage:
                  attempts: 5
                  backoff_ms: 250
                synthesis:
                  retry_sessions: 2
                application:
                  retry_sessions: 6
                repair:
                  retry_turns: 7
                """.trimIndent()
            )

            val config = ProjectConfig.load(file)

            assertEquals(5, config.stage.attempts)
            assertEquals(250L, config.stage.backoffMs)
            assertEquals(2, config.synthesis.retrySessions)
            assertEquals(6, config.application.retrySessions)
            assertEquals(7, config.repair.retryTurns)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `resolves relative paths against config directory`() {
        val dir = Files.createTempDirectory("project-config").toFile()
        try {
            val file = dir.resolve("project.yaml")
            file.writeText(
                """
                triage:
                  manifest_file: manifests/benchmarks.yaml
                paths:
                  eval_repos_dir: data/repos
                  database: data/pipeline.db
                environment:
                  checker_framework_home: tools/checker
                cache:
                  stages_dir: cache/stages
                """.trimIndent()
            )

            val config = ProjectConfig.load(file)

            assertEquals(dir.resolve("manifests/benchmarks.yaml").toString(), config.triage.manifestFile)
            assertEquals(dir.resolve("data/repos").toString(), config.paths.evalReposDir)
            assertEquals(dir.resolve("data/pipeline.db").toString(), config.paths.databaseFile().path)
            assertEquals(dir.resolve("tools/checker").toString(), config.environment.checkerFrameworkHome)
            assertEquals(dir.resolve("cache/stages").toString(), config.cache.stagesDir)
            assertEquals(file.absoluteFile, config.sourceFile)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `rejects unsupported builtin checker`() {
        val dir = Files.createTempDirectory("project-config-builtin").toFile()
        try {
            val file = dir.resolve("project.yaml")
            file.writeText(
                """
                synthesis:
                  builtin_checker: "example.UnknownChecker"
                """.trimIndent()
            )

            val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

            assertTrue(error.message.orEmpty().contains("synthesis.builtin_checker"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ignores legacy project and logging sections`() {
        val dir = Files.createTempDirectory("project-config-legacy").toFile()
        try {
            val file = dir.resolve("project.yaml")
            file.writeText(
                """
                triage:
                  mode: crawler
                  manifest_file: benchmarks.yaml
                paths:
                  eval_repos_dir: repos
                project:
                  name: legacy-project
                logging:
                  level: debug
                """.trimIndent()
            )

            val config = ProjectConfig.load(file)

            assertEquals(pipeline.stages.TriageMode.CRAWLER, config.triage.mode)
            assertEquals(dir.resolve("repos").toString(), config.paths.evalReposDir)
            assertEquals(dir.resolve("data/pipeline.db").toString(), config.paths.databaseFile().path)
            assertEquals("", config.environment.javaHome)
            assertEquals(0.0, config.sample.temperature)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `legacy config resolves catalog feature defaults`() = withTempConfig(
        """
        synthesis:
          freedom_level: "level0"
        """
    ) { file ->
        val config = ProjectConfig.load(file)

        assertEquals(emptyMap(), config.synthesis.featureLevels)
        val policy = config.effectiveFreedomPolicy()
        assertEquals(
            EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap()).fingerprint(),
            policy.fingerprint()
        )
        assertTrue(policy.enabled("marker_lattice"))
        assertTrue(policy.enabled("default_qualifier_must_be_root"))
        assertFalse(policy.enabled("ensures_qualifier"))
    }

    @Test
    fun `decodes feature level overrides`() = withTempConfig(
        """
        synthesis:
          freedom_level: "level1"
          feature_levels:
            ensures_qualifier: "level2"
            value_range_qualifiers: "disabled"
            default_qualifier_must_be_root: "level1"
        """
    ) { file ->
        val config = ProjectConfig.load(file)

        assertEquals(
            mapOf(
                "ensures_qualifier" to "level2",
                "value_range_qualifiers" to "disabled",
                "default_qualifier_must_be_root" to "level1"
            ),
            config.synthesis.featureLevels
        )
        val policy = config.effectiveFreedomPolicy()
        assertTrue(policy.enabled("requires_qualifier"))
        assertFalse(policy.enabled("ensures_qualifier"))
        assertFalse(policy.enabled("value_range_qualifiers"))
        assertTrue(policy.enabled("default_qualifier_must_be_root"))
    }

    @Test
    fun `rejects unknown feature id with valid ids and a suggestion`() = withTempConfig(
        """
        synthesis:
          feature_levels:
            marker_lattic: "level1"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("marker_lattic"), error.message)
        assertTrue(error.message.orEmpty().contains("did you mean 'marker_lattice'"), error.message)
        assertTrue(error.message.orEmpty().contains("annotation_only_sources"), error.message)
    }

    @Test
    fun `rejects invalid feature level with the valid values`() = withTempConfig(
        """
        synthesis:
          feature_levels:
            marker_lattice: "level5"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("invalid level 'level5'"), error.message)
        assertTrue(error.message.orEmpty().contains("level0, level1, level2, level3, level4, disabled"), error.message)
    }

    @Test
    fun `rejects duplicate feature level keys`() = withTempConfig(
        """
        synthesis:
          feature_levels:
            ensures_qualifier: "level1"
            ensures_qualifier: "level2"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("duplicate key 'ensures_qualifier'"), error.message)
    }

    @Test
    fun `rejects duplicate keys with quoted feature levels key`() = withTempConfig(
        """
        synthesis:
          "feature_levels":
            "ensures_qualifier": "level1"
            "ensures_qualifier": "level2"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("duplicate key 'ensures_qualifier'"), error.message)
    }

    @Test
    fun `rejects duplicate keys in a multi-line flow map`() = withTempConfig(
        """
        synthesis:
          feature_levels: {
            ensures_qualifier: "level1",
            value_range_qualifiers: "disabled",
            ensures_qualifier: "level2"
          }
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("duplicate key 'ensures_qualifier'"), error.message)
    }

    @Test
    fun `rejects repeated feature levels blocks`() = withTempConfig(
        """
        synthesis:
          feature_levels:
            ensures_qualifier: "level1"
          feature_levels:
            regex_qualifiers: "level2"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("duplicate key 'feature_levels'"), error.message)
    }

    @Test
    fun `rejects nested mapping values without false duplicate reports`() = withTempConfig(
        """
        synthesis:
          feature_levels:
            ensures_qualifier:
              ensures_qualifier: "level2"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("must be a level string"), error.message)
        assertFalse(error.message.orEmpty().contains("duplicate key"), error.message)
    }

    @Test
    fun `rejects disabling a required feature`() = withTempConfig(
        """
        synthesis:
          feature_levels:
            annotation_only_sources: "disabled"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("required features cannot be disabled"), error.message)
        assertTrue(error.message.orEmpty().contains("annotation_only_sources"), error.message)
    }

    @Test
    fun `rejects non-map feature levels clearly`() = withTempConfig(
        """
        synthesis:
          feature_levels: "level1"
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("synthesis.feature_levels must be a map"), error.message)
    }

    @Test
    fun `rejects null feature levels clearly`() = withTempConfig(
        """
        synthesis:
          feature_levels:
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("synthesis.feature_levels must be a map"), error.message)
        assertTrue(error.message.orEmpty().contains("null"), error.message)
    }

    @Test
    fun `rejects block scalar feature levels clearly`() = withTempConfig(
        """
        synthesis:
          feature_levels: |
            level1
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("synthesis.feature_levels must be a map"), error.message)
        assertTrue(error.message.orEmpty().contains("scalar"), error.message)
    }

    @Test
    fun `rejects list feature levels clearly`() = withTempConfig(
        """
        synthesis:
          feature_levels: ["level1", "level2"]
        """
    ) { file ->
        val error = assertFailsWith<IllegalArgumentException> { ProjectConfig.load(file) }

        assertTrue(error.message.orEmpty().contains("synthesis.feature_levels must be a map"), error.message)
        assertTrue(error.message.orEmpty().contains("list"), error.message)
    }

    @Test
    fun `decodes disabling a restriction`() = withTempConfig(
        """
        synthesis:
          freedom_level: "level0"
          feature_levels:
            default_qualifier_must_be_root: "disabled"
        """
    ) { file ->
        val config = ProjectConfig.load(file)
        val policy = config.effectiveFreedomPolicy()

        assertFalse(policy.enabled("default_qualifier_must_be_root"))
        assertTrue(policy.enabled("annotation_only_sources"))
    }

    @Test
    fun `config snapshot retains feature levels`() = withTempConfig(
        """
        synthesis:
          freedom_level: "level2"
          feature_levels:
            ensures_qualifier: "level2"
        """
    ) { file ->
        val config = ProjectConfig.load(file)
        val snapshot = PipelineJson.compact.encodeToString(ProjectConfig.serializer(), config)
        val synthesis = PipelineJson.compact.parseToJsonElement(snapshot).jsonObject.getValue("synthesis").jsonObject

        assertEquals("level2", synthesis.getValue("freedom_level").toString().trim('"'))
        assertEquals(
            "level2",
            synthesis.getValue("feature_levels").jsonObject.getValue("ensures_qualifier").toString().trim('"')
        )
    }

    @Test
    fun `level3 config parses and gates the new capabilities`() = withTempConfig(
        """
        synthesis:
          freedom_level: "level3"
          feature_levels:
            polymorphic_qualifiers: "level3"
            external_boundary_astubs: "level3"
        """
    ) { file ->
        val config = ProjectConfig.load(file)
        assertEquals(FreedomLevel.LEVEL_3, config.synthesis.freedomLevel)
        val policy = config.effectiveFreedomPolicy()
        assertTrue(policy.enabled("polymorphic_qualifiers"))
        assertTrue(policy.enabled("external_boundary_astubs"))
        assertFalse(policy.enabled("certified_guard_templates"))
        assertEquals(
            EffectiveFreedomPolicy(
                FreedomLevel.LEVEL_3,
                mapOf(
                    "polymorphic_qualifiers" to FeatureLevel.LEVEL_3,
                    "external_boundary_astubs" to FeatureLevel.LEVEL_3
                )
            ).fingerprint(),
            policy.fingerprint()
        )
    }

    @Test
    fun `level4 config parses and enables certified guard templates`() = withTempConfig(
        """
        synthesis:
          freedom_level: "level4"
          feature_levels:
            certified_guard_templates: "level4"
        """
    ) { file ->
        val config = ProjectConfig.load(file)
        assertEquals(FreedomLevel.LEVEL_4, config.synthesis.freedomLevel)
        val policy = config.effectiveFreedomPolicy()
        assertTrue(policy.enabled("certified_guard_templates"))
        assertEquals("level4", policy.promptVariables().getValue("freedom_level"))
    }

    @Test
    fun `rejects unknown freedom level`() = withTempConfig(
        """
        synthesis:
          freedom_level: "level5"
        """
    ) { file ->
        assertFailsWith<Exception> { ProjectConfig.load(file) }
    }
}

private fun withTempConfig(yaml: String, block: (File) -> Unit) {
    val dir = Files.createTempDirectory("project-config-features").toFile()
    try {
        val file = dir.resolve("project.yaml")
        file.writeText(yaml.trimIndent())
        block(file)
    } finally {
        dir.deleteRecursively()
    }
}
