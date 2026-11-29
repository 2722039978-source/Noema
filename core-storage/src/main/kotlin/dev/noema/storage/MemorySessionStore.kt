package dev.noema.storage

import dev.noema.agent.AppendResult
import dev.noema.agent.JournalEntry
import dev.noema.agent.JournalUpdate
import dev.noema.agent.RunCheckpoint
import dev.noema.skills.SessionScope
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef
import dev.noema.skills.WorkspaceFileRef
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/** The only dependencies in this container are bounded RAM buffers and the RAM journal. */
class MemorySessionStore(
    private val maxDraftBytes: Int = minOf(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8).toInt(),
) : SessionStore.Ephemeral {
    private data class Draft(val target: WorkspaceFileRef, val bytes: ByteArray, val ref: ToolDraftRef)
    private class Container(val journal: RamTurnJournal<SessionScope.Ephemeral>) {
        val drafts = linkedMapOf<String, Draft>()
    }

    private val lock = Any()
    private val turns = mutableMapOf<SessionScope.Ephemeral, Container>()
    private var allocated = 0

    init { require(maxDraftBytes > 0) }

    override suspend fun open(): SessionScope.Ephemeral = open(null)

    suspend fun open(conversationId: String?): SessionScope.Ephemeral = synchronized(lock) {
        if (conversationId != null) require(turns.keys.any { it.turn.conversationId == conversationId })
        val scope = SessionScope.Ephemeral(TurnRef(conversationId ?: id(), id(), id()))
        turns[scope] = Container(RamTurnJournal(scope))
        scope
    }

    override suspend fun append(update: JournalUpdate<SessionScope.Ephemeral>): AppendResult =
        container(update.scope)?.journal?.append(update) ?: AppendResult.Stale(0)

    override suspend fun checkpoint(scope: SessionScope.Ephemeral): RunCheckpoint<SessionScope.Ephemeral>? =
        container(scope)?.journal?.checkpoint(scope)

    override fun observe(scope: SessionScope.Ephemeral, afterSeq: Long): Flow<JournalEntry> =
        observeTimed(scope, afterSeq).map { it.entry }

    fun observeTimed(scope: SessionScope.Ephemeral, afterSeq: Long = 0): Flow<StoredJournalEntry> = flow {
        require(afterSeq >= 0)
        container(scope)?.journal?.let { emitAll(it.observeTimed(scope, afterSeq)) }
    }

    suspend fun reviewPaused(scope: SessionScope.Ephemeral) = container(scope)?.journal?.resumeBeforeExecution()

    fun workspaceId(scope: SessionScope.Ephemeral): String = "memory:${scope.turn.turnId}"

    override suspend fun workspace(scope: SessionScope.Ephemeral): ToolWorkspaceAccess<SessionScope.Ephemeral> {
        requireNotNull(container(scope))
        return object : ToolWorkspaceAccess<SessionScope.Ephemeral> {
            override val scope = scope

            override suspend fun read(file: WorkspaceFileRef): InputStream = synchronized(lock) {
                requireWorkspace(scope, file)
                val draft = requireNotNull(requireNotNull(turns[scope]).drafts.values.lastOrNull { it.target == file })
                clearableInput(draft.bytes)
            }

            override suspend fun stage(opId: String, target: WorkspaceFileRef, content: InputStream): ToolDraftRef {
                requireWorkspace(scope, target)
                require(opId.isNotBlank())
                val bytes = boundedRead(content)
                try {
                    return synchronized(lock) {
                        val current = requireNotNull(turns[scope])
                        val existing = current.drafts[opId]
                        if (existing != null) {
                            require(existing.target == target && existing.bytes.contentEquals(bytes))
                            bytes.fill(0)
                            return@synchronized existing.ref
                        }
                        require(bytes.size <= maxDraftBytes - allocated) { "Temporary drafts exceed the memory budget" }
                        val ref = ToolDraftRef(opId, sha256(bytes), id())
                        current.drafts[opId] = Draft(target, bytes, ref)
                        allocated += bytes.size
                        ref
                    }
                } catch (failure: Exception) {
                    bytes.fill(0)
                    throw failure
                }
            }
        }
    }

    fun readDraft(scope: SessionScope.Ephemeral, previewRef: String): InputStream? = synchronized(lock) {
        turns[scope]?.drafts?.values?.firstOrNull { it.ref.previewRef == previewRef }?.let { clearableInput(it.bytes) }
    }

    override suspend fun discard(scope: SessionScope.Ephemeral) {
        val removed = synchronized(lock) {
            turns.remove(scope)?.also { container ->
                container.drafts.values.forEach { draft ->
                    allocated -= draft.bytes.size
                    draft.bytes.fill(0)
                }
                container.drafts.clear()
            }
        }
        removed?.journal?.discard()
    }

    suspend fun clear() {
        val owners = synchronized(lock) { turns.keys.toList() }
        owners.forEach { discard(it) }
    }

    private fun container(scope: SessionScope.Ephemeral): Container? = synchronized(lock) { turns[scope] }

    private fun requireWorkspace(scope: SessionScope.Ephemeral, target: WorkspaceFileRef) {
        require(target.workspaceId == workspaceId(scope) && target.resourceId.isNotBlank())
    }

    private fun boundedRead(content: InputStream): ByteArray {
        val buffer = ByteArray(8192)
        val output = object : ByteArrayOutputStream() { fun clear() { buf.fill(0) } }
        try {
            while (true) {
                val count = content.read(buffer)
                if (count < 0) break
                require(count <= maxDraftBytes - output.size()) { "Temporary draft exceeds the memory budget" }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        } finally {
            buffer.fill(0)
            output.clear()
        }
    }

    private fun clearableInput(bytes: ByteArray): InputStream = object : ByteArrayInputStream(bytes.copyOf()) {
        override fun close() {
            buf.fill(0)
            skip(available().toLong())
        }
    }

    private companion object {
        fun id(): String = UUID.randomUUID().toString()
        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
    }
}
