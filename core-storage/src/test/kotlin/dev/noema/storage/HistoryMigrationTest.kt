package dev.noema.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.sql.DriverManager

class HistoryMigrationTest {
    @Test fun realVersionEightSchemaMigratesWithLiveSearchIndexesAndLegacyImages() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { db ->
            db.createStatement().use { sql ->
                val schema = File("schemas/dev.noema.storage.NoemaDatabase/8.json").readText()
                val old = Json.parseToJsonElement(schema).jsonObject.getValue("database").jsonObject
                for (value in old.getValue("entities").jsonArray) {
                    val entity = value.jsonObject
                    val table = entity.getValue("tableName").jsonPrimitive.content
                    fun create(text: String) = sql.execute(text.replace("\${TABLE_NAME}", table))
                    create(entity.getValue("createSql").jsonPrimitive.content)
                    for (index in entity["indices"]?.jsonArray ?: JsonArray(emptyList())) {
                        create(index.jsonObject.getValue("createSql").jsonPrimitive.content)
                    }
                }
                sql.execute("PRAGMA foreign_keys=ON")
                sql.execute("INSERT INTO conversation VALUES ('chat',1,2,'old title',NULL)")
                sql.execute("INSERT INTO `turn` (turnId,conversationId,ordinal,createdAt,userIntentRef,effortPermille) VALUES ('t','chat',0,1,'m',420)")
                sql.execute("INSERT INTO message VALUES ('m','t',0,'User','original message','Complete')")
                sql.execute("INSERT INTO turn_image VALUES ('i','t',0,'image/png',X'0102')")
                sql.execute("INSERT INTO memory_block VALUES ('b','key','Project','memory body',1,1)")
                val connection = object : SQLiteConnection {
                    override fun close() = Unit
                    override fun prepare(sqlText: String): SQLiteStatement {
                        return Proxy.newProxyInstance(SQLiteStatement::class.java.classLoader,
                            arrayOf(SQLiteStatement::class.java)) { _, method, _ ->
                            when (method.name) {
                                "step" -> sql.execute(sqlText)
                                "close" -> Unit
                                else -> error("Unexpected migration call ${method.name}")
                            }
                        } as SQLiteStatement
                    }
                }
                NoemaDatabase_AutoMigration_8_9_Impl().migrate(connection)
                fun count(query: String) = sql.executeQuery(query).use { rows -> rows.next(); rows.getInt(1) }
                assertEquals(1, count("SELECT count(*) FROM conversation_fts WHERE conversation_fts MATCH 'old'"))
                assertEquals(1, count("SELECT count(*) FROM message_fts WHERE message_fts MATCH 'original'"))
                assertEquals(1, count("SELECT count(*) FROM memory_block_fts WHERE memory_block_fts MATCH 'memory'"))
                assertEquals(2, count("SELECT length(data) FROM turn_image WHERE attachmentId='i'"))
                assertEquals(1, count("SELECT count(*) FROM `turn` WHERE workspaceId IS NULL"))
                sql.execute("UPDATE message SET visibleBody='updated message' WHERE messageId='m'")
                assertEquals(0, count("SELECT count(*) FROM message_fts WHERE message_fts MATCH 'original'"))
                assertEquals(1, count("SELECT count(*) FROM message_fts WHERE message_fts MATCH 'updated'"))
                sql.execute("INSERT INTO conversation(conversationId, createdAt,lastActiveAt,title) VALUES ('keep',2,4,'真实归档前的标题')")
                sql.execute("UPDATE conversation SET rowid=90 WHERE conversationId='keep'")
                sql.execute("VACUUM")
                assertEquals(1, count("SELECT count(*) FROM conversation c WHERE c.conversationId='keep' AND c.title IN (SELECT title FROM conversation_fts WHERE conversation_fts MATCH '真实归档前的标题')"))
                assertEquals(1, count("SELECT count(*) FROM conversation WHERE instr(title,'归档') > 0"))
                sql.execute("UPDATE conversation SET archivedAt=5 WHERE conversationId='keep'")
                assertEquals(0, count("SELECT count(*) FROM conversation WHERE archivedAt IS NULL AND instr(title,'归档') > 0"))
                for (term in listOf("\"", "NEAR", "a:* OR -b", "(", "*")) {
                    db.prepareStatement("SELECT count(*) FROM conversation_fts WHERE conversation_fts MATCH ?").use {
                        it.setString(1, searchPhrase(term))
                        assertTrue(it.executeQuery().next())
                    }
                }
                sql.execute("DELETE FROM message WHERE messageId='m'")
                assertEquals(0, count("SELECT count(*) FROM message_fts WHERE message_fts MATCH 'updated'"))
                assertTrue(sql.executeQuery("PRAGMA foreign_key_check").use { !it.next() })
            }
        }
    }
}
