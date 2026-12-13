package pipeline.validators

import com.github.javaparser.JavaParser
import com.github.javaparser.ParserConfiguration
import com.github.javaparser.Position
import com.github.javaparser.Range
import com.github.javaparser.ast.CompilationUnit
import com.github.javaparser.ast.ImportDeclaration
import com.github.javaparser.ast.Node
import com.github.javaparser.ast.body.ConstructorDeclaration
import com.github.javaparser.ast.body.FieldDeclaration
import com.github.javaparser.ast.body.InitializerDeclaration
import com.github.javaparser.ast.body.MethodDeclaration
import com.github.javaparser.ast.body.TypeDeclaration
import com.github.javaparser.ast.comments.Comment
import java.io.File
import pipeline.util.Hashing

/**
 * Structural identity of a Java test method to strip from an agent workspace.
 *
 * Uses `(typeName, methodName, parameterCount)` rather than raw line numbers
 * so redaction stays accurate even if an upstream stage (such as application)
 * shifts line numbers in the file.
 */
data class RedactedMethod(
    val typeName: String,
    val methodName: String,
    val parameterCount: Int,
) {
    val key: String get() = "$typeName:$methodName:$parameterCount"
}

/**
 * Per-file view redaction applied when exporting a C-1 (or annotated C-1)
 * worktree into an agent workspace.
 *
 * The worktree itself is never mutated; only the exported agent workspace has
 * [omittedFiles] excluded and [strippedMethods] removed from their Java files.
 */
data class TestViewRedactions(
    /** Repo-relative paths (forward slashes) omitted entirely from the agent workspace. */
    val omittedFiles: Set<String> = emptySet(),
    /** Repo-relative Java test paths -> test methods stripped from the exported copy. */
    val strippedMethods: Map<String, Set<RedactedMethod>> = emptyMap(),
) {
    val isEmpty: Boolean get() = omittedFiles.isEmpty() && strippedMethods.isEmpty()

    val affectedPaths: Set<String> get() = omittedFiles + strippedMethods.keys

    /** Deterministic, versioned fingerprint for stage CAS cache keys. */
    fun fingerprint(): String = Hashing.canonicalHash(
        mapOf(
            "version" to REDACTION_VERSION,
            "omitted_files" to omittedFiles.sorted(),
            "stripped_methods" to strippedMethods.toSortedMap().mapValues { (_, methods) ->
                methods.map { it.key }.sorted()
            },
        )
    )

    companion object {
        const val REDACTION_VERSION: Int = 1
        val EMPTY = TestViewRedactions()
    }
}

/**
 * Derives and applies C-1 test-view redactions from `test_patch.diff`.
 *
 * When a pre-existing test at C-1 asserts the buggy behavior, `test_patch.diff`
 * modifies or deletes it. Hiding modified test methods (with a whole-file
 * omission fallback when non-test code or non-Java test resources are modified)
 * prevents application and repair agents from being misled by buggy C-1 tests,
 * while keeping untouched sibling tests visible and leaving the underlying Git
 * worktree pristine for verification.
 */
object TestViewRedactor {

    private val TEST_ANNOTATION_NAMES = setOf(
        "Test",
        "ParameterizedTest",
        "RepeatedTest",
        "TestFactory",
        "TestTemplate",
        "Theory",
        "Property",
    )

    private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")
    private val LEADING_DECLARATION_MODIFIERS = Regex("""^(?:(?:public|protected|private|final)\s+)+""")
    private val WINDOWS_DRIVE = Regex("""^[A-Za-z]:[\\/]""")

    private fun newParser(): JavaParser = JavaParser(
        ParserConfiguration()
            .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_21)
            .setTabSize(1)
    )

    /** Convenience overload that reads [testPatchFile] and C-1 files from [c1Root]. */
    fun derive(
        testPatchFile: File?,
        c1Root: File,
        testRoots: List<String> = SourceRoots.DEFAULT_TEST_ROOTS,
    ): TestViewRedactions {
        if (testPatchFile == null || !testPatchFile.isFile) return TestViewRedactions.EMPTY
        val text = runCatching { testPatchFile.readText() }.getOrNull() ?: return TestViewRedactions.EMPTY
        if (text.isBlank()) return TestViewRedactions.EMPTY
        return derive(
            testPatchText = text,
            readParent = { relPath ->
                val f = File(c1Root, relPath)
                if (f.isFile) runCatching { f.readText() }.getOrNull() else null
            },
            testRoots = testRoots,
        )
    }

    /**
     * Derives [TestViewRedactions] from unified-diff [testPatchText] and C-1
     * file contents provided by [readParent].
     */
    fun derive(
        testPatchText: String,
        readParent: (String) -> String?,
        testRoots: List<String> = SourceRoots.DEFAULT_TEST_ROOTS,
    ): TestViewRedactions {
        if (testPatchText.isBlank()) return TestViewRedactions.EMPTY
        val omitted = linkedSetOf<String>()
        val stripped = linkedMapOf<String, MutableSet<RedactedMethod>>()

        for (block in splitDiffBlocks(testPatchText)) {
            val header = parseBlockHeader(block) ?: continue
            if (header.isNewFile) continue
            val oldPath = header.oldPath ?: continue
            if (!SourceRoots.isTestDir(oldPath, testRoots)) continue

            if (header.isDeletedFile || header.isBinary) {
                omitted += oldPath
                continue
            }

            val edits = parseBlockEdits(block)
            if (edits.deletedLines.isEmpty() && edits.insertionPoints.isEmpty()) continue

            if (!oldPath.endsWith(".java")) {
                omitted += oldPath
                continue
            }

            val source = readParent(oldPath) ?: continue
            val cu = parseCompilationUnit(source)
            if (cu == null) {
                omitted += oldPath
                continue
            }

            classifyJavaFileEdits(source, cu, edits, oldPath, omitted, stripped)
        }

        // Omission supersedes method stripping if the same path appeared twice.
        omitted.forEach { stripped.remove(it) }
        return TestViewRedactions(
            omittedFiles = omitted.toSet(),
            strippedMethods = stripped.mapValues { it.value.toSet() }.filterValues { it.isNotEmpty() },
        )
    }

    /**
     * Applies method-level stripping to already-exported files in [workspace].
     *
     * Omitted files are expected to have been excluded during
     * `FileOps.exportSanitized(..., excludedRelativePaths = redactions.omittedFiles)`
     * and are also deleted here if still present. Stripped files are rewritten
     * and marked read-only; returns a map of `relPath -> sha256` for each
     * stripped file so the caller can skip mirroring unchanged redacted files
     * back into the pristine worktree while still catching agent tampering.
     */
    fun applyToWorkspace(
        workspace: File,
        redactions: TestViewRedactions,
    ): Map<String, String> {
        if (redactions.isEmpty) return emptyMap()

        redactions.omittedFiles.forEach { relPath ->
            val f = File(workspace, relPath)
            if (f.exists()) {
                runCatching { f.setWritable(true, false) }
                runCatching { f.delete() }
            }
        }

        val snapshots = linkedMapOf<String, String>()
        for ((relPath, targets) in redactions.strippedMethods) {
            if (targets.isEmpty()) continue
            val file = File(workspace, relPath)
            if (!file.isFile) continue
            val source = runCatching { file.readText() }.getOrNull() ?: continue
            val stripped = stripMethodsFromSource(source, targets)
            if (stripped == null) {
                // Safe fallback: if parsing fails in the workspace, omit the file.
                runCatching { file.setWritable(true, false) }
                runCatching { file.delete() }
                continue
            }
            if (stripped != source) {
                runCatching { file.setWritable(true, false) }
                file.writeText(stripped)
            }
            runCatching { file.setWritable(false, false) }
            snapshots[relPath] = Hashing.sha256(file)
        }
        return snapshots
    }

    /**
     * Returns the subset of [snapshots] paths whose workspace file still exists
     * and has not been altered by the agent since redaction.
     */
    fun unchangedRedactedPaths(
        workspace: File,
        snapshots: Map<String, String>,
    ): Set<String> {
        if (snapshots.isEmpty()) return emptySet()
        val unchanged = linkedSetOf<String>()
        for ((relPath, expectedSha) in snapshots) {
            val file = File(workspace, relPath)
            if (file.isFile && runCatching { Hashing.sha256(file) == expectedSha }.getOrDefault(false)) {
                unchanged += relPath
            }
        }
        return unchanged
    }

    /**
     * Removes [targets] (including their Javadoc and immediately preceding
     * contiguous orphan comments) from Java [source], returning the updated
     * source text or null if [source] cannot be parsed.
     */
    internal fun stripMethodsFromSource(
        source: String,
        targets: Set<RedactedMethod>,
    ): String? {
        val cu = parseCompilationUnit(source) ?: return null
        val lineOffsets = computeLineStartOffsets(source)
        val intervals = mutableListOf<IntRange>()

        cu.findAll(MethodDeclaration::class.java).forEach { method ->
            val id = methodIdentity(method) ?: return@forEach
            if (id !in targets) return@forEach
            val span = effectiveMethodSpan(method, source, lineOffsets) ?: return@forEach
            val start = positionToOffset(span.begin, lineOffsets, source.length)
            val endExclusive = (positionToOffset(span.end, lineOffsets, source.length) + 1).coerceAtMost(source.length)
            if (start < endExclusive) {
                intervals += expandLineInterval(source, start, endExclusive)
            }
        }

        if (intervals.isEmpty()) return source
        val merged = mergeIntervals(intervals)
        val sb = StringBuilder(source)
        for (range in merged.asReversed()) {
            sb.delete(range.first, range.last + 1)
        }
        return sb.toString()
    }

    // --- Edit classification ------------------------------------------------

    private fun classifyJavaFileEdits(
        source: String,
        cu: CompilationUnit,
        edits: BlockEdits,
        relPath: String,
        omitted: MutableSet<String>,
        stripped: MutableMap<String, MutableSet<RedactedMethod>>,
    ) {
        val lineOffsets = computeLineStartOffsets(source)
        val typesWithAnnotatedTests = cu.findAll(TypeDeclaration::class.java)
            .filter { type -> type.methods.any { hasTestAnnotation(it) } }
            .toSet()

        val testMethods = cu.findAll(MethodDeclaration::class.java).mapNotNull { method ->
            if (!isRecognizedTestMethod(method, typesWithAnnotatedTests)) return@mapNotNull null
            val id = methodIdentity(method) ?: return@mapNotNull null
            val span = effectiveMethodSpan(method, source, lineOffsets) ?: return@mapNotNull null
            TestMethodSpan(id, span)
        }

        val nonTestMemberSpans = collectNonTestMemberSpans(cu, typesWithAnnotatedTests, source, lineOffsets)
        val importRanges = cu.imports.mapNotNull { it.range.orElse(null) }
        val fileHeaderRanges = collectFileHeaderCommentRanges(cu)
        val typeClosingLines = cu.findAll(TypeDeclaration::class.java)
            .mapNotNull { it.range.orElse(null)?.end?.line }
            .toSet()

        val matchedMethods = linkedSetOf<RedactedMethod>()
        var omitWholeFile = false

        for (del in edits.deletedLines) {
            if (del.text.isBlank()) continue
            if (importRanges.any { del.lineNo in it.begin.line..it.end.line }) continue
            if (fileHeaderRanges.any { del.lineNo in it.begin.line..it.end.line }) continue
            if (del.text.trim() == "}" && del.lineNo in typeClosingLines) continue

            val containingTest = testMethods.firstOrNull { del.lineNo in it.span.begin.line..it.span.end.line }
            if (containingTest != null) {
                matchedMethods += containingTest.id
            } else {
                omitWholeFile = true
                break
            }
        }

        if (!omitWholeFile) {
            for ((before, after) in edits.insertionPoints) {
                val containingTest = testMethods.firstOrNull {
                    it.span.begin.line <= before && after <= it.span.end.line
                }
                if (containingTest != null) {
                    matchedMethods += containingTest.id
                    continue
                }
                val containingNonTest = nonTestMemberSpans.any { span ->
                    span.begin.line <= before && after <= span.end.line
                }
                if (containingNonTest) {
                    omitWholeFile = true
                    break
                }
            }
        }

        if (omitWholeFile) {
            omitted += relPath
        } else if (matchedMethods.isNotEmpty()) {
            stripped.getOrPut(relPath) { linkedSetOf() }.addAll(matchedMethods)
        }
    }

    private data class TestMethodSpan(val id: RedactedMethod, val span: Range)

    private fun isRecognizedTestMethod(
        method: MethodDeclaration,
        typesWithAnnotatedTests: Set<TypeDeclaration<*>>,
    ): Boolean {
        if (hasTestAnnotation(method)) return true
        val enclosing = method.parentNode.orElse(null) as? TypeDeclaration<*> ?: return false
        if (enclosing in typesWithAnnotatedTests) return false
        return method.isPublic &&
            method.type.isVoidType &&
            method.parameters.isEmpty() &&
            method.nameAsString.startsWith("test")
    }

    private fun hasTestAnnotation(method: MethodDeclaration): Boolean =
        method.annotations.any { ann ->
            val simple = ann.nameAsString.substringAfterLast('.')
            simple in TEST_ANNOTATION_NAMES
        }

    private fun collectNonTestMemberSpans(
        cu: CompilationUnit,
        typesWithAnnotatedTests: Set<TypeDeclaration<*>>,
        source: String,
        lineOffsets: IntArray,
    ): List<Range> {
        val spans = mutableListOf<Range>()
        cu.findAll(MethodDeclaration::class.java).forEach { method ->
            if (!isRecognizedTestMethod(method, typesWithAnnotatedTests)) {
                effectiveNodeSpan(method, source, lineOffsets)?.let { spans += it }
            }
        }
        cu.findAll(ConstructorDeclaration::class.java).forEach { ctor ->
            effectiveNodeSpan(ctor, source, lineOffsets)?.let { spans += it }
        }
        cu.findAll(InitializerDeclaration::class.java).forEach { init ->
            effectiveNodeSpan(init, source, lineOffsets)?.let { spans += it }
        }
        cu.findAll(FieldDeclaration::class.java).forEach { field ->
            effectiveNodeSpan(field, source, lineOffsets)?.let { spans += it }
        }
        return spans
    }

    private fun collectFileHeaderCommentRanges(cu: CompilationUnit): List<Range> {
        val pkgLine = cu.packageDeclaration.orElse(null)?.range?.orElse(null)?.begin?.line
        val firstImportLine = cu.imports.mapNotNull { it.range.orElse(null)?.begin?.line }.minOrNull()
        val firstType = cu.types.minByOrNull { it.range.orElse(null)?.begin?.line ?: Int.MAX_VALUE }
        val firstTypeLine = firstType?.range?.orElse(null)?.begin?.line
        val firstTypeComment = firstType?.comment?.orElse(null)
        val firstCodeLine = pkgLine ?: listOfNotNull(firstImportLine, firstTypeLine).minOrNull() ?: return emptyList()

        val allComments = linkedSetOf<Comment>()
        cu.comment.ifPresent { allComments += it }
        allComments += cu.allContainedComments

        return allComments.mapNotNull { comment ->
            if (pkgLine == null && comment === firstTypeComment) return@mapNotNull null
            val range = comment.range.orElse(null) ?: return@mapNotNull null
            if (range.end.line < firstCodeLine) range else null
        }
    }

    /**
     * Effective span of a [MethodDeclaration]: union of `method.range`,
     * `method.comment` (if present), and any immediately preceding contiguous
     * orphan comments on the enclosing node (separated by at most one newline
     * and no intervening code).
     */
    private fun effectiveMethodSpan(
        method: MethodDeclaration,
        source: String,
        lineOffsets: IntArray,
    ): Range? = effectiveNodeSpan(method, source, lineOffsets)

    private fun effectiveNodeSpan(
        node: Node,
        source: String,
        lineOffsets: IntArray,
    ): Range? {
        val base = node.range.orElse(null) ?: return null
        var begin = base.begin
        val end = base.end

        node.comment.orElse(null)?.range?.orElse(null)?.let { commentRange ->
            if (commentRange.begin.isBefore(begin)) {
                begin = commentRange.begin
            }
        }

        val parent = node.parentNode.orElse(null)
        if (parent != null) {
            val orphans = parent.orphanComments
                .mapNotNull { it.range.orElse(null) }
                .filter { it.end.isBefore(begin) }
                .sortedByDescending { it.end }

            for (orphan in orphans) {
                val orphanEndOffset = positionToOffset(orphan.end, lineOffsets, source.length) + 1
                val currentBeginOffset = positionToOffset(begin, lineOffsets, source.length)
                if (orphanEndOffset > currentBeginOffset || orphanEndOffset > source.length) continue
                val between = source.substring(orphanEndOffset, currentBeginOffset)
                if (between.isBlank() && countNewlines(between) <= 1) {
                    begin = orphan.begin
                } else {
                    break
                }
            }
        }

        return Range(begin, end)
    }

    private fun methodIdentity(method: MethodDeclaration): RedactedMethod? {
        val typeName = enclosingTypeName(method) ?: return null
        return RedactedMethod(typeName, method.nameAsString, method.parameters.size)
    }

    private fun enclosingTypeName(node: Node?): String? {
        val parts = mutableListOf<String>()
        var current = node?.parentNode?.orElse(null)
        while (current != null) {
            if (current is TypeDeclaration<*>) {
                parts += current.nameAsString
            }
            current = current.parentNode.orElse(null)
        }
        return if (parts.isEmpty()) null else parts.asReversed().joinToString(".")
    }

    private fun parseCompilationUnit(source: String): CompilationUnit? {
        val result = runCatching { newParser().parse(source) }.getOrNull() ?: return null
        if (!result.isSuccessful) return null
        return result.result.orElse(null)
    }

    // --- Unified diff parsing -----------------------------------------------

    private data class BlockHeader(
        val oldPath: String?,
        val isNewFile: Boolean,
        val isDeletedFile: Boolean,
        val isBinary: Boolean,
    )

    private data class DeletedLine(val lineNo: Int, val text: String)

    private data class BlockEdits(
        val deletedLines: List<DeletedLine>,
        val insertionPoints: List<Pair<Int, Int>>,
    )

    private fun splitDiffBlocks(diff: String): List<String> =
        diff.split(Regex("(?=^diff --git )", RegexOption.MULTILINE))
            .map { it.trimEnd('\n', '\r') }
            .filter { it.startsWith("diff --git ") }

    private fun parseBlockHeader(block: String): BlockHeader? {
        var isNewFile = false
        var isDeletedFile = false
        var isBinary = false
        var gitOldPath: String? = null
        var minusPath: String? = null

        for (rawLine in block.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.startsWith("@@")) break
            when {
                line.startsWith("diff --git ") -> {
                    val tokens = splitQuoted(line.removePrefix("diff --git ")).filter { it.isNotBlank() }
                    if (tokens.size >= 2) {
                        gitOldPath = normalizeGitPath(tokens[tokens.size - 2])
                    }
                }
                line.startsWith("new file mode ") -> isNewFile = true
                line.startsWith("deleted file mode ") -> isDeletedFile = true
                line.startsWith("GIT binary patch") || line.startsWith("Binary files ") -> isBinary = true
                line.startsWith("--- ") -> {
                    val target = line.removePrefix("--- ").trim().substringBefore('\t').trim()
                    if (target == "/dev/null") {
                        isNewFile = true
                    } else {
                        minusPath = normalizeGitPath(target)
                    }
                }
                line.startsWith("+++ ") -> {
                    val target = line.removePrefix("+++ ").trim().substringBefore('\t').trim()
                    if (target == "/dev/null") {
                        isDeletedFile = true
                    }
                }
            }
        }

        val oldPath = minusPath ?: gitOldPath ?: return null
        return BlockHeader(oldPath, isNewFile, isDeletedFile, isBinary)
    }

    private fun parseBlockEdits(block: String): BlockEdits {
        val deleted = mutableListOf<DeletedLine>()
        val insertions = mutableListOf<Pair<Int, Int>>()

        val lines = block.lines()
        var idx = 0
        var inHunk = false
        var oldLine = 0

        while (idx < lines.size) {
            val line = lines[idx].trimEnd('\r')
            if (line.startsWith("@@")) {
                val match = HUNK_HEADER.find(line)
                if (match != null) {
                    inHunk = true
                    oldLine = match.groupValues[1].toIntOrNull() ?: 1
                } else {
                    inHunk = false
                }
                idx++
                continue
            }
            if (!inHunk) {
                idx++
                continue
            }
            when {
                line.startsWith("\\") -> {
                    idx++
                }
                line.startsWith(" ") -> {
                    oldLine++
                    idx++
                }
                line.startsWith("-") && !line.startsWith("---") -> {
                    val delRun = mutableListOf<DeletedLine>()
                    while (idx < lines.size) {
                        val cur = lines[idx].trimEnd('\r')
                        if (cur.startsWith("-") && !cur.startsWith("---")) {
                            delRun += DeletedLine(oldLine, cur.substring(1))
                            oldLine++
                            idx++
                        } else if (cur.startsWith("\\")) {
                            idx++
                        } else {
                            break
                        }
                    }
                    val addRun = mutableListOf<String>()
                    while (idx < lines.size) {
                        val cur = lines[idx].trimEnd('\r')
                        if (cur.startsWith("+") && !cur.startsWith("+++")) {
                            addRun += cur.substring(1)
                            idx++
                        } else if (cur.startsWith("\\")) {
                            idx++
                        } else {
                            break
                        }
                    }
                    if (delRun.size == addRun.size) {
                        for (i in delRun.indices) {
                            if (!isModifierOnlyEdit(delRun[i].text, addRun[i])) {
                                deleted += delRun[i]
                            }
                        }
                    } else {
                        deleted += delRun
                    }
                }
                line.startsWith("+") && !line.startsWith("+++") -> {
                    val insertBefore = oldLine - 1
                    val insertAfter = oldLine
                    while (idx < lines.size) {
                        val cur = lines[idx].trimEnd('\r')
                        if ((cur.startsWith("+") && !cur.startsWith("+++")) || cur.startsWith("\\")) {
                            idx++
                        } else {
                            break
                        }
                    }
                    insertions += (insertBefore to insertAfter)
                }
                else -> {
                    idx++
                }
            }
        }

        return BlockEdits(deleted, insertions)
    }

    /**
     * True when [oldText] and [newText] differ only by leading Java visibility
     * or `final` modifiers (for example JUnit 5 cleanup removing `public` from
     * a test class, constructor, or test method header).
     */
    internal fun isModifierOnlyEdit(oldText: String, newText: String): Boolean {
        val normOld = stripLeadingModifiers(oldText)
        val normNew = stripLeadingModifiers(newText)
        return normOld.isNotEmpty() && normOld == normNew
    }

    private fun stripLeadingModifiers(line: String): String {
        val collapsed = line.trim().replace(Regex("""\s+"""), " ")
        return LEADING_DECLARATION_MODIFIERS.replaceFirst(collapsed, "")
    }

    private fun normalizeGitPath(token: String): String? {
        val trimmed = token.trim().trim('"')
        if (trimmed == "/dev/null" || trimmed.isBlank()) return null
        val stripped = when {
            trimmed.startsWith("a/") || trimmed.startsWith("b/") -> trimmed.substring(2)
            else -> trimmed
        }.replace('\\', '/')
        if (stripped.startsWith("/") || WINDOWS_DRIVE.containsMatchIn(stripped) || stripped.split('/').any { it == ".." }) {
            return null
        }
        return stripped
    }

    private fun splitQuoted(line: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var escaped = false
        line.forEach { ch ->
            when {
                escaped -> {
                    current.append(ch)
                    escaped = false
                }
                ch == '\\' && inQuotes -> {
                    current.append(ch)
                    escaped = true
                }
                ch == '"' -> {
                    current.append(ch)
                    inQuotes = !inQuotes
                }
                ch == ' ' && !inQuotes -> {
                    if (current.isNotEmpty()) {
                        tokens += current.toString()
                        current.clear()
                    }
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    // --- Source offset math -------------------------------------------------

    private fun computeLineStartOffsets(source: String): IntArray {
        val starts = mutableListOf(0)
        var i = 0
        while (i < source.length) {
            if (source[i] == '\n') {
                starts += i + 1
            }
            i++
        }
        return starts.toIntArray()
    }

    private fun positionToOffset(pos: Position, lineOffsets: IntArray, length: Int): Int {
        val lineIdx = (pos.line - 1).coerceIn(0, lineOffsets.lastIndex)
        return (lineOffsets[lineIdx] + (pos.column - 1)).coerceIn(0, length)
    }

    /**
     * Expands `[start, endExclusive)` to consume leading horizontal whitespace
     * on the first line and, when the stripped method occupies full lines, any
     * trailing horizontal whitespace, same-line `//` comment, and one newline.
     */
    private fun expandLineInterval(source: String, start: Int, endExclusive: Int): IntRange {
        var s = start
        while (s > 0 && (source[s - 1] == ' ' || source[s - 1] == '\t')) {
            s--
        }
        val atLineStart = (s == 0 || source[s - 1] == '\n')

        var e = endExclusive
        if (atLineStart) {
            var scan = e
            while (scan < source.length && (source[scan] == ' ' || source[scan] == '\t')) {
                scan++
            }
            if (scan + 1 < source.length && source[scan] == '/' && source[scan + 1] == '/') {
                while (scan < source.length && source[scan] != '\n' && source[scan] != '\r') {
                    scan++
                }
            }
            when {
                scan + 1 < source.length && source[scan] == '\r' && source[scan + 1] == '\n' -> e = scan + 2
                scan < source.length && source[scan] == '\n' -> e = scan + 1
                scan == source.length -> e = scan
            }
        } else {
            // Method shares a line with preceding code; don't delete leading spaces if needed.
            s = start
        }
        return s..(e - 1).coerceAtLeast(s)
    }

    private fun mergeIntervals(intervals: List<IntRange>): List<IntRange> {
        if (intervals.isEmpty()) return emptyList()
        val sorted = intervals.sortedBy { it.first }
        val merged = mutableListOf(sorted.first())
        for (i in 1 until sorted.size) {
            val prev = merged.last()
            val cur = sorted[i]
            if (cur.first <= prev.last + 1) {
                merged[merged.lastIndex] = prev.first..maxOf(prev.last, cur.last)
            } else {
                merged += cur
            }
        }
        return merged
    }

    private fun countNewlines(text: String): Int = text.count { it == '\n' }
}
