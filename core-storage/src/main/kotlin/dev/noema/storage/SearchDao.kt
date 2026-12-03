package dev.noema.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import androidx.sqlite.db.SupportSQLiteDatabase

@Fts4(tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "conversation_fts")
data class ConversationFts(val title: String)

@Fts4(tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "message_fts")
data class MessageFts(val visibleBody: String)

@Fts4(tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "memory_block_fts")
data class MemoryBlockFts(val title: String, val content: String)

@Fts4(tokenizer = FtsOptions.TOKENIZER_UNICODE61)
@Entity(tableName = "artifact_fts")
data class ArtifactFts(val name: String)

private const val TitleHit = """(c.title IN (SELECT title FROM conversation_fts WHERE conversation_fts MATCH :phrase)
    OR instr(lower(c.title), lower(:query)) > 0)"""
private const val MessageHit = """(m.visibleBody IN (SELECT visibleBody FROM message_fts WHERE message_fts MATCH :phrase)
    OR instr(lower(m.visibleBody), lower(:query)) > 0)"""

// Only the bound phrase enters MATCH. The substring predicate keeps literal punctuation and CJK searchable.
internal fun searchPhrase(text: String) = "\"" + text.replace('"', ' ').replace('\u0000', ' ') + "\""

@Dao
interface SearchDao {
    @Query("SELECT c.* FROM conversation c WHERE c.archivedAt IS NULL AND $TitleHit ORDER BY c.lastActiveAt DESC, c.conversationId LIMIT :limit OFFSET :offset")
    suspend fun titles(query: String, limit: Int, offset: Int, phrase: String = searchPhrase(query)): List<ConversationEntity>

    @Query("SELECT m.* FROM message m JOIN turn t ON t.turnId = m.turnId JOIN conversation c ON t.conversationId = c.conversationId " +
        "WHERE c.archivedAt IS NULL AND $MessageHit ORDER BY t.createdAt DESC, m.messageId LIMIT :limit OFFSET :offset")
    suspend fun messages(query: String, limit: Int, offset: Int, phrase: String = searchPhrase(query)): List<MessageEntity>

    @Query("SELECT c.* FROM conversation c WHERE c.archivedAt IS NULL AND ($TitleHit OR c.conversationId IN " +
        "(SELECT t.conversationId FROM turn t JOIN message m ON m.turnId = t.turnId WHERE $MessageHit)) " +
        "ORDER BY c.lastActiveAt DESC, c.conversationId LIMIT :limit")
    suspend fun conversations(query: String, limit: Int, phrase: String = searchPhrase(query)): List<ConversationEntity>

    @Query("""SELECT m.* FROM memory_block m WHERE (m.title, m.content) IN
        (SELECT title, content FROM memory_block_fts WHERE memory_block_fts MATCH :phrase)
        OR instr(lower(m.title), lower(:query)) > 0 OR instr(lower(m.content), lower(:query)) > 0
        ORDER BY m.updatedAt DESC, m.blockId LIMIT :limit OFFSET :offset""")
    suspend fun memory(query: String, limit: Int, offset: Int, phrase: String = searchPhrase(query)): List<MemoryBlockEntity>

    @Query("""SELECT a.* FROM artifact a JOIN turn t ON t.turnId = a.turnId JOIN conversation c ON t.conversationId = c.conversationId
        WHERE c.archivedAt IS NULL AND (a.name IN (SELECT name FROM artifact_fts WHERE artifact_fts MATCH :phrase)
        OR instr(lower(a.name), lower(:query)) > 0)
        ORDER BY a.createdAt DESC, a.artifactId LIMIT :limit OFFSET :offset""")
    suspend fun artifacts(query: String, limit: Int, offset: Int, phrase: String = searchPhrase(query)): List<ArtifactEntity>
}

private fun buildSearchIndexes(execute: (String) -> Unit) {
    for ((table, columns) in mapOf("conversation" to listOf("title"), "message" to listOf("visibleBody"),
        "memory_block" to listOf("title", "content"), "artifact" to listOf("name"))) {
        val index = table + "_fts"
        val fields = columns.joinToString()
        val insert = "INSERT INTO $index($fields)"
        val newValues = columns.joinToString { "NEW.$it" }
        val sameContent = columns.joinToString(" AND ") { "$it = OLD.$it" }
        val finalized = if (table == "message") " WHERE NEW.completionState != 'Streaming'" else ""
        val oldFinalized = if (table == "message") " AND OLD.completionState != 'Streaming'" else ""
        val add = "$insert SELECT $newValues$finalized"
        // Store a multiset of searchable values with docids independent of base-table rowids.
        val remove = "DELETE FROM $index WHERE rowid = (SELECT rowid FROM $index WHERE $sameContent$oldFinalized LIMIT 1)"
        val updates = if (table == "message") "$fields, completionState" else fields
        val existing = if (table == "message") " WHERE completionState != 'Streaming'" else ""
        for (suffix in listOf("insert", "delete", "update", "content_update")) execute("DROP TRIGGER IF EXISTS " + index + "_" + suffix)
        execute("DELETE FROM $index")
        execute("$insert SELECT $fields FROM $table$existing")
        execute("CREATE TRIGGER " + index + "_insert AFTER INSERT ON $table BEGIN $add; END")
        execute("CREATE TRIGGER " + index + "_delete AFTER DELETE ON $table BEGIN $remove; END")
        execute("CREATE TRIGGER " + index + "_content_update AFTER UPDATE OF $updates ON $table BEGIN $remove; $add; END")
    }
}

class SearchMigration : AutoMigrationSpec {
    override fun onPostMigrate(connection: SQLiteConnection) = buildSearchIndexes(connection::execSQL)
}

internal object SearchOnCreate : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) = buildSearchIndexes(db::execSQL)

    override fun onOpen(db: SupportSQLiteDatabase) {
        val current = db.query("SELECT 1 FROM sqlite_master WHERE type='trigger' AND name='message_fts_content_update'").use { it.moveToFirst() }
        if (current) return
        db.beginTransaction()
        try {
            buildSearchIndexes(db::execSQL)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
