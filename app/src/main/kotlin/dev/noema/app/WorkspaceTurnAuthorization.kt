package dev.noema.app

import android.content.SharedPreferences
import dev.noema.skills.SessionScope
import dev.noema.storage.WorkspaceEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class VisibleConversationPage(
    val id: String,
    val conversationId: String?,
    val isVisible: () -> Boolean,
)

/** The instance identity is the revocable revision held by a live turn. */
internal class ManagedWorkspaceBinding(val workspaceId: String, val autoApprove: Boolean)

/** SAF selections are consumed at visible registration. Managed bindings are scoped to a persistent conversation. */
internal class WorkspaceTurnAuthorization(private val preferences: SharedPreferences? = null) {
    class Selection(val pageId: String, val conversationId: String?, val root: WorkspaceEntity) {
        fun matches(page: VisibleConversationPage) = pageId == page.id && conversationId == page.conversationId
    }

    private val pending = MutableStateFlow<Selection?>(null)
    val safSelection = pending.asStateFlow()
    private val bindings = MutableStateFlow(readBindings())
    val managedBindings = bindings.asStateFlow()
    private var draftPageId: String? = null

    @Synchronized
    fun grant(page: VisibleConversationPage, root: WorkspaceEntity) {
        require(root.grantState == "Granted" && root.backendKind == "SAF")
        pending.value = Selection(page.id, page.conversationId, root)
    }

    @Synchronized
    fun retainPage(pageId: String?) {
        if (pending.value?.pageId != pageId) pending.value = null
    }

    @Synchronized
    fun pendingFor(page: VisibleConversationPage?): Selection? =
        pending.value?.takeIf { page != null && page.isVisible() && it.matches(page) }

    @Synchronized
    fun consume(
        page: VisibleConversationPage,
        registered: SessionScope.Persistent,
        selection: Selection,
        currentRoot: WorkspaceEntity?,
    ): WorkspaceEntity? {
        if (pending.value !== selection || !selection.matches(page)) return null
        if (selection.conversationId != null && selection.conversationId != registered.turn.conversationId) return null
        pending.value = null
        return currentRoot?.takeIf { page.isVisible() && it == selection.root }
    }

    @Synchronized
    fun managedFor(page: VisibleConversationPage?): ManagedWorkspaceBinding? = page
        ?.takeIf { it.isVisible() && (it.conversationId != null || draftPageId == it.id) }
        ?.let { bindings.value[it.conversationId] }

    @Synchronized
    fun bindManaged(page: VisibleConversationPage, root: WorkspaceEntity, autoApprove: Boolean = true): Boolean {
        if (!page.isVisible() || root.backendKind != "Managed" || root.grantState != "Granted") return false
        if (page.conversationId == null) draftPageId = page.id
        if (pending.value?.matches(page) == true) pending.value = null
        put(page.conversationId, ManagedWorkspaceBinding(root.workspaceId, autoApprove))
        return true
    }

    @Synchronized
    fun setAutomatic(page: VisibleConversationPage, enabled: Boolean): Boolean {
        val current = managedFor(page) ?: return false
        if (current.autoApprove != enabled) put(page.conversationId, ManagedWorkspaceBinding(current.workspaceId, enabled))
        return true
    }

    @Synchronized
    fun unbind(page: VisibleConversationPage): Boolean {
        if (!page.isVisible()) return false
        if (pending.value?.matches(page) == true) pending.value = null
        if (page.conversationId == null) resetDraft() else forget(page.conversationId)
        return true
    }

    @Synchronized
    fun resetDraft() {
        draftPageId = null
        put(null, null)
    }

    @Synchronized
    fun forget(conversationId: String) {
        if (pending.value?.conversationId == conversationId) pending.value = null
        put(conversationId, null)
    }

    @Synchronized
    fun attachManaged(
        page: VisibleConversationPage, registered: SessionScope.Persistent,
        binding: ManagedWorkspaceBinding, currentRoot: WorkspaceEntity?,
    ): ManagedWorkspaceBinding? {
        if (managedFor(page) !== binding || currentRoot?.workspaceId != binding.workspaceId ||
            currentRoot.backendKind != "Managed" || currentRoot.grantState != "Granted"
        ) return null
        val conversationId = registered.turn.conversationId
        if (page.conversationId != null) return binding.takeIf { page.conversationId == conversationId }
        resetDraft()
        put(conversationId, binding)
        return binding
    }

    @Synchronized
    fun isCurrent(conversationId: String, binding: ManagedWorkspaceBinding): Boolean =
        bindings.value[conversationId] === binding

    private fun put(conversationId: String?, binding: ManagedWorkspaceBinding?) {
        bindings.value = if (binding == null) bindings.value - conversationId else bindings.value + (conversationId to binding)
        if (conversationId != null) preferences?.edit()?.apply {
            if (binding == null) remove(conversationId)
            else putString(conversationId, (if (binding.autoApprove) "1:" else "0:") + binding.workspaceId)
        }?.apply()
    }

    private fun readBindings(): Map<String?, ManagedWorkspaceBinding> = preferences?.all.orEmpty().mapNotNull { (key, value) ->
        val entry = value as? String ?: return@mapNotNull null
        val workspaceId = entry.substringAfter(':', "")
        if (!workspaceId.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) return@mapNotNull null
        val autoApprove = when (entry.substringBefore(':')) {
            "1" -> true
            "0" -> false
            else -> return@mapNotNull null
        }
        key to ManagedWorkspaceBinding(workspaceId, autoApprove)
    }.toMap()
}
