package dev.noema.app

import dev.noema.workspace.WorkspaceMessage
import dev.noema.workspace.WorkspaceStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class WorkspaceMessageLabelsTest {
    @Test fun bothLocalesCoverEveryReceiptAndKeepDynamicValues() {
        val english = toolTestStrings("values")
        val chinese = toolTestStrings("values-zh-rCN")
        for (message in WorkspaceMessage.entries) {
            val expected = WorkspaceStrings.Default.message(message, 17, 23)
            assertEquals(expected, chinese.text(message.label, 17, 23))
            assertNotEquals(expected, english.text(message.label, 17, 23))
        }
        assertEquals("Workspace SAF · test.txt", english.text(WorkspaceMessage.WorkspaceTarget.label, "SAF · test.txt"))
        assertEquals("index.html: 已写入并核验", chinese.text(WorkspaceMessage.WriteSummary.label, "index.html"))
    }
}
