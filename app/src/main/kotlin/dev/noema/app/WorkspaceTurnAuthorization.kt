package dev.noema.app

import androidx.core.content.edit

import android.content.SharedPreferences
import dev.noema.storage.WorkspaceBindingDao
import dev.noema.storage.WorkspaceBindingEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
internal class ManagedWorkspaceBinding(val workspaceId: String, val autoApprove: Boolean, val safGeneration: Long? = null)

/** SAF selections are consumed at visible registration. Managed bindings are scoped to a persistent conversation. */
internal class WorkspaceTurnAuthorization(
    private val dao: WorkspaceBindingDao? = null,
    private val legacy: SharedPreferences? = null,
) {
    private val changes = Mutex()
    private var loaded = false

    suspend fun load() = changes.withLock { loadLocked() }

    private suspend fun loadLocked() {
        if (loaded) return
        if (dao != null) {
            for ((id, binding) in readBindings()) if (id != null) dao.importManaged(id, binding.workspaceId, binding.autoApprove)
            bindings.value = dao.list().associate { it.conversationId to ManagedWorkspaceBinding(it.workspaceId, it.autoApprove, it.safGeneration) }
            legacy?.edit { clear() }
        }
        loaded = true
    }

    class Selection(val pageId: String, val conversationId: String?, val root: WorkspaceEntity) {
        fun matches(page: VisibleConversationPage) = pageId == page.id && conversationId == page.conversationId
    }

    private val pending = MutableStateFlow<Selection?>(null)
    val safSelection = pending.asStateFlow()
    private val bindings = MutableStateFlow<Map<String?, ManagedWorkspaceBinding>>(emptyMap())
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

    suspend fun consume(
        page: VisibleConversationPage, registered: SessionScope.Persistent,
        selection: Selection, currentRoot: WorkspaceEntity?,
    ): WorkspaceEntity? = changes.withLock {
        loadLocked()
        if (pending.value !== selection || !selection.matches(page)) return@withLock null
        if (selection.conversationId != null && selection.conversationId != registered.turn.conversationId) return@withLock null
        pending.value = null
        val root = currentRoot?.takeIf { page.isVisible() && it == selection.root } ?: return@withLock null
        put(registered.turn.conversationId, ManagedWorkspaceBinding(root.workspaceId, false, root.lastCheckedAt))
        root
    }

    fun boundFor(page: VisibleConversationPage?): ManagedWorkspaceBinding? =
        page?.takeIf { it.isVisible() && (it.conversationId != null || draftPageId == it.id) }
            ?.let { bindings.value[it.conversationId] }

    @Synchronized
    fun managedFor(page: VisibleConversationPage?): ManagedWorkspaceBinding? =
        boundFor(page)?.takeIf { it.safGeneration == null }

    suspend fun bindManaged(page: VisibleConversationPage, root: WorkspaceEntity, autoApprove: Boolean = true): Boolean =
        changes.withLock {
            loadLocked()
            if (!page.isVisible() || root.backendKind != "Managed" || root.grantState != "Granted") return@withLock false
            if (page.conversationId == null) draftPageId = page.id
            if (pending.value?.matches(page) == true) pending.value = null
            put(page.conversationId, ManagedWorkspaceBinding(root.workspaceId, autoApprove))
            true
        }

    suspend fun setAutomatic(page: VisibleConversationPage, enabled: Boolean): Boolean = changes.withLock {
        loadLocked()
        val current = managedFor(page) ?: return@withLock false
        if (current.autoApprove != enabled) put(page.conversationId, ManagedWorkspaceBinding(current.workspaceId, enabled))
        true
    }

    suspend fun unbind(page: VisibleConversationPage): Boolean = changes.withLock {
        loadLocked()
        if (!page.isVisible()) return@withLock false
        if (pending.value?.matches(page) == true) pending.value = null
        if (page.conversationId == null) resetDraft() else put(page.conversationId, null)
        true
    }

    fun resetDraft() {
        draftPageId = null
        bindings.value = bindings.value - null
    }

    fun forget(conversationId: String) {
        if (pending.value?.conversationId == conversationId) pending.value = null
        bindings.value = bindings.value - conversationId
    }

    suspend fun attachManaged(
        page: VisibleConversationPage, registered: SessionScope.Persistent,
        binding: ManagedWorkspaceBinding, currentRoot: WorkspaceEntity?,
    ): ManagedWorkspaceBinding? = changes.withLock {
        loadLocked()
        if (managedFor(page) !== binding || currentRoot?.workspaceId != binding.workspaceId ||
            currentRoot.backendKind != "Managed" || currentRoot.grantState != "Granted"
        ) return@withLock null
        val conversationId = registered.turn.conversationId
        if (page.conversationId != null) return@withLock binding.takeIf { page.conversationId == conversationId }
        resetDraft()
        put(conversationId, binding)
        binding
    }

    @Synchronized
    fun isCurrent(conversationId: String, binding: ManagedWorkspaceBinding): Boolean =
        bindings.value[conversationId] === binding

    private suspend fun put(conversationId: String?, binding: ManagedWorkspaceBinding?) {
        bindings.value = bindings.value - conversationId
        if (conversationId != null) {
            if (binding == null) dao?.remove(conversationId)
            else dao?.put(WorkspaceBindingEntity(conversationId, binding.workspaceId, binding.autoApprove, binding.safGeneration))
        }
        if (binding != null) bindings.value = bindings.value + (conversationId to binding)
    }

    private fun readBindings(): Map<String?, ManagedWorkspaceBinding> = legacy?.all.orEmpty().mapNotNull { (key, value) ->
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
