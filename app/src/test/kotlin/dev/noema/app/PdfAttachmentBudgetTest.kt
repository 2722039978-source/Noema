package dev.noema.app

import dev.noema.agent.ModelAttachment
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import org.junit.Assert.assertEquals
import org.junit.Test

class PdfAttachmentBudgetTest {
    @Test fun generatedNamesKeepAnExtensionAndRemovePathAndDirectionControls() {
        assertEquals("report.PDF", pdfFileName("report.PDF"))
        assertEquals("_a_b_.pdf", pdfFileName("../a\\b\u202e.pdf"))
        assertEquals("document.pdf", pdfFileName("..."))
    }

    @Test fun pageCountControlsBudgetAtMaximumFileSizeAndInvalidDocumentsFailClosed() {
        val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
        val attachment = ModelAttachment("pdf", "application/pdf", setOf("source"))
        val bytes = mapOf(attachment to ByteArray(4 * 1024 * 1024))
        var reads = 0
        val valid = TurnAttachmentBuffer(scope, bytes) { reads++; 2 }
        repeat(2) { assertEquals(3_000L, valid.tokens(scope, attachment)) }
        assertEquals(1, reads)
        val invalid = TurnAttachmentBuffer(scope, bytes) { null }
        assertEquals(-1L, invalid.tokens(scope, attachment))
    }
}
