package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class ModelTurnPreparerTest {
    private val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val model = ModelProfile("profile", "1", "text-model", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
    private val ledger = ModelDisclosureScope(scope, model) { 0L }
    private val permission = LocalPermissionEngine(ledger)
    private val encoder = ModelRequestEncoder()
    private val preparer = ModelTurnPreparer(
        ModelCapabilities(model, 8192, 2048, supportsTools = false),
        encoder, ModelDestinationPolicy(), permission, "local-session",
    )

    @Test fun privateSourceNeedsTrustedConfirmationBeforeExactBodyCanBeSent() = runBlocking {
        ledger.register("input", ModelDisclosure.AlreadyAuthorized)
        ledger.register("file", ModelDisclosure.ConfirmForRequest)
        ledger.derive("summary", setOf("file"))
        val prompt = TurnPrompt(scope, 0, 1, ReasoningEffort(),
            listOf(ModelMessage.User("Use the attached summary", setOf("input", "summary"))), null)

        val challenge = (preparer.prepare(prompt, null) as ModelPreparation.Ask).challenge
        assertTrue(preparer.prepare(prompt, challenge.id) is ModelPreparation.Pause)
        assertTrue(permission.approveFromTrustedUi(challenge.id, scope, 0))
        val request = (preparer.prepare(prompt, challenge.id) as ModelPreparation.Ready).request
        assertTrue(permission.consume(request, encoder.bodyDigest(request)))
        assertFalse(permission.consume(request, encoder.bodyDigest(request)))
    }

    @Test fun unregisteredOrLocallyBlockedSourceCannotProduceEgress() = runBlocking {
        ledger.register("blocked", ModelDisclosure.LocalOnly)
        val prompt = TurnPrompt(scope, 0, 1, ReasoningEffort(),
            listOf(ModelMessage.User("text", setOf("unregistered"))), null)
        assertTrue(preparer.prepare(prompt, null) is ModelPreparation.Pause)
        assertTrue(preparer.prepare(prompt.copy(
            messages = listOf(ModelMessage.User("text", setOf("blocked"))),
        ), null) is ModelPreparation.Pause)
    }
}
