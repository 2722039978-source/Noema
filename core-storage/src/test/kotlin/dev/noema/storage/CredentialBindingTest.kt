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
