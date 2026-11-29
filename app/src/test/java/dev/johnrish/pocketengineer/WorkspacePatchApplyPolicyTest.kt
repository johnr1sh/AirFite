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
        val updated = if (start >= 0) source.replaceRange(start, start + before.length, after) else source
        val diff = buildString {
            append("--- a/").append(path).append('\n')
            append("+++ b/").append(path).append('\n')
            append("@@ line ").append(lineNumber).append(" @@").append('\n')
            before.removeSuffix("\n").split('\n').forEach {
                append("- ").append(it.removeSuffix("\r")).append('\n')
            }
            if (after.isNotEmpty()) {
                after.removeSuffix("\n").split('\n').forEach {
                    append("+ ").append(it.removeSuffix("\r")).append('\n')
                }
            }
        }
        return WorkspacePatchProposal(
            id = "test-proposal",
            path = path,
            rationale = "Trim user input before greeting.",
            lineNumber = lineNumber,
            before = before,
            after = after,
            diffPreview = diff,
            baseSha256 = WorkspacePatchApplyPolicy.sha256(source),
            proposedSha256 = WorkspacePatchApplyPolicy.sha256(updated)
        )
    }

    @Test
    fun preparesExactReplacementAndFingerprints() {
        val plan = WorkspacePatchApplyPolicy.prepare(proposal(), original)

        assertEquals("src/Greeting.kt", plan.path)
        assertEquals(original, plan.originalContent)
        assertEquals(original.replace(anchor, replacement), plan.proposedContent)
        assertEquals(WorkspacePatchApplyPolicy.sha256(original), plan.originalSha256)
        assertEquals(WorkspacePatchApplyPolicy.sha256(plan.proposedContent), plan.proposedSha256)
    }

    @Test
    fun rejectsSourceChangedAfterPreview() {
        val changed = original.replace("Hello", "Hi")

        assertThrows(IllegalStateException::class.java) {
            WorkspacePatchApplyPolicy.prepare(proposal(), changed)
        }
    }

    @Test
    fun rejectsAmbiguousAnchor() {
        val duplicate = original + anchor
        val duplicateProposal = proposal(source = duplicate)

        assertThrows(IllegalStateException::class.java) {
            WorkspacePatchApplyPolicy.prepare(duplicateProposal, duplicate)
        }
    }

    @Test
    fun rejectsPartialLineAnchor() {
        val partial = "return \"Hello, \" + name"
        val invalid = proposal(before = partial)

        assertThrows(IllegalArgumentException::class.java) {
            WorkspacePatchApplyPolicy.prepare(invalid, original)
        }
    }

    @Test
    fun rejectsIncorrectLineNumber() {
        val invalid = proposal(lineNumber = 3)

        assertThrows(IllegalArgumentException::class.java) {
            WorkspacePatchApplyPolicy.prepare(invalid, original)
        }
    }

    @Test
    fun rejectsResultThatDoesNotMatchReviewedFingerprint() {
        val valid = proposal()
        val tampered = valid.copy(proposedSha256 = "0".repeat(64))

        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(tampered, original)
        }
    }

    @Test
    fun rejectsDiffThatDoesNotMatchTheContentBeingApproved() {
        val tampered = proposal().copy(
            diffPreview = "--- a/src/Greeting.kt\n+++ b/src/Greeting.kt\n- harmless change\n+ dangerous change\n"
        )

        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(tampered, original)
        }
    }

    @Test
    fun rejectsSensitiveTargetAndCredentialBearingSource() {
        val sensitivePath = proposal(path = ".env.production")
        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(sensitivePath, original)
        }

        val secretSource = "api_key = \"sk-abcdefghijklmnopqrstuvwxyz123456\"\n"
        val secretProposal = proposal(
            source = secretSource,
            before = secretSource,
            after = "api_key = \"\"\n",
            lineNumber = 1
        )
        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepare(secretProposal, secretSource)
        }
    }

    @Test
    fun allowsUndoOnlyForExactAppliedVersionAndIntactBackup() {
        val plan = WorkspacePatchApplyPolicy.prepare(proposal(), original)

        val restored = WorkspacePatchApplyPolicy.prepareUndo(
            currentContent = plan.proposedContent,
            backupContent = original,
            expectedAppliedSha256 = plan.proposedSha256,
            expectedOriginalSha256 = plan.originalSha256
        )

        assertEquals(original, restored)
    }

    @Test
    fun refusesUndoAfterExternalEdit() {
        val plan = WorkspacePatchApplyPolicy.prepare(proposal(), original)
        val externallyChanged = plan.proposedContent.replace("Hello", "Welcome")

        assertThrows(IllegalStateException::class.java) {
            WorkspacePatchApplyPolicy.prepareUndo(
                currentContent = externallyChanged,
                backupContent = original,
                expectedAppliedSha256 = plan.proposedSha256,
                expectedOriginalSha256 = plan.originalSha256
            )
        }
    }

    @Test
    fun refusesCorruptedBackup() {
        val plan = WorkspacePatchApplyPolicy.prepare(proposal(), original)

        assertThrows(SecurityException::class.java) {
            WorkspacePatchApplyPolicy.prepareUndo(
                currentContent = plan.proposedContent,
                backupContent = original + "// modified backup\n",
                expectedAppliedSha256 = plan.proposedSha256,
                expectedOriginalSha256 = plan.originalSha256
            )
        }
    }
}
