package dev.johnrish.pocketengineer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspacePatchApplyPolicyTest {
    private val original = "fun greet(name: String): String {\n    return \"Hello, \" + name\n}\n"
    private val anchor = "    return \"Hello, \" + name\n"
    private val replacement = "    return \"Hello, \" + name.trim()\n"

    private fun proposal(
        source: String = original,
        before: String = anchor,
        after: String = replacement,
        lineNumber: Int = 2,
        path: String = "src/Greeting.kt"
    ): WorkspacePatchProposal {
        val start = source.indexOf(before)
        require(start >= 0)
        val proposed = source.replaceRange(start, start + before.length, after)
        return WorkspacePatchProposal(
            id = "$path:${WorkspacePatchApplyPolicy.sha256(source)}:${WorkspacePatchApplyPolicy.sha256(proposed)}",
            path = path,
            rationale = "Improve the greeting implementation.",
            lineNumber = lineNumber,
            before = before,
            after = after,
            diffPreview = diffPreview(path, lineNumber, before, after),
            baseSha256 = WorkspacePatchApplyPolicy.sha256(source),
            proposedSha256 = WorkspacePatchApplyPolicy.sha256(proposed)
        )
    }

    @Test
    fun preparesOnlyTheExactReviewedContentAndDiff() {
        val reviewed = proposal()

        val plan = WorkspacePatchApplyPolicy.prepare(reviewed, original)

        assertEquals("src/Greeting.kt", plan.path)
        assertEquals(original, plan.originalContent)
        assertEquals(original.replace(anchor, replacement), plan.proposedContent)
        assertEquals(reviewed.baseSha256, plan.originalSha256)
        assertEquals(reviewed.proposedSha256, plan.proposedSha256)
    }

    @Test
    fun rejectsAStaleSourceBeforePreparingAPlan() {
        val reviewed = proposal()

        assertThrows(IllegalStateException::class.java) {
            WorkspacePatchApplyPolicy.prepare(reviewed, original.replace("greet", "welcome"))
        }
    }

    @Test
    fun rejectsAnAmbiguousAnchorEvenWhenTheSourceFingerprintMatches() {
        val source = "value\nvalue\n"
        val reviewed = proposal(
            source = source,
            before = "value\n",
            after = "changed\n",
            lineNumber = 1
        )

        assertThrows(IllegalStateException::class.java) {
            WorkspacePatchApplyPolicy.prepare(reviewed, source)
        }
    }

    @Test
    fun rejectsPartialLineAnchorsAndIncorrectLineNumbers() {
        val source = "prefix target suffix\n"
        val partial = proposal(
            source = source,
            before = "target",
            after = "changed",
            lineNumber = 1
        )
        assertThrows(IllegalArgumentException::class.java) {
            WorkspacePatchApplyPolicy.prepare(partial, source)
        }

        val wrongLine = proposal(lineNumber = 3)
        assertThrows(IllegalArgumentException::class.java) {
            WorkspacePatchApplyPolicy.prepare(wrongLine, original)
        }
    }

    @Test
    fun rejectsTamperedDiffAndProposedFingerprint() {
        val reviewed = proposal()
        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(
                reviewed.copy(diffPreview = reviewed.diffPreview.replace("name.trim()", "name.lowercase()")),
                original
            )
        }
        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(
                reviewed.copy(proposedSha256 = WorkspacePatchApplyPolicy.sha256("different")),
                original
            )
        }
    }

    @Test
    fun acceptsWholeLineAnchorsThatIncludeTheirTrailingTerminator() {
        val source = "first()\\nsecond()\\nthird()"
        val reviewed = proposal(
            source = source,
            before = "second()\\n",
            after = "updated()\\n",
            lineNumber = 2
        )

        assertEquals(
            "first()\\nupdated()\\nthird()",
            WorkspacePatchApplyPolicy.prepare(reviewed, source).proposedContent
        )
    }

    @Test
    fun acceptsTheFinalWholeLineWhenTheFileHasNoTrailingTerminator() {
        val source = "first()\\nsecond()"
        val reviewed = proposal(
            source = source,
            before = "second()",
            after = "updated()",
            lineNumber = 2
        )

        assertEquals(
            "first()\\nupdated()",
            WorkspacePatchApplyPolicy.prepare(reviewed, source).proposedContent
        )
    }

    @Test
    fun preservesCrLfAndCrOnlySourceWhenPreparingTheReplacement() {
        val crlfSource = "first\r\nsecond()\r\n"
        val crlf = proposal(
            source = crlfSource,
            before = "second()\r\n",
            after = "third()\r\n",
            lineNumber = 2
        )
        assertEquals(
            "first\r\nthird()\r\n",
            WorkspacePatchApplyPolicy.prepare(crlf, crlfSource).proposedContent
        )

        val crSource = "first\rsecond()\r"
        val crOnly = proposal(
            source = crSource,
            before = "second()\r",
            after = "third()\r",
            lineNumber = 2
        )
        assertEquals(
            "first\rthird()\r",
            WorkspacePatchApplyPolicy.prepare(crOnly, crSource).proposedContent
        )
    }

    @Test
    fun rejectsBinaryAndCredentialBearingSources() {
        val binary = proposal(
            source = "first\u0000second\n",
            before = "first\u0000second\n",
            after = "changed\n",
            lineNumber = 1
        )
        assertThrows(IllegalArgumentException::class.java) {
            WorkspacePatchApplyPolicy.prepare(binary, "first\u0000second\n")
        }

        val secretSource = "api_key = \"sk-abcdefghijklmnopqrstuvwxyz0123456789\"\n"
        val secret = proposal(
            source = secretSource,
            before = secretSource,
            after = "api_key = \"redacted-placeholder\"\n",
            lineNumber = 1
        )
        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(secret, secretSource)
        }
    }

    @Test
    fun rejectsNonCanonicalOrSensitivePaths() {
        val traversal = proposal(path = "../outside.kt")
        assertThrows(IllegalArgumentException::class.java) {
            WorkspacePatchApplyPolicy.prepare(traversal, original)
        }

        val sensitive = proposal(path = "config/secrets.properties")
        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(sensitive, original)
        }
    }

    @Test
    fun allowsUndoOnlyWhenCurrentAndBackupFingerprintsMatch() {
        val reviewed = proposal()
        val plan = WorkspacePatchApplyPolicy.prepare(reviewed, original)

        val restored = WorkspacePatchApplyPolicy.prepareUndo(
            currentContent = plan.proposedContent,
            backupContent = plan.originalContent,
            expectedAppliedSha256 = plan.proposedSha256,
            expectedOriginalSha256 = plan.originalSha256
        )

        assertEquals(original, restored)
    }

    @Test
    fun refusesUndoAfterExternalEditsOrBackupCorruption() {
        val reviewed = proposal()
        val plan = WorkspacePatchApplyPolicy.prepare(reviewed, original)

        assertThrows(IllegalStateException::class.java) {
            WorkspacePatchApplyPolicy.prepareUndo(
                currentContent = plan.proposedContent + "// external edit\n",
                backupContent = plan.originalContent,
                expectedAppliedSha256 = plan.proposedSha256,
                expectedOriginalSha256 = plan.originalSha256
            )
        }
        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepareUndo(
                currentContent = plan.proposedContent,
                backupContent = "corrupted backup",
                expectedAppliedSha256 = plan.proposedSha256,
                expectedOriginalSha256 = plan.originalSha256
            )
        }
    }

    private fun diffPreview(path: String, lineNumber: Int, before: String, after: String): String =
        buildString {
            append("--- a/").append(path).append('\n')
            append("+++ b/").append(path).append('\n')
            append("@@ line ").append(lineNumber).append(" @@").append('\n')
            splitLines(before).forEach { append("- ").append(it).append('\n') }
            if (after.isNotEmpty()) {
                splitLines(after).forEach { append("+ ").append(it).append('\n') }
            }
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
}
