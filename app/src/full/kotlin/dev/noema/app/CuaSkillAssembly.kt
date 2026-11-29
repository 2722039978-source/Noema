package dev.noema.app

import android.os.SystemClock
import dev.noema.agent.ModelDisclosure
import dev.noema.agent.canonicalCallArguments
import dev.noema.cua.CuaAuditRecord
import dev.noema.cua.CuaRuntime
import dev.noema.cua.CuaStepKey
import dev.noema.cua.CuaStepRequest
import dev.noema.cua.UiNodeSnapshot
import dev.noema.skills.CardEnvelope
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.ModelResult
import dev.noema.skills.PayloadKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.storage.CuaAuditEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.job
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

internal fun AppSkillRuntime.installCua(app: NoemaApplication) {
    val observation = packSkill("cua", "cua.observe", "读取脱敏节点", "在本机读取用户选定窗口的脱敏节点",
        setOf("读屏", "界面", "观察"), SkillEffect.Read, setOf(PayloadKind.CuaStepPreview), JsonObject(emptyMap()),
        "仅使用本机返回的脱敏节点。取得当前窗口代际后才能提议滚动。请勿推测敏感控件或要求恢复裁剪数据。",
        AppToolPolicy("observe", { _, _, scope -> currentCua(scope)?.let { "${it.targetPackage}@${it.epoch}" } },
            disclosure = ModelDisclosure.ConfirmForRequest, resultPermitsOtherDestinations = false,
            scopeAvailable = { currentCua(it) != null }),
    ) { key -> CuaObservationTool(key, app) }
    val scroll = packSkill("cua", "cua.scroll", "按语义滚动", "在当前已授权窗口中滚动已验证的框架控件",
        setOf("滚动", "浏览", "读屏"), SkillEffect.Read, setOf(PayloadKind.CuaStepPreview), ScrollSchema,
        "仅使用本机刚返回的 snapshotId 和 nodeRef。它们只在同一窗口与代际内有效，失败后请等待用户重新选择窗口。",
        AppToolPolicy("scroll", { arguments, _, scope ->
            val active = currentCua(scope)
            val snapshot = CuaRuntime.snapshot.value
            if (active != null && snapshot != null && snapshot.epoch == active.epoch &&
                snapshot.snapshotId == arguments.string("snapshotId")) {
                "${snapshot.packageName}:${snapshot.windowId}:${snapshot.windowVersion}:${arguments.string("nodeRef")}"
            } else null
        }, disclosure = ModelDisclosure.ConfirmForRequest, resultPermitsOtherDestinations = false,
            scopeAvailable = { currentCua(it) != null }),
    ) { key -> CuaScrollTool(key, app) }
    install("cua", listOf(observation, scroll))
}

private fun currentCua(scope: SessionScope) = CuaRuntime.currentTask(scope)

private class CuaObservationTool(override val key: SkillKey, private val app: NoemaApplication) : SkillTool<JsonObject> {
    override val arguments = JsonObject.serializer()

    override suspend fun execute(arguments: JsonObject, context: ToolExecutionContext<*>): SkillResult {
        val started = SystemClock.elapsedRealtime()
        val active = currentCua(context.scope) ?: return cuaUnavailable()
        val current = CuaRuntime.snapshot.value ?: return cuaUnavailable()
        val record = CuaRuntime.audit.value.lastOrNull {
            it.snapshotId == current.snapshotId && it.snapshot.sessionId == active.sessionId && it.epoch == active.epoch
        } ?: return cuaUnavailable()
        val target = app.cuaTargetLabel(record.targetPackage)
        // Runtime node handles are projected only to the current, explicitly authorized model request.
        val references = buildList {
            fun visit(node: UiNodeSnapshot) {
                if (node is UiNodeSnapshot.Visible && size < 60) {
                    val fields = node.fields
                    add("${fields.nodeRef} · ${fields.role} · ${fields.safeLabel}")
                    node.children.forEach(::visit)
                }
            }
            record.snapshot.roots.forEach(::visit)
        }
        val card = SkillUiPayload.CuaStepPreview(record.snapshot.sessionId, UUID.randomUUID().toString(),
            record.snapshotId, target, CuaActionClass.Observe, "脱敏节点", CuaRisk.ReadOnly,
            DecisionKind.Allow, CuaEffectState.Verified, SystemClock.elapsedRealtime() - started)
        val facts = "本机脱敏快照 ${record.snapshotId}。已裁剪 ${record.redactedNodeCount} 个分支。\n" +
            references.joinToString("\n").take(1_600)
        return app.cuaCard(context, record, card, facts)
    }
}

private class CuaScrollTool(override val key: SkillKey, private val app: NoemaApplication) : SkillTool<JsonObject> {
    override val arguments = JsonObject.serializer()

    override suspend fun execute(arguments: JsonObject, context: ToolExecutionContext<*>): SkillResult {
        val owner = context.scope as? SessionScope.Persistent ?: return cuaUnavailable()
        val active = currentCua(owner) ?: return cuaUnavailable()
        val session = active.sessionId ?: return cuaUnavailable()
        val snapshot = arguments.string("snapshotId") ?: return cuaUnavailable()
        val node = arguments.string("nodeRef") ?: return cuaUnavailable()
        val forward = arguments["forward"]?.jsonPrimitive?.booleanOrNull ?: return cuaUnavailable()
        val step = CuaStepKey(session, owner.turn.runId, context.callId, UUID.randomUUID().toString(),
            canonicalCallArguments(arguments).sha256)
        val caller = currentCoroutineContext().job
        val response = try {
            val proposed = CuaRuntime.propose(CuaStepRequest(snapshot, node, step, CuaActionClass.Scroll, forward,
                owner, active.epoch, callerActive = { caller.isActive }))
            if (proposed.effectState != CuaEffectState.AwaitingApproval) proposed else {
                withTimeoutOrNull(35_000L) {
                    CuaRuntime.audit.mapNotNull { rows ->
                        rows.lastOrNull { it.result?.step == step }?.result?.takeUnless {
                            it.effectState in setOf(CuaEffectState.AwaitingApproval, CuaEffectState.Dispatched)
                        }
                    }.first()
                } ?: proposed.copy(decision = DecisionKind.Deny, effectState = CuaEffectState.EffectUnknown)
            }
        } finally {
            CuaRuntime.cancelStep(step)
        }
        val record = CuaRuntime.audit.value.lastOrNull { it.snapshotId == snapshot } ?: return cuaUnavailable()
        val target = app.cuaTargetLabel(record.targetPackage)
        val card = SkillUiPayload.CuaStepPreview(session, step.stepId, snapshot, target, response.effectiveClass,
            response.safeTargetLabel, response.risk, response.decision, response.effectState, response.elapsedMs)
        if (response.effectState == CuaEffectState.EffectUnknown) {
            val archival = card.copy(snapshotId = UUID.randomUUID().toString())
            val saved = app.saveCuaAudit(context, record, archival)
            return SkillResult.Failure(SkillFailureCode.EffectUnknown, "滚动后未获得可信回读，本轮已暂停",
                ToolEffectState.EffectUnknown,
                if (saved) dev.noema.skills.DeepLinkTarget.NodeAudit(archival.snapshotId) else null,
                archival.snapshotId.takeIf { saved })
        }
        return app.cuaCard(context, record, card, "本机结论 ${response.effectState.name}")
    }
}

private suspend fun NoemaApplication.cuaCard(
    context: ToolExecutionContext<*>, record: CuaAuditRecord, payload: SkillUiPayload.CuaStepPreview, facts: String,
): SkillResult {
    val archival = payload.copy(snapshotId = UUID.randomUUID().toString())
    if (!saveCuaAudit(context, record, archival)) return cuaUnavailable()
    return SkillResult.Success(ModelResult(facts, listOf("cua-snapshot:${archival.snapshotId}")),
        listOf(CardEnvelope(1, 0, payload.kind, UUID.randomUUID().toString(), 0, context.scope.turn.turnId,
            context.scope.turn.runId, context.callId, context.key.skillId, archival)), archival.snapshotId)
}

private suspend fun NoemaApplication.saveCuaAudit(
    context: ToolExecutionContext<*>, record: CuaAuditRecord, payload: SkillUiPayload.CuaStepPreview,
): Boolean {
    val ordinary = context.scope as? SessionScope.Persistent ?: return false
    val display = record.safeDisplay(payload.targetAppLabel)
    return writeCuaAudit(ordinary, CuaAuditEntity(payload.snapshotId, ordinary.turn.turnId,
        payload.actionClass.name, "${payload.decision.name} · ${payload.effectState.name}", payload.targetAppLabel,
        record.createdAtUtcMs, display.redactedBranches ?: 0, display.truncated, encodeCuaAuditRows(display.rows)))
}

internal fun NoemaApplication.cuaTargetLabel(packageName: String): String =
    CuaRuntime.launchableTargets(this).firstOrNull { it.packageName == packageName }?.label ?: packageName

private fun cuaUnavailable() = SkillResult.Failure(
    SkillFailureCode.Unavailable, "当前会话缺少有效的脱敏快照或窗口读取授权", ToolEffectState.NotDispatched,
)

private val ScrollSchema = Json.parseToJsonElement(
    """{"type":"object","properties":{"snapshotId":{"type":"string","minLength":1,"maxLength":120},"nodeRef":{"type":"string","minLength":1,"maxLength":120},"forward":{"type":"boolean"}},"required":["snapshotId","nodeRef","forward"],"additionalProperties":false}""",
).jsonObject
