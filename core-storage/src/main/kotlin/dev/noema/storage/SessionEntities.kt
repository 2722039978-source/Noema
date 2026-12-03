package dev.noema.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "conversation", indices = [Index("lastActiveAt")])
data class ConversationEntity(
    @PrimaryKey val conversationId: String,
    val createdAt: Long,
    val lastActiveAt: Long,
    val title: String,
    val archivedAt: Long? = null,
    val quickSummary: String? = null,
)

@Entity(
    tableName = "turn",
    foreignKeys = [ForeignKey(ConversationEntity::class, ["conversationId"], ["conversationId"])],
    indices = [Index(value = ["conversationId", "ordinal"], unique = true)],
)
data class TurnEntity(
    @PrimaryKey val turnId: String,
    val conversationId: String,
    val ordinal: Int,
    val createdAt: Long,
    val userIntentRef: String,
    val profileId: String?,
    val profileVersion: String?,
    val modelProfileJson: String?,
    val effortPermille: Int,
    @ColumnInfo(defaultValue = "0") val toolsDisabled: Boolean = false,
    val memorySnapshotId: String? = null,
    val workspaceId: String? = null,
)

@Entity(
    tableName = "run",
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"])],
    indices = [Index(value = ["turnId"], unique = true)],
)
data class RunEntity(
    @PrimaryKey val runId: String,
    val turnId: String,
    val state: String,
    val reason: String?,
    val resumePhase: String?,
    val attempt: Int,
    val epoch: Long,
    val lastSeq: Long,
    val checkpointJson: String,
    val safeResumeRef: String?,
    val startedAt: Long,
    val endedAt: Long?,
)

@Entity(
    tableName = "run_event",
    primaryKeys = ["runId", "seq"],
    foreignKeys = [ForeignKey(RunEntity::class, ["runId"], ["runId"])],
    indices = [Index(value = ["runId", "kind", "seq"])],
)
data class RunEventEntity(
    val runId: String,
    val seq: Long,
    val kind: String,
    val occurredAt: Long,
    val observedMonotonicMs: Long?,
    val safeDataJson: String,
    val callId: String?,
    val cardId: String?,
)

@Entity(
    tableName = "message",
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"])],
    indices = [Index(value = ["turnId", "ordinal"], unique = true)],
)
data class MessageEntity(
    @PrimaryKey val messageId: String,
    val turnId: String,
    val ordinal: Int,
    val role: String,
    val visibleBody: String,
    val completionState: String,
)

@Entity(
    tableName = "context_summary",
    foreignKeys = [ForeignKey(RunEntity::class, ["runId"], ["runId"])],
    indices = [Index("runId")],
)
data class ContextSummaryEntity(
    @PrimaryKey val summaryId: String,
    val runId: String,
    val sourceRange: String,
    val text: String,
    val estimatorVersion: String,
)

@Entity(
    tableName = "invocation",
    primaryKeys = ["runId", "callId"],
    foreignKeys = [ForeignKey(RunEntity::class, ["runId"], ["runId"])],
)
data class InvocationEntity(
    val callId: String,
    val runId: String,
    val skillId: String,
    val revision: String,
    val manifestDigest: String,
    val argsDigest: String?,
    val sanitizedPlan: String?,
    val effectClass: String?,
    val state: String,
    val attempt: Int,
)

@Entity(
    tableName = "approval",
    foreignKeys = [ForeignKey(RunEntity::class, ["runId"], ["runId"])],
    indices = [Index("runId")],
)
data class ApprovalEntity(
    @PrimaryKey val approvalId: String,
    val runId: String,
    val gate: String,
    val callId: String?,
    val requestId: String?,
    val destinationOrigin: String?,
    val sourceRefs: String?,
    val requestBodyDigest: String?,
    val targetFingerprint: String,
    val epoch: Long,
    val decision: String,
    val reason: String?,
    val createdAt: Long,
    val expiresAt: Long,
    val decidedAt: Long?,
)

@Entity(
    tableName = "card",
    primaryKeys = ["cardId", "revision"],
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"])],
    indices = [Index(value = ["turnId", "cardId", "revision"])],
)
data class CardEntity(
    val cardId: String,
    val revision: Long,
    val turnId: String,
    val callId: String,
    val major: Int,
    val minor: Int,
    val kind: String,
    val payloadJson: String,
)

@Entity(
    tableName = "effect_receipt",
    foreignKeys = [ForeignKey(RunEntity::class, ["runId"], ["runId"])],
    indices = [Index(value = ["runId", "callId", "kind", "opId"], unique = true)],
)
data class EffectReceiptEntity(
    @PrimaryKey val receiptId: String,
    val runId: String,
    val callId: String,
    val opId: String?,
    val kind: String,
    val effectState: String,
    val externalRef: String?,
    val safeFactsJson: String,
    val observedAt: Long,
)
