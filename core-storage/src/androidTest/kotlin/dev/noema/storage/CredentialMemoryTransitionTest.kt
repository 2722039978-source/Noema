package dev.noema.storage

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CredentialMemoryTransitionTest {
    private val binding = CredentialBinding.forMcp(UUID.randomUUID().toString(), URI("https://memory-test.example/mcp"))

    @Test fun memoryOnlyAtomicallyReplacesExistingEnvelopeAndFreshStoreCannotReadRamKey() = runBlocking {
        fixture { context, file ->
            val secret = "volatile-${UUID.randomUUID()}"
            val store = AndroidCredentialStore(context)
            val oldEnvelope = file.readBytes()

            assertEquals(CredentialWrite.Stored(KeyStorageChoice.MemoryOnly), store.storeMemoryOnly(binding, secret.encodeToByteArray()))
            assertEquals(CredentialStatus.Available(KeyStorageChoice.MemoryOnly), store.status(binding))
            assertEquals(secret, store.keyFor(binding))
            val reopened = AndroidCredentialStore(context)
            assertEquals(CredentialStatus.Missing, reopened.status(binding))
            assertNull(reopened.keyFor(binding))
            val records = file.parentFile!!.listFiles()!!.toList()
            assertEquals(listOf(file), records)
            assertFalse(oldEnvelope.contentEquals(file.readBytes()))
            assertEquals(Int.SIZE_BYTES.toLong(), file.length())
            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(secret))
        }
    }

    @Test fun invalidInputPreservesPreviousPersistentEnvelope() = runBlocking {
        fixture { context, file ->
            val store = AndroidCredentialStore(context)
            val oldEnvelope = file.readBytes()
            assertEquals(CredentialWrite.Failed(CredentialWriteFailure.InvalidKey), store.storeMemoryOnly(binding, byteArrayOf()))
            assertArrayEquals(oldEnvelope, file.readBytes())
            assertEquals(CredentialStatus.Invalidated, store.status(binding))
            assertNull(store.keyFor(binding))
        }
    }

    @Test fun unavailablePersistentSlotDoesNotInstallAnyRamKey() = runBlocking {
        fixture { context, file ->
            val original = file.readBytes()
            assertTrue(file.delete())
            assertTrue(file.mkdir())
            val blocked = File(file, "retained-record").apply { writeBytes(original) }
            val store = AndroidCredentialStore(context)
            assertEquals(
                CredentialWrite.Failed(CredentialWriteFailure.StorageUnavailable),
                store.storeMemoryOnly(binding, "new-memory-key".encodeToByteArray()),
            )
            assertArrayEquals(original, blocked.readBytes())
            assertEquals(CredentialStatus.Invalidated, store.status(binding))
            assertNull(store.keyFor(binding))
        }
    }

    @Test fun bindingLeaseStaysCurrentForInvalidInputAndDiesBeforeReplacementOrRemoval() = runBlocking {
        fixture { context, _ ->
            val store = AndroidCredentialStore(context)
            val old = "first-memory-key"
            assertEquals(CredentialWrite.Stored(KeyStorageChoice.MemoryOnly), store.storeMemoryOnly(binding, old.encodeToByteArray()))
            val lease = requireNotNull(store.credentialFor(binding))
            assertEquals(old, lease.secret)
            assertFalse(lease.toString().contains(old))
            assertTrue(lease.isCurrent())
            assertEquals(CredentialWrite.Failed(CredentialWriteFailure.InvalidKey), store.storeMemoryOnly(binding, byteArrayOf()))
            assertTrue(lease.isCurrent())
            assertEquals(CredentialWrite.Stored(KeyStorageChoice.MemoryOnly),
                store.storeMemoryOnly(binding, "updated-memory-key".encodeToByteArray()))
            assertFalse(lease.isCurrent())
            val replacement = requireNotNull(store.credentialFor(binding))
            assertEquals("updated-memory-key", replacement.secret)
            assertTrue(replacement.isCurrent())
            store.remove(binding)
            assertFalse(replacement.isCurrent())
            assertNull(store.credentialFor(binding))
        }
    }

    private suspend fun fixture(check: suspend (Context, File) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(app.noBackupFilesDir.toPath(), "credentials-test-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
        }
        try {
            val vault = CredentialVault(context)
            // The structurally valid fixture has no key alias and cannot be decrypted.
            val envelope = CredentialEnvelope(CredentialEnvelopeVersion.Tee, ByteArray(12) { 3 }, ByteArray(30) { 9 })
            assertTrue(vault.write(binding, envelope))
            val file = requireNotNull(File(directory, "credentials").listFiles()).single()
            check(context, file)
        } finally {
            directory.deleteRecursively()
        }
    }
}
