package dev.noema.app

import dev.noema.agent.*
import dev.noema.skills.*
import dev.noema.storage.ArtifactEntity
import dev.noema.storage.VerifiedArtifact
import dev.noema.storage.fileCard
import kotlinx.serialization.json.*
import org.junit.Assert.*
import java.io.File
import java.util.UUID

internal class ReopenedTestFiles(private val directory: File) : ArtifactWriter {
    private val records = mutableMapOf<String, ArtifactEntity>()

    override suspend fun write(context: ToolExecutionContext<*>, name: String, mime: String, previewKind: PreviewKind, bytes: ByteArray): SkillUiPayload.DeliverableFile {
        require(context.scope is SessionScope.Persistent)
        val id = UUID.randomUUID().toString()
        val file = File(directory, id)
        file.writeBytes(bytes)
        val sha = mcpBodyHash(file.readBytes())
        check(sha == mcpBodyHash(bytes))
        val entry = ArtifactEntity(id, context.scope.turn.turnId, context.callId, sha, name, mime, bytes.size.toLong(),
            sha, previewKind.name, LocationState.Draft.name, Verification.Verified.name, System.currentTimeMillis())
        records[id] = entry
        return entry.fileCard()
    }

    fun open(id: String, turnId: String): VerifiedArtifact? {
        val record = records[id]?.takeIf { it.turnId == turnId } ?: return null
        val bytes = File(directory, id).readBytes()
        if (mcpBodyHash(bytes) != record.sha256 || bytes.size.toLong() != record.byteCount) return null
        return VerifiedArtifact(record, bytes)
    }
}

internal suspend fun AppSkillSession.prepareFixtureCall(
    scope: SessionScope, id: String, callId: String, arguments: JsonObject, sources: Set<String> = setOf("user-input"),
): ToolPreparation {
    val select = tools().single { it.wireName == "select_skills" }
    val ids = buildJsonObject { putJsonArray("ids") { add(id) } }
    val selected = resolve(ProviderCall("selection-$callId", select.wireName, ids, sources), select, scope, 0)
    if (selected !is ToolPreparation.Selection) return selected
    val tool = tools().single { it.key.skillId == id }
    return resolve(ProviderCall(callId, tool.wireName, arguments, sources), tool, scope, 0)
}

internal suspend fun LocalPermissionEngine.runApproved(prepared: ToolPreparation.Valid): SkillResult {
    val request = prepared.request
    val pending = evaluate(request) as PermissionDecision.Ask
    assertTrue(evaluate(request, pending.challenge.id) is PermissionDecision.Deny)
    assertTrue(approveFromTrustedUi(pending.challenge.id, request.scope, request.epoch))
    val grant = (evaluate(request, pending.challenge.id) as PermissionDecision.Allow).grant
    assertTrue(consumeTool(request, grant))
    return prepared.execute(grant)
}
