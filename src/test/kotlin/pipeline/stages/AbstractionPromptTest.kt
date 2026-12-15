package pipeline.stages

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AbstractionPromptTest {
    private val template = PromptTemplates.load("synthesis_abstract.md")

    @Test
    fun `abstractor prompt carries no benchmark identity or commit metadata`() {
        val prompt = PromptTemplates.renderStrict(
            template,
            mapOf(
                "benchmark_id" to "CANARY_BENCHMARK",
                "commit_hash" to "CANARY_COMMIT",
                "parent_hash" to "CANARY_PARENT",
                "description" to "CANARY_DESCRIPTION",
                "commit_diff" to "diff --git a/Example.java b/Example.java",
            ),
        )

        listOf("Benchmark:", "Fixed commit:", "Description:").forEach { label ->
            assertFalse(label in prompt, "abstractor prompt leaked '$label':\n$prompt")
        }
        listOf("CANARY_BENCHMARK", "CANARY_COMMIT", "CANARY_PARENT", "CANARY_DESCRIPTION").forEach { canary ->
            assertFalse(canary in prompt, "abstractor prompt leaked '$canary':\n$prompt")
        }
        listOf("benchmark_id", "commit_hash", "parent_hash", "description").forEach { key ->
            assertFalse("{{$key}}" in template, "abstractor template still renders {{$key}}")
        }
        assertTrue("diff --git a/Example.java b/Example.java" in prompt, prompt)
        assertFalse("{{" in prompt || "}}" in prompt, prompt)
    }
}
