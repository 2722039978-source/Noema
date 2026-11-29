package dev.noema.app

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskNotificationFactoryTest {
    @Test
    fun isolateStopReplyAndApprovalPendingIntents() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val notice = TaskForegroundNotice(
            "task-test-abc-1234", 7, false, TaskNoticeStage.Reasoning, replyNonce = "reply-test-abc-1234",
        )
        val normal = TaskNotifications.running(context, notice, actionsAvailable = true)
        assertEquals(2, normal.actions.size)
        assertNull(normal.actions[0].remoteInputs)
        assertEquals(TASK_REPLY_KEY, normal.actions[1].remoteInputs.single().resultKey)
        assertNotNull(normal.contentIntent)
        if (Build.VERSION.SDK_INT >= 31) {
            assertTrue(normal.actions[0].actionIntent.isImmutable)
            assertTrue(!normal.actions[1].actionIntent.isImmutable)
            assertTrue(normal.actions[1].isAuthenticationRequired)
        }
        val temporary = TaskNotifications.running(context, notice.copy(temporary = true, replyNonce = null), actionsAvailable = true)
        assertEquals(1, temporary.actions.size)
        assertNull(temporary.contentIntent)
        assertNull(temporary.actions.single().remoteInputs)
        val approval = TaskNotifications.awaitingApproval(context, notice.leaseId)
        assertTrue(approval.actions.isNullOrEmpty())
        assertNotNull(approval.contentIntent)
    }
}
