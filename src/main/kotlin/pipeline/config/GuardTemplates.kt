package pipeline.config

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

@Serializable
enum class GuardTemplateKind { REGEX, RANGE, ENUM_MEMBERSHIP }

@Serializable
data class GuardTemplateSpec(
    val id: String,
    val kind: GuardTemplateKind,
    val signature: String,
    val body: String,
    val literalArguments: List<String>,
    val positiveFixture: String,
    val negativeFixture: String,
)

/**
 * Certified guard templates are harness-owned Java sources. An agent selects a
 * template id and literal arguments; the harness emits the source, so no
 * arbitrary helper body can enter the qualifier jar.
 */
object GuardTemplateCatalog {
    val templates: List<GuardTemplateSpec> = listOf(
        GuardTemplateSpec(
            id = "regex_matches",
            kind = GuardTemplateKind.REGEX,
            signature = "boolean matches(String pattern, String input)",
            body = "return input.matches(pattern);",
            literalArguments = listOf("pattern", "input"),
            positiveFixture = "matches(\"[a-z]+\", \"abc\")",
            negativeFixture = "matches(\"[a-z]+\", \"123\")",
        ),
        GuardTemplateSpec(
            id = "range_contains",
            kind = GuardTemplateKind.RANGE,
            signature = "boolean inRange(int value, int from, int to)",
            body = "return value >= from && value <= to;",
            literalArguments = listOf("value", "from", "to"),
            positiveFixture = "inRange(5, 0, 10)",
            negativeFixture = "inRange(11, 0, 10)",
        ),
        GuardTemplateSpec(
            id = "enum_membership",
            kind = GuardTemplateKind.ENUM_MEMBERSHIP,
            signature = "boolean isMember(String value, String... allowed)",
            body = "return java.util.Arrays.asList(allowed).contains(value);",
            literalArguments = listOf("value", "allowed"),
            positiveFixture = "isMember(\"ALPHA\", \"ALPHA\", \"BETA\")",
            negativeFixture = "isMember(\"GAMMA\", \"ALPHA\", \"BETA\")",
        ),
    )

    val byId: Map<String, GuardTemplateSpec> = templates.associateBy { it.id }

    fun digest(): String {
        val canonical = templates.sortedBy { it.id }.joinToString(";") { spec ->
            "${spec.id}|${spec.kind}|${spec.signature}|${spec.body}|${spec.literalArguments.joinToString(",")}"
        }
        val bytes = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Path, relative to `custom_quals_src/`, where the harness writes its generated helper. */
    const val GENERATED_SOURCE_PATH = "harness/generated/CertifiedGuards.java"

    /**
     * Emits the one admissible helper source. The header records the selected
     * template and its literal arguments so a validator can re-emit the expected
     * bytes from the source itself and compare them exactly.
     */
    fun emitJava(templateId: String, literalArguments: List<String>): String {
        val spec = byId[templateId]
            ?: throw IllegalArgumentException(
                "unknown guard template '$templateId'; valid ids: ${byId.keys.sorted().joinToString(", ")}"
            )
        require(literalArguments.isNotEmpty()) { "guard template '$templateId' requires literal arguments" }
        require(literalArguments.all(::isJavaLiteral)) {
            "guard template arguments must be Java literals (strings or numbers), got: $literalArguments"
        }
        return buildString {
            append("package demo.guards;\n")
            append("import org.checkerframework.dataflow.qual.Pure;\n")
            append("import org.checkerframework.dataflow.qual.SideEffectFree;\n")
            append("// harness-owned; generated from a certified template\n")
            append("// certified-template: $templateId\n")
            append("// literal-arguments: ${literalArgumentsJson(literalArguments)}\n")
            append("public final class CertifiedGuards {\n")
            append("  @Pure @SideEffectFree\n")
            append("  public static ${spec.signature} {\n")
            append("    ${spec.body}\n")
            append("  }\n")
            append("}\n")
        }
    }

    /** SHA-256 of the exact emitted source, recorded as `certified_helpers_digest`. */
    fun sourceDigest(source: String): String = hex(MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8)))

    private fun literalArgumentsJson(args: List<String>): String =
        JsonArray(args.map(::JsonPrimitive)).toString()

    /** Reads the template id and literal arguments back from a harness-emitted source. */
    fun decodeEmittedSource(source: String): EmittedGuard? {
        val templateId = Regex("""^// certified-template: (.*)$""", RegexOption.MULTILINE)
            .find(source)?.groupValues?.get(1)?.trim() ?: return null
        val argsText = Regex("""^// literal-arguments: (.*)$""", RegexOption.MULTILINE)
            .find(source)?.groupValues?.get(1)?.trim() ?: return null
        val arguments = runCatching {
            pipeline.util.PipelineJson.json.parseToJsonElement(argsText)
        }.getOrNull() as? JsonArray ?: return null
        val literalArguments = arguments.mapNotNull { (it as? JsonPrimitive)?.content }
        if (literalArguments.size != arguments.size) return null
        return EmittedGuard(templateId, literalArguments)
    }

    data class EmittedGuard(val templateId: String, val literalArguments: List<String>)

    /** True when [source] is byte-identical to the harness emission it claims to be. */
    fun isHarnessEmitted(source: String): Boolean {
        val decoded = decodeEmittedSource(source) ?: return false
        return runCatching { emitJava(decoded.templateId, decoded.literalArguments) }.getOrNull() == source
    }

    fun isJavaLiteral(value: String): Boolean {
        val v = value.trim()
        return (v.length >= 2 && v.first() == '"' && v.last() == '"') ||
            v.toIntOrNull() != null || v.toLongOrNull() != null
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
