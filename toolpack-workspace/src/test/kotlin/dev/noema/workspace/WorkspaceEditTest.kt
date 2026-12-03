package dev.noema.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceEditTest {
    @Test fun exactReplacementRetainsWhitespaceAndRejectsOverlaps() {
        val args = WorkspaceEditArguments("w", "f", "z", old_text = "aa")
        assertEquals("\ufeffz\r\nb", applyWorkspaceEdit("\ufeffaa\r\nb", args))
        assertThrows(IllegalArgumentException::class.java) { applyWorkspaceEdit("aaa", args) }
        assertThrows(IllegalArgumentException::class.java) { applyWorkspaceEdit("bb", args) }
        assertThrows(IllegalArgumentException::class.java) { applyWorkspaceEdit("aa", args.copy(startLine = 1)) }
    }

    @Test fun boundedSearchAcceptsFlatRegexAndFilenameGlobs() {
        for (anchor in listOf("^", "$", "\\A", "\\Z", "\\z", "\\G", "\\b", "\\B")) {
            for (suffix in listOf("?", "*", "+", "{2}")) {
                assertThrows(IllegalArgumentException::class.java) { safeSearchPattern(anchor + suffix, false) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) { safeSearchPattern("\\A?".repeat(40) + "x", false) }
        assertEquals("abc", safeSearchPattern("[a-z]+", true).find("123abc")?.value)
        assertThrows(IllegalArgumentException::class.java) { safeSearchPattern("(a+)+", false) }
        assertEquals(true, workspaceGlob("src/*Test.??", "src/OneTest.kt"))
        assertEquals(false, workspaceGlob("src/*Test.??", "src/OneTest.java"))
    }

    @Test fun linePatchPreservesCrLfAndDoesNotCreatePhantomTrailingLine() {
        val args = WorkspaceEditArguments("w", "f", "edited", startLine = 2, endLine = 3)
        assertEquals("a\r\nedited\r\n", applyWorkspaceEdit("a\r\nb\r\nc\r\n", args))
        assertThrows(IllegalArgumentException::class.java) { applyWorkspaceEdit("a\nb\n", args) }
    }
}
