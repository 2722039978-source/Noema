package dev.noema.app

import android.app.Activity
import android.content.Intent
import androidx.lifecycle.Lifecycle
import dev.noema.agent.ModelProfile
import dev.noema.agent.canonicalCallArguments
import dev.noema.cua.CuaAuditRecord
import dev.noema.cua.CuaOverlayControl
import dev.noema.cua.CuaOverlayController
import dev.noema.cua.CuaOperation
import dev.noema.cua.CuaPhase
import dev.noema.cua.CuaProjectionAuthority
import dev.noema.cua.CuaProjectionBinding
import dev.noema.cua.CuaProjectionPort
import dev.noema.cua.CuaRuntime
import dev.noema.cua.CuaStepRequest
import dev.noema.cua.CuaToolReceipt
import dev.noema.cua.OverlayStatus
import dev.noema.cua.StopReason
import dev.noema.cua.UiNodeSnapshot
import dev.noema.skills.SessionScope
import dev.noema.storage.CuaAuditEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class AppFlavorHost(private val app: NoemaApplication, scope: CoroutineScope) : CuaSkillHost {
    val projection = CuaProjectionPort(app, object : CuaProjectionAuthority {
        override fun isCurrent(binding: CuaProjectionBinding) = CuaRuntime.isCurrent(binding)
        override fun currentWindow(binding: CuaProjectionBinding) = CuaRuntime.currentWindow(binding)
        override fun onProjectionRevoked(binding: CuaProjectionBinding) = CuaRuntime.onProjectionRevoked(binding)
    }, R.drawable.ic_noema_notification)

    private val overlay = CuaOverlayController(
        app,
        stop = { CuaRuntime.stopNow(it) },
        confirmVisible = { CuaRuntime.confirmVisibleControls(app, it) },
        returnToNoema = ::returnToNoema,
    )
    private var captureBinding: CuaProjectionBinding? = null

    init {
        CuaRuntime.initialize(app, R.drawable.ic_noema_notification)
        CuaRuntime.installOverlayControl(object : CuaOverlayControl {
            override fun ready(sessionId: String) = overlay.hasConfirmedSurface(sessionId)
            override fun touchBounds(sessionId: String) = overlay.touchBounds(sessionId)
            override fun stopOwnedTurn(owner: SessionScope.Persistent) {
                app.conversations.stopOwnedTurn(owner)
            }
            override fun stop(sessionId: String) {
                overlay.stop(sessionId)
                if (captureBinding?.sessionId == sessionId) stopProjection()
            }
        })
        scope.launch {
            CuaRuntime.state.collect { active ->
                val id = active.sessionId ?: return@collect
                val status = when (active.phase) {
                    CuaPhase.Observing -> OverlayStatus.Observing
                    CuaPhase.Executing -> OverlayStatus.ExecutingStep
                    CuaPhase.HandedOff -> OverlayStatus.HandedOff
                    CuaPhase.Completed -> OverlayStatus.Completed
                    CuaPhase.Arming, CuaPhase.Paused, CuaPhase.Stopped, CuaPhase.Idle -> OverlayStatus.Paused
                }
                if (active.phase in setOf(CuaPhase.Completed, CuaPhase.HandedOff)) stopProjection()
                overlay.setStatus(id, status, active.stepLabel)
            }
        }
    }

    fun installSkills(registry: AppSkillRuntime) = registry.installCua(this)

    fun arm(targetPackage: String, origin: VisibleConversationPage, profile: ModelProfile): Boolean {
        val activity = app.foregroundActivity ?: return false
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED ||
            !activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed
        ) return false
        val session = CuaRuntime.prepare(app, targetPackage, origin.id, origin.conversationId, profile.cuaBinding()) ?: return false
        if (overlay.show(session, CuaRuntime.state.value.displayId)) return true
        CuaRuntime.stopNow(StopReason.PermissionLost)
        return false
    }

    fun bindVisibleTurn(page: VisibleConversationPage, turn: SessionScope.Persistent, profile: ModelProfile?) {
        if (!page.isVisible()) return
        if (profile == null || !CuaRuntime.bindVisibleTurn(page.id, page.conversationId, turn, profile.cuaBinding())) {
            CuaRuntime.abandonVisiblePage(page.id)
        }
    }

    fun abandonVisiblePage(page: VisibleConversationPage) = CuaRuntime.abandonVisiblePage(page.id)

    fun abandonConversation(conversationId: String) = CuaRuntime.abandonConversation(conversationId)

    fun ownsInteractiveTurn(turn: SessionScope.Persistent) = CuaRuntime.ownsActiveTurn(turn)

    private fun profile(scope: SessionScope): ModelProfile? = app.conversations.state.value.conversation(scope.turn.conversationId)
        ?.turns?.lastOrNull { it.registeredTurn == scope.turn }?.modelProfile

    override fun currentTask(scope: SessionScope) = CuaRuntime.currentTask(scope)

    override fun canDisclose(scope: SessionScope, sessionId: String): Boolean {
        val profile = profile(scope) ?: return false
        return CuaRuntime.canDisclose(scope, sessionId, profile.cuaBinding())
    }

    override suspend fun perform(request: CuaStepRequest): CuaToolReceipt {
        val pinned = profile(request.owner)
        val vision = app.conversations.state.value.modelChoices.any { it.capabilities.profile == pinned && it.capabilities.supportsImages }
        return CuaRuntime.perform(request.copy(modelBinding = pinned?.cuaBinding(), captureImage = vision),
            app.foregroundActivity?.takeIf {
                request.operation == CuaOperation.LaunchTarget && it.lifecycle.currentState == Lifecycle.State.RESUMED
            })
    }

    override fun targetLabel(packageName: String) = app.cuaTargetLabel(packageName)

    override suspend fun saveAudit(scope: SessionScope.Persistent, audit: CuaAuditEntity) = app.writeCuaAudit(scope, audit)

    fun projectionConsent(activity: Activity) = CuaRuntime.state.value.sessionId
        ?.let(CuaRuntime::captureBinding)
        ?.let { binding ->
            projection.prepareConsent(activity, binding)?.also { captureBinding = binding }
        }

    fun stopProjection() {
        val capture = captureBinding ?: return
        captureBinding = null
        projection.stop(capture.sessionId, capture.epoch)
    }

    private fun returnToNoema(sessionId: String) {
        val active = CuaRuntime.state.value
        if (active.sessionId != sessionId) return
        if (active.phase !in setOf(CuaPhase.Observing, CuaPhase.Executing)) overlay.stop(sessionId)
        app.startActivity(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }
}

internal fun ModelProfile.cuaBinding(): String = canonicalCallArguments(buildJsonObject {
    put("profile", profileId)
    put("revision", revision)
    put("model", modelId)
    put("endpoint", endpoint.toASCIIString())
    put("protocol", protocol.name)
}).sha256

internal fun CuaAuditRecord.safeDisplay(targetLabel: String): CuaAuditDisplay = CuaAuditDisplay(
    targetLabel,
    result?.effectiveClass?.name ?: "Observe",
    result?.let { "${it.decision.name} · ${it.effectState.name}" } ?: "已在本机脱敏",
    createdAtUtcMs,
    redactedNodeCount.coerceIn(0, 200),
    snapshot.truncated,
    snapshot.safeRows(),
)

private fun dev.noema.cua.UiTreeSnapshot.safeRows(): List<CuaAuditNode> = buildList {
    fun visit(node: UiNodeSnapshot, depth: Int) {
        if (size >= 200 || depth > 12) return
        when (node) {
            UiNodeSnapshot.Redacted -> add(CuaAuditNode(depth, "已裁剪", ""))
            is UiNodeSnapshot.Visible -> {
                add(CuaAuditNode(depth, node.fields.role, node.fields.safeLabel))
                node.children.forEach { visit(it, depth + 1) }
            }
        }
    }
    roots.forEach { visit(it, 0) }
}
