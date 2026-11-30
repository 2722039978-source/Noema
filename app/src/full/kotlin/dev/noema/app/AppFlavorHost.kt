package dev.noema.app

import android.app.Activity
import android.content.Intent
import androidx.lifecycle.Lifecycle
import dev.noema.cua.CuaAuditRecord
import dev.noema.cua.CuaOverlayControl
import dev.noema.cua.CuaOverlayController
import dev.noema.cua.CuaPhase
import dev.noema.cua.CuaProjectionAuthority
import dev.noema.cua.CuaProjectionBinding
import dev.noema.cua.CuaProjectionPort
import dev.noema.cua.CuaRuntime
import dev.noema.cua.OverlayStatus
import dev.noema.cua.StopReason
import dev.noema.cua.UiNodeSnapshot
import dev.noema.skills.SessionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class AppFlavorHost(private val app: NoemaApplication, scope: CoroutineScope) {
    private val pendingAudit = MutableStateFlow<String?>(null)
    val auditRequests = pendingAudit.asStateFlow()
    val projection = CuaProjectionPort(app, object : CuaProjectionAuthority {
        override fun isCurrent(binding: CuaProjectionBinding) = CuaRuntime.isCurrent(binding)
        override fun currentWindow(binding: CuaProjectionBinding) = CuaRuntime.currentWindow(binding)
        override fun onProjectionRevoked(binding: CuaProjectionBinding) = CuaRuntime.onProjectionRevoked(binding)
    }, R.drawable.ic_noema_notification)

    private val overlay = CuaOverlayController(
        app,
        stop = { CuaRuntime.stopNow(it) },
        confirmVisible = { CuaRuntime.confirmVisibleControls(app, it) },
        openAudit = ::openOverlayAudit,
    )
    private var captureBinding: CuaProjectionBinding? = null

    init {
        CuaRuntime.initialize(app, R.drawable.ic_noema_notification)
        CuaRuntime.installOverlayControl(object : CuaOverlayControl {
            override fun ready(sessionId: String) = overlay.hasConfirmedSurface(sessionId)
            override fun hideForApproval(sessionId: String, approvalId: String) =
                overlay.hideForApproval(sessionId, approvalId)
            override fun restoreAfterApproval(sessionId: String, approvalId: String) =
                overlay.resumeAfterApproval(sessionId, approvalId)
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
                    CuaPhase.AwaitingApproval -> OverlayStatus.AwaitingApproval
                    CuaPhase.Executing -> OverlayStatus.ExecutingStep
                    CuaPhase.Arming, CuaPhase.Paused, CuaPhase.Stopped, CuaPhase.Idle -> OverlayStatus.Paused
                }
                overlay.setStatus(id, status)
            }
        }
    }

    fun installSkills(registry: AppSkillRuntime) = registry.installCua(app)

    fun arm(targetPackage: String, origin: VisibleConversationPage): Boolean {
        val activity = app.foregroundActivity ?: return false
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED ||
            !activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed
        ) return false
        val session = CuaRuntime.prepare(app, targetPackage, origin.id, origin.conversationId) ?: return false
        if (overlay.show(session, CuaRuntime.state.value.displayId)) return true
        CuaRuntime.stopNow(StopReason.PermissionLost)
        return false
    }

    fun bindVisibleTurn(page: VisibleConversationPage, turn: SessionScope.Persistent) {
        if (page.isVisible()) CuaRuntime.bindVisibleTurn(page.id, page.conversationId, turn)
    }

    fun abandonVisiblePage(page: VisibleConversationPage) = CuaRuntime.abandonVisiblePage(page.id)

    fun finishCuaTurn(turn: SessionScope.Persistent) = CuaRuntime.finishOwnedTurn(turn)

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

    fun consumeAudit(id: String) { pendingAudit.compareAndSet(id, null) }

    private fun openOverlayAudit(sessionId: String) {
        val active = CuaRuntime.state.value
        if (active.sessionId != sessionId || active.phase !in setOf(CuaPhase.Observing, CuaPhase.Executing)) return
        val recent = CuaRuntime.audit.value.lastOrNull { it.snapshot.sessionId == sessionId && it.epoch == active.epoch } ?: return
        pendingAudit.value = recent.snapshotId
        app.startActivity(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }
}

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
