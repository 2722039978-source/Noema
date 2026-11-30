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
class ModelActivationDaoTest {
    @Test
    fun deletingASelectedModelChecksTheRevisionAndKeepsOtherRowsIntact() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "delete-model-${UUID.randomUUID()}.db"
        val database = NoemaDatabase.open(context, name)
        try {
            val dao = database.modelProfileDao()
            val active = profile("active", "https://active.example")
            val other = profile("other", "https://other.example")
            assertTrue(dao.putAndSelect(active, null))
            assertTrue(dao.put(other, null))

            assertEquals(0, dao.deleteIfCurrent(active.profileId, "stale"))
            assertEquals(active.profileId, dao.observeSelected().first()?.profileId)
            assertEquals(1, dao.deleteIfCurrent(active.profileId, active.revision))
            assertNull(dao.observeSelected().first())
            assertNull(ReadOnlyModelProfiles(context, name).findEnabled(active.profileId))
            assertEquals(other, dao.find(other.profileId))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun savingAndActivatingMovesSelectionTogetherAndExposesImageMetadataToReadOnlySettings() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "activate-model-${UUID.randomUUID()}.db"
        val database = NoemaDatabase.open(context, name)
        try {
            val dao = database.modelProfileDao()
            val previous = profile("active", "https://active.example")
            val disabled = profile("disabled", "https://old.example")
            assertTrue(dao.putAndSelect(previous, null))
            assertTrue(dao.put(disabled, null))
            assertEquals(1, dao.setEnabled(disabled.profileId, false))
            val replacement = profile("replacement", "https://new.example").copy(supportsImages = true)
            assertFalse(dao.putAndSelect(replacement, disabled))
            assertNull(dao.find(replacement.profileId))
            assertEquals(previous.profileId, dao.observeSelected().first()?.profileId)

            val current = requireNotNull(dao.find(disabled.profileId))
            assertTrue(dao.putAndSelect(replacement, current))
            assertNull(dao.find(disabled.profileId))
            assertEquals(replacement.copy(selected = true), dao.observeSelected().first())
            assertFalse(requireNotNull(dao.find(previous.profileId)).selected)
            assertEquals(replacement.copy(selected = true), ReadOnlyModelProfiles(context, name).findEnabled(replacement.profileId))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun profile(id: String, origin: String) = ModelProfileEntity(
        profileId = id, title = id, provider = "CompatibleResponses", modelId = "provider-model",
        endpoint = "$origin/v1/responses", origin = origin, revision = "revision-1",
        capabilityVersion = "configured-1", reasoningMode = "EndpointDefault",
        windowTokens = 32_768, outputTokens = 4096, supportsTools = false, enabled = true, selected = false, updatedAt = 1,
    )
}
