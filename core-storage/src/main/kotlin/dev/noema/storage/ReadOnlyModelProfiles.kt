package dev.noema.storage

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Opens only the model configuration table, without starting Room, migrations or history recovery. */
class ReadOnlyModelProfiles(context: Context, databaseName: String = NoemaDatabase.DefaultName) {
    private val file = context.applicationContext.getDatabasePath(databaseName)

    private val snapshot = ModelProfileSnapshot.forDatabase(file)

    suspend fun enabled(): List<ModelProfileEntity> = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext emptyList()
        snapshot.read()?.let { return@withContext it }
        // Pre-snapshot databases in rollback mode support a direct read without creating any WAL files.
        val rollback = try {
            java.io.RandomAccessFile(file, "r").use { it.seek(18); it.read() == 1 && it.read() == 1 }
        } catch (_: java.io.IOException) { false }
        if (!rollback) return@withContext emptyList()
        try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS) {
                throw android.database.sqlite.SQLiteDatabaseCorruptException("Cannot read model configuration")
            }.use { db ->
                db.query("model_profile", null, "enabled = 1", null, null, null, "selected DESC, title COLLATE NOCASE, profileId")
                    .use { rows -> buildList { while (rows.moveToNext()) add(rows.profile()) } }
            }
        } catch (_: android.database.sqlite.SQLiteException) { emptyList() }
    }

    suspend fun findEnabled(id: String): ModelProfileEntity? = enabled().singleOrNull { it.profileId == id }
}

internal fun Cursor.profile(): ModelProfileEntity {
    fun number(name: String) = getInt(getColumnIndexOrThrow(name))
    fun text(name: String) = getString(getColumnIndexOrThrow(name))
    val window = getColumnIndexOrThrow("windowTokens")
    val approval = getColumnIndex("temporaryApproval")
    val images = getColumnIndex("supportsImages")
    val quick = getColumnIndex("quickSelected")
    return ModelProfileEntity(
        profileId = text("profileId"), title = text("title"), provider = text("provider"), modelId = text("modelId"),
        endpoint = text("endpoint"), origin = text("origin"), revision = text("revision"),
        capabilityVersion = text("capabilityVersion"), reasoningMode = text("reasoningMode"),
        windowTokens = if (isNull(window)) null else getInt(window), outputTokens = number("outputTokens"),
        supportsTools = number("supportsTools") == 1, enabled = number("enabled") == 1,
        selected = number("selected") == 1, updatedAt = getLong(getColumnIndexOrThrow("updatedAt")),
        temporaryApproval = if (approval >= 0 && !isNull(approval)) getString(approval) else null,
        supportsImages = images >= 0 && getInt(images) == 1,
        quickSelected = quick >= 0 && getInt(quick) == 1,
    )
}
