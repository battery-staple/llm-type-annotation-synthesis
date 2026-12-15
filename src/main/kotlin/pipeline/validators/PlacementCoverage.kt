package pipeline.validators

import com.github.javaparser.StaticJavaParser
import com.github.javaparser.ast.CompilationUnit
import com.github.javaparser.ast.Node
import com.github.javaparser.ast.body.ConstructorDeclaration
import com.github.javaparser.ast.body.MethodDeclaration
import com.github.javaparser.ast.body.Parameter
import com.github.javaparser.ast.body.TypeDeclaration
import com.github.javaparser.ast.expr.AnnotationExpr
import java.io.File
import kotlinx.serialization.Serializable

/**
 * A production member whose body the defect-fix commit modified.
 *
 * [typeName] is the nested type path (`Outer.Inner`); [memberName] is the
 * method or constructor name; [parameterCount] and [parameterTypes] identify
 * one overload. [oldStartLine] records the C-1 hunk for forensics and never
 * participates in equality checks.
 */
@Serializable
data class CoverageTarget(
    val filePath: String,
    val typeName: String,
    val memberName: String,
    val parameterCount: Int,
    val oldStartLine: Int = 0,
    val parameterTypes: List<String> = emptyList(),
) {
    /** Stable identity used to match a target across line shifts. */
    val key: String
        get() = buildString {
            append("$filePath:$typeName:$memberName:$parameterCount")
            if (parameterTypes.isNotEmpty()) append("(${parameterTypes.joinToString(",")})")
        }
    val display: String
        get() = if (parameterTypes.isEmpty()) {
            "$typeName.$memberName($parameterCount params) in $filePath"
        } else {
            "$typeName.$memberName(${parameterTypes.joinToString(", ")}) in $filePath"
        }
}

@Serializable
data class CoverageTargetsFile(
    val version: Int = CURRENT_VERSION,
    val targets: List<CoverageTarget> = emptyList(),
) {
    companion object {
        /**
         * Bumped when target derivation changes. The synthesis cache key
         * includes it, so a bundle produced before the coverage gate existed
         * or before targets carried parameter types cannot be restored into a
         * run that expects overload-accurate targets.
         */
        const val CURRENT_VERSION: Int = 2
    }
}

data class CoverageEvaluation(
    val targets: List<CoverageTarget>,
    val covered: List<CoverageTarget>,
    val uncovered: List<CoverageTarget>,
) {
    /** No targets means the gate is inapplicable; one covered target is enough. */
    val passed: Boolean get() = targets.isEmpty() || covered.isNotEmpty()
}

/**
 * Derives the defect-flow coverage targets from a production diff and checks
 * whether the annotation placement reached them.
 *
 * The gate exists because a placement can be internally consistent, checker-
 * driven, and still encode the wrong flow: cmsx-00b0d381 spent four repair
 * sessions on the grading-page API while the defect lived in the export
 * routine. Deriving targets from the diff is deterministic and cannot be
 * gamed by the agent; the targets are shown to application (which is not the
 * blind fixer) and never to repair.
 *
 * Only *modified* hunks count. Pure deletions and additions are excluded
 * because a placement that annotates the code the fix deletes (or a class the
 * fix introduces) has not touched the surviving defect flow. If a diff has no
 * modified method hunks, the gate is skipped rather than guessed.
 */
object PlacementCoverage {

    const val MAX_TARGETS: Int = 16

    /**
     * @param diff unified diff text (production paths only)
     * @param readParent returns the C-1 text for a repository-relative path,
     *        or null when the file did not exist at C-1 (pure addition).
     */
    fun deriveTargets(diff: String, readParent: (String) -> String?): List<CoverageTarget> {
        val targets = LinkedHashMap<String, CoverageTarget>()
        var file: String? = null
        var hunk: Hunk? = null

        fun flush() {
            val h = hunk ?: return
            hunk = null
            val path = file ?: return
            if (!path.endsWith(".java")) return
            if (h.oldCount <= 0 || h.addedLines == 0 || h.removedLines == 0) return
            if (targets.size >= MAX_TARGETS) return
            val source = readParent(path) ?: return
            val cu = runCatching { StaticJavaParser.parse(source) }.getOrNull() ?: return
            val end = h.oldStart + h.oldCount - 1
            membersInRange(cu, path, h.oldStart, end).forEach { target ->
                if (targets.size < MAX_TARGETS) targets.putIfAbsent(target.key, target)
            }
        }

        diff.lineSequence().forEach { line ->
            when {
                line.startsWith("diff --git ") -> {
                    flush()
                    file = null
                }
                line.startsWith("+++ ") -> {
                    flush()
                    val raw = line.removePrefix("+++ ").trim().substringBefore('\t')
                    file = if (raw == "/dev/null") null else raw.removePrefix("b/")
                }
                line.startsWith("@@") -> {
                    flush()
                    hunk = parseHunk(line)
                }
                else -> {
                    val current = hunk ?: return@forEach
                    when {
                        line.startsWith("+") && !line.startsWith("+++") -> hunk = current.copy(addedLines = current.addedLines + 1)
                        line.startsWith("-") && !line.startsWith("---") -> hunk = current.copy(removedLines = current.removedLines + 1)
                    }
                }
            }
        }
        flush()
        return targets.values.toList()
    }

    fun evaluate(
        worktree: File,
        changedPaths: List<String>,
        targets: List<CoverageTarget>,
        qualifierSimpleNames: Set<String>,
    ): CoverageEvaluation {
        if (targets.isEmpty() || qualifierSimpleNames.isEmpty()) {
            return CoverageEvaluation(targets, emptyList(), targets)
        }
        val changed = changedPaths.map { it.replace('\\', '/').removePrefix("./") }.toSet()
        val covered = mutableListOf<CoverageTarget>()
        for (target in targets) {
            if (target.filePath !in changed) continue
            val file = File(worktree, target.filePath)
            if (!file.isFile) continue
            val cu = runCatching { StaticJavaParser.parse(file) }.getOrNull() ?: continue
            // Comments are not qualifier placements, but JavaParser can attach
            // a leading comment to an annotation and include it in the
            // annotation's text. Strip comments before scanning so a comment
            // mentioning `SomeQualifier.class` cannot satisfy coverage.
            cu.allComments.forEach { it.remove() }
            cu.removeComment()
            val type = findType(cu, target.typeName) ?: continue
            val member = findMember(type, target) ?: continue
            if (hasQualifier(member, qualifierSimpleNames)) covered += target
        }
        val coveredKeys = covered.mapTo(mutableSetOf()) { it.key }
        return CoverageEvaluation(targets, covered, targets.filterNot { it.key in coveredKeys })
    }

    // --- diff parsing -------------------------------------------------------

    private data class Hunk(
        val oldStart: Int,
        val oldCount: Int,
        val addedLines: Int = 0,
        val removedLines: Int = 0,
    )

    private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")

    private fun parseHunk(line: String): Hunk? {
        val match = HUNK_HEADER.find(line) ?: return null
        val oldStart = match.groupValues[1].toIntOrNull() ?: return null
        val oldCount = match.groupValues[2].toIntOrNull() ?: 1
        return Hunk(oldStart, oldCount)
    }

    // --- AST lookup ---------------------------------------------------------

    private fun membersInRange(
        cu: CompilationUnit,
        filePath: String,
        start: Int,
        end: Int,
    ): List<CoverageTarget> {
        val out = LinkedHashMap<String, CoverageTarget>()

        fun add(owner: Node?, name: String, arity: Int, parameterTypes: List<String>) {
            val typeName = enclosingTypeName(owner) ?: return
            val target = CoverageTarget(filePath, typeName, name, arity, start, parameterTypes)
            out.putIfAbsent(target.key, target)
        }

        cu.findAll(MethodDeclaration::class.java).forEach { method ->
            val range = method.range.orElse(null) ?: return@forEach
            if (range.begin.line <= end && range.end.line >= start) {
                add(method, method.nameAsString, method.parameters.size, normalizedParameterTypes(method.parameters))
            }
        }
        cu.findAll(ConstructorDeclaration::class.java).forEach { ctor ->
            val range = ctor.range.orElse(null) ?: return@forEach
            if (range.begin.line <= end && range.end.line >= start) {
                add(ctor, ctor.nameAsString, ctor.parameters.size, normalizedParameterTypes(ctor.parameters))
            }
        }
        return out.values.toList()
    }

    private fun enclosingTypeName(node: Node?): String? {
        var current = node?.parentNode?.orElse(null)
        while (current != null) {
            if (current is TypeDeclaration<*>) return typePath(current)
            current = current.parentNode.orElse(null)
        }
        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun typePath(type: TypeDeclaration<*>): String {
        val parent = generateSequence(type.parentNode.orElse(null)) { it.parentNode.orElse(null) }
            .filterIsInstance<TypeDeclaration<*>>()
            .firstOrNull()
        return if (parent == null) type.nameAsString else typePath(parent as TypeDeclaration<*>) + "." + type.nameAsString
    }

    private fun findType(cu: CompilationUnit, path: String): TypeDeclaration<*>? =
        cu.findAll(TypeDeclaration::class.java).firstOrNull { typePath(it as TypeDeclaration<*>) == path }

    private fun findMember(
        type: TypeDeclaration<*>,
        target: CoverageTarget,
    ): Node? {
        val methods = type.members.filterIsInstance<MethodDeclaration>()
            .filter { it.nameAsString == target.memberName && it.parameters.size == target.parameterCount }
        val constructors = type.members.filterIsInstance<ConstructorDeclaration>()
            .filter { it.nameAsString == target.memberName && it.parameters.size == target.parameterCount }
        val candidates: List<Node> = methods + constructors
        if (target.parameterTypes.isEmpty()) return candidates.firstOrNull()
        return candidates.firstOrNull { node ->
            val parameters = when (node) {
                is MethodDeclaration -> node.parameters
                is ConstructorDeclaration -> node.parameters
                else -> emptyList()
            }
            normalizedParameterTypes(parameters) == target.parameterTypes
        }
    }

    /**
     * Erases type-use annotations and formatting whitespace so the C-1
     * signature still matches the annotated tree, while keeping generic
     * arguments and varargs distinguishable across overloads.
     */
    private fun normalizedParameterTypes(parameters: List<Parameter>): List<String> =
        parameters.map { parameter ->
            val type = parameter.type.clone()
            type.findAll(AnnotationExpr::class.java).forEach { it.remove() }
            val text = type.asString().replace(WHITESPACE, "")
            if (parameter.isVarArgs) "$text..." else text
        }

    private val WHITESPACE = Regex("\\s+")

    private fun hasQualifier(node: Node, qualifierSimpleNames: Set<String>): Boolean =
        node.findAll(AnnotationExpr::class.java).any { annotation ->
            val simple = annotation.nameAsString.substringAfterLast('.')
            simple in qualifierSimpleNames ||
                qualifierSimpleNames.any { qualifier -> annotation.toString().contains("$qualifier.class") }
        }
}
