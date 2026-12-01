package dev.noema.app

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.CredentialBinding
import dev.noema.storage.CredentialStatus
import dev.noema.storage.CredentialWrite
import dev.noema.storage.KeyStorageChoice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidCredentialStoreTest {
    @Test
    fun sshSecretCannotBeReadThroughAnotherHostPortOrPurpose() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = AndroidCredentialStore(context)
        val id = UUID.randomUUID().toString()
        val binding = CredentialBinding.forSsh(id, "ssh.example", 22)
        val secret = "P.dGVzdA==.".encodeToByteArray()
        try {
            when (val written = store.storeHardware(binding, secret)) {
                is CredentialWrite.NeedsChoice ->
                    assertTrue(store.chooseMemoryOnly(written.offer, secret) is CredentialWrite.Stored)
                is CredentialWrite.Stored -> assertTrue(written.choice is KeyStorageChoice.HardwareProtected)
                is CredentialWrite.Failed -> error("SSH vault write failed ${written.reason}")
            }
            val lease = requireNotNull(store.credentialFor(binding))
            assertEquals(secret.decodeToString(), lease.secret)
            assertNull(store.keyFor(CredentialBinding.forSsh(id, "ssh.example", 2222)))
            assertNull(store.keyFor(CredentialBinding.forSsh(id, "other.example", 22)))
            assertNull(store.keyFor(CredentialBinding.forMcp(id, URI("https://ssh.example"))))
            assertTrue(store.remove(binding))
            assertFalse(lease.isCurrent())
        } finally {
            secret.fill(0)
            store.remove(binding)
        }
    }

    @Test
    fun persistentVaultUsesHardwareOrRequiresAnExplicitScopedChoice() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = AndroidCredentialStore(context)
        val serverId = UUID.randomUUID().toString()
        val binding = CredentialBinding.forMcp(serverId, URI("https://credentials-test.example/mcp"))
        val different = CredentialBinding.forMcp(serverId, URI("https://different.example/mcp"))
        val key = "noema-test-${UUID.randomUUID()}"
        val secret = key.encodeToByteArray()
        val before = envelopes(context).mapTo(mutableSetOf()) { it.name }
        try {
            assertEquals(CredentialStatus.Missing, store.status(binding))
            assertNull(store.keyFor(different))
            when (val write = store.storeHardware(binding, secret)) {
                is CredentialWrite.Stored -> {
                    assertTrue(write.choice is KeyStorageChoice.HardwareProtected)
                    assertEquals(key, AndroidCredentialStore(context).keyFor(binding))
                    assertEquals(CredentialStatus.Available(write.choice), store.status(binding))
                    val file = envelopes(context).single { it.name !in before }
                    val first = file.readBytes()
                    assertFalse(first.toString(Charsets.ISO_8859_1).contains(key))
                    val changed = first.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
                    file.writeBytes(changed)
                    assertEquals(CredentialStatus.Invalidated, AndroidCredentialStore(context).status(binding))
                    assertNull(store.keyFor(binding))
                    val second = store.storeHardware(binding, secret)
                    assertTrue(second is CredentialWrite.Stored)
                    assertFalse(first.contentEquals(file.readBytes()))
                    switchToMemoryOnly(context, store, binding, file)
                }
                is CredentialWrite.NeedsChoice -> {
                    assertEquals(before, envelopes(context).mapTo(mutableSetOf()) { it.name })
                    assertNull(AndroidCredentialStore(context).keyFor(binding))
                    val offer = write.offer
                    val wrong = "different-key".encodeToByteArray()
                    assertTrue(store.chooseMemoryOnly(offer, wrong) is CredentialWrite.Failed)
                    assertEquals(CredentialWrite.Stored(KeyStorageChoice.MemoryOnly), store.chooseMemoryOnly(offer, secret))
                    assertNull(store.requestDebugConfirmation(offer))
                    assertEquals(key, store.keyFor(binding))
                    assertNull(AndroidCredentialStore(context).keyFor(binding))
                    assertEquals(before, envelopes(context).mapTo(mutableSetOf()) { it.name })

                    val retry = store.storeHardware(binding, secret) as CredentialWrite.NeedsChoice
                    val debug = store.requestDebugConfirmation(retry.offer)
                    assertNotNull(debug)
                    assertNull(store.requestDebugConfirmation(retry.offer))
                    when (val result = store.confirmDebug(requireNotNull(debug), secret)) {
                        is CredentialWrite.Stored -> {
                            val choice = result.choice as KeyStorageChoice.DebugDegraded
                            val reopened = AndroidCredentialStore(context)
                            assertEquals(CredentialStatus.Available(choice), reopened.status(binding))
                            assertEquals(key, reopened.keyFor(binding))
                            val file = envelopes(context).single { it.name !in before }
                            assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(key))
                            switchToMemoryOnly(context, store, binding, file)
                        }
                        is CredentialWrite.Failed -> {
                            assertEquals(before, envelopes(context).mapTo(mutableSetOf()) { it.name })
                        }
                        is CredentialWrite.NeedsChoice -> {
                            assertFalse(result.offer.debugAvailable)
                            assertNull(store.requestDebugConfirmation(result.offer))
                            assertEquals(CredentialWrite.Stored(KeyStorageChoice.MemoryOnly), store.chooseMemoryOnly(result.offer, secret))
                            assertNull(AndroidCredentialStore(context).keyFor(binding))
                            assertEquals(before, envelopes(context).mapTo(mutableSetOf()) { it.name })
                        }
                    }
                    assertTrue(store.confirmDebug(debug, secret) is CredentialWrite.Failed)
                }
                is CredentialWrite.Failed -> error("Unable to verify credential persistence: ${write.reason}")
            }
            assertNull(store.keyFor(different))
        } finally {
            secret.fill(0)
            store.remove(binding)
        }
    }

    private fun envelopes(context: Context): List<File> =
        File(context.noBackupFilesDir, "credentials").listFiles { file ->
            file.isFile && file.extension == "vault"
        }?.toList().orEmpty()

    private suspend fun switchToMemoryOnly(
        context: Context,
        store: AndroidCredentialStore,
        binding: CredentialBinding,
        oldEnvelope: File,
    ) {
        val newKey = "ram-only-${UUID.randomUUID()}"
        val bytes = newKey.encodeToByteArray()
        try {
            val initiallyStored = oldEnvelope.readBytes()
            assertEquals(CredentialWrite.Stored(KeyStorageChoice.MemoryOnly), store.storeMemoryOnly(binding, bytes))
            assertEquals(newKey, store.keyFor(binding))
            assertFalse(initiallyStored.contentEquals(oldEnvelope.readBytes()))
            assertNull(AndroidCredentialStore(context).keyFor(binding))
            assertEquals(CredentialStatus.Missing, AndroidCredentialStore(context).status(binding))
        } finally {
            bytes.fill(0)
        }
    }
}
