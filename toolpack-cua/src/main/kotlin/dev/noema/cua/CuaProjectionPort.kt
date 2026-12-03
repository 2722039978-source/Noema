package dev.noema.cua

import android.app.Activity
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

data class CuaProjectionBinding(
    val sessionId: String,
    val epoch: Long,
    val packageName: String,
    val windowId: Int,
    val displayId: Int,
) {
    init { require(sessionId.isNotBlank() && packageName.isNotBlank() && epoch >= 0 && windowId >= 0 && displayId >= 0) }
}

data class CuaProjectionBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    init { require(left >= 0 && top >= 0 && right > left && bottom > top) }
}

data class CuaProjectionWindowProof(
    val binding: CuaProjectionBinding,
    val windowGeneration: Long,
    val unobscured: Boolean,
    val bounds: CuaProjectionBounds,
) {
    init { require(windowGeneration >= 0) }
}

interface CuaProjectionAuthority {
    /** Selection, epoch, permissions and independent stop channel. Does not require the selected app to have focus. */
    fun isCurrent(binding: CuaProjectionBinding): Boolean
    /** Read the freshly focused, owned application window. Cached node labels do not constitute window proof. */
    fun currentWindow(binding: CuaProjectionBinding): CuaProjectionWindowProof?
    fun onProjectionRevoked(binding: CuaProjectionBinding)
}

@ConsistentCopyVisibility
data class CuaProjectionConsent internal constructor(val requestId: String, val intent: Intent)

@ConsistentCopyVisibility
data class CuaFrameRef internal constructor(val id: String, val sessionId: String, val epoch: Long)

class MaskedProjectionFrame internal constructor(
    val ref: CuaFrameRef,
    val width: Int,
    val height: Int,
    private val png: ByteArray,
) {
    val byteCount: Int get() = png.size
    fun copyPng(): ByteArray = png.copyOf()
}

enum class CuaProjectionFailure {
    Declined, StaleScope, NotificationUnavailable, NoWindow, UnsupportedTemplate, UnsafeFrame, Unavailable, Timeout, Revoked,
}

sealed interface CuaProjectionState {
    data object Idle : CuaProjectionState
    data class AwaitingConsent(val binding: CuaProjectionBinding) : CuaProjectionState
    data class Capturing(val binding: CuaProjectionBinding) : CuaProjectionState
    data class Ready(val frameRef: CuaFrameRef) : CuaProjectionState
    data class Unavailable(val reason: CuaProjectionFailure) : CuaProjectionState
}

/** Owns one user-requested frame. No platform token, image or saved state is shared with the assistant. */
class CuaProjectionPort(
    context: Context,
    private val authority: CuaProjectionAuthority,
    internal val notificationIcon: Int,
    private val localizedResources: (Context) -> android.content.res.Resources = { it.resources },
) {
    private val app = context.applicationContext
    private val stateFlow = MutableStateFlow<CuaProjectionState>(CuaProjectionState.Idle)
    val state: StateFlow<CuaProjectionState> = stateFlow.asStateFlow()
    private var frame: Pair<CuaProjectionBinding, MaskedProjectionFrame>? = null

    internal fun label(id: Int): String = localizedResources(app).getString(id)

    fun supportsTarget(packageName: String): Boolean = app.isDebugProjectionTemplate(packageName)

    fun prepareConsent(activity: Activity, binding: CuaProjectionBinding): CuaProjectionConsent? {
        if (!supportsTarget(binding.packageName)) {
            stateFlow.value = CuaProjectionState.Unavailable(CuaProjectionFailure.UnsupportedTemplate)
            return null
        }
        if (activity.isFinishing || activity.isDestroyed || !activity.window.decorView.isShown || !activity.hasWindowFocus() ||
            activity.applicationContext !== app || !eligible(binding)
        ) {
            stateFlow.value = CuaProjectionState.Unavailable(CuaProjectionFailure.StaleScope)
            return null
        }
        createProjectionNotificationChannel(app, label(R.string.cua_projection_channel))
        if (!projectionNotificationsAvailable(app)) {
            stateFlow.value = CuaProjectionState.Unavailable(CuaProjectionFailure.NotificationUnavailable)
            return null
        }
        val manager = app.getSystemService(MediaProjectionManager::class.java) ?: return null
        val consent = try { manager.createScreenCaptureIntent() } catch (_: RuntimeException) { return null }
        val existing = ProjectionInbox.current()
        if (existing != null && !existing.owner.eligible(existing.binding)) {
            existing.owner.stop(existing.binding.sessionId, existing.binding.epoch)
        }
        val ticket = ProjectionInbox.reserve(this, binding) ?: return null
        return CuaProjectionConsent(ticket.id, consent)
    }

    fun finishConsent(requestId: String, resultCode: Int, data: Intent?): Boolean {
        val ticket = ProjectionInbox.current()?.takeIf { it.owner === this && it.id == requestId } ?: return false
        if (resultCode != Activity.RESULT_OK || data == null) {
            ProjectionInbox.reject(ticket, CuaProjectionFailure.Declined)
            return false
        }
        if (!eligible(ticket.binding) || !projectionNotificationsAvailable(app)) {
            ProjectionInbox.reject(ticket, CuaProjectionFailure.StaleScope)
            return false
        }
        if (!ProjectionInbox.accept(ticket, Intent(data))) return false
        return try {
            app.startForegroundService(Intent(app, CuaProjectionService::class.java).putExtra(ProjectionTicketExtra, requestId))
                ?: error("Projection service unavailable")
            true
        } catch (_: RuntimeException) {
            ProjectionInbox.finish(ticket, CuaProjectionState.Unavailable(CuaProjectionFailure.Unavailable))
            false
        }
    }

    fun stop(sessionId: String, epoch: Long) {
        if (ProjectionInbox.stop(this, sessionId, epoch)) {
            app.stopService(Intent(app, CuaProjectionService::class.java))
        }
    }

    fun takeFrame(ref: CuaFrameRef): MaskedProjectionFrame? {
        val snapshot = synchronized(ProjectionInbox) { frame?.takeIf { it.second.ref == ref } } ?: return null
        if (!eligible(snapshot.first)) {
            stop(snapshot.first.sessionId, snapshot.first.epoch)
            return null
        }
        return synchronized(ProjectionInbox) {
            frame?.second?.takeIf { it.ref == ref }?.also { frame = null }
        }
    }

    internal fun eligible(binding: CuaProjectionBinding): Boolean =
        supportsTarget(binding.packageName) && app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false &&
            runCatching { authority.isCurrent(binding) }.getOrDefault(false)

    internal fun window(binding: CuaProjectionBinding): CuaProjectionWindowProof? =
        runCatching { authority.currentWindow(binding) }.getOrNull()?.takeIf { it.binding == binding && it.unobscured }

    internal fun notifyRevoked(binding: CuaProjectionBinding) { authority.onProjectionRevoked(binding) }

    /** These mutations are serialized by ProjectionInbox, including frame publication and stop. */
    internal fun state(value: CuaProjectionState) {
        if (value !is CuaProjectionState.Ready) frame = null
        stateFlow.value = value
    }

    internal fun store(ticket: ProjectionTicket, width: Int, height: Int, png: ByteArray) {
        val ref = CuaFrameRef(UUID.randomUUID().toString(), ticket.binding.sessionId, ticket.binding.epoch)
        frame = ticket.binding to MaskedProjectionFrame(ref, width, height, png)
        stateFlow.value = CuaProjectionState.Ready(ref)
    }

    internal fun clearStoppedFrame(sessionId: String, epoch: Long) {
        val previous = frame?.first
        val ready = stateFlow.value as? CuaProjectionState.Ready
        if (previous?.let { it.sessionId == sessionId && it.epoch == epoch } == true ||
            ready?.frameRef?.let { it.sessionId == sessionId && it.epoch == epoch } == true
        ) state(CuaProjectionState.Idle)
    }
}

internal const val ProjectionTicketExtra = "dev.noema.cua.projection_request"
internal const val ProjectionChannel = "noema_projection_capture"

internal class ProjectionTicket(val owner: CuaProjectionPort, val id: String, val binding: CuaProjectionBinding)
internal data class ProjectionStart(val ticket: ProjectionTicket, val result: Intent)

/** Single same-process inbox. Consent Intent is removed before MediaProjectionManager sees it. */
internal object ProjectionInbox {
    private enum class Phase { Awaiting, Accepted, Started }
    private var ticket: ProjectionTicket? = null
    private var phase = Phase.Awaiting
    private var consent: Intent? = null

    @Synchronized fun current() = ticket

    @Synchronized fun reserve(owner: CuaProjectionPort, binding: CuaProjectionBinding): ProjectionTicket? {
        if (ticket != null) return null
        return ProjectionTicket(owner, UUID.randomUUID().toString(), binding).also {
            ticket = it
            phase = Phase.Awaiting
            owner.state(CuaProjectionState.AwaitingConsent(binding))
        }
    }

    @Synchronized fun accept(request: ProjectionTicket, result: Intent): Boolean {
        if (ticket !== request || phase != Phase.Awaiting) return false
        consent = result
        phase = Phase.Accepted
        return true
    }

    @Synchronized fun claim(id: String?): ProjectionStart? {
        val request = ticket?.takeIf { it.id == id && phase == Phase.Accepted } ?: return null
        val result = consent ?: return null
        consent = null
        phase = Phase.Started
        request.owner.state(CuaProjectionState.Capturing(request.binding))
        return ProjectionStart(request, result)
    }

    /** Serializes first display allocation with revocation of this exact in-memory consent. */
    @Synchronized fun <T> allocate(request: ProjectionTicket, create: () -> T): T? =
        if (ticket === request && phase == Phase.Started) create() else null

    @Synchronized fun reject(request: ProjectionTicket, reason: CuaProjectionFailure) {
        if (phase == Phase.Awaiting) finish(request, CuaProjectionState.Unavailable(reason))
    }

    @Synchronized fun finish(request: ProjectionTicket, state: CuaProjectionState): Boolean {
        if (ticket !== request) return false
        clear()
        request.owner.state(state)
        return true
    }

    @Synchronized fun publish(request: ProjectionTicket, width: Int, height: Int, png: ByteArray): Boolean {
        if (ticket !== request || phase != Phase.Started) return false
        clear()
        request.owner.store(request, width, height, png)
        return true
    }

    @Synchronized fun stop(owner: CuaProjectionPort, sessionId: String, epoch: Long): Boolean {
        owner.clearStoppedFrame(sessionId, epoch)
        val request = ticket ?: return false
        if (request.owner !== owner || request.binding.sessionId != sessionId || request.binding.epoch != epoch) return false
        val stopService = phase != Phase.Awaiting
        finish(request, CuaProjectionState.Idle)
        return stopService
    }

    private fun clear() {
        ticket = null
        consent = null
        phase = Phase.Awaiting
    }
}

private fun createProjectionNotificationChannel(context: Context, label: String) {
    context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
        NotificationChannel(ProjectionChannel, label, NotificationManager.IMPORTANCE_LOW)
    )
}

internal fun projectionNotificationsAvailable(context: Context): Boolean =
    context.getSystemService(NotificationManager::class.java)?.let {
        it.areNotificationsEnabled() &&
            it.getNotificationChannel(ProjectionChannel)?.importance?.let { importance ->
                importance != NotificationManager.IMPORTANCE_NONE
            } == true
    } == true
