package pipeline.validators

import com.github.javaparser.ParserConfiguration
import com.github.javaparser.StaticJavaParser
import com.github.javaparser.ast.CompilationUnit
import com.github.javaparser.ast.ImportDeclaration
import com.github.javaparser.ast.Modifier
import com.github.javaparser.ast.Node
import com.github.javaparser.ast.NodeList
import com.github.javaparser.ast.body.AnnotationDeclaration
import com.github.javaparser.ast.body.CallableDeclaration
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration
import com.github.javaparser.ast.body.CompactConstructorDeclaration
import com.github.javaparser.ast.body.ConstructorDeclaration
import com.github.javaparser.ast.body.FieldDeclaration
import com.github.javaparser.ast.body.InitializerDeclaration
import com.github.javaparser.ast.body.MethodDeclaration
import com.github.javaparser.ast.body.TypeDeclaration
import com.github.javaparser.ast.expr.AnnotationExpr
import com.github.javaparser.ast.expr.ArrayInitializerExpr
import com.github.javaparser.ast.expr.CastExpr
import com.github.javaparser.ast.expr.ClassExpr
import com.github.javaparser.ast.expr.EnclosedExpr
import com.github.javaparser.ast.expr.Expression
import com.github.javaparser.ast.expr.IntegerLiteralExpr
import com.github.javaparser.ast.expr.LiteralExpr
import com.github.javaparser.ast.expr.LongLiteralExpr
import com.github.javaparser.ast.expr.MethodCallExpr
import com.github.javaparser.ast.expr.NameExpr
import com.github.javaparser.ast.expr.NormalAnnotationExpr
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr
import com.github.javaparser.ast.expr.StringLiteralExpr
import com.github.javaparser.ast.expr.UnaryExpr
import com.github.javaparser.ast.stmt.BlockStmt
import com.github.javaparser.ast.stmt.ExpressionStmt
import com.github.javaparser.ast.type.ClassOrInterfaceType
import com.github.javaparser.ast.type.Type
import com.github.javaparser.ast.type.TypeParameter
import com.github.javaparser.ast.type.VarType
import java.io.File
import pipeline.cas.ChangedPath
import pipeline.config.EffectiveFreedomPolicy
import pipeline.config.FeatureCatalog
import pipeline.config.GuardTemplateCatalog
import pipeline.stages.AnnotationScanner
import pipeline.stages.BuiltinCheckerCatalog
import pipeline.stages.CheckerCategory
import pipeline.stages.FreedomLevel
import pipeline.stages.GuardrailViolationCategory
import pipeline.stages.QualifierDiscovery
import pipeline.stages.ScannedPlacement
import pipeline.stages.SynthesizedLattice
import pipeline.util.Git

data class AstViolation(
    override val category: GuardrailViolationCategory,
    override val filePath: String?,
    val line: Int?,
    override val message: String
) : GuardrailViolationView

data class AstAuditResult(
    val valid: Boolean,
    val violations: List<AstViolation>,
    val placements: List<ScannedPlacement>,
    val details: String = ""
)

/**
 * Shape of the single executable addition admitted at level 4. The helper source
 * itself is harness-emitted; application code may contain at most one call whose
 * scope is `CertifiedGuards`, whose method name is registered in the catalog, and
 * whose arguments are plain Java string/numeric literals. Shared with the repair
 * guard so a certified call frozen in the annotated baseline cannot be rewritten.
 */
internal object CertifiedGuardSyntax {
    const val HELPER_CLASS = "CertifiedGuards"
    const val HELPER_PACKAGE = "demo.guards"
    val allowedImport: String = "$HELPER_PACKAGE.$HELPER_CLASS"

    /** Method names come from catalog signatures, never from a hard-coded list. */
    val methodNames: Set<String> = GuardTemplateCatalog.templates.map { spec ->
        spec.signature.substringBefore('(').trim().substringAfterLast(' ')
    }.toSet()

    fun isGuardScope(call: MethodCallExpr): Boolean {
        val scope = call.scope.orElse(null) ?: return false
        val written = scope.toString().replace(Regex("\\s+"), "")
        return written == HELPER_CLASS || written == allowedImport
    }

    private fun isLiteralArgument(expr: Expression): Boolean = when (expr) {
        is StringLiteralExpr, is IntegerLiteralExpr, is LongLiteralExpr -> true
        else -> false
    }

    fun literalArguments(call: MethodCallExpr): List<String>? {
        val args = call.arguments
        if (args.isEmpty() || args.any { !isLiteralArgument(it) }) return null
        return args.map { it.toString() }
    }

    fun isAllowedCall(call: MethodCallExpr): Boolean =
        isGuardScope(call) && call.nameAsString in methodNames && literalArguments(call) != null

    fun key(callable: CallableDeclaration<*>): String {
        val params = callable.parameters.joinToString(",") {
            it.type.asString().replace(Regex("\\s+"), "")
        }
        return callable.nameAsString + "(" + params + ")"
    }

    /** Key of the enclosing executable, or null for initializers/top-level expressions. */
    fun enclosingCallableKey(node: Node): String? {
        var current: Node? = node.parentNode.orElse(null)
        while (current != null) {
            if (current is CallableDeclaration<*>) return key(current)
            if (current is InitializerDeclaration) return null
            current = current.parentNode.orElse(null)
        }
        return null
    }
}

/**
 * Application-stage AST gate: only type annotations, policy-enabled declaration
 * contracts and their imports may change. Strips validated annotations and all
 * imports from both ASTs, then requires the normalized trees to be identical.
 *
 * The framework-annotation allowlist is derived from [FeatureCatalog] name hints
 * filtered by the effective freedom policy; there is no blanket
 * `org.checkerframework.*` allowance. A disabled contract or dependent
 * qualifier cannot be smuggled in by its fully qualified name.
 */
object AstGuard {

    private val suppressionNames = setOf("SuppressWarnings", "AssumeAssertion")
    private val contractNames: Set<String> = FeatureCatalog.inGroup(FeatureCatalog.CONTRACT_GROUP)
        .flatMap { it.nameHints }.toSet()
    private val executableContractExpression = Regex("[A-Za-z_$][A-Za-z0-9_$.]*\\s*\\(|\\bnew\\s|\\blambda\\s")

    private val packageInfoAllowedFqns = setOf(
        "org.checkerframework.framework.qual.DefaultQualifier",
        "org.checkerframework.framework.qual.DefaultQualifierInHierarchy",
        "org.checkerframework.framework.qual.QualifierDefaults"
    )
    private val packageInfoAllowedSimple = setOf(
        "DefaultQualifier", "DefaultQualifierInHierarchy", "QualifierDefaults"
    )

    /**
     * Fail-closed default for callers that do not pass a policy: only the
     * baseline (L0) features are available. Elevated contract and dependent
     * features must never be granted merely because a caller omitted the
     * argument; production callers pass the project's effective policy.
     */
    private val restrictivePolicy = EffectiveFreedomPolicy(FreedomLevel.LEVEL_0, emptyMap())

    private fun ensureLanguageLevel() {
        runCatching {
            StaticJavaParser.getParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
        }
    }

    fun validate(
        worktree: File,
        changedPaths: List<ChangedPath>,
        lattice: SynthesizedLattice,
        allowPackageInfoAddition: Boolean = true,
        policy: EffectiveFreedomPolicy = restrictivePolicy,
        restrictImports: Boolean = false,
    ): AstAuditResult {
        ensureLanguageLevel()
        val effectivePolicy = policy
        val violations = mutableListOf<AstViolation>()
        val builtinQualifiers = if (lattice.checkerCategory == CheckerCategory.BUILTIN_CHECKER) {
            BuiltinCheckerCatalog.get(lattice.processor)?.qualifierNames.orEmpty()
        } else {
            emptyList()
        }
        val visibleBuiltins = BuiltinCheckerCatalog.visibleQualifierNames(builtinQualifiers, effectivePolicy)
        // Framework annotations are allowed only when their feature is enabled.
        val frameworkNames = FeatureCatalog.features
            .filter { it.nameHints.isNotEmpty() && effectivePolicy.enabled(it.id) }
            .flatMap { it.nameHints }
            .toSet()
        val guardsEnabled = effectivePolicy.enabled("certified_guard_templates")
        val guardCalls = mutableListOf<Pair<String, MethodCallExpr>>()
        // Bottom qualifiers are uninhabited, and contract conflicts can only be
        // judged against a discovered lattice. Discovery is small and
        // lattice-scoped; compute it once per audit.
        val contractLattice = contractLatticeInfo(lattice)

        // Allowlisting is strictly by resolved fully-qualified name. Simple names
        // are used only for telemetry, never for deciding whether an annotation
        // may be added or stripped.
        val allowedNames = (lattice.qualifierClassNames.map { it.value } + visibleBuiltins + frameworkNames).toSet()
        val allowedSimple = allowedNames.map { it.substringAfterLast('.') }.toSet()
        val qualifierPackages = allowedNames.map { it.substringBeforeLast('.') }
            .filter { it.isNotBlank() }.toSet()

        for (cp in changedPaths) {
            val relPath = cp.path.replace('\\', '/')
            val file = File(worktree, cp.path)

            if (FilesystemGuard.isPackageInfo(relPath)) {
                if (cp.isAddition && !allowPackageInfoAddition) {
                    violations += AstViolation(
                        GuardrailViolationCategory.PACKAGE_INFO_CHANGE, relPath, null,
                        "New package-info.java is not permitted in this stage: $relPath"
                    )
                    continue
                }
                if (cp.isDeletion) {
                    violations += AstViolation(
                        GuardrailViolationCategory.PACKAGE_INFO_CHANGE, relPath, null,
                        "package-info.java may not be deleted: $relPath"
                    )
                    continue
                }
                if (!file.isFile) {
                    violations += AstViolation(
                        GuardrailViolationCategory.PACKAGE_INFO_CHANGE, relPath, null,
                        "package-info.java is missing from the worktree: $relPath"
                    )
                    continue
                }
                validatePackageInfo(file.readText()).forEach { problem ->
                    violations += AstViolation(
                        GuardrailViolationCategory.PACKAGE_INFO_CHANGE, relPath, null, problem
                    )
                }
                continue
            }

            if (cp.isDeletion) {
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, null,
                    "File deletion is not a type-annotation edit: $relPath"
                )
                continue
            }
            if (!file.isFile) {
                violations += AstViolation(
                    GuardrailViolationCategory.FILE_ADDITION, relPath, null,
                    "New source file is not permitted (only package-info.java may be added): $relPath"
                )
                continue
            }

            val modifiedText = file.readText()
            val modified: CompilationUnit = try {
                StaticJavaParser.parse(modifiedText).also(::stripComments)
            } catch (e: Exception) {
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, null,
                    "Modified file does not parse: ${e.message?.take(300)}"
                )
                continue
            }

            val originalText = readOriginal(worktree, relPath)
            if (originalText == null) {
                violations += AstViolation(
                    GuardrailViolationCategory.FILE_ADDITION, relPath, null,
                    "No HEAD baseline for modified file (untracked addition): $relPath"
                )
                continue
            }
            val original: CompilationUnit = try {
                StaticJavaParser.parse(originalText).also(::stripComments)
            } catch (e: Exception) {
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, null,
                    "Baseline file does not parse: ${e.message?.take(300)}"
                )
                continue
            }

            if (restrictImports) {
                checkAddedImports(original, modified, qualifierPackages, relPath, violations, guardsEnabled)
            }
            checkAddedAnnotations(original, modified, allowedNames, relPath, violations)
            checkAddedCastAnnotations(original, modified, relPath, violations)
            checkContractPositions(modified, allowedNames, relPath, violations)
            checkContractSemantics(modified, allowedNames, contractLattice, relPath, violations)
            if (guardsEnabled) {
                checkCertifiedGuardEdits(original, modified, relPath, violations, guardCalls)
            }

            val strippedOriginal = stripForComparison(original, allowedNames, guardsEnabled)
            val strippedModified = stripForComparison(modified, allowedNames, guardsEnabled)
            alignVarExpansions(strippedOriginal, strippedModified)
            if (normalize(strippedOriginal.toString()) != normalize(strippedModified.toString())) {
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, null,
                    "Non-annotation executable change detected after stripping qualifier " +
                        "annotations and imports: $relPath"
                )
            }
        }

        if (guardCalls.size > 1) {
            violations += AstViolation(
                GuardrailViolationCategory.EXECUTABLE_EDIT, guardCalls.first().first, null,
                "At most one CertifiedGuards call is allowed in an application change " +
                    "(found ${guardCalls.size})"
            )
        }

        val placements = runCatching {
            val changedSet = changedPaths.map { it.path.replace('\\', '/') }.toSet()
            AnnotationScanner.scan(worktree, allowedSimple)
                .filter { it.filePath in changedSet }
        }.getOrDefault(emptyList())

        val details = buildString {
            append("checked ${changedPaths.size} file(s), ")
            append("${violations.size} violation(s), ")
            append("${placements.size} qualifier placement(s) in changed files")
        }
        return AstAuditResult(violations.isEmpty(), violations, placements, details)
    }

    /**
     * Validates a package-info.java body. Returns problems; empty means valid.
     * Only the package declaration, imports, and the explicit Checker
     * Framework defaulting annotations are allowed.
     */
    fun validatePackageInfo(text: String): List<String> {
        ensureLanguageLevel()
        val problems = mutableListOf<String>()
        val cu: CompilationUnit = try {
            StaticJavaParser.parse(text)
        } catch (e: Exception) {
            return listOf("package-info.java does not parse: ${e.message?.take(300)}")
        }

        if (!cu.packageDeclaration.isPresent) {
            problems += "package-info.java must declare a package"
        }
        if (cu.types.isNotEmpty()) {
            problems += "package-info.java must not declare types " +
                "(found: ${cu.types.joinToString { it.nameAsString }}); " +
                "no fields, methods, initializers, or nested types are allowed"
        }

        val imports = cu.imports.map { it.name.asString() }
        imports.filterNot { it.startsWith("org.checkerframework.") }.forEach { name ->
            problems += "package-info.java imports only org.checkerframework.* (found: $name)"
        }

        val annotations = cu.packageDeclaration.map { it.annotations }.orElse(null)
        if (annotations == null) {
            problems += "package-info.java annotations could not be read"
        } else {
            annotations.forEach { annotation ->
                val name = annotation.nameAsString
                val simple = name.substringAfterLast('.')
                val allowed = when {
                    '.' in name -> name in packageInfoAllowedFqns
                    else -> simple in packageInfoAllowedSimple &&
                        imports.any { imp -> imp.startsWith("org.checkerframework.") && imp.endsWith(".$simple") }
                }
                if (!allowed) {
                    problems += "package-info.java allows only DefaultQualifier, " +
                        "DefaultQualifierInHierarchy, or QualifierDefaults from " +
                        "org.checkerframework.framework.qual (found: $name)"
                }
            }
        }
        return problems
    }

    // --- internal helpers ---

    /**
     * Comments are not executable, and JavaParser binds a leading line comment
     * to whichever node starts at the next token. Adding an allowlisted
     * annotation can therefore attach an existing comment to that annotation;
     * removing the annotation later in [stripForComparison] would drop or
     * relocate the comment and make an annotation-only edit look structural.
     * Strip comments before every check so their placement cannot affect
     * annotation matching or the final tree comparison.
     */
    private fun stripComments(cu: CompilationUnit) {
        cu.allComments.forEach { it.remove() }
        cu.removeComment()
    }

    private fun readOriginal(worktree: File, relPath: String): String? {
        val result = Git.run(worktree, "show", "HEAD:$relPath")
        if (result.exitCode != 0) return null
        return result.stdout
    }

    private fun checkAddedImports(
        original: CompilationUnit,
        modified: CompilationUnit,
        qualifierPackages: Set<String>,
        relPath: String,
        violations: MutableList<AstViolation>,
        guardsEnabled: Boolean = false,
    ) {
        val originalImports = original.imports.map { importKey(it) }.toSet()
        modified.imports.forEach { import ->
            if (importKey(import) in originalImports) return@forEach
            val name = import.name.asString()
            val allowed = name.startsWith("org.checkerframework.") ||
                qualifierPackages.any { pkg -> name == pkg || name.startsWith("$pkg.") } ||
                (guardsEnabled && name == CertifiedGuardSyntax.allowedImport)
            if (!allowed) {
                val line = import.range.map { it.begin.line }.orElse(null)
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, line,
                    "Unauthorized import '$name' (only lattice qualifier packages and " +
                        "org.checkerframework.* are allowed)"
                )
            }
        }
    }

    private fun importKey(import: ImportDeclaration): String =
        (if (import.isStatic) "static:" else "") + import.nameAsString +
            (if (import.isAsterisk) ".*" else "")

    private fun checkAddedAnnotations(
        original: CompilationUnit,
        modified: CompilationUnit,
        allowedNames: Set<String>,
        relPath: String,
        violations: MutableList<AstViolation>
    ) {
        val remaining = original.findAll(AnnotationExpr::class.java)
            .groupingBy { normalize(it.toString()) }.eachCount().toMutableMap()
        val added = mutableListOf<AnnotationExpr>()
        modified.findAll(AnnotationExpr::class.java).forEach { annotation ->
            val key = normalize(annotation.toString())
            val count = remaining.getOrDefault(key, 0)
            if (count > 0) remaining[key] = count - 1 else added += annotation
        }

        added.forEach { annotation ->
            val rawName = annotation.nameAsString
            val name = resolveAnnotationName(annotation, modified, allowedNames)
            if (name !in allowedNames) {
                val line = annotation.range.map { it.begin.line }.orElse(null)
                val category = if (rawName.substringAfterLast('.') in suppressionNames) {
                    GuardrailViolationCategory.SUPPRESSION
                } else {
                    val parent = annotation.parentNode.orElse(null)
                    if (parent != null && parent !is Type) {
                        // Declaration-position annotations alter signatures, not types.
                        GuardrailViolationCategory.SIGNATURE_TAMPERING
                    } else {
                        GuardrailViolationCategory.EXECUTABLE_EDIT
                    }
                }
                violations += AstViolation(
                    category, relPath, line,
                    "Added annotation '$rawName' resolves to '$name', which is not enabled " +
                        "by the effective freedom policy " +
                        "(parent: ${annotation.parentNode.map { it.javaClass.simpleName }.orElse("unknown")})"
                )
                return@forEach
            }
            checkArgumentShapes(annotation, name, relPath, violations)
        }
    }

    /**
     * Application annotates declarations, never cast types. An annotation
     * added anywhere inside a cast's type (including nested type arguments)
     * asserts the expression's qualifier without the checker verifying the
     * operand, so it is a bypass rather than a placement. Only additions
     * relative to the baseline are flagged: an annotated cast already present
     * in C-1 and left unchanged is not the agent's edit.
     */
    private fun checkAddedCastAnnotations(
        original: CompilationUnit,
        modified: CompilationUnit,
        relPath: String,
        violations: MutableList<AstViolation>
    ) {
        fun castTypeAnnotations(cu: CompilationUnit): List<AnnotationExpr> =
            cu.findAll(CastExpr::class.java)
                .flatMap { cast -> cast.type.findAll(AnnotationExpr::class.java) }
        val remaining = castTypeAnnotations(original)
            .groupingBy { normalize(it.toString()) }.eachCount().toMutableMap()
        castTypeAnnotations(modified).forEach { annotation ->
            val key = normalize(annotation.toString())
            val count = remaining.getOrDefault(key, 0)
            if (count > 0) {
                remaining[key] = count - 1
            } else {
                violations += AstViolation(
                    GuardrailViolationCategory.CAST, relPath,
                    annotation.range.map { it.begin.line }.orElse(null),
                    "Added annotation '${annotation.nameAsString}' on a cast type is not " +
                        "permitted in application: annotate the declaration, not a cast"
                )
            }
        }
    }

    /**
     * Resolves an annotation spelling to a fully-qualified class name using the
     * compilation unit's imports. A bare simple name without a matching import
     * stays unresolved and is therefore never allowlisted; a qualified spelling
     * must be an exact allowlisted FQCN. This prevents a disallowed annotation
     * from passing merely because its simple name matches an enabled qualifier.
     */
    private fun resolveAnnotationName(
        annotation: AnnotationExpr,
        cu: CompilationUnit,
        allowedNames: Set<String>,
    ): String {
        val written = annotation.nameAsString.replace(Regex("\\s+"), "")
        if ('.' in written) return written

        cu.imports.firstOrNull { imp ->
            !imp.isAsterisk && !imp.isStatic && imp.nameAsString.substringAfterLast('.') == written
        }?.let { return it.nameAsString }

        cu.imports.filter { it.isAsterisk && !it.isStatic }
            .map { it.nameAsString }
            .firstOrNull { pkg -> "$pkg.$written" in allowedNames }
            ?.let { pkg -> return "$pkg.$written" }

        // An import-free simple name can only resolve from the same package.
        val samePackage = cu.packageDeclaration.map { it.nameAsString }.orElse(null)
        if (samePackage != null && "$samePackage.$written" in allowedNames) {
            return "$samePackage.$written"
        }
        return written
    }

    /**
     * Contract annotations are declaration annotations on methods and
     * constructors only. Placing one on a field, parameter, type use or class
     * changes semantics beyond a bound, so every occurrence is position-checked
     * (including annotations merely moved from one position to another).
     */
    private fun checkContractPositions(
        modified: CompilationUnit,
        allowedNames: Set<String>,
        relPath: String,
        violations: MutableList<AstViolation>
    ) {
        modified.findAll(AnnotationExpr::class.java).forEach { annotation ->
            val name = resolveAnnotationName(annotation, modified, allowedNames)
            if (name !in contractNames) return@forEach
            val parent = annotation.parentNode.orElse(null)
            if (parent is MethodDeclaration || parent is ConstructorDeclaration ||
                parent is CompactConstructorDeclaration
            ) return@forEach
            violations += AstViolation(
                GuardrailViolationCategory.SIGNATURE_TAMPERING,
                relPath,
                annotation.range.map { it.begin.line }.orElse(null),
                "Contract annotation '$name' must be declared on a method or constructor; " +
                    "found on ${parent?.javaClass?.simpleName ?: "unknown"}"
            )
        }
    }

    /**
     * Minimal semantic lint for contract annotations. The Checker Framework
     * already validates flow-expression grammar, parameter indices and names,
     * result types and field resolution, so only one property is checked here:
     * a single declaration may not carry contradictory contracts for one target.
     *
     * Contradiction is judged against the discovered hierarchy: requiring both
     * a qualifier and one of its ancestors is redundant but consistent, so only
     * an incomparable pair is a conflict. With no custom hierarchy (for example
     * a built-in checker), the check does not run because the lattice is unknown.
     *
     * A contract may name the lattice bottom. In a lattice with a single child,
     * that child is the bottom and the only refined qualifier, so rejecting it
     * made every contract the synthesized design called for inadmissible.
     */
    private fun checkContractSemantics(
        modified: CompilationUnit,
        allowedNames: Set<String>,
        contractLattice: ContractLatticeInfo,
        relPath: String,
        violations: MutableList<AstViolation>
    ) {
        val contracts = mutableListOf<ContractRecord>()
        modified.findAll(AnnotationExpr::class.java).forEach { annotation ->
            val resolved = resolveAnnotationName(annotation, modified, allowedNames)
            if (resolved !in contractNames) return@forEach
            val kind = resolved.substringAfterLast('.')
            val members = normalAnnotationMembers(annotation)
            val expression = stringMember(members["expression"])
            val qualifier = qualifierSimpleName(members["qualifier"])
            val line = annotation.range.map { it.begin.line }.orElse(null)

            val owner = enclosingCallable(annotation)
            if (owner != null && expression != null && qualifier != null) {
                contracts += ContractRecord(
                    owner = CertifiedGuardSyntax.key(owner),
                    kind = kind,
                    expression = expression,
                    qualifier = qualifier,
                    result = members["result"]?.toString(),
                    line = line
                )
            }
        }

        // No discovered hierarchy means no basis for a contradiction. Built-in
        // lattices keep their qualifier relations in compiled sources, so this
        // lint must stay silent rather than guess.
        if (contractLattice.ancestors.isEmpty()) return

        // Group once per declaration so the same contradiction is reported a
        // single time rather than once per participating annotation.
        contracts.groupBy { record ->
            buildList {
                add(record.owner)
                add(record.kind)
                add(record.expression)
                if (record.kind == "EnsuresQualifierIf") add(record.result ?: "")
            }
        }.forEach { (key, group) ->
            val qualifiers = group.map { it.qualifier }.distinct()
            if (qualifiers.size <= 1) return@forEach
            if (!hasIncomparablePair(qualifiers, contractLattice.ancestors)) return@forEach
            val resultSuffix =
                if (key[1] == "EnsuresQualifierIf") " (result=${key[3]})" else ""
            violations += AstViolation(
                GuardrailViolationCategory.SIGNATURE_TAMPERING, relPath, group.first().line,
                "Conflicting contracts for expression '${key[2]}'$resultSuffix: " +
                    qualifiers.joinToString(" vs ") { "@$it" }
            )
        }
    }

    private data class ContractRecord(
        val owner: String,
        val kind: String,
        val expression: String,
        val qualifier: String,
        val result: String?,
        val line: Int?
    )

    /** Discovered contract-relevant lattice facts; empty for built-ins. */
    private data class ContractLatticeInfo(
        /** Simple name to every transitive ancestor simple name. */
        val ancestors: Map<String, Set<String>>
    )

    private fun contractLatticeInfo(lattice: SynthesizedLattice): ContractLatticeInfo {
        val discovered = runCatching {
            QualifierDiscovery.discover(lattice.customQualsSrcDir)
        }.getOrDefault(emptyList())
        if (discovered.isEmpty()) return ContractLatticeInfo(emptyMap())
        return ContractLatticeInfo(
            ancestors = qualifierAncestors(
                discovered.associate {
                    it.simpleName to it.subtypesOf.map { parent -> parent.substringAfterLast('.') }.toSet()
                }
            )
        )
    }

    /** Transitive ancestor closure over direct `subtypesOf` edges. */
    private fun qualifierAncestors(
        directParents: Map<String, Set<String>>
    ): Map<String, Set<String>> {
        val resolved = mutableMapOf<String, Set<String>>()
        fun ancestorsOf(name: String, visiting: MutableSet<String>): Set<String> {
            resolved[name]?.let { return it }
            if (!visiting.add(name)) return emptySet()
            val parents = directParents[name].orEmpty()
            val result = parents + parents.flatMap { ancestorsOf(it, visiting) }
            visiting.remove(name)
            resolved[name] = result
            return result
        }
        directParents.keys.forEach { ancestorsOf(it, mutableSetOf()) }
        return resolved
    }

    /** True when some distinct qualifier pair is neither an ancestor nor a descendant. */
    private fun hasIncomparablePair(
        qualifiers: List<String>,
        ancestors: Map<String, Set<String>>
    ): Boolean {
        for (i in qualifiers.indices) {
            for (j in i + 1 until qualifiers.size) {
                val first = qualifiers[i]
                val second = qualifiers[j]
                val comparable = first in ancestors[second].orEmpty() ||
                    second in ancestors[first].orEmpty()
                if (!comparable) return true
            }
        }
        return false
    }

    /** Members of a normal annotation by name; empty for any other form. */
    private fun normalAnnotationMembers(annotation: AnnotationExpr): Map<String, Expression> =
        if (annotation is NormalAnnotationExpr) {
            annotation.pairs.associate { it.nameAsString to it.value }
        } else {
            emptyMap()
        }

    private fun stringMember(expression: Expression?): String? = when (expression) {
        is StringLiteralExpr -> expression.value
        null -> null
        else -> expression.toString()
    }

    /** Simple class name from a `qualifier = X.class` argument, if present. */
    private fun qualifierSimpleName(expression: Expression?): String? = when (expression) {
        is ClassExpr -> expression.type.asString().substringAfterLast('.')
        is EnclosedExpr -> qualifierSimpleName(expression.inner)
        else -> null
    }

    private fun enclosingCallable(node: Node): CallableDeclaration<*>? {
        var current: Node? = node.parentNode.orElse(null)
        while (current != null) {
            if (current is CallableDeclaration<*>) return current
            current = current.parentNode.orElse(null)
        }
        return null
    }

    /**
     * Annotation arguments must be compile-time constants. Method calls, object
     * creation, field access, casts and similar executable expressions never
     * belong in a bound or contract expression.
     */
    private fun checkArgumentShapes(
        annotation: AnnotationExpr,
        resolvedName: String,
        relPath: String,
        violations: MutableList<AstViolation>
    ) {
        val values: List<Expression> = when (annotation) {
            is NormalAnnotationExpr -> annotation.pairs.map { it.value }
            is SingleMemberAnnotationExpr -> listOf(annotation.memberValue)
            else -> emptyList()
        }
        if (values.isEmpty()) return
        val line = annotation.range.map { it.begin.line }.orElse(null)
        if (values.any { isExecutableArgument(it) }) {
            violations += AstViolation(
                GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, line,
                "Annotation '${annotation.nameAsString}' has an executable argument " +
                    "(method call, object creation, field access or cast); bounds and " +
                    "contracts must be literal constants"
            )
        }
        if (resolvedName in contractNames) {
            values.filterIsInstance<StringLiteralExpr>().forEach { literal ->
                if (executableContractExpression.containsMatchIn(literal.value)) {
                    violations += AstViolation(
                        GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, line,
                        "Contract expression must be a symbolic expression, not executable code: ${literal.value}"
                    )
                }
            }
        }
    }

    private fun isExecutableArgument(expr: Expression): Boolean = when (expr) {
        is LiteralExpr -> false
        is ClassExpr -> false
        is NameExpr -> false
        is UnaryExpr -> isExecutableArgument(expr.expression)
        is EnclosedExpr -> isExecutableArgument(expr.inner)
        is ArrayInitializerExpr -> expr.values.any { isExecutableArgument(it) }
        else -> true
    }

    /**
     * Validates the one admissible executable addition. Anything that is not a
     * registered, literal-only call used as a standalone statement in a method
     * that already exists in the baseline is rejected explicitly; the structural
     * comparison below remains the final backstop.
     */
    private fun checkCertifiedGuardEdits(
        original: CompilationUnit,
        modified: CompilationUnit,
        relPath: String,
        violations: MutableList<AstViolation>,
        guardCalls: MutableList<Pair<String, MethodCallExpr>>,
    ) {
        val originalCallables = original.findAll(CallableDeclaration::class.java)
            .map { CertifiedGuardSyntax.key(it) }.toSet()

        modified.findAll(TypeDeclaration::class.java).forEach { type ->
            if (type.nameAsString == CertifiedGuardSyntax.HELPER_CLASS) {
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath,
                    type.range.map { it.begin.line }.orElse(null),
                    "Helper declaration '${CertifiedGuardSyntax.HELPER_CLASS}' is not permitted " +
                        "in application code; certified guard helpers are supplied by the tooling"
                )
            }
        }

        modified.findAll(MethodCallExpr::class.java).forEach { call ->
            if (!CertifiedGuardSyntax.isGuardScope(call)) return@forEach
            val line = call.range.map { it.begin.line }.orElse(null)
            if (!CertifiedGuardSyntax.isAllowedCall(call)) {
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, line,
                    "Certified guard call must be CertifiedGuards.<method>(literal, ...) with a " +
                        "registered method name and only Java string/numeric literal arguments; " +
                        "found: ${normalize(call.toString())}"
                )
                return@forEach
            }
            val statement = call.parentNode.orElse(null)
            val block = (statement as? ExpressionStmt)?.parentNode?.orElse(null)
            val owner = CertifiedGuardSyntax.enclosingCallableKey(call)
            if (statement !is ExpressionStmt || block !is BlockStmt ||
                owner == null || owner !in originalCallables
            ) {
                violations += AstViolation(
                    GuardrailViolationCategory.EXECUTABLE_EDIT, relPath, line,
                    "A certified guard call must be a standalone statement in an existing " +
                        "method body; found: ${normalize(call.toString())}"
                )
                return@forEach
            }
            guardCalls += relPath to call
        }
    }

    private fun stripForComparison(
        cu: CompilationUnit,
        allowedNames: Set<String>,
        stripGuards: Boolean = false,
    ): CompilationUnit {
        val copy = cu.clone()
        copy.imports.clear()
        copy.findAll(AnnotationExpr::class.java)
            .filter { isStrippable(it, cu, allowedNames) }
            .forEach { it.remove() }
        if (stripGuards) {
            copy.findAll(MethodCallExpr::class.java)
                .filter { CertifiedGuardSyntax.isAllowedCall(it) }
                .toList()
                .forEach { call ->
                    val statement = call.parentNode.orElse(null)
                    if (statement is ExpressionStmt) statement.remove() else call.remove()
                }
        }
        normalizeAnnotationScaffolding(copy)
        return copy
    }

    /**
     * Java syntax sometimes requires explicit scaffolding that carries no
     * executable meaning beyond attaching a type annotation. Normalize those
     * annotation-only forms before the structural comparison:
     * - an explicit receiver parameter (`@Qual Foo this`),
     * - redundant `public` on interface/annotation members,
     * - the implicit `extends Object` bound on a type parameter.
     *
     * Any remaining semantic difference (such as an unauthorized annotation on
     * the receiver or a non-Object bound) is deliberately preserved.
     */
    private fun normalizeAnnotationScaffolding(cu: CompilationUnit) {
        removeCleanReceiverParameters(cu)
        stripImplicitInterfacePublicModifiers(cu)
        stripRedundantObjectTypeParameterBounds(cu)
    }

    private fun removeCleanReceiverParameters(cu: CompilationUnit) {
        cu.findAll(CallableDeclaration::class.java).forEach { callable ->
            val receiver = callable.receiverParameter.orElse(null) ?: return@forEach
            val hasAnnotations =
                receiver.annotations.isNotEmpty() ||
                    receiver.type.findAll(AnnotationExpr::class.java).isNotEmpty()
            if (!hasAnnotations) callable.removeReceiverParameter()
        }
    }

    private fun stripImplicitInterfacePublicModifiers(cu: CompilationUnit) {
        fun isInterfaceLike(node: Node?): Boolean =
            (node is ClassOrInterfaceDeclaration && node.isInterface) || node is AnnotationDeclaration

        cu.findAll(MethodDeclaration::class.java)
            .filter { isInterfaceLike(it.parentNode.orElse(null)) }
            .forEach { it.modifiers.removeAll { modifier -> modifier.keyword == Modifier.Keyword.PUBLIC } }

        cu.findAll(FieldDeclaration::class.java)
            .filter { isInterfaceLike(it.parentNode.orElse(null)) }
            .forEach { it.modifiers.removeAll { modifier -> modifier.keyword == Modifier.Keyword.PUBLIC } }

        cu.findAll(TypeDeclaration::class.java)
            .filter { isInterfaceLike(it.parentNode.orElse(null)) }
            .forEach { it.modifiers.removeAll { modifier -> modifier.keyword == Modifier.Keyword.PUBLIC } }
    }

    private fun stripRedundantObjectTypeParameterBounds(cu: CompilationUnit) {
        cu.findAll(TypeParameter::class.java).forEach { typeParameter ->
            val bounds = typeParameter.typeBound
            if (bounds.size == 1 && isPlainObjectBound(bounds[0])) {
                typeParameter.setTypeBound(NodeList())
            }
        }
    }

    private fun isPlainObjectBound(bound: ClassOrInterfaceType): Boolean {
        if (bound.annotations.isNotEmpty() || bound.findAll(AnnotationExpr::class.java).isNotEmpty()) {
            return false
        }
        if (bound.typeArguments.isPresent && bound.typeArguments.get().isNotEmpty()) return false
        val text = bound.asString().replace(Regex("\\s+"), "")
        return text == "Object" || text == "java.lang.Object"
    }

    /**
     * Allows expanding `var` (e.g., on local variables, record patterns, or
     * lambda parameters) into an explicit type so the agent can attach type
     * annotations that Java syntax forbids on `var`. Any other structural
     * difference is preserved and caught by the comparison.
     */
    private fun alignVarExpansions(original: Node, modified: Node) {
        if (original is VarType && modified is Type) {
            modified.replace(VarType())
            return
        }
        if (original::class != modified::class) return
        val origChildren = original.childNodes
        val modChildren = modified.childNodes
        if (origChildren.size != modChildren.size) return
        for (i in origChildren.indices) {
            alignVarExpansions(origChildren[i], modChildren[i])
        }
    }

    private fun isStrippable(
        annotation: AnnotationExpr,
        cu: CompilationUnit,
        allowedNames: Set<String>,
    ): Boolean {
        // Only annotations whose resolved FQCN is policy-enabled are stripped.
        // Everything else remains in the tree so structural comparison sees it.
        return resolveAnnotationName(annotation, cu, allowedNames) in allowedNames
    }

    internal fun normalize(text: String): String =
        text.replace(Regex("\\s+"), " ").trim()
}
