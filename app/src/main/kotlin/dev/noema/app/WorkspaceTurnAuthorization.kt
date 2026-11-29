package dev.noema.app

import dev.noema.skills.SessionScope
import dev.noema.storage.WorkspaceEntity

internal class VisibleConversationPage(
    val id: String,
    val conversationId: String?,
    val isVisible: () -> Boolean,
)

/** Used on the navigation/runtime thread. Consumption is inside the serialized turn registration. */
internal class WorkspaceTurnAuthorization {
    class Selection(val pageId: String, val conversationId: String?, val root: WorkspaceEntity) {
        fun matches(page: VisibleConversationPage) = pageId == page.id && conversationId == page.conversationId
    }

    private var pending: Selection? = null

    fun grant(page: VisibleConversationPage, root: WorkspaceEntity) {
        require(root.grantState == "Granted")
        pending = Selection(page.id, page.conversationId, root)
    }

    fun retainPage(pageId: String?) {
        if (pending?.pageId != pageId) pending = null
    }

    fun pendingFor(page: VisibleConversationPage?): Selection? =
        pending?.takeIf { page != null && page.isVisible() && it.matches(page) }

    fun consume(
        page: VisibleConversationPage,
        registered: SessionScope.Persistent,
        selection: Selection,
        currentRoot: WorkspaceEntity?,
    ): WorkspaceEntity? {
        if (pending !== selection || !selection.matches(page)) return null
        if (selection.conversationId != null && selection.conversationId != registered.turn.conversationId) return null
        pending = null
        return currentRoot?.takeIf { page.isVisible() && it == selection.root }
    }
}
