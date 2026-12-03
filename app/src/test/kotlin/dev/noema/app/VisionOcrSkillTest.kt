package dev.noema.app

import dev.noema.agent.LlmProtocol
import dev.noema.agent.LocalPermissionEngine
import dev.noema.agent.ModelAttachment
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelDisclosure
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelProfile
import dev.noema.agent.PermissionDecision
import dev.noema.agent.PermissionFactsProvider
import dev.noema.agent.ProviderCall
import dev.noema.agent.ToolPreparation
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillResult
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef
import dev.noema.skills.WorkspaceFileRef
import dev.noema.storage.WorkspaceEntry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.URI

class VisionOcrSkillTest {
    private val owner = SessionScope.Persistent(TurnRef("conv", "turn", "run"))
    private val profile = ModelProfile("deepseek", "rev", "deepseek-flash",
        URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat)
    private val connection = ConversationModelConnection(
        ModelCapabilities(profile, 100_000, 4096, true), ModelCredentialProvider { "test-token" },
    )
    private val image = ModelAttachment("photo", "image/png", setOf("user-photo"))
    private val labels = toolTestStrings()
    private val declaration = AppSkillRuntime().apply {
        installVisionOcr(labels) { _, _, _ -> error("An unapproved or changed input cannot create an OCR artifact") }
    }
    private val disclosure = ModelDisclosureScope(owner, profile) { 0 }.apply {
        register("user-photo", ModelDisclosure.AlreadyAuthorized, permitsOtherDestinations = false)
    }

    @Test fun attachmentToolRequiresItsOwnApprovalEvenForAnOfficialDeepSeekTurn() = runBlocking {
        val noVision = declaration.session(owner, "ocr", disclosure, emptySet(), null) { 0 }
        assertTrue(noVision.tools().none { it.key.skillId == VisionOcrSkillId })
        assertFalse(noVision.systemMessage()?.text.orEmpty().contains(VisionOcrSkillId))
        val vision = VisionOcrTurn(owner, connection, profile.endpoint, listOf(image), { _, _ -> byteArrayOf(1, 2) },
            null, emptySet(), labels, { null })
        val session = declaration.session(owner, "请识别图片", disclosure, emptySet(), null, visionOcr = vision) { 0 }
        checkNotNull(session.systemMessage())
        val tool = session.tools().single { it.key.skillId == VisionOcrSkillId }
        val arguments = buildJsonObject { put("attachmentIndex", 1) }
        val call = ProviderCall("photo-ocr", tool.wireName, arguments, setOf("user-photo"))
        val preparation = session.resolve(call, tool, owner, 0) as ToolPreparation.Valid
        val permission = LocalPermissionEngine(PermissionFactsProvider(session::permissionFacts))
        val challenge = permission.evaluate(preparation.request) as PermissionDecision.Ask
        assertTrue(challenge.challenge.humanSummary.contains("https://api.deepseek.com/v1/tools/ocr"))
        assertTrue(challenge.challenge.humanSummary.contains("第 1 张图片"))
        assertTrue(challenge.challenge.humanSummary.contains("SHA-256"))
        assertFalse(disclosure.canRequestExternalDisclosure(setOf("user-photo")))
        assertTrue(permission.evaluate(preparation.request, challenge.challenge.id) is PermissionDecision.Deny)
    }

    @Test fun vlmChoiceBindsTheSelectedVisionModelAndEndpoint() = runBlocking {
        val selected = ModelProfile("vision", "1", "gpt-5.4", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val vlm = ConversationModelConnection(ModelCapabilities(selected, 65000, 4096, true, supportsImages = true),
            ModelCredentialProvider { "test" })
        val vision = VisionOcrTurn(owner, connection, selected.endpoint, listOf(image), { _, _ -> byteArrayOf(1, 2) },
            null, emptySet(), labels, { null }).apply { visionModel = vlm }
        val prepared = requireNotNull(vision.prepare(VisionOcrArgs(attachmentIndex = 1, engine = "vlm")))
        assertEquals(selected.endpoint, prepared.destination)
        assertEquals(selected.modelId, prepared.vlmId)
        assertTrue(prepared.fingerprint(vision.modelOrigin).contains(selected.modelId))
        val official = requireNotNull(vision.prepare(VisionOcrArgs(attachmentIndex = 1, engine = "deepseek")))
        assertEquals(dev.noema.agent.DeepSeekOcrEndpoint, official.destination)
        vision.visionModel = null
        assertEquals(null, vision.prepare(VisionOcrArgs(attachmentIndex = 1, engine = "vlm")))
    }

    @Test fun switchingLanguagesChangesTheApprovalTextButNotTheSourceOrDestinationBinding() = runBlocking {
        suspend fun upload(labels: ToolStrings): PreparedVisionOcr {
            val turn = VisionOcrTurn(owner, connection, profile.endpoint, listOf(image), { _, _ -> byteArrayOf(1, 2) },
                null, emptySet(), labels) { null }
            return requireNotNull(turn.prepare(VisionOcrArgs(attachmentIndex = 1)))
        }
        val en = upload(toolTestStrings("values"))
        val zh = upload(labels)
        assertEquals(en.fingerprint("https://model.test"), zh.fingerprint("https://model.test"))
        val english = en.approvalTarget("https://model.test")
        val chinese = zh.approvalTarget("https://model.test")
        assertTrue(english.contains("Image 1 in this turn"))
        assertTrue(chinese.contains("第 1 张图片"))
        for (summary in listOf(english, chinese)) {
            assertTrue(summary.contains(en.destination.toASCIIString()))
            assertTrue(summary.contains(en.fileSha256))
            assertTrue(summary.contains("https://model.test"))
        }
        val file = en.copy(source = VisionOcrSource.Workspace(WorkspaceFileRef("root", "document")), label = "a\u202eb.pdf")
        assertTrue(file.approvalTarget("https://model.test").contains("a\\u202eb.pdf"))
        assertFalse(file.approvalTarget("https://model.test").contains('\u202e'))
        assertTrue(file.fingerprint("https://model.test") != en.fingerprint("https://model.test"))
    }

    @Test fun explicitLoopbackVisionUsesModelEgressWhileToolEgressStaysHttpsOnly() = runBlocking {
        val local = ModelProfile("loopback", "rev", "local-vlm", URI("http://127.0.0.1:9000/v1/responses"),
            LlmProtocol.OpenAiResponses, allowLocalLoopback = true)
        val conn = ConversationModelConnection(ModelCapabilities(local, 32000, 4096, true, supportsImages = true),
            ModelCredentialProvider { "unit-test" }, dev.noema.agent.ModelDestinationPolicy(setOf(local)))
        val turn = VisionOcrTurn(owner, connection, local.endpoint, listOf(image), { _, _ -> byteArrayOf(1, 2) },
            null, emptySet(), labels, { null }).apply { visionModel = conn }
        val upload = requireNotNull(turn.prepare(VisionOcrArgs(attachmentIndex = 1, engine = "vlm")))
        assertEquals("http://127.0.0.1:9000", turn.modelOrigin)
        turn.bindPermissions(LocalPermissionEngine(PermissionFactsProvider(turn::permissionFacts)))
        val refs = setOf("user-photo")
        val key = dev.noema.skills.SkillKey(VisionOcrSkillId, "v2", "a".repeat(64))
        val ctx = dev.noema.skills.ToolExecutionContext(owner, "call", key, dev.noema.skills.ExecutionGrantRef("grant","call",0), 0, null)
        val invocation = VisionOcrInvocation(turn, upload, ctx, refs, { true }, { true })
        val hash = "b".repeat(64)
        val draft = dev.noema.agent.ModelRequestDraft("request", owner, local, dev.noema.agent.ReasoningEffort(),
            dev.noema.agent.EffectiveReasoning.EndpointDefault, 4096, listOf(dev.noema.agent.ModelMessage.User("ocr", refs)), emptyList(), "session")
        assertFalse(invocation.authorize(local.endpoint, hash, hash))
        assertFalse(invocation.authorizeModel(draft, "c".repeat(64), hash))
        assertTrue(invocation.authorizeModel(draft, hash, hash))
        assertFalse(invocation.authorizeModel(draft, hash, hash))
    }

    @Test fun changedWorkspaceBytesFailBeforeTheRecognizeRequest() = runBlocking {
        val file = WorkspaceFileRef("root", "stable-resource-id")
        var contents = "%PDF-fixture-1".encodeToByteArray()
        val workspace = object : ToolWorkspaceAccess<SessionScope.Persistent> {
            override val scope = owner
            override suspend fun read(file: WorkspaceFileRef) = contents.inputStream()
            override suspend fun stage(opId: String, target: WorkspaceFileRef, content: InputStream): ToolDraftRef =
                error("OCR is a read-only workspace tool")
        }
        val vision = VisionOcrTurn(owner, connection, profile.endpoint, emptyList(), { _, _ -> null }, workspace,
            setOf("root"), labels) { ref -> WorkspaceEntry(ref.resourceId, "fixture.pdf", false, contents.size.toLong()) }
        val session = declaration.session(owner, "ocr", disclosure, setOf("root"), workspace,
            verifyWorkspaceSource = { true }, visionOcr = vision) { 0 }
        checkNotNull(session.systemMessage())
        val tool = session.tools().single { it.key.skillId == VisionOcrSkillId }
        val arguments = buildJsonObject { put("workspaceId", file.workspaceId); put("resourceId", file.resourceId) }
        val call = ProviderCall("file-ocr", tool.wireName, arguments, setOf("user-photo"))
        val preparation = session.resolve(call, tool, owner, 0) as ToolPreparation.Valid
        val permission = LocalPermissionEngine(PermissionFactsProvider(session::permissionFacts))
        val decision = permission.evaluate(preparation.request) as PermissionDecision.Ask
        assertTrue(permission.approveFromTrustedUi(decision.challenge.id, owner, 0))
        val grant = (permission.evaluate(preparation.request, decision.challenge.id) as PermissionDecision.Allow).grant
        assertTrue(permission.consumeTool(preparation.request, grant))
        contents = "%PDF-fixture-2".encodeToByteArray()

        val denied = preparation.execute(grant) as SkillResult.Failure
        assertEquals(ToolEffectState.NotDispatched, denied.effectState)
        assertTrue(denied.userMessage.contains("已改变"))
    }
}
