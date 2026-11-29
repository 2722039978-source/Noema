package dev.noema.app

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.WorkspaceEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceTurnAuthorizationTest {
    private val root = WorkspaceEntity("workspace", "SAF", "工作区", "tree", "provider",
        "root", 3, "Granted", "SafWritable", "1", 1)
    private val page = VisibleConversationPage("page", "chat") { true }
    private val registered = SessionScope.Persistent(TurnRef("chat", "turn", "run"))

    @Test
    fun onlyTheRegisteredVisibleSubmissionConsumesTheSelection() {
        val approvals = WorkspaceTurnAuthorization()
        approvals.grant(page, root)
        assertNull(approvals.pendingFor(null)) // Notification input has no visible page.
        assertNull(approvals.pendingFor(VisibleConversationPage("other", "chat") { true }))
        assertNull(approvals.pendingFor(VisibleConversationPage("page", "other-chat") { true }))
        val beforeFailure = requireNotNull(approvals.pendingFor(page))
        // A rejected/failed turn registration never enters the consumption path.
        assertEquals(beforeFailure, approvals.pendingFor(page))
        assertEquals(root, approvals.consume(page, registered, beforeFailure, root))
        assertNull(approvals.consume(page, registered, beforeFailure, root))
        assertNull(approvals.pendingFor(page))
    }

    @Test
    fun losingThePageOrChangingTheRegisteredGrantInvalidatesTheSelection() {
        val approvals = WorkspaceTurnAuthorization()
        var visible = true
        val owner = VisibleConversationPage("page", "chat") { visible }
        approvals.grant(owner, root)
        val approved = requireNotNull(approvals.pendingFor(owner))
        visible = false
        assertNull(approvals.consume(owner, registered, approved, root))
        visible = true
        assertNull(approvals.pendingFor(owner))

        for (changed in listOf(null, root.copy(grantState = "Revoked"), root.copy(lastCheckedAt = 2))) {
            approvals.grant(owner, root)
            assertNull(approvals.consume(owner, registered, requireNotNull(approvals.pendingFor(owner)), changed))
            assertNull(approvals.pendingFor(owner))
        }

        approvals.grant(owner, root)
        approvals.retainPage("different")
        assertNull(approvals.pendingFor(owner))
        approvals.grant(owner, root)
        approvals.retainPage(null)
        assertNull(approvals.pendingFor(owner))
    }

    @Test
    fun aHomeGrantCanBindToTheNewlyCreatedConversationOnlyOnce() {
        val approvals = WorkspaceTurnAuthorization()
        val home = VisibleConversationPage("home", null) { true }
        approvals.grant(home, root)
        assertEquals(root, approvals.consume(home, registered, requireNotNull(approvals.pendingFor(home)), root))
        assertNull(approvals.pendingFor(home))
    }
}
