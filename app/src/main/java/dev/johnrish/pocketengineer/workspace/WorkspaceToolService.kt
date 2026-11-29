package dev.johnrish.pocketengineer.workspace

import java.security.MessageDigest

/**
 * Android-free metadata exposed to the workspace agent.
 *
 * This deliberately contains no Uri, DocumentFile, Context, or provider-specific handle. The
 * Android adapter remains responsible for resolving a path against the currently granted SAF tree.
 */
data class WorkspaceToolEntry(
    val relativePath: String,
    val isDirectory: Boolean,
    val size: Long
)

/** Boundary between tool policy and the Android Storage Access Framework implementation. */
interface WorkspaceToolDataSource {
    fun listEntries(): List<WorkspaceToolEntry>

    /** Must re-resolve [relativePath] against the live, user-authorized workspace before reading. */
    fun readTextFile(relativePath: String): String

    fun searchFiles(query: String): List<String>
}

sealed interface WorkspaceToolResult {
    data class FileList(val entries: List<WorkspaceToolEntry>) : WorkspaceToolResult
    data class FileContent(val path: String, val content: String) : WorkspaceToolResult
    data class SearchMatches(val paths: List<String>) : WorkspaceToolResult
    data class PatchProposal(
        val path: String,
        val rationale: String,
        val lineNumber: Int,
        val before: String,
        val after: String,
        val diffPreview: String,
        val baseSha256: String,
        val proposedSha256: String
    ) : WorkspaceToolResult
}

/**
 * Validates and dispatches workspace tool requests without depending on Android or JSON.
 *
 * Read access is limited to exact entries in the current user-granted workspace. Patch proposals
 * are read-only: one bounded, unique, whole-line anchor is replaced in memory and returned as a
 * preview. No data-source write method exists in this interface.
 */
class WorkspaceToolService(
    private val dataSource: WorkspaceToolDataSource,
    private val maxSearchQueryChars: Int = DEFAULT_MAX_SEARCH_QUERY_CHARS
) {
    init {
        require(maxSearchQueryChars > 0) { "Search query limit must be positive." }
    }

    fun execute(name: String, arguments: Map<String, Any?>): WorkspaceToolResult {
        return when (name) {
            LIST_FILES -> {
                requireOnlyKeys(arguments, emptySet())
                WorkspaceToolResult.FileList(dataSource.listEntries().toList())
            }

            READ_FILE -> {
                requireOnlyKeys(arguments, setOf(PATH_ARGUMENT))
                val path = parseSafePath(stringArgument(arguments, PATH_ARGUMENT))
                val matches = dataSource.listEntries().filter { it.relativePath == path.value }
                if (matches.size != 1 || matches.single().isDirectory) {
                    throw SecurityException("Path is not a unique file inside the selected workspace.")
                }
                WorkspaceToolResult.FileContent(path.value, dataSource.readTextFile(path.value))
            }

            SEARCH_FILES -> {
                requireOnlyKeys(arguments, setOf(QUERY_ARGUMENT))
                val needle = stringArgument(arguments, QUERY_ARGUMENT).trim()
                if (needle.length > maxSearchQueryChars) {
                    throw IllegalArgumentException("Search query exceeds the $maxSearchQueryChars character limit.")
                }
                WorkspaceToolResult.SearchMatches(
                    if (needle.isEmpty()) emptyList() else dataSource.searchFiles(needle).toList()
                )
            }

            PROPOSE_PATCH -> proposePatch(arguments)

            else -> throw IllegalArgumentException("Unknown workspace tool.")
        }
    }

    private fun proposePatch(arguments: Map<String, Any?>): WorkspaceToolResult.PatchProposal {
        requireOnlyKeys(
            arguments,
            setOf(PATH_ARGUMENT, EXPECTED_TEXT_ARGUMENT, REPLACEMENT_TEXT_ARGUMENT, RATIONALE_ARGUMENT)
        )
        val path = parseSafePath(stringArgument(arguments, PATH_ARGUMENT))
        val expected = stringArgument(arguments, EXPECTED_TEXT_ARGUMENT)
        val replacement = stringArgument(arguments, REPLACEMENT_TEXT_ARGUMENT)
        val rationale = stringArgument(arguments, RATIONALE_ARGUMENT).trim()

        if (expected.isEmpty()) throw IllegalArgumentException("Patch anchor must not be empty.")
        if (expected.length > MAX_PATCH_SNIPPET_CHARS || replacement.length > MAX_PATCH_SNIPPET_CHARS) {
            throw IllegalArgumentException("Patch snippets must not exceed $MAX_PATCH_SNIPPET_CHARS characters each.")
        }
        if (rationale.isEmpty() || rationale.length > MAX_PATCH_RATIONALE_CHARS) {
            throw IllegalArgumentException("Patch rationale must contain 1 to $MAX_PATCH_RATIONALE_CHARS characters.")
        }
        if (expected.any { it.code == 0 } || replacement.any { it.code == 0 }) {
            throw IllegalArgumentException("Patch snippets must not contain NUL characters.")
        }
        if (expected == replacement) throw IllegalArgumentException("Patch does not change the selected text.")

        val matches = dataSource.listEntries().filter { it.relativePath == path.value }
        if (matches.size != 1 || matches.single().isDirectory) {
            throw SecurityException("Path is not a unique file inside the selected workspace.")
        }

        val current = dataSource.readTextFile(path.value)
        if (current.length > MAX_PATCH_SOURCE_CHARS) {
            throw IllegalArgumentException("Source file exceeds the patch preview limit.")
        }
        // The before-snippet and diff are returned to the provider and shown in chat. Reject
        // secret-bearing source before constructing either, even if the proposed replacement
        // would remove the credential from the resulting file.
        SensitiveFileGuard.requireSafeContent(current)
        val start = current.indexOf(expected)
        if (start < 0) {
            throw IllegalStateException("Patch is stale: the expected source text was not found. Read the file again.")
        }
        if (current.indexOf(expected, start + expected.length) >= 0) {
            throw IllegalStateException("Patch is ambiguous: the expected source text occurs more than once.")
        }

        val end = start + expected.length
        if (!isLineStart(current, start) || !isLineEnd(current, end)) {
            throw IllegalArgumentException("Patch anchor must cover complete lines. Include the full line text.")
        }
        if (end < current.length && expected.endsWithLineTerminator() != replacement.endsWithLineTerminator()) {
            throw IllegalArgumentException("Patch must preserve the line ending before the following source line.")
        }
        requireCompatibleLineEndings(current, start, end, expected, replacement)

        val proposed = current.replaceRange(start, end, replacement)
        if (proposed.length > MAX_PATCH_SOURCE_CHARS) {
            throw IllegalArgumentException("Proposed source file exceeds the patch preview limit.")
        }
        SensitiveFileGuard.requireSafeContent(proposed)

        val lineNumber = lineNumberAt(current, start)
        val diffPreview = buildString {
            append("--- a/").append(path.value).append('\n')
            append("+++ b/").append(path.value).append('\n')
            append("@@ line ").append(lineNumber).append(" @@").append('\n')
            splitLines(expected).forEach { append("- ").append(it).append('\n') }
            if (replacement.isNotEmpty()) {
                splitLines(replacement).forEach { append("+ ").append(it).append('\n') }
            }
        }
        return WorkspaceToolResult.PatchProposal(
            path = path.value,
            rationale = rationale,
            lineNumber = lineNumber,
            before = expected,
            after = replacement,
            diffPreview = diffPreview,
            baseSha256 = sha256(current),
            proposedSha256 = sha256(proposed)
        )
    }


    private fun isLineStart(value: String, offset: Int): Boolean =
        offset == 0 || value[offset - 1] == '\n' ||
            (value[offset - 1] == '\r' && value.getOrNull(offset) != '\n')

    private fun isLineEnd(value: String, offset: Int): Boolean =
        offset == value.length || value[offset] == '\r' ||
            (value[offset] == '\n' && (offset == 0 || value[offset - 1] != '\r'))

    private fun String.endsWithLineTerminator(): Boolean =
        endsWith("\n") || endsWith("\r")

    private fun lineNumberAt(value: String, offset: Int): Int {
        var line = 1
        var index = 0
        while (index < offset) {
            when (value[index]) {
                '\r' -> {
                    line++
                    index += if (value.getOrNull(index + 1) == '\n' && index + 1 < offset) 2 else 1
                }
                '\n' -> {
                    line++
                    index++
                }
                else -> index++
            }
        }
        return line
    }

    /**
     * Prevent a patch from silently introducing mixed line endings. When the anchor contains no
     * newline but the replacement adds lines, infer the style from the adjacent source boundaries.
     * Mixed or conflicting local styles fail closed instead of guessing.
     */
    private fun requireCompatibleLineEndings(
        current: String,
        start: Int,
        end: Int,
        expected: String,
        replacement: String
    ) {
        val replacementStyles = lineEndingKinds(replacement)
        if (replacementStyles.isEmpty()) return

        val anchorStyles = lineEndingKinds(expected)
        val requiredStyle = when {
            anchorStyles.size == 1 -> anchorStyles.single()
            anchorStyles.size > 1 -> throw IllegalArgumentException(
                "Patch anchor contains mixed line endings; select a smaller, consistent region."
            )
            else -> {
                val before = lineEndingBefore(current, start)
                val after = lineEndingAt(current, end)
                if (before != null && after != null && before != after) {
                    throw IllegalArgumentException(
                        "Patch is next to conflicting line endings; select a smaller, consistent region."
                    )
                }
                val sourceStyles = lineEndingKinds(current)
                before ?: after ?: sourceStyles.singleOrNull()
                    ?: if (sourceStyles.isEmpty()) "\n" else throw IllegalArgumentException(
                        "Cannot safely infer a line-ending style for this replacement."
                    )
            }
        }

        if (replacementStyles != setOf(requiredStyle)) {
            val label = when (requiredStyle) {
                "\r\n" -> "CRLF"
                "\r" -> "CR"
                else -> "LF"
            }
            throw IllegalArgumentException("Replacement must preserve the source $label line-ending style.")
        }
    }

    private fun lineEndingKinds(value: String): Set<String> {
        val styles = linkedSetOf<String>()
        var index = 0
        while (index < value.length) {
            when (value[index]) {
                '\r' -> {
                    if (value.getOrNull(index + 1) == '\n') {
                        styles += "\r\n"
                        index += 2
                    } else {
                        styles += "\r"
                        index++
                    }
                }
                '\n' -> {
                    styles += "\n"
                    index++
                }
                else -> index++
            }
        }
        return styles
    }

    private fun lineEndingBefore(value: String, offset: Int): String? = when {
        offset >= 2 && value[offset - 2] == '\r' && value[offset - 1] == '\n' -> "\r\n"
        offset >= 1 && value[offset - 1] == '\n' -> "\n"
        offset >= 1 && value[offset - 1] == '\r' -> "\r"
        else -> null
    }

    private fun lineEndingAt(value: String, offset: Int): String? = when {
        offset >= value.length -> null
        value[offset] == '\r' && value.getOrNull(offset + 1) == '\n' -> "\r\n"
        value[offset] == '\n' && (offset == 0 || value[offset - 1] != '\r') -> "\n"
        value[offset] == '\r' -> "\r"
        else -> null
    }

    private fun splitLines(value: String): List<String> {
        val lines = mutableListOf<String>()
        var start = 0
        var index = 0
        while (index < value.length) {
            when (value[index]) {
                '\r' -> {
                    lines += value.substring(start, index)
                    index += if (value.getOrNull(index + 1) == '\n') 2 else 1
                    start = index
                }
                '\n' -> {
                    lines += value.substring(start, index)
                    index++
                    start = index
                }
                else -> index++
            }
        }
        if (start < value.length || lines.isEmpty()) lines += value.substring(start)
        return lines
    }

    private fun parseSafePath(raw: String): WorkspacePath {
        val path = WorkspacePath.parse(raw)
        SensitiveFileGuard.requireSafePath(path.value)
        return path
    }

    private fun stringArgument(arguments: Map<String, Any?>, key: String): String =
        arguments[key] as? String ?: throw IllegalArgumentException("Tool field '$key' must be a string.")

    private fun requireOnlyKeys(arguments: Map<String, Any?>, allowed: Set<String>) {
        if (arguments.keys.any { it !in allowed }) {
            throw IllegalArgumentException("Tool arguments contain an unsupported field.")
        }
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    companion object {
        const val LIST_FILES = "workspace.list_files"
        const val READ_FILE = "workspace.read_file"
        const val SEARCH_FILES = "workspace.search_files"
        const val PROPOSE_PATCH = "workspace.propose_patch"
        const val PATH_ARGUMENT = "path"
        const val QUERY_ARGUMENT = "query"
        const val EXPECTED_TEXT_ARGUMENT = "expectedText"
        const val REPLACEMENT_TEXT_ARGUMENT = "replacementText"
        const val RATIONALE_ARGUMENT = "rationale"
        const val DEFAULT_MAX_SEARCH_QUERY_CHARS = 256
        const val MAX_PATCH_SNIPPET_CHARS = 4 * 1024
        const val MAX_PATCH_RATIONALE_CHARS = 400
        const val MAX_PATCH_SOURCE_CHARS = 512 * 1024
    }
}
