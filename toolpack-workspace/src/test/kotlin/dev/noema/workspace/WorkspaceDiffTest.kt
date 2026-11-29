package dev.noema.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceDiffTest {
    @Test fun alignsUnchangedLinesAroundRealAddsAndRemoves() {
        val comparison = WorkspaceDiff.compare(
            "first\nold\nkeep\nrepeat\nrepeat\nlast\n".encodeToByteArray(),
            "first\nnew\nkeep\nrepeat\nextra\nrepeat\nlast\n".encodeToByteArray(),
        ) as WorkspaceComparison.Text
        assertEquals(2, comparison.addedLines)
        assertEquals(1, comparison.removedLines)
        assertEquals(
            listOf(
                Triple(DiffLineKind.Removed, 2, null),
                Triple(DiffLineKind.Added, null, 2),
                Triple(DiffLineKind.Added, null, 5),
            ),
            comparison.lines.filter { it.kind != DiffLineKind.Context }.map { Triple(it.kind, it.oldNumber, it.newNumber) },
        )
    }

    @Test fun missingAndEmptyHaveDifferentIdentitiesAndHashes() {
        val created = WorkspaceDiff.compare(null, byteArrayOf()) as WorkspaceComparison.Text
        assertNull(created.before)
        assertEquals(0L, created.after?.byteCount)
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", created.after?.sha256)
        assertEquals(0, created.addedLines)
    }

    @Test fun newlineAndFinalTerminatorChangesRemainRealLineChanges() {
        val comparison = WorkspaceDiff.compare("line\r\nlast\r\n".encodeToByteArray(), "line\nlast".encodeToByteArray())
            as WorkspaceComparison.Text
        assertEquals(2, comparison.addedLines)
        assertEquals(2, comparison.removedLines)
        assertNotEquals(comparison.before?.sha256, comparison.after?.sha256)
        assertEquals(listOf(LineEnding.CrLf, LineEnding.CrLf), comparison.lines.filter { it.kind == DiffLineKind.Removed }.map { it.ending })
        assertEquals(listOf(LineEnding.Lf, LineEnding.None), comparison.lines.filter { it.kind == DiffLineKind.Added }.map { it.ending })
    }

    @Test fun recognizesDocumentByteOrderMarksAndRejectsMalformedUtf8() {
        val bom = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "你好".toByteArray(Charsets.UTF_16LE)
        val text = WorkspaceDiff.compare(bom, "你好".encodeToByteArray()) as WorkspaceComparison.Text
        assertEquals(0, text.addedLines)
        assertEquals(0, text.removedLines)
        assertNotEquals(text.before?.sha256, text.after?.sha256)
        val binary = WorkspaceDiff.compare(byteArrayOf(0xC3.toByte(), 0x28), null) as WorkspaceComparison.Summary
        assertEquals(DiffPreviewLimit.NonText, binary.reason)
    }

    @Test fun extensiveUnrelatedChangesReturnVerifiedHashesWithoutInventingLineNumbers() {
        val old = (1..2000).joinToString("\n") { "before $it" }.encodeToByteArray()
        val proposed = (1..2000).joinToString("\n") { "after $it" }.encodeToByteArray()
        val summary = WorkspaceDiff.compare(old, proposed) as WorkspaceComparison.Summary
        assertEquals(DiffPreviewLimit.Size, summary.reason)
        assertEquals(old.size.toLong(), summary.before?.byteCount)
        assertEquals(proposed.size.toLong(), summary.after?.byteCount)
    }
}
