package pipeline.stages

import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.GuardTemplateCatalog
import pipeline.util.PipelineJson

/**
 * Declarative selection of a harness-owned guard helper. The agent never writes
 * helper source: it only names a registered template and supplies Java literals,
 * and the harness emits the corresponding `CertifiedGuards.java`.
 */
@Serializable
data class GuardSelection(
    @SerialName("templateId") val templateId: String,
    @SerialName("literalArguments") val literalArguments: List<String> = emptyList(),
)

/** At most one guard may be selected per run. */
data class GuardDecision(val guards: List<GuardSelection> = emptyList()) {
    companion object {
        const val FILE_NAME = "guard-decision.json"
    }

    val guard: GuardSelection? get() = guards.singleOrNull()
}

object GuardDecisionParser {
    /** Parses without policy gating; a missing file means no generated helper. */
    fun parse(file: File): GuardDecision? {
        if (!file.isFile) return null
        return try {
            parseElement(PipelineJson.json.parseToJsonElement(file.readText()))
        } catch (error: Exception) {
            throw IllegalArgumentException("${GuardDecision.FILE_NAME} parse error: ${error.message}", error)
        }
    }

    /** When the feature is disabled the decision file is ignored entirely. */
    fun parse(file: File, policy: EffectiveFreedomPolicy): GuardDecision? =
        if (policy.enabled("certified_guard_templates")) parse(file) else null

    fun parseText(text: String): GuardDecision =
        parseElement(PipelineJson.json.parseToJsonElement(text))

    private fun parseElement(element: JsonElement): GuardDecision {
        if (element !is JsonObject) {
            throw IllegalArgumentException("${GuardDecision.FILE_NAME} must be a JSON object")
        }
        val rawGuards = when {
            "guards" in element -> element.getValue("guards")
            "guard" in element -> JsonArray(listOf(element.getValue("guard")))
            "templateId" in element || "template_id" in element -> JsonArray(listOf(element))
            else -> throw IllegalArgumentException(
                "${GuardDecision.FILE_NAME} must declare templateId and literalArguments (or a guards array)"
            )
        }
        if (rawGuards !is JsonArray) {
            throw IllegalArgumentException("${GuardDecision.FILE_NAME}: 'guards' must be an array")
        }
        return GuardDecision(rawGuards.map { parseSelection(it) })
    }

    private fun parseSelection(element: JsonElement): GuardSelection {
        if (element !is JsonObject) {
            throw IllegalArgumentException("${GuardDecision.FILE_NAME}: each guard must be an object")
        }
        val templateId = element.stringField("templateId", "template_id")
            ?: throw IllegalArgumentException("${GuardDecision.FILE_NAME}: guard is missing templateId")
        val rawArguments = element["literalArguments"] ?: element["literal_arguments"]
        val arguments = when (rawArguments) {
            null -> emptyList()
            is JsonArray -> rawArguments.map { arg ->
                (arg as? JsonPrimitive)?.content
                    ?: throw IllegalArgumentException(
                        "${GuardDecision.FILE_NAME}: literalArguments must contain JSON strings"
                    )
            }
            else -> throw IllegalArgumentException("${GuardDecision.FILE_NAME}: literalArguments must be an array")
        }
        return GuardSelection(templateId, arguments)
    }

    private fun JsonObject.stringField(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
        (this[name] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
    }
}

object GuardDecisionValidator {
    fun validate(decision: GuardDecision): List<String> {
        val problems = mutableListOf<String>()
        if (decision.guards.size > 1) {
            problems += "${GuardDecision.FILE_NAME} declares ${decision.guards.size} guards; at most one is allowed"
        }
        decision.guards.forEach { guard ->
            if (guard.templateId !in GuardTemplateCatalog.byId) {
                problems += "unknown guard template '${guard.templateId}'; valid ids: " +
                    GuardTemplateCatalog.byId.keys.sorted().joinToString(", ")
            }
            if (guard.literalArguments.isEmpty()) {
                problems += "guard template '${guard.templateId}' requires literal arguments"
            }
            val nonLiterals = guard.literalArguments.filterNot(GuardTemplateCatalog::isJavaLiteral)
            if (nonLiterals.isNotEmpty()) {
                problems += "${GuardDecision.FILE_NAME}: guard arguments must be Java literals; got: " +
                    nonLiterals.joinToString(", ")
            }
        }
        return problems
    }
}
