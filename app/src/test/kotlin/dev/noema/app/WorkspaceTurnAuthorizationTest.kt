package dev.noema.app

import dev.noema.agent.AgentTurnState
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.WorkspaceEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceTurnAuthorizationTest {
    private val root = WorkspaceEntity("workspace", "SAF", "工作区", "tree", "provider",
        "root", 3, "Granted", "SafWritable", "1", 1)
    private val page = VisibleConversationPage("page", "chat") { true }
    private val registered = SessionScope.Persistent(TurnRef("chat", "turn", "run"))

    @Test
    fun onlyTheRegisteredVisibleSubmissionConsumesTheSelection() = runBlocking {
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
    fun losingThePageOrChangingTheRegisteredGrantInvalidatesTheSelection() = runBlocking {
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
    fun aHomeGrantCanBindToTheNewlyCreatedConversationOnlyOnce() = runBlocking {
        val approvals = WorkspaceTurnAuthorization()
        val home = VisibleConversationPage("home", null) { true }
        approvals.grant(home, root)
        assertEquals(root, approvals.consume(home, registered, requireNotNull(approvals.pendingFor(home)), root))
        assertNull(approvals.pendingFor(home))
    }

    @Test
    fun managedBindingFollowsTheConversationAndRevokesOlderAuthority() = runBlocking {
        val managed = root.copy(backendKind = "Managed", treeUri = null, authority = null, rootDocumentId = null)
        val approvals = WorkspaceTurnAuthorization()
        val home = VisibleConversationPage("home", null) { true }
        assertTrue(approvals.bindManaged(home, managed))
        val selection = requireNotNull(approvals.managedFor(home))
        assertTrue(selection.autoApprove)
        val attached = requireNotNull(approvals.attachManaged(home, registered, selection, managed))
        assertNull(approvals.managedFor(home))
        approvals.retainPage(null)
        assertEquals(attached, approvals.managedFor(VisibleConversationPage("restored", "chat") { true }))
        assertNull(approvals.managedFor(VisibleConversationPage("other", "other") { true }))

        assertTrue(approvals.setAutomatic(page, false))
        assertFalse(approvals.isCurrent("chat", attached))
        val manual = requireNotNull(approvals.managedFor(page))
        assertFalse(manual.autoApprove)
        assertTrue(approvals.isCurrent("chat", manual))
        assertTrue(approvals.unbind(page))
        assertFalse(approvals.isCurrent("chat", manual))
        assertNull(approvals.managedFor(page))
    }

    @Test
    fun externalBindingIsRetainedForVisibleRoundsAndRevokedOnUnbind() = runBlocking {
        val approvals = WorkspaceTurnAuthorization()
        approvals.grant(page, root)
        assertEquals(root, approvals.consume(page, registered, requireNotNull(approvals.pendingFor(page)), root))
        val bound = requireNotNull(approvals.boundFor(page))
        assertFalse(bound.autoApprove)
        assertEquals(root.lastCheckedAt, bound.safGeneration)
        assertNull(approvals.boundFor(null))
        assertNull(approvals.managedFor(page))
        assertTrue(approvals.unbind(page))
        assertFalse(approvals.isCurrent("chat", bound))
    }

    @Test
    fun safNeverAcquiresManagedPermissionsAndStillNeedsTheVisiblePage() = runBlocking {
        val approvals = WorkspaceTurnAuthorization()
        assertFalse(approvals.bindManaged(page, root))
        approvals.grant(page, root)
        assertNull(approvals.managedFor(page))
        assertNull(approvals.pendingFor(null))
        assertEquals(root, approvals.consume(page, registered, requireNotNull(approvals.pendingFor(page)), root))
        assertNull(approvals.pendingFor(page))
    }

    @Test
    fun conversationRuntimeReusesManagedBindingAcrossVisibleRoundsAndHonorsUnbind() = runBlocking {
        val managed = root.copy(backendKind = "Managed", treeUri = null, authority = null, rootDocumentId = null)
        val approvals = WorkspaceTurnAuthorization()
        val runtime = ConversationRuntime(temporary = false, parent = this,
            workspaceAuthorization = approvals, workspaceRoot = { managed.takeIf { root -> root.workspaceId == it } })
        try {
            val home = VisibleConversationPage("home", null) { true }
            assertTrue(approvals.bindManaged(home, managed))
            val id = requireNotNull(runtime.submit(null, "first", home))
            val chat = VisibleConversationPage("chat-page", id) { true }
            withTimeout(2_000) { runtime.state.first { it.conversation(id)?.turns?.last()?.state is AgentTurnState.Paused } }
            runtime.retainWorkspacePage(null)
            assertEquals(id, runtime.submit(id, "second", chat))
            withTimeout(2_000) {
                runtime.state.first { state ->
                    val turns = state.conversation(id)?.turns.orEmpty()
                    turns.size == 2 && turns.last().state is AgentTurnState.Paused
                }
            }
            val turns = requireNotNull(runtime.state.value.conversation(id)).turns
            assertEquals(listOf(managed, managed), turns.map { it.workspace })
            assertTrue(turns[0].managedBinding === turns[1].managedBinding)
            assertTrue(approvals.unbind(chat))
            assertEquals(id, runtime.submit(id, "third", chat))
            assertNull(runtime.state.value.conversation(id)?.turns?.last()?.workspace)
        } finally {
            runtime.close()
        }
    }
}
