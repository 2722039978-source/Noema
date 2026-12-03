package dev.noema.skills

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable

data class TurnRef(val conversationId: String, val turnId: String, val runId: String) {
    init { require(listOf(conversationId, turnId, runId).all { it.isNotBlank() }) }
}

sealed interface SessionScope {
    val turn: TurnRef
    data class Persistent(override val turn: TurnRef) : SessionScope
    data class Ephemeral(override val turn: TurnRef) : SessionScope
}

data class ExecutionGrantRef(val id: String, val callId: String, val epoch: Long)

/** Ports are injected into the tool at assembly. The context contains no platform object, path or raw credential. */
data class ToolExecutionContext<S : SessionScope>(
    val scope: S, val callId: String, val key: SkillKey, val grant: ExecutionGrantRef, val epoch: Long,
    /** Already scoped to this turn and selected roots. Ephemeral assembly supplies a RAM-only draft capability. */
    val workspace: ToolWorkspaceAccess<S>?,
    val inputSourceRefs: Set<String> = emptySet(),
) {
    init {
        require(callId.isNotBlank() && epoch >= 0 && grant.callId == callId && grant.epoch == epoch)
        require(workspace == null || workspace.scope == scope)
    }
}

@Serializable
data class WorkspaceFileRef(val workspaceId: String, val resourceId: String)

@Serializable
data class WorkspaceContentSource(val file: WorkspaceFileRef, val sha256: String?)

fun workspaceRootSource(workspaceId: String): String = "workspace-root:$workspaceId"
data class ToolDraftRef(val opId: String, val sha256: String, val previewRef: String)

data class WorkspaceTreeEntry(
    val resourceId: String, val name: String, val directory: Boolean, val byteCount: Long?, val path: String? = null,
)
data class ManagedWorkspaceWriteReceipt(val opId: String, val receiptRef: String, val sha256: String, val baseHash: String?)

data class WorkspacePathChange(val opId: String, val before: String?, val after: String?, val path: String)

/** Narrow upstream capability for the workspace toolpack. Writes require a live managed-workspace grant. */
interface ToolWorkspaceAccess<out S : SessionScope> {
    val scope: S
    suspend fun read(file: WorkspaceFileRef): java.io.InputStream
    suspend fun stage(opId: String, target: WorkspaceFileRef, content: java.io.InputStream): ToolDraftRef
    suspend fun list(workspaceId: String, directoryId: String?): List<WorkspaceTreeEntry> =
        throw SecurityException("Workspace listing is unavailable in this session")
    suspend fun writeText(workspaceId: String, path: String, bytes: ByteArray, callId: String): ManagedWorkspaceWriteReceipt? =
        throw SecurityException("Workspace writing is unavailable in this session")
    suspend fun managedRevision(file: WorkspaceFileRef): String? = null
    suspend fun changeManagedPath(workspaceId: String, path: String, operation: String, destination: String?,
        expectedSha256: String?, callId: String, expectedRevision: String? = null): List<WorkspacePathChange>? =
        throw SecurityException("Managed path mutations are unavailable in this session")
    /** A null expected SHA means that the target must still be absent. */
    suspend fun writeTextIfUnchanged(
        workspaceId: String, path: String, bytes: ByteArray, callId: String, expectedSha256: String?,
    ): ManagedWorkspaceWriteReceipt? = throw SecurityException("Conditional writes are unavailable in this session")
    suspend fun stageIfUnchanged(
        opId: String, target: WorkspaceFileRef, content: java.io.InputStream, expectedSha256: String,
    ): ToolDraftRef? = throw SecurityException("Conditional drafts are unavailable in this session")
}

data class ModelResult(
    val facts: String,
    val sourceRefs: List<String>,
    val workspaceParents: List<WorkspaceContentSource> = emptyList(),
    /** A live, model-only visual result. The journal stores only cards and text summaries. */
    val jpegImage: ByteArray? = null,
    val observationFingerprint: String? = null,
    val historySummary: String? = null,
)
enum class SkillFailureCode { Denied, Unavailable, InvalidArguments, LimitExceeded, VerificationFailed, EffectUnknown, Cancelled }
enum class ToolEffectState { NotDispatched, Dispatched, Verified, HandedToUser, EffectUnknown }

sealed interface SkillResult {
    data class Success(val modelResult: ModelResult, val cards: List<CardEnvelope>, val receiptRef: String) : SkillResult {
        init { require(cards.isNotEmpty() && receiptRef.isNotBlank()) }
    }
    data class Failure(
        val code: SkillFailureCode, val userMessage: String, val effectState: ToolEffectState,
        val recoveryAction: DeepLinkTarget? = null, val receiptRef: String? = null,
        val modelSafe: Boolean = false,
    ) : SkillResult
}

interface SkillTool<Arguments : Any> {
    val key: SkillKey
    val arguments: DeserializationStrategy<Arguments>
    suspend fun execute(arguments: Arguments, context: ToolExecutionContext<*>): SkillResult
}
