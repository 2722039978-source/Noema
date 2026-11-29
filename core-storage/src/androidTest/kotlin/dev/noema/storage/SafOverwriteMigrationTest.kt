package dev.noema.storage

import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SafOverwriteMigrationTest {
    @Test fun v4BackupSurvivesMigrationAndAnIndependentAttemptForTheSameDraft() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val name = "workspace-saf-migration-${UUID.randomUUID()}.db"
        val file = target.getDatabasePath(name)
        val tree = "content://fixture/tree/root"
        val source = "a".repeat(64)
        val proposed = "b".repeat(64)
        val v4 = SafOverwriteEntity(
            "op", "fixture", "root", "item", source, proposed, "first", null,
            "older-backup", source, 0, "BackupVerified", tree,
        )
        try {
            val schema = instrumentation.context.assets.open("dev.noema.storage.NoemaDatabase/4.json")
                .bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonObject.getValue("database").jsonObject }
            file.parentFile?.mkdirs()
            SQLiteDatabase.openOrCreateDatabase(file, null).use { sqlite ->
                val marker = '$' + "{TABLE_NAME}"
                for (entity in schema.getValue("entities").jsonArray.map { it.jsonObject }) {
                    val table = entity.getValue("tableName").jsonPrimitive.content
                    sqlite.execSQL(entity.getValue("createSql").jsonPrimitive.content.replace(marker, table))
                    entity["indices"]?.jsonArray?.forEach { index ->
                        sqlite.execSQL(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace(marker, table))
                    }
                }
                for (query in schema.getValue("setupQueries").jsonArray) sqlite.execSQL(query.jsonPrimitive.content)
                sqlite.execSQL("INSERT INTO conversation (conversationId,createdAt,lastActiveAt,title) VALUES ('conversation',0,0,'Test')")
                sqlite.execSQL(
                    "INSERT INTO turn (turnId,conversationId,ordinal,createdAt,userIntentRef,effortPermille) " +
                        "VALUES ('turn','conversation',0,0,'intent',0)",
                )
                sqlite.execSQL(
                    "INSERT INTO workspace VALUES ('work','SAF','Root',?,'fixture','root',3,'Granted','SafWritable',NULL,0)",
                    arrayOf(tree),
                )
                sqlite.execSQL(
                    "INSERT INTO file_op VALUES ('op','turn','work',0,'Replace','item','Item','root',1,NULL,?,NULL,1,?,NULL,NULL,NULL,'Draft',NULL)",
                    arrayOf(source, proposed),
                )
                sqlite.execSQL(
                    "INSERT INTO saf_overwrite VALUES ('op','fixture','root','item',?,?,'first',NULL,'older-backup',?,0,'BackupVerified')",
                    arrayOf(source, proposed, source),
                )
                sqlite.version = 4
            }
            val new = v4.copy(firstId = "new-first", backupId = "newer-backup", epoch = 1)
            val db = NoemaDatabase.open(target, name)
            try {
                val dao = db.workspaceDao()
                assertEquals(v4, dao.overwriteByBackup(v4.backupId))
                dao.putOverwrite(new)
                assertEquals(new, dao.overwrite("op"))
            } finally {
                db.close()
            }
            val reopened = NoemaDatabase.open(target, name)
            try {
                val dao = reopened.workspaceDao()
                assertEquals(v4, dao.overwriteByBackup(v4.backupId))
                assertEquals(new, dao.overwriteByBackup(new.backupId))
            } finally {
                reopened.close()
            }
        } finally {
            target.deleteDatabase(name)
        }
    }
}
