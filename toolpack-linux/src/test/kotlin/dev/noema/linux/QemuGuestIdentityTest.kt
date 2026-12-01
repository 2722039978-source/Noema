package dev.noema.linux

import com.jcraft.jsch.JSch
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class QemuGuestIdentityTest {
    @Test
    fun `ephemeral ECDSA key is accepted by JSch and only public data is seeded`() {
        QemuGuestIdentity.generate(preferEd25519 = false).use { identity ->
            val expected = identity.publicKey.substringAfter(' ').let(Base64.getDecoder()::decode)
            val client = JSch()
            val session = client.getSession("root", "127.0.0.1", 55_555)
            identity.credentials.install(client, session)
            val key = client.identityRepository.identities.single()
            try {
                assertArrayEquals(expected, key.publicKeyBlob)
                assertTrue(key.getSignature(byteArrayOf(1))?.isNotEmpty() == true)
            } finally {
                client.removeAllIdentity()
            }
            val bytes = identity.seedBytes()
            val lines = bytes.toString(Charsets.US_ASCII).split('\n')
            assertEquals(4096, bytes.size)
            assertEquals("NOEMA-SSH-PUBKEY-v1", lines[0])
            assertEquals(identity.publicKey, lines[1])
            assertTrue(lines[2].all { it == '\u0000' })
            QemuGuestIdentity.generate(preferEd25519 = false).use { second ->
                assertNotEquals(identity.publicKey, second.publicKey)
            }
        }
    }

    @Test
    fun `serial readiness requires one consistent pinned host key and resets between launches`() {
        val boot = QemuSerialOutput()
        val fingerprint = "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        boot.append("NOEMA_SSH_HOST_KEY_SHA256=$fingerprint\r\nNOEMA_WORKSPACE_9P=1\r\n".toByteArray())
        assertNull(boot.ready())
        boot.append("NOEMA_GUEST_READY=1\r\n".toByteArray())
        assertEquals(fingerprint, boot.ready()?.hostKeySha256)
        assertEquals(true, boot.ready()?.workspaceMounted)
        assertNull(QemuSerialOutput().ready())
    }

    @Test
    fun `Ed25519 provider signs through JSch using the published public key`() {
        QemuGuestIdentity.generate().use { identity ->
            assertTrue(identity.publicKey.startsWith("ssh-ed25519 "))
            assertNotEquals(SshCredentials.PrivateKey::class.java, identity.credentials::class.java)
            val pub = ByteBuffer.wrap(Base64.getDecoder().decode(identity.publicKey.substringAfter(' ')))
            assertEquals("ssh-ed25519", pub.sshString().toString(Charsets.US_ASCII))
            val encoded = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00) + pub.sshString()
            val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(encoded))
            val jsch = JSch()
            val session = jsch.getSession("root", "127.0.0.1", 55_555)
            identity.credentials.install(jsch, session)
            try {
                val payload = "Noema SSH session".toByteArray()
                val signer = jsch.identityRepository.identities.single()
                val packet = ByteBuffer.wrap(signer.getSignature(payload, "ssh-ed25519"))
                assertEquals("ssh-ed25519", packet.sshString().toString(Charsets.US_ASCII))
                val verifier = Signature.getInstance("Ed25519")
                verifier.initVerify(publicKey)
                verifier.update(payload)
                assertTrue(verifier.verify(packet.sshString()))
            } finally {
                jsch.removeAllIdentity()
            }
        }
    }

    @Test
    fun `serial rejects ready before host key and conflicting fingerprints`() {
        val noPin = QemuSerialOutput()
        noPin.append("NOEMA_GUEST_READY=1\n".toByteArray())
        assertThrows(IOException::class.java) { noPin.ready() }
        val ambiguous = QemuSerialOutput()
        ambiguous.append("NOEMA_SSH_HOST_KEY_SHA256=SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA\n".toByteArray())
        ambiguous.append("NOEMA_SSH_HOST_KEY_SHA256=SHA256:BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBE\n".toByteArray())
        ambiguous.append("NOEMA_GUEST_READY=1\n".toByteArray())
        assertThrows(IOException::class.java) { ambiguous.ready() }
    }

    private fun ByteBuffer.sshString(): ByteArray = ByteArray(int).also { get(it) }
}
