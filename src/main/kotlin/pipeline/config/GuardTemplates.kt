package pipeline.config

import kotlinx.serialization.Serializable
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
            append("public final class CertifiedGuards {\n")
            append("  @Pure @SideEffectFree\n")
            append("  public static ${spec.signature} {\n")
            append("    ${spec.body}\n")
            append("  }\n")
            append("}\n")
        }
    }

    internal fun isJavaLiteral(value: String): Boolean {
        val v = value.trim()
        return (v.length >= 2 && v.first() == '"' && v.last() == '"') ||
            v.toIntOrNull() != null || v.toLongOrNull() != null
    }
}
