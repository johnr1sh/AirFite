package dev.johnrish.pocketengineer

import dev.johnrish.pocketengineer.workspace.SensitiveFileGuard
import dev.johnrish.pocketengineer.workspace.WorkspacePath
import java.security.MessageDigest

/**
 * Revalidates a user-visible patch proposal against the live file immediately before an apply.
 *
 * This class deliberately performs no I/O. The SAF adapter must obtain the current content,
 * call [prepare], durably back it up, and only then attempt a provider-specific replacement.
 */
data class WorkspacePatchApplyPlan internal constructor(
    val path: String,
    val originalContent: String,
    val proposedContent: String,
    val originalSha256: String,
    val proposedSha256: String
)

object WorkspacePatchApplyPolicy {
    const val MAX_SOURCE_CHARS = 512 * 1024
    private val SHA256_PATTERN = Regex("^[a-f0-9]{64}$")

    /**
     * Fail closed if the source changed, the anchor is ambiguous/partial, or either side contains
     * recognized credentials. The computed replacement must match the preview's proposed hash.
     */
    fun prepare(
        proposal: WorkspacePatchProposal,
        currentContent: String
    ): WorkspacePatchApplyPlan {
        val path = WorkspacePath.parse(proposal.path)
        require(path.value == proposal.path) { "Patch path is not canonical." }
        SensitiveFileGuard.requireSafePath(path.value)
        require(SHA256_PATTERN.matches(proposal.baseSha256)) { "Patch source fingerprint is invalid." }
        require(SHA256_PATTERN.matches(proposal.proposedSha256)) { "Patch result fingerprint is invalid." }
        require(currentContent.length <= MAX_SOURCE_CHARS) { "Source file exceeds the patch apply limit." }
        require(currentContent.none { it == '\u0000' }) { "Binary files cannot be patched as text." }
        SensitiveFileGuard.requireSafeContent(currentContent)

        val currentHash = sha256(currentContent)
        if (currentHash != proposal.baseSha256) {
            throw IllegalStateException("Patch is stale: the file changed after this preview. Read it again and create a new proposal.")
        }

        val anchor = proposal.before
        require(anchor.isNotEmpty()) { "Patch anchor must not be empty." }
        require(anchor.length <= WorkspacePatchProposal.MAX_SNIPPET_CHARS) { "Patch anchor exceeds the size limit." }
        require(proposal.after.length <= WorkspacePatchProposal.MAX_SNIPPET_CHARS) { "Patch replacement exceeds the size limit." }
        require(anchor != proposal.after) { "Patch does not change the selected text." }

        val start = currentContent.indexOf(anchor)
        if (start < 0) {
            throw IllegalStateException("Patch is stale: the expected source text was not found.")
        }
        if (currentContent.indexOf(anchor, start + anchor.length) >= 0) {
            throw IllegalStateException("Patch is ambiguous: the expected source text occurs more than once.")
        }

        val end = start + anchor.length
        val startsAtLineBoundary = start == 0 || currentContent[start - 1] == '\n'
        val endsAtLineBoundary = end == currentContent.length ||
            currentContent[end] == '\n' ||
            (currentContent[end] == '\r' && currentContent.getOrNull(end + 1) == '\n')
        require(startsAtLineBoundary && endsAtLineBoundary) {
            "Patch anchor must cover complete lines. Include the full line text."
        }
        if (end < currentContent.length && anchor.endsWith("\n") != proposal.after.endsWith("\n")) {
            throw IllegalArgumentException("Patch must preserve the line ending before the following source line.")
        }

        val actualLine = currentContent.substring(0, start).count { it == '\n' } + 1
        require(actualLine == proposal.lineNumber) { "Patch line number no longer matches the source." }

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
     * Undo is allowed only while the current file is exactly the version AirFite applied and the
     * encrypted backup still hashes to the original version. External edits are never overwritten.
     */
    fun prepareUndo(
        currentContent: String,
        backupContent: String,
        expectedAppliedSha256: String,
        expectedOriginalSha256: String
    ): String {
        require(SHA256_PATTERN.matches(expectedAppliedSha256)) { "Applied fingerprint is invalid." }
        require(SHA256_PATTERN.matches(expectedOriginalSha256)) { "Backup fingerprint is invalid." }
        require(currentContent.length <= MAX_SOURCE_CHARS) { "Current file exceeds the undo limit." }
        require(backupContent.length <= MAX_SOURCE_CHARS) { "Backup exceeds the undo limit." }
        require(currentContent.none { it == '\u0000' } && backupContent.none { it == '\u0000' }) {
            "Binary files cannot be restored as text."
        }
        SensitiveFileGuard.requireSafeContent(currentContent)
        SensitiveFileGuard.requireSafeContent(backupContent)

        if (sha256(currentContent) != expectedAppliedSha256) {
            throw IllegalStateException("Undo stopped: the file has changed since AirFite applied the patch. Your backup was preserved.")
        }
        if (sha256(backupContent) != expectedOriginalSha256) {
            throw SecurityException("Undo stopped: the encrypted backup failed its integrity check.")
        }
        return backupContent
    }

    private fun buildDiffPreview(path: String, lineNumber: Int, before: String, after: String): String =
        buildString {
            append("--- a/").append(path).append('\n')
            append("+++ b/").append(path).append('\n')
            append("@@ line ").append(lineNumber).append(" @@").append('\n')
            before.removeSuffix("\n").split('\n').forEach {
                append("- ").append(it.removeSuffix("\r")).append('\n')
            }
            if (after.isNotEmpty()) {
                after.removeSuffix("\n").split('\n").forEach {
                    append("+ ").append(it.removeSuffix("\r")).append('\n')
                }
            }
        }

    fun sha256(content: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
