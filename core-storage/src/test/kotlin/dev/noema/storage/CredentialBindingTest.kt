package dev.noema.storage

import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.URI

class CredentialBindingTest {
    @Test
    fun wireCredentialsAndMultilineSecretsUsePurposeSpecificFraming() {
        val pem = "-----BEGIN PRIVATE KEY-----\r\nYQ==\n-----END PRIVATE KEY-----\n".encodeToByteArray()
        for (purpose in CredentialPurpose.entries) {
            assertEquals(purpose == CredentialPurpose.SshSecret, validCredential(pem, purpose))
            assertEquals(true, validCredential(ByteArray(dev.noema.agent.MaxWireCredentialBytes) { 65 }, purpose))
            assertEquals(false, validCredential(ByteArray(dev.noema.agent.MaxWireCredentialBytes + 1) { 65 }, purpose))
            assertEquals(false, validCredential(byteArrayOf(65, 0, 66), purpose))
        }
    }

    @Test
    fun sshSecretBindsToCanonicalProfileHostAndExplicitPort() {
        val binding = CredentialBinding.forSsh("server", "SSH.Example.com", 22)
        assertEquals(CredentialPurpose.SshSecret, binding.purpose)
        assertEquals("ssh://ssh.example.com:22", binding.origin)
        assertEquals(binding, CredentialBinding.forSsh("server", "ssh.example.com", 22))
        assertEquals("ssh://[::1]:8022", CredentialBinding.forSsh("server", "::1", 8022).origin)
        assertNotEquals(binding, CredentialBinding.forSsh("different", "ssh.example.com", 22))
        assertNotEquals(binding, CredentialBinding.forSsh("server", "ssh.example.com", 2222))
        assertNotEquals(binding, CredentialBinding.forMcp("server", URI("https://ssh.example.com")))
    }

    @Test
    fun sshSecretRejectsAmbiguousAuthoritiesAndPorts() {
        for (invalid in listOf("", "ssh://host", "user@host", "host/path", "host:22", "host%1", " host")) {
            assertThrows(invalid, IllegalArgumentException::class.java) { CredentialBinding.forSsh("ssh", invalid, 22) }
        }
        for (invalid in listOf(0, -1, 65_536)) {
            assertThrows(IllegalArgumentException::class.java) { CredentialBinding.forSsh("ssh", "host", invalid) }
        }
    }

    @Test
    fun bindingUsesCanonicalOriginAndKeepsModelAndMcpCredentialsSeparate() {
        val endpoint = URI("HTTPS://API.Example.com:443/v1/chat")
        val profile = ModelProfile("profile-1", "revision-1", "chat", endpoint, LlmProtocol.OpenAiChat)
        val model = CredentialBinding.forModel(profile)
        val mcp = CredentialBinding.forMcp(profile.profileId, endpoint)
        assertEquals("https://api.example.com", model.origin)
        assertEquals(model, CredentialBinding.forModel(profile.copy(endpoint = URI("https://api.example.com/v2/chat"))))
        assertNotEquals(model, CredentialBinding.forModel(profile.copy(endpoint = URI("https://api.example.com:8443/v1/chat"))))
        assertNotEquals(model, mcp)
        assertThrows(IllegalArgumentException::class.java) {
            CredentialBinding.forMcp("server", URI("http://api.example.com/mcp"))
        }
    }
}
