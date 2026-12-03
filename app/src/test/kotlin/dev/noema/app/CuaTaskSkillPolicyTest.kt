package dev.noema.app

import dev.noema.agent.LlmProtocol
import dev.noema.agent.LocalPermissionEngine
import dev.noema.agent.ModelDisclosure
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelProfile
import dev.noema.agent.PermissionDecision
import dev.noema.agent.PermissionFactsProvider
import dev.noema.agent.ProviderCall
import dev.noema.agent.ToolPreparation
import dev.noema.agent.modelEgressPermission
import dev.noema.skills.CardEnvelope
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.ManagedWorkspaceWriteReceipt
import dev.noema.skills.ModelResult
import dev.noema.skills.PayloadKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceFileRef
import dev.noema.workspace.WorkspaceToolOutput
import dev.noema.workspace.WorkspaceWriteTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest

class CuaTaskSkillPolicyTest {
    private val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
    private val profile = ModelProfile("selected", "1", "model", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
    private val snapshotRef = "cua-live-snapshot"
    private val userRefs = setOf("user-input")
    private val screen = "#1 [按钮] 搜索"

    @Test fun ordinaryActionIsAvailableOnlyToTheArmedTurnAndCannotReplayAfterStop() = runBlocking {
        val fixture = Fixture()
        val unrelated = SessionScope.Persistent(owner.turn.copy(runId = "other-run"))
        val temporary = SessionScope.Ephemeral(owner.turn)
        for (scope in listOf(unrelated, temporary)) {
            assertFalse(fixture.runtime.session(scope, "保存内容", fixture.disclosure, emptySet(), null) { 1 }
                .systemMessage()?.text.orEmpty().contains("cua.tap"))
        }
        val first = fixture.plan("cua.tap", "tap-1", JsonObject(emptyMap()), userRefs)
        val grant = (fixture.engine.evaluate(first.request, null) as PermissionDecision.Allow).grant
        assertTrue(fixture.engine.consumeTool(first.request, grant))
        assertTrue(first.execute(grant) is SkillResult.Success)
        assertFalse(fixture.engine.consumeTool(first.request, grant))

        val next = fixture.plan("cua.tap", "tap-2", JsonObject(emptyMap()), userRefs)
        val nextGrant = fixture.approve(next.request)
        fixture.armed = false
        assertFalse(fixture.engine.consumeTool(next.request, nextGrant))
        assertTrue(next.execute(nextGrant) is SkillResult.Failure)
        assertEquals(1, fixture.actions)
    }

    @Test fun approvedScreenFactsCanWriteToTheBoundWorkspaceAndStayOnTheSelectedModel() = runBlocking {
        val fixture = Fixture()
        val tap = fixture.plan("cua.tap", "tap-1", JsonObject(emptyMap()), userRefs)
        val captured = fixture.execute(tap) as SkillResult.Success
        val refs = captured.modelResult.sourceRefs.toSet()
        assertTrue(fixture.disclosure.revalidateSources(refs))
        val ownEgress = modelEgressPermission(owner, profile, "reply", refs, "a".repeat(64), 1)
        val other = profile.copy(endpoint = URI("https://relay.example/v1/responses"))
        fixture.approve(ownEgress)
        assertTrue(fixture.engine.evaluate(modelEgressPermission(owner, other, "reply", refs, "a".repeat(64), 1), null)
            is PermissionDecision.Deny)
        assertFalse(fixture.disclosure.canRequestExternalDisclosure(refs))

        val arguments = buildJsonObject {
            put("workspaceId", "root")
            put("path", "screen.txt")
            put("content", captured.modelResult.facts)
        }
        val write = fixture.plan("workspace.write", "write-1", arguments, refs)
        val written = fixture.execute(write, trustedApproval = true) as SkillResult.Success
        assertEquals(listOf(screen), fixture.workspace.contents)
        assertFalse(fixture.disclosure.canRequestExternalDisclosure(written.modelResult.sourceRefs.toSet()))

        val next = fixture.plan("workspace.write", "write-2", arguments, refs)
        val grant = fixture.approve(next.request)
        assertTrue(fixture.engine.consumeTool(next.request, grant))
        fixture.armed = false
        assertFalse(fixture.disclosure.revalidateSources(refs))
        assertTrue(next.execute(grant) is SkillResult.Failure)
        assertEquals(listOf(screen), fixture.workspace.contents)
    }

    @Test fun lowRiskDispatchThroughTheLiveSafetyInterceptorSurvivesTaint() = runBlocking {
        val fixture = Fixture(intercepted = true)
        fixture.disclosure.markUntrusted("untrusted-web:example")
        val next = fixture.plan("cua.tap", "navigation", JsonObject(emptyMap()), userRefs)
        assertTrue(fixture.engine.evaluate(next.request, null) is PermissionDecision.Allow)
        fixture.armed = false
        assertTrue(fixture.engine.evaluate(next.request, null) is PermissionDecision.Deny)
    }

    private inner class Fixture(intercepted: Boolean = false) {
        var armed = true
        var actions = 0
        val workspace = RecordingWorkspace()
        val runtime = AppSkillRuntime().apply {
            install("cua", listOf(packSkill("cua", "cua.tap", "点击", "点击当前目标", setOf("点击"),
                SkillEffect.DeviceWrite, setOf(PayloadKind.CuaStepPreview), json("""{"type":"object","additionalProperties":false}"""),
                "Uses only the live authorized target", AppToolPolicy(
                    "CuaTap", { _, _, scope -> "target@1".takeIf { armed && scope == owner } },
                    disclosure = ModelDisclosure.AlreadyAuthorized, resultPermitsOtherDestinations = false,
                    scopeAvailable = { armed && it == owner }, userBoundDeviceTask = true, usesCuaSafetyInterceptor = intercepted,
                    resultSourceCurrent = { source, scope -> armed && source == snapshotRef && scope == owner },
                )) { key ->
                object : SkillTool<JsonObject> {
                    override val key = key
                    override val arguments = JsonObject.serializer()
                    override suspend fun execute(arguments: JsonObject, context: ToolExecutionContext<*>): SkillResult {
                        actions++
                        val payload = SkillUiPayload.CuaStepPreview("session", context.callId, "snapshot", "Fixture",
                            CuaActionClass.Select, "搜索", CuaRisk.Low, DecisionKind.Allow, CuaEffectState.Dispatched, 0)
                        val card = CardEnvelope(1, 0, payload.kind, context.callId, 0, owner.turn.turnId, owner.turn.runId,
                            context.callId, key.skillId, payload)
                        return SkillResult.Success(ModelResult(screen, listOf(snapshotRef)), listOf(card), context.callId)
                    }
                }
            }))
            install("workspace", listOf(packSkill("workspace", "workspace.write", "写文件", "写入已绑定工作区", setOf("文件"),
                SkillEffect.Publish, setOf(PayloadKind.CodeDiffSummary),
                json("""{"type":"object","properties":{"workspaceId":{"type":"string"},"path":{"type":"string"},"content":{"type":"string"}},"required":["workspaceId","path","content"],"additionalProperties":false}"""),
                "Writes to the bound workspace", AppToolPolicy("ManagedWorkspaceWrite", { args, roots, _ ->
                    args.string("workspaceId")?.takeIf(roots::contains)
                })) { WorkspaceWriteTool(it, workspace) }))
        }
        private lateinit var session: AppSkillSession
        val disclosure = ModelDisclosureScope(owner, profile, sourceIsCurrent = { session.isSourceCurrent(it) }) { 1 }
        val engine = LocalPermissionEngine(PermissionFactsProvider { disclosure.current(it) ?: session.permissionFacts(it) })

        init {
            disclosure.register(userRefs.single(), ModelDisclosure.AlreadyAuthorized)
            session = runtime.session(owner, "保存内容", disclosure, setOf("root"), workspace,
                workspaceIsManaged = true, workspaceUsesAutomaticApproval = true) { 1 }
            assertTrue(session.systemMessage()?.text.orEmpty().contains("cua.tap"))
        }

        suspend fun plan(id: String, callId: String, args: JsonObject, refs: Set<String>): ToolPreparation.Valid {
            val tool = session.tools().single { it.key.skillId == id }
            return session.resolve(ProviderCall(callId, tool.wireName, args, refs), tool, owner, 1) as ToolPreparation.Valid
        }

        suspend fun approve(request: dev.noema.agent.PermissionRequest): dev.noema.skills.ExecutionGrantRef {
            val ask = engine.evaluate(request, null) as PermissionDecision.Ask
            assertTrue(engine.approveFromTrustedUi(ask.challenge.id, owner, request.epoch))
            return (engine.evaluate(request, ask.challenge.id) as PermissionDecision.Allow).grant
        }

        suspend fun execute(prepared: ToolPreparation.Valid, trustedApproval: Boolean = false): SkillResult {
            val grant = if (trustedApproval) approve(prepared.request) else (engine.evaluate(prepared.request, null) as PermissionDecision.Allow).grant
            assertTrue(engine.consumeTool(prepared.request, grant))
            return prepared.execute(grant)
        }
    }

    private inner class RecordingWorkspace : ToolWorkspaceAccess<SessionScope.Persistent>, WorkspaceToolOutput {
        override val scope = owner
        val contents = mutableListOf<String>()
        override suspend fun writeText(workspaceId: String, path: String, bytes: ByteArray, callId: String): ManagedWorkspaceWriteReceipt {
            assertEquals("root", workspaceId)
            assertEquals("screen.txt", path)
            contents += bytes.decodeToString()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            return ManagedWorkspaceWriteReceipt(callId, callId, hash, null)
        }
        override suspend fun read(file: WorkspaceFileRef): InputStream = error("Unexpected read")
        override suspend fun stage(opId: String, target: WorkspaceFileRef, content: InputStream): ToolDraftRef = error("Unexpected draft")
        override suspend fun describe(scope: SessionScope, ref: WorkspaceFileRef) = null
        override suspend fun searchFiles(scope: SessionScope, workspaceId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun recordArtifact(context: ToolExecutionContext<*>, workspaceId: String, displayName: String,
            mime: String, bytes: ByteArray, sources: List<WorkspaceContentSource>) = error("Unexpected artifact")
        override suspend fun compareDraft(scope: SessionScope, draft: ToolDraftRef) = null
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
}
