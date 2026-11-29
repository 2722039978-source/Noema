package dev.noema.storage

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Opens only the model configuration table, without starting Room, migrations or history recovery. */
class ReadOnlyModelProfiles(context: Context, databaseName: String = NoemaDatabase.DefaultName) {
    private val file = context.applicationContext.getDatabasePath(databaseName)

    suspend fun enabled(): List<ModelProfileEntity> = query(
        "enabled = 1", emptyArray(), "selected DESC, title COLLATE NOCASE, profileId",
    )

    suspend fun findEnabled(id: String): ModelProfileEntity? =
        query("enabled = 1 AND profileId = ?", arrayOf(id), null).singleOrNull()

    private suspend fun query(selection: String, arguments: Array<String>, order: String?): List<ModelProfileEntity> =
        withContext(Dispatchers.IO) {
            if (!file.isFile) return@withContext emptyList()
            try {
                val flags = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                SQLiteDatabase.openDatabase(file.path, null, flags).use { db ->
                    // Use SQLite's built-in NOCASE collation, with no localized collation metadata writes.
                    db.query("model_profile", null, selection, arguments, null, null, order).use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.profile()) }
                    }
                }
            } catch (_: SQLiteException) {
                emptyList()
            }
        }

    private fun Cursor.profile(): ModelProfileEntity {
        fun number(name: String) = getInt(getColumnIndexOrThrow(name))
        fun text(name: String) = getString(getColumnIndexOrThrow(name))
        val window = getColumnIndexOrThrow("windowTokens")
        val approval = getColumnIndex("temporaryApproval")
        val images = getColumnIndex("supportsImages")
        return ModelProfileEntity(
            profileId = text("profileId"), title = text("title"), provider = text("provider"), modelId = text("modelId"),
            endpoint = text("endpoint"), origin = text("origin"), revision = text("revision"),
            capabilityVersion = text("capabilityVersion"), reasoningMode = text("reasoningMode"),
            windowTokens = if (isNull(window)) null else getInt(window), outputTokens = number("outputTokens"),
            supportsTools = number("supportsTools") == 1, enabled = number("enabled") == 1,
            selected = number("selected") == 1, updatedAt = getLong(getColumnIndexOrThrow("updatedAt")),
            temporaryApproval = if (approval >= 0 && !isNull(approval)) getString(approval) else null,
            supportsImages = images >= 0 && getInt(images) == 1,
        )
    }
}
