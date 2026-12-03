package dev.noema.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.JournalUpdate
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.ScopedEvent
import dev.noema.agent.DeliveryOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MemoryAndHistoryStoreTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun memoryValidationStableIdentityAndEnabledFiltering() = runBlocking {
        withDatabase(Room.inMemoryDatabaseBuilder(context, NoemaDatabase::class.java).build()) { db ->
            val memory = RoomMemoryBlockStore(db) { 123L }
            assertNull(memory.upsert("bad key", "Bad", "text"))
            assertNull(memory.upsert("long", "Title", "x".repeat(4_001)))
            val created = requireNotNull(memory.upsert("pref", "偏好", "Kotlin"))
            assertEquals(listOf(created), memory.enabled())
            assertTrue(memory.setEnabled(created.blockId, false))
            val changed = requireNotNull(memory.upsert("pref", "偏好", "Java"))
            assertEquals(created.blockId, changed.blockId)
            assertFalse(changed.enabled)
            assertEquals(emptyList<MemoryBlockEntity>(), memory.enabled())
            assertEquals("Java", memory.blocks.first().single().content)
            assertTrue(memory.delete("pref"))
            assertFalse(memory.delete("pref"))
            assertTrue(memory.blocks.first().isEmpty())
        }
    }

    @Test
    fun presetMemoryTitlesFollowLocaleAndPreserveEditedOrUserCreatedLabels() = runBlocking {
        withDatabase(Room.inMemoryDatabaseBuilder(context, NoemaDatabase::class.java).build()) { db ->
            val english = context.createConfigurationContext(android.content.res.Configuration(context.resources.configuration).apply {
                setLocale(java.util.Locale.ENGLISH)
            }).resources
            val memory = RoomMemoryBlockStore(db, displayResources = { english })
            val key = "personal-preferences"
            val legacy = english.getString(R.string.legacy_seed_preferences)
            db.memoryBlockDao().put(MemoryBlockEntity(key, key, legacy, "", true, 1))
            val title = english.getString(R.string.memory_seed_preferences)
            assertEquals(title, memory.list().single().title)
            assertEquals(key, memory.search(title).single().key)
            assertEquals("My notes", memory.upsert(key, "My notes", "edited")?.title)
            assertEquals(legacy, memory.upsert("custom", legacy, "mine")?.title)
            assertEquals(setOf("My notes", legacy), memory.list().map { it.title }.toSet())
        }
    }

    @Test
    fun renameAndDeleteAreScopedAndClearDependentRunRows() = runBlocking {
        withDatabase(Room.inMemoryDatabaseBuilder(context, NoemaDatabase::class.java).build()) { db ->
            val sessions = RoomPersistentSessionStore(db, AndroidWorkspaceStore(context, db))
            suspend fun open(title: String) = sessions.openTurn(PersistentTurnInput(null, title, "input", ReasoningEffort(), null,
                listOf(TurnImageInput("image-$title", "image/jpeg", byteArrayOf(1)))))
            val first = open("first")
            val other = open("other")
            val id = first.turn.conversationId
            val inputId = requireNotNull(db.sessionDao().turn(first.turn.turnId)).userIntentRef
            sessions.append(JournalUpdate(first, 0, listOf(ScopedEvent(first, AgentEvent.StateChanged(AgentTurnState.Input))),
                RunCheckpoint(first, AgentTurnState.Input, null)))
            assertFalse(sessions.renameConversation(id, "  "))
            assertFalse(sessions.renameConversation("unknown", "renamed"))
            assertTrue(sessions.renameConversation(id, "  新标题  "))
            assertEquals("新标题", sessions.conversation(id)?.title)
            assertTrue(sessions.deleteConversation(id))
            assertFalse(sessions.deleteConversation(id))
            assertNull(sessions.conversation(id))
            assertNull(sessions.resume(first.turn))
            assertNull(db.sessionDao().input(inputId, first.turn.turnId))
            assertTrue(db.sessionDao().images(first.turn.turnId).isEmpty())
            assertTrue(db.sessionDao().events(first.turn.runId, 0, 100).isEmpty())
            assertEquals("other", sessions.conversation(other.turn.conversationId)?.title)
            assertEquals(listOf(other.turn.conversationId), sessions.history().map { it.conversationId })
        }
    }

    @Test
    fun reopeningRoomPreservesMoreThan128TurnsInConversationOrderWithRecaps() = runBlocking {
        val name = "history-reopen-${UUID.randomUUID()}.db"
        try {
            var conversationId: String? = null
            withDatabase(NoemaDatabase.open(context, name)) { db ->
                val sessions = RoomPersistentSessionStore(db, AndroidWorkspaceStore(context, db))
                repeat(130) { index ->
                    val turn = sessions.openTurn(PersistentTurnInput(conversationId, "历史", "输入 $index", ReasoningEffort(), null))
                    conversationId = turn.turn.conversationId
                    if (index == 0) {
                        val settled = AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList())
                        sessions.append(JournalUpdate(turn, 0, listOf(
                            ScopedEvent(turn, AgentEvent.ToolTiming("first-call", 10, "index.html: 已写入")),
                            ScopedEvent(turn, AgentEvent.StateChanged(settled)),
                        ), RunCheckpoint(turn, settled, null)))
                    }
                }
            }
            withDatabase(NoemaDatabase.open(context, name)) { db ->
                val sessions = RoomPersistentSessionStore(db, AndroidWorkspaceStore(context, db))
                val restored = requireNotNull(sessions.conversation(requireNotNull(conversationId)))
                assertEquals((0 until 130).map { "输入 $it" }, restored.turns.map { it.input })
                assertEquals(AgentEvent.ToolTiming("first-call", 10, "index.html: 已写入"),
                    restored.turns.first().events.first().entry.event)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun migrateVersionSevenInPlaceAndSeedOnlyOnce() = migrateAndCheck(7)

    @Test
    fun migrateVersionEightAndBackfillSearchIndexesInPlace() = migrateAndCheck(8)

    private fun migrateAndCheck(version: Int) = runBlocking {
        val name = "memory-migration-${UUID.randomUUID()}.db"
        val schema = InstrumentationRegistry.getInstrumentation().context.assets
            .open("dev.noema.storage.NoemaDatabase/$version.json").bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        try {
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { legacy ->
                val entities = schema.getJSONArray("entities")
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    legacy.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) {
                        legacy.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                val setup = schema.getJSONArray("setupQueries")
                for (i in 0 until setup.length()) legacy.execSQL(setup.getString(i))
                legacy.execSQL("INSERT INTO conversation VALUES ('legacy', 1, 2, '旧版本对话', NULL)")
                legacy.execSQL("INSERT INTO `turn` (turnId, conversationId, ordinal, createdAt, userIntentRef, effortPermille) VALUES ('old-turn', 'legacy', 0, 1, 'old-user', 400)")
                legacy.execSQL("INSERT INTO message VALUES ('old-user', 'old-turn', 0, 'User', '已有消息', 'Complete')")
                legacy.execSQL("INSERT INTO turn_image VALUES ('old-image', 'old-turn', 0, 'image/png', X'02')")
                if (version == 8) {
                    legacy.execSQL("INSERT INTO memory_block VALUES ('p','personal-preferences','Preferences','indexed memory',1,1)")
                    legacy.execSQL("INSERT INTO memory_block VALUES ('l','long-term-project','Project','',1,1)")
                }
                legacy.version = version
            }
            withDatabase(NoemaDatabase.open(context, name)) { db ->
                assertEquals("旧版本对话", db.sessionDao().conversation("legacy")?.title)
                assertEquals("legacy", db.searchDao().titles("旧版本对话", 10, 0).single().conversationId)
                assertEquals("old-user", db.searchDao().messages("已有消息", 10, 0).single().messageId)
                if (version == 8) assertEquals("p", db.searchDao().memory("indexed", 10, 0).single().blockId)
                db.sessionDao().renameConversation("legacy", "updated title")
                assertTrue(db.searchDao().titles("旧版本对话", 10, 0).isEmpty())
                assertEquals("legacy", db.searchDao().titles("updated", 10, 0).single().conversationId)
                val search = db.searchDao()
                val writer = db.openHelper.writableDatabase
                writer.execSQL("UPDATE conversation SET rowid=90 WHERE conversationId='legacy'")
                writer.execSQL("VACUUM")
                assertEquals("legacy", search.conversations("有消", 10).single().conversationId)
                assertEquals("legacy", search.titles("updated", 10, 0).single().conversationId)
                db.sessionDao().renameConversation("legacy", "literal \"quote\" % _")
                assertEquals("legacy", search.conversations("\"quote\" % _", 10).single().conversationId)
                assertTrue(search.titles("NEAR (:*)", 10, 0).isEmpty())
                writer.execSQL("UPDATE conversation SET archivedAt=3 WHERE conversationId='legacy'")
                assertTrue(search.conversations("有消", 10).isEmpty())
                assertTrue(search.messages("已有消息", 10, 0).isEmpty())
                assertTrue(search.titles("quote", 10, 0).isEmpty())
                assertNull(db.sessionDao().turn("old-turn")?.workspaceId)
                assertEquals("已有消息", db.sessionDao().input("old-user", "old-turn")?.visibleBody)
                assertEquals("old-image", db.sessionDao().images("old-turn").single().attachmentId)
                assertNull(db.sessionDao().turn("old-turn")?.memorySnapshotId)
                val memory = RoomMemoryBlockStore(db)
                assertEquals(setOf("personal-preferences", "long-term-project"), memory.list().map { it.key }.toSet())
                for (block in memory.list()) assertTrue(memory.delete(block.key))
            }
            withDatabase(NoemaDatabase.open(context, name)) { db ->
                assertTrue(RoomMemoryBlockStore(db).list().isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun withDatabase(db: NoemaDatabase, block: suspend (NoemaDatabase) -> Unit) {
        try {
            block(db)
        } finally {
            db.close()
        }
    }
}
