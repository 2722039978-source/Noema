package dev.noema.app

import dev.noema.storage.CredentialBinding
import dev.noema.storage.CredentialWrite
import dev.noema.storage.CredentialWriteFailure
import dev.noema.storage.KeyStorageChoice
import dev.noema.storage.ModelProfileDao
import dev.noema.storage.ModelProfileEntity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelProfileActivationTest {
    private val dao = InMemoryModelDao()
    private var changes = 0
    private val store = ModelProfileStore(dao) { changes++ }

    @Test
    fun failedCredentialLeavesCurrentProfileSelected() = runBlocking {
        val current = prepare().copy(selected = true)
        dao.put(current, null)
        dao.select(current.profileId)
        val next = prepare()

        val result = store.saveAndActivate(next, null, resolveCredential = {
            CredentialWrite.Failed(CredentialWriteFailure.InvalidKey)
        })

        assertEquals(ModelActivation.CredentialFailed(CredentialWriteFailure.InvalidKey), result)
        assertEquals(current, dao.find(current.profileId))
        assertNull(dao.find(next.profileId))
        assertEquals(0, changes)
    }

    @Test
    fun credentialsResolveBeforeProfileIsSavedAndActivated() = runBlocking {
        val current = prepare()
        dao.put(current, null)
        dao.select(current.profileId)
        val next = prepare(ModelProvider.DeepSeek.defaultDraft())
        val expectedBinding = CredentialBinding.forModel(requireNotNull(next.capabilities()).profile)

        val result = store.saveAndActivate(next, null, resolveCredential = { binding ->
            assertEquals(expectedBinding, binding)
            assertTrue(dao.find(current.profileId)?.selected == true)
            assertNull(dao.find(next.profileId))
            CredentialWrite.Stored(KeyStorageChoice.MemoryOnly)
        })

        assertEquals(ModelActivation.Activated(next.copy(selected = true)), result)
        assertEquals(next.copy(selected = true), dao.find(next.profileId))
        assertFalse(requireNotNull(dao.find(current.profileId)).selected)
        assertEquals(1, changes)
    }

    @Test
    fun originChangesRequireNewBindingAndDoNotReuseExistingKey() = runBlocking {
        val oldDraft = ModelProvider.CompatibleChat.defaultDraft("relay-model").copy(apiBase = "https://old.example/v1")
        val current = prepare(oldDraft)
        dao.put(current, null)
        dao.select(current.profileId)
        val before = CredentialBinding.forModel(requireNotNull(current.capabilities()).profile)
        val replacement = prepare(oldDraft.copy(apiBase = "https://new.example/v1"), current)
        assertNotEquals(current.profileId, replacement.profileId)

        val result = store.saveAndActivate(replacement, current, resolveCredential = { binding ->
            assertNotEquals(before, binding)
            assertEquals("https://new.example", binding.origin)
            null
        })

        assertEquals(ModelActivation.MissingCredential, result)
        assertTrue(dao.find(current.profileId)?.selected == true)
        assertNull(dao.find(replacement.profileId))
    }

    @Test
    fun sameOriginModelAndBudgetEditsKeepTheCredentialBindingAndUpdateTheRevision() = runBlocking {
        val current = prepare(ModelProvider.OpenAi.defaultDraft("gpt-6.2-sol"))
        dao.putAndSelect(current, null)
        val new = prepare(current.editDraft().copy(modelId = "gpt-5.4-mini", window = "100000", output = "8192"), current)
        val credential = CredentialBinding.forModel(requireNotNull(current.capabilities()).profile)

        val result = store.saveAndActivate(new, current, resolveCredential = { binding ->
            assertEquals(credential, binding)
            CredentialWrite.Stored(KeyStorageChoice.MemoryOnly)
        }, discardUnboundCredential = { error("existing credential must be kept") })

        assertEquals(ModelActivation.Activated(new.copy(selected = true)), result)
        assertEquals(current.profileId, new.profileId)
        assertNotEquals(current.revision, new.revision)
        assertEquals("gpt-5.4-mini", dao.find(current.profileId)?.modelId)
        assertEquals(8192, dao.find(current.profileId)?.outputTokens)
    }

    @Test
    fun onlyActualChangesToTheBoundProfileRevokeItsSetupFence() = runBlocking {
        val draft = ModelProvider.CompatibleChat.defaultDraft("model").copy(apiBase = "https://relay.example/v1")
        val row = prepare(draft)
        val other = prepare()
        dao.putAndSelect(row, null)
        dao.put(other, null)
        val canSend = requireNotNull(store.setupVersionFence(row))

        assertTrue(store.select(other.profileId))
        assertTrue(store.setEnabled(other.profileId, false))
        assertTrue(canSend())

        val change = prepare(draft.copy(apiBase = "https://relay.example/next/v1", modelId = "model-new"), row)
        assertEquals(row.profileId, change.profileId)
        assertEquals(ModelActivation.MissingCredential, store.saveAndActivate(change, row, { null }))
        assertTrue(canSend())

        assertTrue(store.saveAndActivate(change, row, { CredentialWrite.Stored(KeyStorageChoice.MemoryOnly) }) is ModelActivation.Activated)
        assertFalse(canSend())
        assertNull(store.setupVersionFence(row))
        val canSendCurrent = requireNotNull(store.setupVersionFence(change))
        assertTrue(canSendCurrent())
        assertEquals(ModelRemoval.Removed, store.remove(change) { true })
        assertFalse(canSendCurrent())
    }

    @Test
    fun addingTheSamePresetRequiresACredentialForTheNewProfile() = runBlocking {
        val current = prepare()
        dao.putAndSelect(current, null)
        val new = prepare()
        val oldBinding = CredentialBinding.forModel(requireNotNull(current.capabilities()).profile)
        val result = store.saveAndActivate(new, null, resolveCredential = { binding ->
            assertNotEquals(oldBinding, binding)
            assertEquals(oldBinding.origin, binding.origin)
            null
        })
        assertEquals(ModelActivation.MissingCredential, result)
        assertTrue(dao.find(current.profileId)?.selected == true)
        assertNull(dao.find(new.profileId))
    }

    @Test
    fun migratingAnUnsupportedSavedRecordDiscardsTheOriginalBindingOnlyAfterActivation() = runBlocking {
        val current = prepare().copy(provider = "UnknownLegacyProtocol")
        dao.putAndSelect(current, null)
        val replacement = prepare(ModelProvider.CompatibleChat.defaultDraft("relay-model").copy(apiBase = "https://new.example/v1"), current)
        val discarded = mutableListOf<CredentialBinding>()
        val result = store.saveAndActivate(replacement, current,
            resolveCredential = { binding ->
                assertEquals("https://new.example", binding.origin)
                assertNotEquals(current.profileId, binding.id)
                assertEquals(emptyList<CredentialBinding>(), discarded)
                CredentialWrite.Stored(KeyStorageChoice.MemoryOnly)
            },
            discardUnboundCredential = { discarded += it },
        )
        assertEquals(ModelActivation.Activated(replacement.copy(selected = true)), result)
        assertEquals(current.profileId, discarded.single().id)
        assertEquals(current.origin, discarded.single().origin)
        assertNull(dao.find(current.profileId))
    }

    @Test
    fun deletionRemovesTheExactSavedBindingAndDoesNotChangeAnotherModelsSelection() = runBlocking {
        val retired = prepare().copy(provider = "Anthropic", endpoint = "https://api.anthropic.com/v1/messages",
            origin = "https://api.anthropic.com")
        val selected = prepare()
        dao.put(retired, null)
        dao.putAndSelect(selected, null)
        var removed: CredentialBinding? = null

        val result = store.remove(retired) { binding ->
            removed = binding
            true
        }

        assertEquals(ModelRemoval.Removed, result)
        assertEquals(retired.profileId, removed?.id)
        assertEquals("https://api.anthropic.com", removed?.origin)
        assertNull(dao.find(retired.profileId))
        assertTrue(dao.find(selected.profileId)?.selected == true)
        assertEquals(1, changes)
    }

    @Test
    fun deletionChecksRevisionAndRetainsTheRowWhenCredentialCleanupFails() = runBlocking {
        val row = prepare()
        dao.putAndSelect(row, null)
        val next = prepare(row.editDraft().copy(title = "Updated"), row)
        assertTrue(dao.putAndSelect(next, row))

        assertEquals(ModelRemoval.Stale, store.remove(row) { error("stale deletion cannot remove a credential") })
        assertEquals(ModelRemoval.CredentialCleanupFailed, store.remove(next) { false })
        assertEquals(next.copy(selected = true), dao.find(row.profileId))
        assertEquals(0, changes)
    }

    @Test
    fun staleRevisionCannotChangeCredentialOrActivation() = runBlocking {
        val current = prepare()
        dao.put(current, null)
        val edit = prepare(current.editDraft().copy(title = "Edit"), current)
        dao.setEnabled(current.profileId, false)

        val result = store.saveAndActivate(edit, current, resolveCredential = { error("credential must stay untouched") })

        assertEquals(ModelActivation.Stale, result)
        assertFalse(requireNotNull(dao.find(current.profileId)).enabled)
        assertEquals(0, changes)
    }

    @Test
    fun rejectedProfileTransactionDiscardsOnlyNewUnboundCredential() = runBlocking {
        val next = prepare()
        val discarded = mutableListOf<CredentialBinding>()
        dao.rejectActivation = true

        val result = store.saveAndActivate(next, null,
            resolveCredential = { CredentialWrite.Stored(KeyStorageChoice.MemoryOnly) },
            discardUnboundCredential = { discarded += it },
        )

        assertEquals(ModelActivation.Stale, result)
        assertEquals(listOf(CredentialBinding.forModel(requireNotNull(next.capabilities()).profile)), discarded)
        assertEquals(0, changes)
    }

    @Test
    fun sameOriginKeyReplacementNeverWritesIntoTheLiveBindingBeforeActivation() = runBlocking {
        val current = prepare()
        dao.put(current, null)
        dao.select(current.profileId)
        val editing = current.editDraft()
        val staged = (editing.prepareSave(current, replacesCredential = true) as ModelDraftValidation.Valid).profile
        val oldBinding = CredentialBinding.forModel(requireNotNull(current.capabilities()).profile)
        val stagedBinding = CredentialBinding.forModel(requireNotNull(staged.capabilities()).profile)
        assertNotEquals(oldBinding, stagedBinding)
        assertEquals(oldBinding.origin, stagedBinding.origin)
        val discarded = mutableListOf<CredentialBinding>()
        val write: suspend (CredentialBinding) -> CredentialWrite = { binding ->
            assertEquals(stagedBinding, binding)
            assertTrue(dao.find(current.profileId)?.selected == true)
            CredentialWrite.Stored(KeyStorageChoice.MemoryOnly)
        }
        dao.rejectActivation = true
        assertEquals(ModelActivation.Stale, store.saveAndActivate(staged, current, write, { discarded += it }))
        assertEquals(listOf(stagedBinding), discarded)
        assertTrue(dao.find(current.profileId)?.selected == true)
        assertNull(dao.find(staged.profileId))

        dao.rejectActivation = false
        discarded.clear()
        assertEquals(ModelActivation.Activated(staged.copy(selected = true)),
            store.saveAndActivate(staged, current, write, { discarded += it }))
        assertNull(dao.find(current.profileId))
        assertEquals(listOf(oldBinding), discarded)
    }

    private fun prepare(draft: ModelProfileDraft = ModelProvider.OpenAi.defaultDraft(), editing: ModelProfileEntity? = null) =
        (draft.prepareSave(editing) as ModelDraftValidation.Valid).profile

    private class InMemoryModelDao : ModelProfileDao() {
        override suspend fun selectQuickRows(id: String?): Int = error("Outside this fixture")
        override suspend fun quick(): ModelProfileEntity? = error("Outside this fixture")
        private val rows = MutableStateFlow(emptyMap<String, ModelProfileEntity>())
        var rejectActivation = false

        override suspend fun putAndSelect(profile: ModelProfileEntity, previous: ModelProfileEntity?): Boolean =
            !rejectActivation && super.putAndSelect(profile, previous)

        override fun observeAll() = rows.map { it.values.toList() }
        override fun observe(id: String) = rows.map { it[id] }
        override fun observeSelected() = rows.map { it.values.firstOrNull { row -> row.selected && row.enabled } }
        override suspend fun find(id: String) = rows.value[id]
        override suspend fun insert(profile: ModelProfileEntity) {
            check(profile.profileId !in rows.value)
            update(profile)
        }
        override suspend fun update(profile: ModelProfileEntity) {
            rows.value += profile.profileId to profile
        }
        override suspend fun deleteIfCurrentRows(id: String, expectedRevision: String): Int {
            if (rows.value[id]?.revision != expectedRevision) return 0
            rows.value -= id
            return 1
        }
        override suspend fun selectRows(id: String): Int {
            if (find(id)?.enabled != true) return 0
            rows.value = rows.value.mapValues { (profileId, row) -> row.copy(selected = profileId == id) }
            return 1
        }
        override suspend fun setEnabledRows(id: String, enabled: Boolean, revision: String): Int {
            val row = find(id)?.takeIf { it.enabled != enabled } ?: return 0
            update(row.copy(enabled = enabled, selected = enabled && row.selected, revision = revision, temporaryApproval = null))
            return 1
        }
        override suspend fun setTemporaryApprovalRows(id: String, expectedRevision: String, nextRevision: String, approval: String?): Int {
            val row = find(id)?.takeIf { it.enabled && it.revision == expectedRevision } ?: return 0
            update(row.copy(revision = nextRevision, temporaryApproval = approval))
            return 1
        }
    }
}
