package dev.noema.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ModelProfileDaoTest {
    @Test
    fun coldReadOnlyModelLoadSeesApprovalAndRevocationWithoutCreatingHistoryOrDatabase() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "private-model-read-${UUID.randomUUID()}.db"
        val file = context.getDatabasePath(name)
        val reader = ReadOnlyModelProfiles(context, name)
        val row = profile("configured").copy(provider = "CompatibleChat",
            endpoint = "https://example.test/v1/chat/completions", origin = "https://example.test")
        try {
            assertTrue(reader.enabled().isEmpty())
            assertFalse(file.exists())
            withDatabase(context, name) { database ->
                val dao = database.modelProfileDao()
                assertTrue(dao.put(row, null))
                assertEquals(1, dao.select(row.profileId))
                assertEquals(1, dao.setTemporaryApproval(row.profileId, row.revision, row.revision, "consent"))
                assertTrue(database.sessionDao().recent(1, 0).isEmpty())
            }
            val before = file.readBytes()
            val sidecars = listOf("-wal", "-shm").map { java.io.File(file.path + it) }
            val existing = sidecars.map { it.exists() }
            assertEquals("consent", reader.enabled().single().temporaryApproval)
            assertTrue(before.contentEquals(file.readBytes()))
            assertEquals(existing, sidecars.map { it.exists() })
            withDatabase(context, name) { database ->
                val dao = database.modelProfileDao()
                assertEquals(1, dao.setTemporaryApproval(row.profileId, row.revision, "revoked", null))
                assertEquals(0, dao.setTemporaryApproval(row.profileId, row.revision, row.revision, "stale"))
                assertNull(reader.findEnabled(row.profileId)?.temporaryApproval)
                assertEquals("revoked", reader.findEnabled(row.profileId)?.revision)
                assertEquals(1, dao.setEnabled(row.profileId, false))
                assertNull(reader.findEnabled(row.profileId))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun coldLegacyWalWithoutPublishedProfilesRemainsUnopened() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "legacy-wal-" + UUID.randomUUID() + ".db"
        val file = context.getDatabasePath(name)
        try {
            android.database.sqlite.SQLiteDatabase.openDatabase(file.path, null,
                android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY or
                    android.database.sqlite.SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { db ->
                db.execSQL("CREATE TABLE legacy_history(id INTEGER PRIMARY KEY)")
                db.execSQL("INSERT INTO legacy_history VALUES(1)")
            }
            val before = file.readBytes()
            assertEquals(2, before[18].toInt())
            val sidecars = listOf("-wal", "-shm", ".profiles").map { java.io.File(file.path + it) }
            val previous = sidecars.map { if (it.exists()) it.readBytes().toList() else null }
            assertTrue(ReadOnlyModelProfiles(context, name).enabled().isEmpty())
            assertTrue(before.contentEquals(file.readBytes()))
            assertEquals(previous, sidecars.map { if (it.exists()) it.readBytes().toList() else null })
        } finally { context.deleteDatabase(name) }
    }

    @Test fun missingModelTableInLegacyRollbackDatabaseIsReadWithoutMutation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "legacy-private-models-" + UUID.randomUUID() + ".db"
        val file = context.getDatabasePath(name)
        try {
            android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.rawQuery("PRAGMA journal_mode=DELETE", null).use { result ->
                    assertTrue(result.moveToFirst())
                    assertEquals("delete", result.getString(0))
                }
                db.execSQL("CREATE TABLE legacy_history(id INTEGER PRIMARY KEY)")
            }
            val before = file.readBytes()
            assertTrue(ReadOnlyModelProfiles(context, name).enabled().isEmpty())
            assertTrue(before.contentEquals(file.readBytes()))
            for (suffix in listOf("-wal", "-shm", ".profiles")) assertFalse(java.io.File(file.path + suffix).exists())
        } finally { context.deleteDatabase(name) }
    }

    @Test
    fun selectedProfilePersistsAndStaleEditsCannotRestoreOrReplaceSelection() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "model-profiles-test-${UUID.randomUUID()}.db"
        val first = profile("m1")
        val second = profile("m2")
        try {
            withDatabase(context, name) { database ->
                val dao = database.modelProfileDao()
                assertTrue(dao.put(first, null))
                assertTrue(dao.put(second, null))
                assertNull(dao.observeSelected().first())
                assertEquals(1, dao.select(first.profileId))
                assertEquals(0, dao.select("unknown"))
                assertEquals(first.profileId, dao.observeSelected().first()?.profileId)
                assertEquals(2, dao.select(second.profileId))
                assertFalse(dao.put(second.copy(revision = "overwritten"), expectedRevision = "stale"))
                assertTrue(dao.put(second.copy(title = "updated", revision = "r2"), expectedRevision = second.revision))
                assertEquals("updated", dao.observeSelected().first()?.title)
                assertEquals(second.profileId, dao.observeSelected().first()?.profileId)
            }
            withDatabase(context, name) { database ->
                val dao = database.modelProfileDao()
                assertEquals(second.profileId, dao.observeSelected().first()?.profileId)
                assertEquals(1, dao.setEnabled(second.profileId, false))
                assertEquals(0, dao.select(second.profileId))
                assertNull(dao.observeSelected().first())
                assertEquals(2, dao.observeAll().first().size)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun movingEndpointsRetiresTheOldProfileAndReturningUsesANewIdentity() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "model-origin-test-${UUID.randomUUID()}.db"
        val first = profile("first")
        val second = profile("new-origin").copy(
            provider = "CompatibleResponses", endpoint = "https://model.example/v1/responses", origin = "https://model.example",
        )
        val returned = profile("returned-origin")
        try {
            withDatabase(context, name) { database ->
                val dao = database.modelProfileDao()
                assertTrue(dao.put(first, null))
                assertEquals(1, dao.select(first.profileId))
                assertFalse(dao.put(first.copy(origin = second.origin, endpoint = second.endpoint), first.revision))
                assertFalse(dao.moveToOrigin(first.profileId, "stale", second))
                assertEquals(first.profileId, dao.observeSelected().first()?.profileId)
                assertTrue(dao.moveToOrigin(first.profileId, first.revision, second))
                assertNull(dao.observe(first.profileId).first())
                assertEquals(second.profileId, dao.observeSelected().first()?.profileId)
                assertTrue(dao.moveToOrigin(second.profileId, second.revision, returned))
                assertEquals(returned.profileId, dao.observeSelected().first()?.profileId)
                assertNull(dao.observe(first.profileId).first())
                assertNull(dao.observe(second.profileId).first())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    private suspend fun withDatabase(context: Context, name: String, block: suspend (NoemaDatabase) -> Unit) {
        val database = NoemaDatabase.open(context, name)
        try {
            block(database)
        } finally {
            database.close()
        }
    }

    private fun profile(id: String) = ModelProfileEntity(
        profileId = id, title = id, provider = "OpenAi", modelId = "gpt-6.2-sol",
        endpoint = "https://api.openai.com/v1/responses", origin = "https://api.openai.com", revision = "r1",
        capabilityVersion = "official-2026-11-29", reasoningMode = "OpenAiFourLevels",
        windowTokens = 1_050_000, outputTokens = 4096, supportsTools = true, enabled = true, selected = false, updatedAt = 1,
    )
}
