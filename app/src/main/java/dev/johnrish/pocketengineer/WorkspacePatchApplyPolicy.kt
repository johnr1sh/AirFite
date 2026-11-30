package dev.johnrish.pocketengineer

import dev.johnrish.pocketengineer.workspace.SensitiveFileGuard
import dev.johnrish.pocketengineer.workspace.WorkspacePath
import java.security.MessageDigest

/**
 * Revalidates a user-reviewed patch against a fresh file snapshot immediately before a future
 * writer is allowed to proceed. This policy performs no I/O and never mutates a workspace.
 *
 * A future SAF adapter must resolve the exact user-granted document, read it again, call [prepare],
 * durably preserve the returned original content, and only then perform a provider-specific write.
 */
@ConsistentCopyVisibility
data class WorkspacePatchApplyPlan internal constructor(
    val path: String,
    val originalContent: String,
    val proposedContent: String,
    val originalSha256: String,
    val proposedSha256: String
)

/**
 * Fail-closed preflight for applying and undoing one reviewed text patch.
 *
 * The policy binds approval to the exact preview (source hash, unique whole-line anchor, line
 * number, canonical diff and proposed hash). It is deliberately Android-free so its invariants
 * can be tested without a Storage Access Framework provider.
 */
object WorkspacePatchApplyPolicy {
    const val MAX_SOURCE_CHARS = 512 * 1024
    private val sha256Pattern = Regex("^[a-f0-9]{64}$")

    fun prepare(
        proposal: WorkspacePatchProposal,
        currentContent: String
    ): WorkspacePatchApplyPlan {
        val path = WorkspacePath.parse(proposal.path)
        require(path.value == proposal.path) { "Patch path is not canonical." }
        SensitiveFileGuard.requireSafePath(path.value)

        require(sha256Pattern.matches(proposal.baseSha256)) { "Patch source fingerprint is invalid." }
        require(sha256Pattern.matches(proposal.proposedSha256)) { "Patch result fingerprint is invalid." }
        require(proposal.lineNumber > 0) { "Patch line number is invalid." }
        require(proposal.rationale.isNotBlank() &&
            proposal.rationale.length <= WorkspacePatchProposal.MAX_RATIONALE_CHARS
        ) { "Patch rationale is invalid." }
        require(proposal.before.isNotEmpty()) { "Patch anchor must not be empty." }
        require(proposal.before.length <= WorkspacePatchProposal.MAX_SNIPPET_CHARS) {
            "Patch anchor exceeds the size limit."
        }
        require(proposal.after.length <= WorkspacePatchProposal.MAX_SNIPPET_CHARS) {
            "Patch replacement exceeds the size limit."
        }
        require(proposal.before != proposal.after) { "Patch does not change the selected text." }
        require(proposal.diffPreview.isNotEmpty() &&
            proposal.diffPreview.length <= WorkspacePatchProposal.MAX_DIFF_PREVIEW_CHARS
        ) { "Patch diff preview is invalid." }

        require(currentContent.length <= MAX_SOURCE_CHARS) { "Source file exceeds the patch apply limit." }
        require(currentContent.none { it == '\u0000' }) { "Binary files cannot be patched as text." }
        SensitiveFileGuard.requireSafeContent(currentContent)

        val currentHash = sha256(currentContent)
        if (currentHash != proposal.baseSha256) {
            throw IllegalStateException(
                "Patch is stale: the file changed after this preview. Read it again and create a new proposal."
            )
        }

        val anchor = proposal.before
        val start = currentContent.indexOf(anchor)
        if (start < 0) {
            throw IllegalStateException("Patch is stale: the expected source text was not found.")
        }
        if (currentContent.indexOf(anchor, start + anchor.length) >= 0) {
            throw IllegalStateException("Patch is ambiguous: the expected source text occurs more than once.")
        }

        val end = start + anchor.length
        require(isLineStart(currentContent, start) && isLineEnd(currentContent, end)) {
            "Patch anchor must cover complete lines. Include the full line text."
        }
        if (end < currentContent.length &&
            anchor.endsWithLineTerminator() != proposal.after.endsWithLineTerminator()
        ) {
            throw IllegalArgumentException(
                "Patch must preserve the line ending before the following source line."
            )
        }
        requireCompatibleLineEndings(currentContent, start, end, anchor, proposal.after)

        val actualLine = lineNumberAt(currentContent, start)
        require(actualLine == proposal.lineNumber) {
            "Patch line number no longer matches the source."
        }

        val proposed = currentContent.replaceRange(start, end, proposal.after)
        require(proposed.length <= MAX_SOURCE_CHARS) { "Proposed source file exceeds the patch apply limit." }
        require(proposed.none { it == '\u0000' }) { "Patch result is not valid text." }
        SensitiveFileGuard.requireSafeContent(proposed)

        val expectedDiff = buildDiffPreview(path.value, actualLine, anchor, proposal.after)
        if (proposal.diffPreview != expectedDiff) {
            throw SecurityException("Displayed diff does not match the patch content being approved.")
        }

        val proposedHash = sha256(proposed)
        if (proposedHash != proposal.proposedSha256) {
            throw SecurityException("Patch result fingerprint does not match the reviewed preview.")
        }

        return WorkspacePatchApplyPlan(
            path = path.value,
            originalContent = currentContent,
            proposedContent = proposed,
            originalSha256 = currentHash,
            proposedSha256 = proposedHash
        )
    }

    /**
     * Restore only when the live file is still exactly the version AirFite applied and the
     * preserved backup still matches the original source fingerprint. Never overwrite later edits.
     */
    fun prepareUndo(
        currentContent: String,
        backupContent: String,
        expectedAppliedSha256: String,
        expectedOriginalSha256: String
    ): String {
        require(sha256Pattern.matches(expectedAppliedSha256)) { "Applied fingerprint is invalid." }
        require(sha256Pattern.matches(expectedOriginalSha256)) { "Backup fingerprint is invalid." }
        require(expectedAppliedSha256 != expectedOriginalSha256) { "Undo fingerprints must describe a change." }
        require(currentContent.length <= MAX_SOURCE_CHARS) { "Current file exceeds the undo limit." }
        require(backupContent.length <= MAX_SOURCE_CHARS) { "Backup exceeds the undo limit." }
        require(currentContent.none { it == '\u0000' } && backupContent.none { it == '\u0000' }) {
            "Binary files cannot be restored as text."
        }
        SensitiveFileGuard.requireSafeContent(currentContent)
        SensitiveFileGuard.requireSafeContent(backupContent)

        if (sha256(currentContent) != expectedAppliedSha256) {
            throw IllegalStateException(
                "Undo stopped: the file has changed since AirFite applied the patch. Your backup was preserved."
            )
        }
        if (sha256(backupContent) != expectedOriginalSha256) {
            throw SecurityException("Undo stopped: the preserved backup failed its integrity check.")
        }
        return backupContent
    }

    fun sha256(content: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun isLineStart(value: String, offset: Int): Boolean =
        offset == 0 || value[offset - 1] == '\n' ||
            (value[offset - 1] == '\r' && value.getOrNull(offset) != '\n')

    private fun isLineEnd(value: String, offset: Int): Boolean {
        if (offset == value.length || value[offset] == '\r') return true
        if (value[offset] == '\n') {
            // The offset may point at the terminator or immediately after a previous LF.
            // Do not accept the position between CR and LF as a complete line boundary.
            return offset == 0 || value[offset - 1] != '\r'
        }
        // Patch anchors commonly include their trailing newline. In that case the end offset
        // is already at the next line's first character rather than at the terminator itself.
        return offset > 0 && (
            value[offset - 1] == '\n' ||
                (value[offset - 1] == '\r' && value[offset] != '\n')
            )
    }

    private fun String.endsWithLineTerminator(): Boolean = endsWith("\n") || endsWith("\r")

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

    /** Match the preview service's LF, CRLF and CR handling; mixed local styles fail closed. */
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

    private fun buildDiffPreview(path: String, lineNumber: Int, before: String, after: String): String =
        buildString {
            append("--- a/").append(path).append('\n')
            append("+++ b/").append(path).append('\n')
            append("@@ line ").append(lineNumber).append(" @@").append('\n')
            splitLines(before).forEach { append("- ").append(it).append('\n') }
            if (after.isNotEmpty()) {
                splitLines(after).forEach { append("+ ").append(it).append('\n') }
            }
        }
}
