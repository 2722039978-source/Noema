package dev.noema.storage

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.ProviderException
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

/** The format version identifies the independent wrapping-key slot. */
internal enum class CredentialEnvelopeVersion(val wire: Int, val aliasSuffix: String) {
    Tee(1, "tee"), StrongBox(2, "strongbox"), ExplicitDegraded(3, "debug-degraded"),
}

internal data class CredentialEnvelope(
    val version: CredentialEnvelopeVersion,
    val iv: ByteArray,
    val ciphertext: ByteArray,
)

internal class ProtectedCredential(val choice: KeyStorageChoice, val envelope: CredentialEnvelope)

internal sealed interface VaultRead {
    data object Missing : VaultRead
    data object Invalidated : VaultRead
    class Ready(val choice: KeyStorageChoice, val secret: ByteArray) : VaultRead
}

internal class CredentialVault(private val context: Context) {
    private val directory get() = File(context.noBackupFilesDir, "credentials")
    private val namespace = "dev.noema.credentials"

    fun protectWithHardware(binding: CredentialBinding, plaintext: ByteArray): ProtectedCredential? {
        if (Build.VERSION.SDK_INT >= 28 && context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)) {
            protect(binding, plaintext, CredentialEnvelopeVersion.StrongBox)?.let { return it }
        }
        return protect(binding, plaintext, CredentialEnvelopeVersion.Tee)
    }

    fun protectWithDegradedKey(binding: CredentialBinding, plaintext: ByteArray, acknowledgement: UUID): ProtectedCredential? =
        protect(binding, plaintext, CredentialEnvelopeVersion.ExplicitDegraded, acknowledgement)

    private fun protect(
        binding: CredentialBinding,
        secret: ByteArray,
        slot: CredentialEnvelopeVersion,
        acknowledgement: UUID? = null,
    ): ProtectedCredential? = keyOperation {
        val keyStore = openKeyStore()
        val alias = alias(binding, slot)
        val existing = keyStore.containsAlias(alias)
        val key = if (existing) {
            keyStore.getKey(alias, null) as? SecretKey ?: return@keyOperation null
        } else {
            generate(alias, slot)
        }
        val protection = protection(key, slot)
        if (protection == null) {
            if (!existing) keyStore.deleteEntry(alias)
            return@keyOperation null
        }
        val choice = if (slot == CredentialEnvelopeVersion.ExplicitDegraded) {
            KeyStorageChoice.DebugDegraded(requireNotNull(acknowledgement).toString())
        } else {
            KeyStorageChoice.HardwareProtected(requireNotNull(protection.level))
        }
        val payload = if (acknowledgement == null) {
            secret
        } else {
            ByteBuffer.allocate(UUID_BYTES + secret.size)
                .putLong(acknowledgement.mostSignificantBits).putLong(acknowledgement.leastSignificantBits)
                .put(secret).array()
        }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad(binding, slot))
            val iv = cipher.iv
            if (iv.size != IV_BYTES) return@keyOperation null
            val envelope = CredentialEnvelope(slot, iv, cipher.doFinal(payload))
            ProtectedCredential(choice, envelope)
        } finally {
            if (payload !== secret) payload.fill(0)
        }
    }

    fun write(binding: CredentialBinding, envelope: CredentialEnvelope): Boolean {
        val file = envelopeFile(binding)
        val written = writeRecord(file) {
            writeInt(envelope.version.wire)
            write(envelope.iv)
            write(envelope.ciphertext)
        }
        if (!written) return false
        val observed = keyOperation { readEnvelope(file) } ?: return false
        return envelope.version == observed.version && envelope.iv.contentEquals(observed.iv) &&
            envelope.ciphertext.contentEquals(observed.ciphertext)
    }

    /** Replace any old record before the caller can publish a new RAM-only key. */
    fun deactivatePersistent(binding: CredentialBinding): Boolean {
        val file = envelopeFile(binding)
        try {
            if (readEnvelope(file) == null) return true
        } catch (_: FileNotFoundException) {
            val base = file.baseFile
            val possibleRecords = listOf(base, File(base.path + ".bak"), File(base.path + ".new"))
            return keyOperation { possibleRecords.all { Files.notExists(it.toPath(), LinkOption.NOFOLLOW_LINKS) } } == true
        } catch (_: IOException) {
            // A corrupt envelope is still replaced, so it cannot become active again.
        } catch (_: SecurityException) {
            return false
        }
        return writeRecord(file) { writeInt(DISABLED_WIRE) } &&
            keyOperation { readEnvelope(file) == null } == true
    }

    fun read(binding: CredentialBinding): VaultRead {
        val file = envelopeFile(binding)
        val envelope = try {
            readEnvelope(file) ?: return VaultRead.Missing
        } catch (_: FileNotFoundException) {
            return if (file.baseFile.exists()) VaultRead.Invalidated else VaultRead.Missing
        } catch (_: IOException) {
            return VaultRead.Invalidated
        } catch (_: SecurityException) {
            return VaultRead.Invalidated
        }
        return keyOperation {
            val key = openKeyStore().getKey(alias(binding, envelope.version), null) as? SecretKey ?: return@keyOperation null
            val protection = protection(key, envelope.version) ?: return@keyOperation null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, envelope.iv))
            cipher.updateAAD(aad(binding, envelope.version))
            val raw = cipher.doFinal(envelope.ciphertext)
            try {
                if (envelope.version == CredentialEnvelopeVersion.ExplicitDegraded) {
                    if (raw.size <= UUID_BYTES) return@keyOperation null
                    val acknowledgement = ByteBuffer.wrap(raw).let { UUID(it.long, it.long) }
                    val secret = raw.copyOfRange(UUID_BYTES, raw.size)
                    if (validCredential(secret, binding.purpose)) {
                        VaultRead.Ready(KeyStorageChoice.DebugDegraded(acknowledgement.toString()), secret)
                    } else {
                        secret.fill(0)
                        null
                    }
                } else if (validCredential(raw, binding.purpose)) {
                    VaultRead.Ready(KeyStorageChoice.HardwareProtected(requireNotNull(protection.level)), raw.copyOf())
                } else {
                    null
                }
            } finally {
                raw.fill(0)
            }
        } ?: VaultRead.Invalidated
    }

    fun remove(binding: CredentialBinding): Boolean {
        val file = envelopeFile(binding)
        val deleted = keyOperation {
            file.delete()
            !file.baseFile.exists()
        } == true
        val cleared = keyOperation {
            val keyStore = openKeyStore()
            CredentialEnvelopeVersion.entries.forEach { keyStore.deleteEntry(alias(binding, it)) }
            true
        } == true
        return deleted && cleared
    }

    private fun envelopeFile(binding: CredentialBinding): AtomicFile =
        AtomicFile(File(directory, "${bindingDigest(binding)}.vault"))

    private fun alias(binding: CredentialBinding, slot: CredentialEnvelopeVersion): String =
        "$namespace.${bindingDigest(binding)}.${slot.aliasSuffix}"

    private fun bindingDigest(binding: CredentialBinding): String =
        MessageDigest.getInstance("SHA-256").digest(bindingBytes(binding, 0)).joinToString("") { "%02x".format(it) }

    private fun aad(binding: CredentialBinding, version: CredentialEnvelopeVersion): ByteArray =
        bindingBytes(binding, version.wire)

    private fun bindingBytes(binding: CredentialBinding, version: Int): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeUTF(namespace)
            output.writeUTF(binding.id)
            output.writeUTF(binding.origin)
            output.writeUTF(binding.purpose.name)
            output.writeInt(version)
        }
        return bytes.toByteArray()
    }

    private fun generate(alias: String, slot: CredentialEnvelopeVersion): SecretKey {
        val constraints = KeyGenParameterSpec.Builder(alias, KEY_PURPOSES)
            .setKeySize(AES_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
        if (Build.VERSION.SDK_INT >= 28 && slot == CredentialEnvelopeVersion.StrongBox) {
            constraints.setIsStrongBoxBacked(true)
        }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
            init(constraints.build())
        }.generateKey()
    }

    private class Protection(val level: HardwareSecurity?)

    private fun protection(key: SecretKey, slot: CredentialEnvelopeVersion): Protection? {
        val exported = key.encoded
        if (exported != null) {
            exported.fill(0)
            return null
        }
        val info = SecretKeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .getKeySpec(key, KeyInfo::class.java) as? KeyInfo ?: return null
        if (info.keySize != AES_BITS || info.purposes != KEY_PURPOSES ||
            !info.blockModes.contentEquals(arrayOf(KeyProperties.BLOCK_MODE_GCM)) ||
            !info.encryptionPaddings.contentEquals(arrayOf(KeyProperties.ENCRYPTION_PADDING_NONE))
        ) return null
        if (slot == CredentialEnvelopeVersion.ExplicitDegraded) return Protection(null)
        val proven = if (Build.VERSION.SDK_INT >= 31) {
            when (info.securityLevel) {
                KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> HardwareSecurity.Tee
                KeyProperties.SECURITY_LEVEL_STRONGBOX -> HardwareSecurity.StrongBox
                else -> null
            }
        } else {
            legacyHardwareLevel(info, slot)
        }
        return when {
            slot == CredentialEnvelopeVersion.StrongBox && proven == HardwareSecurity.StrongBox -> Protection(proven)
            slot == CredentialEnvelopeVersion.Tee && proven == HardwareSecurity.Tee -> Protection(proven)
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyHardwareLevel(info: KeyInfo, slot: CredentialEnvelopeVersion): HardwareSecurity? {
        if (!info.isInsideSecureHardware) return null
        return when (slot) {
            CredentialEnvelopeVersion.StrongBox -> if (Build.VERSION.SDK_INT >= 28) HardwareSecurity.StrongBox else null
            CredentialEnvelopeVersion.Tee -> HardwareSecurity.Tee
            CredentialEnvelopeVersion.ExplicitDegraded -> null
        }
    }

    private fun writeRecord(file: AtomicFile, write: DataOutputStream.() -> Unit): Boolean {
        val stream = keyOperation { file.startWrite() } ?: return false
        try {
            val output = DataOutputStream(stream)
            write(output)
            output.flush()
            stream.fd.sync()
            file.finishWrite(stream)
            return true
        } catch (_: IOException) {
            file.failWrite(stream)
            return false
        } catch (_: SecurityException) {
            file.failWrite(stream)
            return false
        }
    }

    private fun readEnvelope(file: AtomicFile): CredentialEnvelope? = file.openRead().use { stream ->
        val header = Int.SIZE_BYTES + IV_BYTES
        val size = stream.channel.size()
        val input = DataInputStream(stream)
        if (size == Int.SIZE_BYTES.toLong() && input.readInt() == DISABLED_WIRE) return@use null
        if (size !in (header + TAG_BYTES + 1).toLong()..(header + TAG_BYTES + UUID_BYTES + MAX_CREDENTIAL_BYTES).toLong()) {
            throw IOException("Credential envelope size invalid")
        }
        val wireVersion = input.readInt()
        val version = CredentialEnvelopeVersion.entries.firstOrNull { it.wire == wireVersion }
            ?: throw IOException("Credential envelope version invalid")
        val iv = ByteArray(IV_BYTES).also(input::readFully)
        val ciphertext = ByteArray((size - header).toInt()).also(input::readFully)
        if (input.read() != -1) throw IOException("Credential envelope changed")
        CredentialEnvelope(version, iv, ciphertext)
    }

    private inline fun <T> keyOperation(operation: () -> T?): T? = try {
        operation()
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: ProviderException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val AES_BITS = 256
        const val IV_BYTES = 12
        const val TAG_BYTES = 16
        const val UUID_BYTES = 16
        const val DISABLED_WIRE = 0
        const val KEY_PURPOSES = KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT

        fun openKeyStore() = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }
}
