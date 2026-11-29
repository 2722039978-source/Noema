package dev.noema.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationInputTest {
    @Test fun acknowledgementWordsAreOnlyQueuedOnceAsText() {
        val inbox = NotificationInput(4L, "visible-lease")
        assertFalse(inbox.accept(3L, "visible-lease", "我同意"))
        assertFalse(inbox.accept(4L, "wrong-lease", "我同意"))
        assertTrue(inbox.accept(4L, "visible-lease", " 我同意 "))
        assertFalse(inbox.accept(4L, "visible-lease", "另一个请求"))
        assertEquals("我同意", inbox.takeQueued())
        assertNull(inbox.takeQueued())
    }

    @Test fun replacingTheServiceLeaseInvalidatesTheOldNonceAndBoundsNewInput() {
        val inbox = NotificationInput(4L, "old-lease")
        inbox.refresh("new-lease")
        assertFalse(inbox.accept(4L, "old-lease", "继续"))
        assertFalse(inbox.accept(4L, "new-lease", " ".repeat(20)))
        assertFalse(inbox.accept(4L, "new-lease", "x".repeat(2_049)))
        assertFalse(inbox.accept(4L, "new-lease", "secret\u0000data"))
        assertTrue(inbox.accept(4L, "new-lease", "新问题\n第二行"))
        assertEquals("新问题\n第二行", inbox.takeQueued())
    }
}
