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
import dev.noema.skills.LocationState
import dev.noema.skills.ModelResult
import dev.noema.skills.PayloadKind
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.TurnRef
import dev.noema.skills.Verification
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.workspaceRootSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class WorkspaceSkillPolicyTest {
    private val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
    private val profile = ModelProfile("selected", "1", "model", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
    private val digest = "a".repeat(64)

    @Test
    fun boundManagedWriteAndModelEgressCanProceedUntilTheBindingIsWithdrawn() = runBlocking {
        var current = true
        val (session, disclosure, engine) = setup(managed = true, automatic = true, isCurrent = { current })
        val write = session.plan("workspace.write")
        val grant = (engine.evaluate(write.request, null) as PermissionDecision.Allow).grant
        assertTrue(engine.consumeTool(write.request, grant))
        val result = write.execute(grant) as SkillResult.Success
        val refs = result.modelResult.sourceRefs.toSet()
        val egress = modelEgressPermission(owner, profile, "request", refs, digest, 1)
        assertTrue(engine.evaluate(egress, null) is PermissionDecision.Allow)
        assertTrue(disclosure.revalidateSources(refs))

        val nextWrite = session.plan("workspace.write", "later")
        val nextGrant = (engine.evaluate(nextWrite.request, null) as PermissionDecision.Allow).grant
        current = false
        assertFalse(engine.consumeTool(nextWrite.request, nextGrant))
        assertFalse(disclosure.revalidateSources(refs))
    }

    @Test
    fun optOutSafAndOtherToolsKeepTheirApprovalRequirements() = runBlocking {
        val (manual, _, manualEngine) = setup(managed = true, automatic = false)
        assertTrue(manualEngine.evaluate(manual.plan("workspace.write").request, null) is PermissionDecision.Ask)
        val (saf, _, safEngine) = setup(managed = false, automatic = true)
        assertTrue(saf.tools().size == 1)
        assertTrue(safEngine.evaluate(saf.plan("workspace.read").request, null) is PermissionDecision.Ask)
        val (managed, _, managedEngine) = setup(managed = true, automatic = true)
        assertTrue(managedEngine.evaluate(managed.plan("other.write").request, null) is PermissionDecision.Ask)
    }

    private fun setup(
        managed: Boolean, automatic: Boolean, isCurrent: () -> Boolean = { true },
    ): Triple<AppSkillSession, ModelDisclosureScope, LocalPermissionEngine> {
        val runtime = AppSkillRuntime()
        runtime.install("test", listOf(
            tool("workspace.read", SkillEffect.Read, "WorkspaceRead"),
            tool("workspace.write", SkillEffect.Publish, "ManagedWorkspaceWrite"),
            tool("other.write", SkillEffect.DeviceWrite, "CalendarWrite"),
        ))
        val disclosure = ModelDisclosureScope(owner, profile, sourceIsCurrent = { it != workspaceRootSource("root") || isCurrent() }) { 1 }
        disclosure.register("user", ModelDisclosure.AlreadyAuthorized)
        val session = runtime.session(owner, "workspace", disclosure, setOf("root"), null,
            workspaceIsManaged = managed, workspaceUsesAutomaticApproval = automatic, workspacePermissionCurrent = isCurrent,
            verifyWorkspaceSource = { true }) { 1 }
        requireNotNull(session.systemMessage())
        return Triple(session, disclosure, LocalPermissionEngine(PermissionFactsProvider { disclosure.current(it) ?: session.permissionFacts(it) }))
    }

    private suspend fun AppSkillSession.plan(id: String, callId: String = "call"): ToolPreparation.Valid {
        val control = tools().first()
        val chosen = resolve(ProviderCall("select-$callId", control.wireName, json("""{"ids":["$id"]}"""), setOf("user")), control, owner, 1)
        assertTrue(chosen is ToolPreparation.Selection)
        val tool = tools().single { it.key.skillId == id }
        return resolve(ProviderCall(callId, tool.wireName, json("""{"workspaceId":"root"}"""), setOf("user")), tool, owner, 1)
            as ToolPreparation.Valid
    }

    private fun tool(id: String, effect: SkillEffect, action: String) = packSkill(
        "test", id, id, "local test", emptySet(), effect, setOf(PayloadKind.DeliverableFile),
        json("""{"type":"object","properties":{"workspaceId":{"type":"string"}},"required":["workspaceId"],"additionalProperties":false}"""),
        "Local test", AppToolPolicy(action, { args, roots, _ -> args.string("workspaceId")?.takeIf(roots::contains) }),
    ) { key ->
        object : SkillTool<JsonObject> {
            override val key: SkillKey = key
            override val arguments = JsonObject.serializer()
            override suspend fun execute(arguments: JsonObject, context: ToolExecutionContext<*>): SkillResult {
                val payload = SkillUiPayload.DeliverableFile("file", "file.txt", "text/plain", 1, digest,
                    LocationState.Draft, Verification.Verified, PreviewKind.Text)
                val card = CardEnvelope(1, 0, payload.kind, context.callId, 0, owner.turn.turnId, owner.turn.runId,
                    context.callId, key.skillId, payload)
                return SkillResult.Success(ModelResult("verified", listOf("source:${context.callId}"),
                    listOf(WorkspaceContentSource(WorkspaceFileRef("root", "file"), digest))), listOf(card), context.callId)
            }
        }
    }

    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
}
