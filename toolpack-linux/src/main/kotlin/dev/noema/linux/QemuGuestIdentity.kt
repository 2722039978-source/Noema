package dev.noema.linux

import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.Session
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.ProviderException
import java.security.Signature
import java.util.Base64
import javax.security.auth.Destroyable
import java.security.PrivateKey as JcaPrivateKey

internal class QemuGuestIdentity private constructor(
    val publicKey: String,
    val credentials: SshCredentials,
) : AutoCloseable {
    fun seedBytes(): ByteArray = ByteArray(4096).also {
        "NOEMA-SSH-PUBKEY-v1\n$publicKey\n".toByteArray(Charsets.US_ASCII).copyInto(it)
    }

    override fun close() = credentials.close()

    companion object {
        fun generate(preferEd25519: Boolean = true): QemuGuestIdentity {
            if (preferEd25519) generateEd25519()?.let { return it }
            val client = JSch()
            val key = KeyPair.genKeyPair(client, KeyPair.ECDSA, 256)
            try {
                val publicKey = "ecdsa-sha2-nistp256 ${Base64.getEncoder().encodeToString(key.publicKeyBlob)}"
                return QemuGuestIdentity(publicKey, SshCredentials.PrivateKey(key.forSSHAgent()))
            } finally {
                key.dispose()
            }
        }

        private fun generateEd25519(): QemuGuestIdentity? {
            val pair = try {
                KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            } catch (_: GeneralSecurityException) {
                return null
            } catch (_: ProviderException) {
                return null
            }
            val publicDer = pair.public.encoded
            if (publicDer == null || publicDer.size != ED25519_SPKI.size + 32 ||
                !publicDer.copyOfRange(0, ED25519_SPKI.size).contentEquals(ED25519_SPKI)) {
                pair.private.release()
                return null
            }
            val blob = ed25519Blob(publicDer.copyOfRange(ED25519_SPKI.size, publicDer.size))
            if (Ed25519Identity(pair.private, blob).getSignature(byteArrayOf(1)) == null) {
                pair.private.release()
                return null
            }
            return QemuGuestIdentity("$ED25519 ${Base64.getEncoder().encodeToString(blob)}", Ed25519Credentials(pair.private, blob))
        }

        // RFC 8410 SubjectPublicKeyInfo with no parameters and a 32-byte public key bit string.
        private val ED25519_SPKI = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)
    }
}

private const val ED25519 = "ssh-ed25519"
private val ED25519_NAME = ED25519.toByteArray(Charsets.US_ASCII)

private fun ed25519Blob(bytes: ByteArray): ByteArray = ByteBuffer.allocate(8 + ED25519_NAME.size + bytes.size)
    .putInt(ED25519_NAME.size).put(ED25519_NAME).putInt(bytes.size).put(bytes).array()

private fun JcaPrivateKey.release() {
    if (this is Destroyable) runCatching { destroy() }
}

private class Ed25519Credentials(private var key: JcaPrivateKey?, private val blob: ByteArray) : SshCredentials({ true }) {
    override fun installSecret(client: JSch, session: Session) {
        val currentKey = key ?: throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
        session.setConfig("PreferredAuthentications", "publickey")
        session.setConfig("PubkeyAcceptedAlgorithms", ED25519)
        client.addIdentity(Ed25519Identity(currentKey, blob), null)
    }

    override fun erase() {
        key?.release()
        key = null
    }
}

private class Ed25519Identity(private var key: JcaPrivateKey?, private val blob: ByteArray) : Identity {
    override fun setPassphrase(passphrase: ByteArray?) = passphrase == null
    override fun getPublicKeyBlob() = blob.copyOf()
    override fun getSignature(data: ByteArray): ByteArray? = getSignature(data, ED25519)
    override fun getSignature(data: ByteArray, algorithm: String): ByteArray? {
        val currentKey = key ?: return null
        if (algorithm != ED25519) return null
        return try {
            val signature = Signature.getInstance("Ed25519")
            signature.initSign(currentKey)
            signature.update(data)
            signature.sign().takeIf { it.size == 64 }?.let(::ed25519Blob)
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: ProviderException) {
            null
        }
    }

    override fun getAlgName() = ED25519
    override fun getName() = "noema-vm-session"
    override fun isEncrypted() = false
    override fun clear() { key = null }
}

internal data class QemuGuestReady(val hostKeySha256: String, val workspaceMounted: Boolean)

internal class QemuSerialOutput {
    private val transcript = ByteArray(64 * 1024)
    private var cursor = 0
    private var filled = 0
    private val line = ByteArrayOutputStream()
    private var discardLine = false
    private var hostKey: String? = null
    private var workspaceMounted = false
    private var bootError: String? = null
    private var bootReady: QemuGuestReady? = null

    @Synchronized
    fun append(bytes: ByteArray, count: Int = bytes.size) {
        repeat(count) { index ->
            val byte = bytes[index]
            transcript[cursor] = byte
            cursor = (cursor + 1) % transcript.size
            if (filled < transcript.size) filled++
            if (bootReady != null || bootError != null) return@repeat
            if (byte == '\n'.code.toByte()) {
                if (!discardLine) inspect(line.toString(Charsets.US_ASCII.name()).trimEnd('\r'))
                line.reset()
                discardLine = false
            } else if (!discardLine && line.size() < 256) {
                line.write(byte.toInt())
            } else {
                discardLine = true
            }
        }
    }

    @Synchronized
    fun ready(): QemuGuestReady? {
        bootError?.let { throw IOException(it) }
        return bootReady
    }

    @Synchronized
    fun text(): String {
        val start = (cursor + transcript.size - filled) % transcript.size
        val first = minOf(transcript.size - start, filled)
        val bytes = ByteArray(filled)
        transcript.copyInto(bytes, 0, start, start + first)
        transcript.copyInto(bytes, first, 0, filled - first)
        return bytes.toString(Charsets.UTF_8).filter { it == '\n' || it == '\r' || it == '\t' || !it.isISOControl() }
    }

    private fun inspect(value: String) {
        when {
            value.startsWith(HOST_KEY_PREFIX) -> {
                val reported = value.removePrefix(HOST_KEY_PREFIX)
                if (!HOST_FINGERPRINT.matches(reported) || (hostKey != null && reported != hostKey)) {
                    bootError = "Invalid or ambiguous Linux guest host key on serial console"
                } else {
                    hostKey = reported
                }
            }
            value == "NOEMA_WORKSPACE_9P=1" -> workspaceMounted = true
            value == "NOEMA_GUEST_READY=1" -> {
                val fingerprint = hostKey
                if (fingerprint == null) bootError = "Linux guest reported ready before its host key"
                else bootReady = QemuGuestReady(fingerprint, workspaceMounted)
            }
        }
    }

    companion object {
        private const val HOST_KEY_PREFIX = "NOEMA_SSH_HOST_KEY_SHA256="
        private val HOST_FINGERPRINT = Regex("SHA256:[A-Za-z0-9+/]{43}")
    }
}
