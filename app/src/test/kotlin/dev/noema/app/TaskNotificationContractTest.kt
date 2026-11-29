package dev.noema.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskNotificationContractTest {
    @Test
    fun quickReplyIsBoundedOrdinaryTextIncludingWordsThatLookLikeApproval() {
        assertEquals("我同意", taskReplyText("  我同意  "))
        assertEquals("追加下一项", taskReplyText("追加下一项"))
        assertEquals("line\nline", taskReplyText("line\nline"))
        assertNull(taskReplyText("  \n "))
        assertNull(taskReplyText("bad\u0000text"))
        assertNull(taskReplyText("码".repeat(800)))
    }

    @Test
    fun temporaryNotificationDoesNotRevealThePhaseOrCounts() {
        val first = TaskForegroundNotice("lease-temp-123456", 0, true, TaskNoticeStage.Preparing)
        val later = first.copy(stage = TaskNoticeStage.Executing, verifiedCount = 3, totalCount = 7)
        assertEquals(taskNoticeContent(first), taskNoticeContent(later))
        assertTrue(taskNoticeContent(later).indeterminate)
        val ordinary = taskNoticeContent(later.copy(temporary = false))
        assertFalse(ordinary.indeterminate)
        assertEquals(3, ordinary.verified)
        assertEquals(7, ordinary.total)
    }
}
