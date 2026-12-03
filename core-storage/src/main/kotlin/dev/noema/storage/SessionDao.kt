package dev.noema.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

private const val ConversationTurns = "(SELECT turnId FROM `turn` WHERE conversationId = :id)"
private const val ConversationRuns = "(SELECT runId FROM run WHERE turnId IN $ConversationTurns)"
private const val ConversationFileOperations = "(SELECT opId FROM file_op WHERE turnId IN $ConversationTurns)"

data class QuickSourceRow(val turnId: String, val role: String, val body: String)

data class LibraryCardRow(val title: String, val cardId: String, val turnId: String, val runId: String, val callId: String, val payloadJson: String)

@Dao
interface SessionDao {
    @Query("""SELECT conversation.title, card.cardId, card.turnId, run.runId, card.callId, card.payloadJson
        FROM card JOIN run ON run.turnId = card.turnId JOIN turn ON turn.turnId = card.turnId
        JOIN conversation ON conversation.conversationId = turn.conversationId
        WHERE conversation.archivedAt IS NULL AND card.kind IN (:kinds)
        AND card.revision = (SELECT MAX(c.revision) FROM card c WHERE c.cardId = card.cardId)
        ORDER BY turn.createdAt DESC, card.cardId""")
    fun cardsOfKinds(kinds: List<String>): Flow<List<LibraryCardRow>>

    @Query("SELECT safeDataJson FROM run_event WHERE kind='Usage' ORDER BY rowid LIMIT :limit OFFSET :offset")
    suspend fun usagePage(limit: Int, offset: Int): List<String>

    @Query("""SELECT t.turnId, m.role, substr(m.visibleBody, 1, 1024) AS body
        FROM `turn` t JOIN message m ON t.turnId=m.turnId
        WHERE t.turnId IN (SELECT turnId FROM `turn` WHERE conversationId=:id ORDER BY ordinal DESC LIMIT 8)
        AND length(m.visibleBody)>0 AND (m.role='User' OR (m.role='Assistant' AND m.completionState='Complete'
          AND t.workspaceId IS NULL AND t.memorySnapshotId IS NULL
          AND NOT EXISTS (SELECT 1 FROM file_op f WHERE f.turnId=t.turnId)
          AND NOT EXISTS (SELECT 1 FROM card c WHERE c.turnId=t.turnId)
          AND NOT EXISTS (SELECT 1 FROM turn_image i WHERE i.turnId=t.turnId)
          AND NOT EXISTS (SELECT 1 FROM turn_image_blob i WHERE i.turnId=t.turnId)
          AND NOT EXISTS (SELECT 1 FROM invocation i JOIN run r ON r.runId=i.runId WHERE r.turnId=t.turnId)))
        ORDER BY t.ordinal, m.ordinal""")
    suspend fun quickSources(id: String): List<QuickSourceRow>

    @Query("SELECT * FROM `turn` WHERE conversationId=:id ORDER BY ordinal DESC LIMIT 1")
    suspend fun lastTurn(id: String): TurnEntity?

    @Insert suspend fun insert(conversation: ConversationEntity)
    @Insert suspend fun insert(turn: TurnEntity)
    @Insert suspend fun insert(run: RunEntity)
    @Query("UPDATE message SET visibleBody = visibleBody || :delta WHERE turnId = :turnId AND role = 'Assistant'")
    suspend fun appendAssistantText(turnId: String, delta: String): Int
    @Insert suspend fun insert(message: MessageEntity)
    @Insert suspend fun insertImageBlob(image: TurnImageBlobEntity)
    @Insert suspend fun insertImages(images: List<TurnImageEntity>)
    @Insert suspend fun insert(events: List<RunEventEntity>)
    @Insert suspend fun insert(summary: ContextSummaryEntity)
    @Insert suspend fun insert(card: CardEntity)
    @Update suspend fun update(run: RunEntity)
    @Upsert suspend fun upsert(invocation: InvocationEntity)
    @Upsert suspend fun upsert(approval: ApprovalEntity)
    @Upsert suspend fun upsert(receipt: EffectReceiptEntity)

    @Query("SELECT * FROM conversation WHERE conversationId = :id AND archivedAt IS NULL")
    suspend fun conversation(id: String): ConversationEntity?

    @Query("SELECT * FROM conversation WHERE archivedAt IS NULL ORDER BY lastActiveAt DESC, conversationId LIMIT :limit OFFSET :offset")
    suspend fun recent(limit: Int, offset: Int): List<ConversationEntity>

    @Query("UPDATE conversation SET lastActiveAt = :at WHERE conversationId = :id")
    suspend fun touch(id: String, at: Long)

    @Query("UPDATE conversation SET quickSummary = :summary WHERE conversationId = :id")
    suspend fun updateSummary(id: String, summary: String): Int

    @Query("UPDATE conversation SET title = :title WHERE conversationId = :id AND archivedAt IS NULL")
    suspend fun renameConversation(id: String, title: String): Int

    @Query("""SELECT blobHash FROM artifact UNION SELECT sha256 FROM turn_image_blob
        UNION SELECT blobHash FROM document_head WHERE blobHash IS NOT NULL
        UNION SELECT baseBlob FROM file_op WHERE baseBlob IS NOT NULL
        UNION SELECT proposedBlob FROM file_op WHERE proposedBlob IS NOT NULL
        UNION SELECT postHash FROM provider_receipt WHERE postHash IS NOT NULL
        UNION SELECT backupHash FROM saf_overwrite""")
    suspend fun referencedHashes(): List<String>

    @Query("SELECT sha256 FROM blob")
    suspend fun blobHashes(): List<String>

    @Query("DELETE FROM blob WHERE sha256 = :hash")
    suspend fun deleteBlob(hash: String)

    @Query("""SELECT turnId || '/' || opId || '/proposed-' || proposedHash FROM standalone_draft
        UNION SELECT turnId || '/' || opId || '/proposed-' || proposedHash FROM file_op WHERE proposedHash IS NOT NULL
        UNION SELECT f.turnId || '/' || f.opId || '/history/' || s.backupId FROM saf_overwrite s JOIN file_op f ON s.opId=f.opId
        UNION SELECT f.turnId || '/' || f.opId || '/proposed-' || s.proposedHash FROM saf_overwrite s JOIN file_op f ON s.opId=f.opId""")
    suspend fun draftKeys(): List<String>

    @Query("SELECT artifactId || '/' || name FROM artifact")
    suspend fun exportKeys(): List<String>

    @Query("DELETE FROM conversation WHERE conversationId = :id")
    suspend fun deleteConversation(id: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM file_op WHERE turnId IN $ConversationTurns AND (commitState IN ('Applying','EffectUnknown') OR undoState IN ('Undoing','EffectUnknown')))")
    suspend fun hasInFlightWorkspaceEffect(id: String): Boolean

    @Query("DELETE FROM run_event WHERE runId IN $ConversationRuns")
    suspend fun deleteRunEvents(id: String)

    @Query("DELETE FROM context_summary WHERE runId IN $ConversationRuns")
    suspend fun deleteSummaries(id: String)

    @Query("DELETE FROM invocation WHERE runId IN $ConversationRuns")
    suspend fun deleteInvocations(id: String)

    @Query("DELETE FROM approval WHERE runId IN $ConversationRuns")
    suspend fun deleteApprovals(id: String)

    @Query("DELETE FROM effect_receipt WHERE runId IN $ConversationRuns")
    suspend fun deleteEffectReceipts(id: String)

    @Query("DELETE FROM run WHERE turnId IN $ConversationTurns")
    suspend fun deleteRuns(id: String)

    @Query("DELETE FROM message WHERE turnId IN $ConversationTurns")
    suspend fun deleteMessages(id: String)

    @Query("DELETE FROM card WHERE turnId IN $ConversationTurns")
    suspend fun deleteCards(id: String)

    @Query("DELETE FROM artifact WHERE turnId IN $ConversationTurns")
    suspend fun deleteArtifacts(id: String)

    @Query("DELETE FROM cua_audit WHERE turnId IN $ConversationTurns")
    suspend fun deleteCuaAudits(id: String)

    @Query("DELETE FROM batch_item WHERE opId IN $ConversationFileOperations OR batchId IN (SELECT batchId FROM batch WHERE turnId IN $ConversationTurns)")
    suspend fun deleteWorkspaceBatchItems(id: String)

    @Query("DELETE FROM batch WHERE turnId IN $ConversationTurns")
    suspend fun deleteWorkspaceBatches(id: String)

    @Query("DELETE FROM saf_overwrite WHERE opId IN $ConversationFileOperations")
    suspend fun deleteWorkspaceBackups(id: String)

    @Query("DELETE FROM provider_receipt WHERE opId IN $ConversationFileOperations")
    suspend fun deleteProviderReceipts(id: String)

    @Query("DELETE FROM file_op WHERE turnId IN $ConversationTurns")
    suspend fun deleteWorkspaceOperations(id: String)

    @Query("DELETE FROM `turn` WHERE conversationId = :id")
    suspend fun deleteTurns(id: String)

    @Query("UPDATE `turn` SET memorySnapshotId = :snapshotId WHERE turnId = :turnId")
    suspend fun setMemorySnapshot(turnId: String, snapshotId: String?)

    @Query("SELECT COALESCE(MAX(ordinal), -1) FROM `turn` WHERE conversationId = :id")
    suspend fun lastOrdinal(id: String): Int

    @Query("SELECT * FROM `turn` WHERE turnId = :id")
    suspend fun turn(id: String): TurnEntity?

    @Query("SELECT * FROM `turn` WHERE conversationId = :id ORDER BY ordinal")
    suspend fun turns(id: String): List<TurnEntity>

    @Query("SELECT * FROM run WHERE turnId = :id")
    suspend fun runForTurn(id: String): RunEntity?

    @Query("""SELECT run.* FROM run JOIN `turn` ON `turn`.turnId = run.turnId
        WHERE run.runId = :runId AND run.turnId = :turnId AND `turn`.conversationId = :conversationId""")
    suspend fun ownedRun(conversationId: String, turnId: String, runId: String): RunEntity?

    @Query("""SELECT run.lastSeq FROM run JOIN `turn` ON `turn`.turnId = run.turnId
        WHERE run.runId = :runId AND run.turnId = :turnId AND `turn`.conversationId = :conversationId""")
    fun watermark(conversationId: String, turnId: String, runId: String): Flow<Long?>

    @Query("SELECT * FROM run WHERE state IN ('Input', 'Reasoning', 'Tooling', 'AwaitingApproval', 'Executing')")
    suspend fun interrupted(): List<RunEntity>

    @Query("SELECT * FROM run_event WHERE runId = :runId AND seq > :afterSeq ORDER BY seq LIMIT :limit")
    suspend fun events(runId: String, afterSeq: Long, limit: Int): List<RunEventEntity>

    @Query("SELECT * FROM message WHERE messageId = :id AND turnId = :turnId AND role = 'User'")
    suspend fun input(id: String, turnId: String): MessageEntity?

    @Query("""SELECT attachmentId, mime, byteCount FROM (
        SELECT attachmentId, mime, ordinal, length(data) AS byteCount FROM turn_image WHERE turnId = :turnId
        UNION ALL SELECT i.attachmentId, i.mime, i.ordinal, b.byteCount FROM turn_image_blob i
        JOIN blob b ON b.sha256 = i.sha256 WHERE i.turnId = :turnId) ORDER BY ordinal""")
    suspend fun images(turnId: String): List<TurnImageMetadata>

    @Query("SELECT sha256 FROM turn_image_blob WHERE turnId = :turnId AND attachmentId = :attachmentId")
    suspend fun imageHash(turnId: String, attachmentId: String): String?

    @Query("SELECT substr(data, :offset, :size) FROM turn_image WHERE turnId = :turnId AND attachmentId = :attachmentId")
    suspend fun imageSlice(turnId: String, attachmentId: String, offset: Int, size: Int): ByteArray?

    @Query("SELECT * FROM message WHERE turnId = :turnId AND ordinal = 1 AND role = 'Assistant'")
    suspend fun assistant(turnId: String): MessageEntity?

    @Update suspend fun update(message: MessageEntity)

    @Query("SELECT * FROM run_event WHERE runId = :runId AND kind IN ('StateChanged','UserSteering','PublicSummary','ToolTiming','ToolFailed','EffectRecorded','Usage') ORDER BY seq")
    suspend fun transcriptMetadata(runId: String): List<RunEventEntity>

    @Query("UPDATE `turn` SET workspaceId = :workspaceId WHERE turnId = :turnId")
    suspend fun bindWorkspace(turnId: String, workspaceId: String)

    @Query("""SELECT * FROM conversation WHERE archivedAt IS NULL AND
        (lastActiveAt < :time OR (lastActiveAt = :time AND conversationId > :id))
        ORDER BY lastActiveAt DESC, conversationId LIMIT :limit""")
    suspend fun before(time: Long, id: String, limit: Int): List<ConversationEntity>

    @Query("UPDATE message SET completionState = :state WHERE turnId = :turnId AND role = 'Assistant'")
    suspend fun settleAssistant(turnId: String, state: String)

    @Query("DELETE FROM message WHERE turnId = :turnId AND role = 'Assistant' AND completionState = 'Interrupted'")
    suspend fun clearInterruptedAssistant(turnId: String)

    @Query("""
        UPDATE `turn` SET profileId = :profileId, profileVersion = :revision, modelProfileJson = :profileJson
        WHERE turnId = :turnId AND modelProfileJson IS NULL
    """)
    suspend fun bindResumeProfile(turnId: String, profileId: String, revision: String, profileJson: String): Int

    @Query("SELECT * FROM invocation WHERE runId = :runId AND callId = :callId")
    suspend fun invocation(runId: String, callId: String): InvocationEntity?

    @Query("SELECT COUNT(*) FROM invocation WHERE runId = :runId")
    suspend fun invocationCount(runId: String): Int

    @Query("SELECT * FROM effect_receipt WHERE runId = :runId ORDER BY observedAt, receiptId")
    suspend fun receipts(runId: String): List<EffectReceiptEntity>

    @Query("UPDATE approval SET decision = :decision, decidedAt = :at WHERE runId = :runId AND approvalId = :id AND decision = 'Pending'")
    suspend fun resolveApproval(runId: String, id: String, decision: String, at: Long)

    @Query("UPDATE approval SET decision = 'Expired', decidedAt = :at WHERE runId = :runId AND decision = 'Pending'")
    suspend fun expireApprovals(runId: String, at: Long)

    @Query("SELECT * FROM card WHERE cardId = :cardId ORDER BY revision DESC LIMIT 1")
    suspend fun card(cardId: String): CardEntity?

    @Query("""SELECT card.* FROM card WHERE turnId = :turnId AND revision =
        (SELECT MAX(previous.revision) FROM card AS previous WHERE previous.cardId = card.cardId)
        ORDER BY cardId""")
    suspend fun cards(turnId: String): List<CardEntity>
}
