package dev.noema.cua

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.SessionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** The same process-local gate protects every dispatch, the turn scope, and emergency stop. */
object CuaRuntime {
    private val gate = Any()
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val mutableState = MutableStateFlow(CuaSessionView())
    private val mutableSnapshot = MutableStateFlow<UiTreeSnapshot?>(null)
    private val mutableAudit = MutableStateFlow<List<CuaAuditRecord>>(emptyList())
    val state: StateFlow<CuaSessionView> = mutableState.asStateFlow()
    val snapshot: StateFlow<UiTreeSnapshot?> = mutableSnapshot.asStateFlow()
    val audit: StateFlow<List<CuaAuditRecord>> = mutableAudit.asStateFlow()

    private var platform: CuaPlatform? = null
    private var service: NoemaAccessibilityService? = null
    private var overlay: CuaOverlayControl? = null
    private var installed: InstalledTarget? = null
    private var approvedApps: Map<String, InstalledTarget> = emptyMap()
    private var task: CuaTaskAuthorization? = null
    private var windowId: Int? = null
    private var windowVersion = 0L
    private var live: LocalWindow.Collection? = null
    private var delivered: LocalWindow.Collection? = null
    private var lastScreenshotRequestAt: Long? = null
    private var notificationStarted = 0L
    private var volumeObserved = false
    private data class Review(
        val claim: CuaApprovalClaim, val signer: String, val snapshot: UiTreeSnapshot, val request: CuaStepRequest,
        val started: Long, val expiresAt: Long, val completion: CompletableDeferred<CuaToolReceipt>,
    )
    private var review: Review? = null
    private var pauseAfterStep = false
    private var inFlight: Dispatched? = null
    private var activeScript: ActiveScript? = null
    private val seenCalls = mutableSetOf<String>()
    private val stopListeners = mutableSetOf<(String, StopReason) -> Unit>()

    internal fun text(resource: Int): String = platform?.ui?.getString(resource).orEmpty()

    fun initialize(context: Context, notificationIcon: Int,
        localizedResources: (Context) -> android.content.res.Resources = { it.resources }) = synchronized(gate) {
        if (platform != null) return@synchronized
        val app = context.applicationContext
        platform = CuaPlatform(app, notificationIcon, localizedResources).also(CuaPlatform::dismiss)
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) stopNow(StopReason.Locked)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, filter)
    }

    fun installOverlayControl(control: CuaOverlayControl) = synchronized(gate) {
        if (overlay !== control && armed()) closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
        overlay = control
    }

    fun readiness(context: Context): CuaReadiness = synchronized(gate) {
        val local = platform?.takeIf { it.context.packageName == context.packageName }
        CuaReadiness(service != null, local?.overlayAllowed() == true, local?.notificationsAvailable() == true,
            local?.unlocked() == true, volumeObserved)
    }

    fun launchableTargets(context: Context, packageName: String? = null): List<CuaEligibleTarget> = synchronized(gate) {
        platform?.takeIf { it.context.packageName == context.packageName }
    }?.targets(packageName).orEmpty()

    fun profileHandoffs(context: Context): List<ProfileHandoff> = synchronized(gate) {
        platform?.takeIf { it.context.packageName == context.packageName }
    }?.profileHandoffs().orEmpty()

    fun openProfileHandoff(context: Context, target: ProfileHandoff): Boolean = synchronized(gate) {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val local = platform?.takeIf { it.context.packageName == context.packageName } ?: return false
        closeLocked(StopReason.User, CuaPhase.Stopped)
        local.openProfileHandoff(target)
    }

    fun prepare(
        context: Context, targetPackage: String, pageId: String, conversationId: String?, modelBinding: String,
        expectedSignerSetSha256: String? = null, allowedPackages: Set<String> = setOf(targetPackage),
    ): String? = synchronized(gate) {
        if (Looper.myLooper() != Looper.getMainLooper()) return null
        val local = platform?.takeIf { it.context.packageName == context.packageName } ?: return null
        if (service == null || overlay == null || !local.unlocked() || !local.overlayAllowed() ||
            !local.notificationsAvailable()) return null
        val identities = pinCuaTargets(targetPackage, allowedPackages, local::targetIdentity) ?: return null
        val target = identities.getValue(targetPackage)
        if (expectedSignerSetSha256 != null && target.signerSetSha256 != expectedSignerSetSha256) return null
        if (pageId.isBlank() || modelBinding.isBlank() || conversationId?.isBlank() == true) return null
        if (armed()) {
            if (state.value.phase != CuaPhase.HandedOff && state.value.targetPackage == targetPackage) return null
            closeLocked(StopReason.User, CuaPhase.Stopped)
        }
        state.value.sessionId?.let { overlay?.stop(it) }
        installed = target
        approvedApps = identities
        task = CuaTaskAuthorization(pageId, conversationId, modelBinding = modelBinding)
        delivered = null
        windowId = null
        seenCalls.clear()
        advanceWindow()
        val id = UUID.randomUUID().toString()
        mutableState.value = CuaSessionView(CuaPhase.Arming, id, targetPackage, 0, state.value.epoch + 1, allowedPackages = identities.keys.toSet())
        handler.postDelayed({ synchronized(gate) {
            if (state.value.sessionId == id && task?.owner == null && armed()) {
                closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
            }
        } }, ARM_TIMEOUT_MS)
        id
    }

    fun bindVisibleTurn(pageId: String, conversationId: String?, owner: SessionScope.Persistent, modelBinding: String): Boolean =
        synchronized(gate) {
            if (state.value.phase != CuaPhase.Observing || activeScript != null) return@synchronized false
            val previous = task ?: return@synchronized false
            task = previous.bind(pageId, conversationId, owner, modelBinding) ?: return@synchronized false
            val current = state.value
            var epoch = current.epoch
            if (previous.owner != null) {
                cancelReview()
                epoch++
                delivered = null
                seenCalls.clear()
                advanceWindow()
                scheduleCollection()
            }
            mutableState.value = current.copy(epoch = epoch, stepLabel = CuaOverlayText(R.string.cua_overlay_prepare))
            true
        }

    fun abandonVisiblePage(pageId: String): Unit = synchronized(gate) {
        if (task?.let { it.pageId == pageId && it.owner == null } == true) {
            closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
        }
    }

    fun abandonConversation(conversationId: String): Unit = synchronized(gate) {
        if (task?.conversationId == conversationId) closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
    }

    fun currentTask(scope: SessionScope): CuaSessionView? = synchronized(gate) {
        state.value.takeIf { it.phase == CuaPhase.Observing && !it.userPaused && it.targetPackage != null && task?.owns(scope) == true }
    }

    fun ownsActiveTurn(scope: SessionScope.Persistent): Boolean = synchronized(gate) {
        val active = state.value
        val id = active.sessionId ?: return false
        active.phase in listeningPhases && task?.owns(scope) == true && baseFailure() == null &&
            platform?.notificationVisible() == true &&
            (Looper.myLooper() != Looper.getMainLooper() || overlay?.ready(id) == true)
    }

    fun canDisclose(scope: SessionScope, sessionId: String, modelBinding: String): Boolean = synchronized(gate) {
        sessionId == state.value.sessionId && task?.let { it.owns(scope) && it.modelBinding == modelBinding } == true &&
            (state.value.phase == CuaPhase.HandedOff ||
                (state.value.phase in listeningPhases && baseFailure() == null && platform?.notificationVisible() == true))
    }

    fun confirmVisibleControls(context: Context, sessionId: String): Boolean = synchronized(gate) {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val staged = state.value
        val local = platform?.takeIf { it.context.packageName == context.packageName } ?: return false
        if (staged.phase != CuaPhase.Arming || staged.sessionId != sessionId) return false
        if (baseFailure() != null || overlay?.ready(sessionId) != true || !local.showStop(sessionId)) {
            closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
            return false
        }
        notificationStarted = SystemClock.uptimeMillis()
        mutableState.value = staged.copy(phase = CuaPhase.Observing, stepLabel = CuaOverlayText(R.string.cua_overlay_waiting))
        scheduleCollection()
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
        true
    }

    /** Called only by the local takeover dialog. End capture before displaying the OS task overview. */
    fun openRecentsFromCenter(activity: Activity, sessionId: String): Boolean = synchronized(gate) {
        val current = state.value
        val local = platform ?: return false
        val connected = service ?: return false
        if (Looper.myLooper() != Looper.getMainLooper() || activity.isDestroyed || activity.isFinishing ||
            activity.packageName != local.context.packageName || !local.unlocked() || current.sessionId != sessionId ||
            current.phase != CuaPhase.HandedOff || !current.recentsHandoff) return false
        if (!closeLocked(StopReason.User, CuaPhase.Stopped)) return false
        connected.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
    }

    fun stopNow(reason: StopReason): Boolean = synchronized(gate) { closeLocked(reason, CuaPhase.Stopped) }

    fun stopPendingIntent(context: Context, sessionId: String): PendingIntent {
        val intent = Intent(context, CuaStopReceiver::class.java).setAction(CUA_STOP_ACTION)
            .setData(Uri.Builder().scheme("noema-cua").authority("stop").appendPath(sessionId).build())
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun addStopListener(listener: (String, StopReason) -> Unit): AutoCloseable {
        synchronized(gate) { stopListeners.add(listener) }
        return AutoCloseable { synchronized(gate) { stopListeners.remove(listener) } }
    }

    fun captureBinding(sessionId: String): CuaProjectionBinding? = synchronized(gate) {
        val current = state.value
        val id = windowId ?: return null
        val target = current.targetPackage ?: return null
        if (current.sessionId != sessionId || current.phase != CuaPhase.Observing || current.userPaused || baseFailure() != null) return null
        CuaProjectionBinding(sessionId, current.epoch, target, id, current.displayId)
    }

    fun isCurrent(binding: CuaProjectionBinding): Boolean = synchronized(gate) {
        val current = state.value
        current.phase == CuaPhase.Observing && !current.userPaused && current.sessionId == binding.sessionId && current.epoch == binding.epoch &&
            current.targetPackage == binding.packageName && windowId == binding.windowId && current.displayId == binding.displayId &&
            baseFailure() == null && platform?.notificationVisible() == true
    }

    fun isCurrent(sessionId: String, epoch: Long, packageName: String, displayId: Int): Boolean = synchronized(gate) {
        val binding = captureBinding(sessionId) ?: return false
        binding.epoch == epoch && binding.packageName == packageName && binding.displayId == displayId && isCurrent(binding)
    }

    fun currentWindow(binding: CuaProjectionBinding): CuaProjectionWindowProof? = synchronized(gate) {
        if (Looper.myLooper() != Looper.getMainLooper() || !isCurrent(binding) || overlay?.ready(binding.sessionId) != true) return null
        service?.withCurrentWindow(binding.packageName, binding.windowId) {
            CuaProjectionWindowProof(binding, windowVersion, it.unobscured,
                CuaProjectionBounds(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom))
        }
    }

    fun onProjectionRevoked(binding: CuaProjectionBinding): Unit = synchronized(gate) {
        if (state.value.sessionId == binding.sessionId && state.value.epoch == binding.epoch) {
            closeLocked(StopReason.ProjectionRevoked, CuaPhase.Paused)
        }
    }

    internal fun stopForNotification(sessionId: String): Unit = synchronized(gate) {
        if (state.value.sessionId == sessionId) closeLocked(StopReason.Notification, CuaPhase.Stopped)
    }

    internal fun onVolumeKey(connected: NoemaAccessibilityService): Unit = synchronized(gate) {
        if (service === connected && armed()) {
            volumeObserved = true
            closeLocked(StopReason.VolumeKey, CuaPhase.Stopped)
        }
    }

    internal fun onServiceConnected(connected: NoemaAccessibilityService) = synchronized(gate) {
        if (service != null && service !== connected) closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
        service = connected
    }

    internal fun onServiceDisconnected(disconnected: NoemaAccessibilityService): Unit = synchronized(gate) {
        if (service === disconnected) {
            service = null
            closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
        }
    }

    internal fun onWindowEvent(connected: NoemaAccessibilityService, event: AccessibilityEvent) = synchronized(gate) {
        if (service !== connected || state.value.userPaused || state.value.phase !in listeningPhases) return@synchronized
        val windowChange = event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val targetEvent = event.packageName?.toString() == state.value.targetPackage && event.windowId == windowId
        if (windowChange || targetEvent) {
            val pending = review
            if (pending != null && Build.VERSION.SDK_INT >= 29 && event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                event.windowChanges == android.view.accessibility.AccessibilityEvent.WINDOWS_CHANGE_BOUNDS &&
                overlay?.ownsWindow(pending.request.step.sessionId, event.windowId) == true) return@synchronized
            advanceWindow()
            if (state.value.phase == CuaPhase.Observing) scheduleCollection()
        }
    }

    suspend fun runScript(script: CuaScript, request: CuaStepRequest, expectedTarget: CuaReplayableScript? = null): CuaScriptReceipt =
        withContext(Dispatchers.Main.immediate) {
            val reservation = synchronized(gate) {
                val target = installed
                if ((expectedTarget != null && (expectedTarget.targetPackage != target?.packageName ||
                        expectedTarget.signerSetSha256 != target.signerSetSha256)) ||
                    !ownsRequest(request, CuaPhase.Observing) || !dispatchReady(request.step.sessionId) ||
                    (script.steps.any { it.target is CuaScriptTarget.Node } &&
                        (delivered == null || (request.snapshotId != null && request.snapshotId != delivered?.snapshot?.snapshotId))) ||
                    target == null || seenCalls.size >= MAX_STEPS || !seenCalls.add(request.step.callId)
                ) return@withContext CuaScriptReceipt(script.steps.size, emptyList(), CuaScriptStop.Blocked, null)
                ActiveScript(UUID.randomUUID().toString(), delivered, target.packageName, target.signerSetSha256)
                    .also { activeScript = it }
            }
            try {
                val result = CuaScriptRunner().run(script, request.copy(scriptId = reservation.id)) { perform(it) }
                val replayable = if (result.completed) script.withReplayTargets { index, ref ->
                    reservation.selectors[index to ref]
                }?.let { CuaReplayableScript(reservation.targetPackage, reservation.signerSetSha256, it) } else null
                result.copy(replayable = replayable)
            } finally {
                synchronized(gate) { if (activeScript === reservation) activeScript = null }
            }
        }

    /** Called after a user-started local replay has collected its terminal receipt. */
    fun finishLocalReplay(sessionId: String, completed: Boolean): Unit = synchronized(gate) {
        if (state.value.sessionId == sessionId && state.value.phase in setOf(CuaPhase.Arming, CuaPhase.Observing)) {
            if (completed) closeLocked(StopReason.Completed, CuaPhase.Completed)
            else closeLocked(StopReason.HostCancelled, CuaPhase.Paused)
        }
    }

    fun setOverlayPaused(sessionId: String, pause: Boolean): Boolean = synchronized(gate) {
        val view = state.value
        if (Looper.myLooper() != Looper.getMainLooper() || view.sessionId != sessionId || !dispatchReady(sessionId)) return false
        if (view.phase == CuaPhase.Executing && pause && inFlight != null) {
            pauseAfterStep = true
            mutableState.value = view.copy(stepLabel = CuaOverlayText(R.string.cua_overlay_pausing))
            return true
        }
        if (view.phase != CuaPhase.Observing || view.userPaused == pause || inFlight != null) return false
        cancelReview()
        delivered = null
        advanceWindow()
        mutableState.value = view.copy(userPaused = pause, epoch = view.epoch + 1, stepLabel = if (pause) CuaOverlayText(R.string.cua_overlay_paused_by_user) else CuaOverlayText(R.string.cua_overlay_observe_again))
        if (!pause) scheduleCollection()
        true
    }

    private fun cancelReview() {
        val old = review ?: return
        review = null
        overlay?.clearReview(old.request.step.sessionId, old.claim.id)
        old.completion.complete(receipt(old.request, old.started, reason = CuaBlockReason.InvalidApproval))
    }

    suspend fun perform(request: CuaStepRequest, launchFrom: Activity? = null): CuaToolReceipt =
        withContext(Dispatchers.Main.immediate) {
            val completion = CompletableDeferred<CuaToolReceipt>()
            val started = SystemClock.uptimeMillis()
            val outcome = try {
                synchronized(gate) { evaluate(request, launchFrom, started, completion) } ?: completion.await()
            } finally {
                synchronized(gate) {
                    if (review?.request?.step == request.step) cancelReview()
                    if (inFlight?.request?.step == request.step) closeLocked(StopReason.HostCancelled, CuaPhase.Paused)
                }
            }
            if (request.captureImage && Build.VERSION.SDK_INT >= 30 && outcome.record != null &&
                outcome.result.effectState in setOf(CuaEffectState.Verified, CuaEffectState.Dispatched)
            ) appendScreenshot(if (request.operation is CuaOperation.SwitchApp) request.copy(epoch = outcome.record.epoch) else request, started, outcome) else outcome
        }

    private fun evaluate(
        request: CuaStepRequest, launchFrom: Activity?, started: Long, completion: CompletableDeferred<CuaToolReceipt>,
    ): CuaToolReceipt? {
        fun blocked(reason: CuaBlockReason = CuaBlockReason.TargetChanged) = receipt(request, started, reason = reason)
        if (state.value.userPaused || review != null || !ownsRequest(request, CuaPhase.Observing) ||
            (request.scriptId == null && (seenCalls.size >= MAX_STEPS || !seenCalls.add(request.step.callId)))
        ) return blocked()
        if (!dispatchReady(request.step.sessionId)) return blocked(CuaBlockReason.PolicyDenied)
        val current = state.value
        val pkg = current.targetPackage ?: return blocked()
        val connected = service ?: return blocked()
        var manual = false
        if (request.operation is CuaOperation.SwitchApp) {
            if (request.scriptId != null || request.operation.packageName == pkg || inFlight != null) return blocked()
            val destination = approvedApps[request.operation.packageName] ?: return blocked(CuaBlockReason.PolicyDenied)
            val local = platform ?: return blocked()
            if (local.targetIdentity(destination.packageName) != destination) return blocked(CuaBlockReason.TargetChanged)
            val intent = local.launchIntent(destination) ?: return blocked(CuaBlockReason.TargetNotVisible)
            val sourceWindow = connected.withCurrentWindow(pkg, onManual = { manual = true }) { collectWindow(it) }
            if (manual || sourceWindow?.hasPassword == true || sourceWindow?.screenHazard != null) return handoff(request, started)
            val appVisible = launchFrom?.takeIf { it.hasWindowFocus() && !it.isFinishing && !it.isDestroyed }
            if (sourceWindow == null && appVisible == null) return blocked(CuaBlockReason.TargetNotVisible)
            if (!dispatchReady(request.step.sessionId) || !request.callerActive()) return blocked()
            installed = destination
            delivered = null
            windowId = null
            advanceWindow()
            val next = current.epoch + 1
            mutableState.value = current.copy(targetPackage = destination.packageName, epoch = next)
            val flight = begin(request.copy(epoch = next), CuaActionClass.Observe, destination.packageName,
                CuaOverlayText(R.string.cua_overlay_open_named, destination.packageName), started, completion, LAUNCH_TIMEOUT_MS)
            if (!canContinue(flight)) { finish(flight, CuaEffectState.NotDispatched); return null }
            flight.attempted = true
            if (runCatching { (appVisible ?: connected).startActivity(intent) }.isFailure) finish(flight, CuaEffectState.EffectUnknown)
            else awaitLaunchedWindow(flight)
            return null
        }
        if (request.operation == CuaOperation.Observe || request.operation == CuaOperation.LaunchTarget) {
            mutableState.value = current.copy(stepLabel = CuaOverlayText(R.string.cua_overlay_reading))
            val captured = collectCurrent { manual = true }
            if (captured != null) {
                if (captured.tree.hasPassword || (request.scriptId != null && captured.tree.screenHazard != null)) {
                    return handoff(request, started, record = captured.record)
                }
                val label = if (request.operation == CuaOperation.LaunchTarget) text(R.string.cua_foreground) else text(R.string.cua_safe_nodes)
                val condition = request.condition
                val matched = condition?.let { captured.matches(it) }
                if (matched == true && condition is CuaScriptTarget.Node) {
                    val expected = activeScript?.initial?.candidates?.get(condition.nodeId)
                    val currentRef = expected?.let(captured.tree::rebound)
                    if (currentRef != null) rememberSelector(request, condition.nodeId, currentRef, captured.tree)
                }
                delivered = captured.tree
                return receipt(request, started, CuaActionClass.Observe, label, CuaEffectState.Verified, captured.record)
                    .copy(conditionMatched = matched)
            }
            delivered = null
            if (manual) return handoff(request, started)
            if (request.operation == CuaOperation.Observe) return blocked(CuaBlockReason.TargetNotVisible)
            return launch(request, launchFrom, started, completion)
        }
        if (request.operation == CuaOperation.Recents) {
            val receipt = handoff(request, started)
            if (state.value.phase == CuaPhase.HandedOff) mutableState.value = state.value.copy(recentsHandoff = true)
            return receipt
        }
        if (request.operation is CuaOperation.NodeGesture && (request.snapshotId == null || request.scriptId != null)) return blocked()
        val previous = if (request.scriptId == null) delivered else activeScript?.initial
        val second = (request.operation as? CuaOperation.NodeGesture)?.destination?.let {
            previous?.candidates?.get(it) ?: return blocked()
        }
        val priorCandidate = request.operation.nodeRef?.let { previous?.candidates?.get(it) ?: return blocked() }
        val expectedWindow = previous?.snapshot?.windowId.takeIf { priorCandidate != null }
        val evaluated = connected.withCurrentWindow(pkg, expectedWindow, onManual = { manual = true }) { window ->
            val fresh = collectWindow(window)
            if (fresh.hasPassword || (request.scriptId != null && fresh.screenHazard != null)) {
                return@withCurrentWindow WindowEvaluation(handoff(request, started, record = publishCollection(fresh).record))
            }
            val selector = request.operation.selector
            val expected = if (selector == null) priorCandidate else {
                val selected = CuaViewFinder(fresh.snapshot.roots).findFirst(selector)
                fresh.candidates[selected?.nodeRef] ?: return@withCurrentWindow WindowEvaluation(
                    blocked(CuaBlockReason.SelectorNotFound),
                )
            }
            val target = CuaDispatchTarget(request, if (priorCandidate != null) checkNotNull(previous).snapshot else fresh.snapshot, second)
            val operation = rebindNode(request.operation, expected, fresh, target.destination) ?: return@withCurrentWindow WindowEvaluation(blocked())
            val overlayBounds = overlay?.touchBounds(request.step.sessionId)
                ?: return@withCurrentWindow WindowEvaluation(blocked(CuaBlockReason.PolicyDenied))
            if (!target.matches(state.value, task, CuaPhase.Observing, window.windowId) || !dispatchReady(request.step.sessionId)) {
                return@withCurrentWindow WindowEvaluation(blocked())
            }
            request.operation.nodeRef?.let { originalRef ->
                operation.nodeRef?.let { rememberSelector(request, originalRef, it, fresh) }
            }
            val actual = CuaGesturePolicy.evaluate(operation, fresh, window.coverage + overlayBounds)
            if (actual.boundEditor && (request.scriptId != null || request.snapshotId == null)) {
                return@withCurrentWindow WindowEvaluation(handoff(request, started, actual, publishCollection(fresh).record))
            }
            WindowEvaluation(when (val disposition = disposition(target, actual)) {
                is CuaDisposition.Ask -> {
                    val node = actual.candidate
                    val signer = installed?.signerSetSha256
                    val logical = expected != null && node != null && expected.fingerprint == node.fingerprint &&
                        (request.operation.nodeRef != null || request.operation.selector != null)
                    val effect = disposition.action.effect
                    val button = request.operation is CuaOperation.Tap && node?.hazard == effect && node.clickable
                    val entity = if (node?.addressField == true && request.operation is CuaOperation.InputText) request.operation.value
                    else overlayReviewEntity(effect, actual.label, node?.contentDesc)
                    val addressEdit = request.operation is CuaOperation.InputText && node?.addressField == true
                    val actionable = actual.gesture != null || actual.nodeClick || button || addressEdit
                    val unknownPayload = effect == CuaActionClass.Send && fresh.hitCandidates.any { it.editable || it.ordinaryField || it.role == CuaNodeRole.Input }
                    if (!logical || !actionable || unknownPayload || entity == null || signer == null || !reviewable(window, fresh) ||
                        (effect in setOf(CuaActionClass.Send, CuaActionClass.Delete) && !button)) {
                        handoff(request, started, actual, publishCollection(fresh).record)
                    } else {
                        val ticket = Review(CuaApprovalClaim(UUID.randomUUID().toString(), request.step, disposition.action.target, effect),
                            signer, fresh.snapshot, request, started, SystemClock.uptimeMillis() + 30_000, completion)
                        review = ticket
                        val label = when {
                            actual.boundEditor && request.operation is CuaOperation.InputText -> CuaOverlayText(R.string.cua_overlay_insert, request.operation.value)
                            request.operation is CuaOperation.NodeGesture -> request.operation.kind.overlayText()
                            effect == CuaActionClass.Send -> CuaOverlayText(R.string.cua_overlay_send)
                            effect == CuaActionClass.Delete -> CuaOverlayText(R.string.cua_overlay_delete)
                            else -> CuaOverlayText(R.string.cua_overlay_execute_step)
                        }
                        val offer = CuaOverlayReview(ticket.claim.id, pkg, label, entity)
                        val shown = overlay?.review(request.step.sessionId, offer) { accept ->
                            synchronized(gate) {
                                if (review === ticket && Looper.myLooper() == Looper.getMainLooper()) {
                                    overlay?.clearReview(request.step.sessionId, ticket.claim.id)
                                    if (!accept || !ownsRequest(request, CuaPhase.Observing) || !dispatchReady(request.step.sessionId) ||
                                        state.value.userPaused || installed?.signerSetSha256 != signer || SystemClock.uptimeMillis() >= ticket.expiresAt) {
                                        cancelReview()
                                    } else {
                                        try { dispatch(request, target, expected, actual, connected, started, completion, ticket) }
                                        finally { if (review === ticket) cancelReview() }
                                    }
                                }
                            }
                        } == true
                        if (shown) {
                            handler.postDelayed({ synchronized(gate) { if (review === ticket) cancelReview() } }, 30_000L)
                            null
                        } else {
                            review = null
                            handoff(request, started, actual, publishCollection(fresh).record)
                        }
                    }
                }
                is CuaDisposition.HumanOnly -> {
                    handoff(request, started, actual, publishCollection(fresh).record)
                }
                is CuaDisposition.Eligible -> dispatch(request, target, expected, actual, connected, started, completion)
                is CuaDisposition.Blocked -> blocked(disposition.reason)
                is CuaDisposition.Approved -> blocked(CuaBlockReason.InvalidApproval)
            })
        } ?: return if (manual) handoff(request, started) else blocked(CuaBlockReason.TargetNotVisible)
        return evaluated.immediate
    }

    private fun rebindNode(operation: CuaOperation, expected: LocalWindow.Candidate?, tree: LocalWindow.Collection,
        second: LocalWindow.Candidate? = null): CuaOperation? {
        if (expected == null) return operation
        val ref = tree.rebound(expected) ?: return null
        if (tree.candidates[ref]?.fingerprint != expected.fingerprint) return null
        return when (operation) {
            is CuaOperation.NodeGesture -> {
                val destination = second?.let { next ->
                    val key = tree.rebound(next) ?: return null
                    if (tree.candidates[key]?.fingerprint != next.fingerprint) return null
                    key
                }
                if ((destination == null) != (operation.destination == null)) return null
                operation.copy(nodeRef = ref, destination = destination)
            }
            is CuaOperation.Tap -> operation.copy(nodeRef = ref, selector = null)
            is CuaOperation.Swipe -> operation.copy(nodeRef = ref, selector = null)
            is CuaOperation.InputText -> CuaOperation.InputText(ref, operation.value)
            else -> null
        }
    }

    private fun handoff(
        request: CuaStepRequest, started: Long, actual: CuaActionTarget? = null, record: CuaAuditRecord? = null,
    ): CuaToolReceipt {
        val outcome = receipt(request, started, actual?.effect ?: CuaActionClass.Handoff,
            actual?.label?.takeIf(String::isNotBlank) ?: text(R.string.cua_overlay_handed_off), CuaEffectState.HandedToUser, record, CuaBlockReason.NeedsManual)
        closeLocked(StopReason.HandedOff, CuaPhase.HandedOff)
        return outcome
    }

    private fun reviewable(window: LocalWindow, tree: LocalWindow.Collection) = window.unobscured && tree.proofComplete &&
        !tree.snapshot.truncated && !tree.hasSensitiveContent && !tree.hasPassword && tree.redactedCount == 0 && tree.masked.isEmpty()

    private fun disposition(target: CuaDispatchTarget, actual: CuaActionTarget, ticket: Review? = null): CuaDisposition {
        val request = target.request
        val local = CuaTarget(target.snapshot.packageName, target.snapshot.windowId,
            actual.candidate?.identity ?: "window", target.snapshot.windowVersion.toString() + ":" +
                (actual.candidate?.fingerprint ?: target.snapshot.snapshotId) + actual.destination?.let { ":" + it.fingerprint }.orEmpty(), request.epoch)
        if (actual.effect == CuaActionClass.Handoff) return CuaDisposition.HumanOnly(local, HumanFinalStep.SensitiveInput)
        val offered = when (actual.effect) {
            CuaActionClass.Send -> CuaAction.Send(local)
            CuaActionClass.Delete -> CuaAction.Delete(local)
            CuaActionClass.Edit -> CuaAction.Edit(local, request.step.argsDigest)
            else -> when (request.operation) {
                is CuaOperation.Tap, is CuaOperation.SystemAction, is CuaOperation.NodeGesture -> CuaAction.Select(local)
                is CuaOperation.Swipe -> CuaAction.Scroll(local, true)
                is CuaOperation.InputText -> CuaAction.Edit(local, request.step.argsDigest)
                else -> CuaAction.Observe(local)
            }
        }
        return CuaSafetyInterceptor.intercept(offered, ObservedCuaTarget(local, actual.effect, request.step),
            CuaSafetyInterceptor { _, observed ->
                when {
                    observed.effectiveClass == CuaActionClass.Unknown -> LocalDecision.Deny
                    request.operation is CuaOperation.NodeGesture || actual.boundEditor ||
                        (request.operation is CuaOperation.InputText && actual.needsUrlApproval) -> LocalDecision.Ask
                    else -> LocalDecision.Allow
                }
            }, ticket?.claim, CuaApprovalConsumer { claim ->
                if (review !== ticket || ticket == null || claim != ticket.claim || SystemClock.uptimeMillis() >= ticket.expiresAt ||
                    installed?.signerSetSha256 != ticket.signer || state.value.userPaused) false
                else { review = null; true }
            })
    }

    private fun dispatch(
        request: CuaStepRequest, target: CuaDispatchTarget, expected: LocalWindow.Candidate?, actual: CuaActionTarget,
        connected: NoemaAccessibilityService, started: Long, completion: CompletableDeferred<CuaToolReceipt>, ticket: Review? = null,
    ): CuaToolReceipt? {
        val name = when (request.operation) {
            is CuaOperation.Tap -> CuaOverlayText(R.string.cua_overlay_tap, actual.label.take(22))
            is CuaOperation.NodeGesture -> request.operation.kind.overlayText()
            is CuaOperation.Swipe -> CuaOverlayText(R.string.cua_overlay_swipe)
            is CuaOperation.InputText -> CuaOverlayText(R.string.cua_overlay_input)
            is CuaOperation.SystemAction -> if (request.operation.action == CuaSystemAction.Back) CuaOverlayText(R.string.cua_overlay_back) else CuaOverlayText(R.string.cua_overlay_home)
            else -> return receipt(request, started, reason = CuaBlockReason.PolicyDenied)
        }
        val flight = begin(request, actual.effect, actual.label.ifBlank { text(R.string.cua_window) }, name, started, completion)
        var manual = false
        var manualObservation: Observation? = null
        val dispatched = connected.withCurrentWindow(target.snapshot.packageName, target.snapshot.windowId,
            onManual = { manual = true }) { window ->
            val overlayBounds = overlay?.touchBounds(request.step.sessionId) ?: return@withCurrentWindow false
            val fresh = collectWindow(window)
            if (fresh.hasPassword || (request.scriptId != null && fresh.screenHazard != null)) {
                manual = true
                manualObservation = publishCollection(fresh)
                return@withCurrentWindow false
            }
            val operation = rebindNode(request.operation, expected, fresh, target.destination) ?: return@withCurrentWindow false
            val selector = request.operation.selector
            if (selector != null && CuaViewFinder(fresh.snapshot.roots).findFirst(selector)?.nodeRef != operation.nodeRef) {
                return@withCurrentWindow false
            }
            val checked = CuaGesturePolicy.evaluate(operation, fresh, window.coverage + overlayBounds)
            if (!actual.matches(checked) || !canContinue(flight) ||
                !target.matches(state.value, task, CuaPhase.Executing, window.windowId)
            ) return@withCurrentWindow false
            if (ticket != null) {
                if (!reviewable(window, fresh) || fresh.snapshot.copy(snapshotId = ticket.snapshot.snapshotId) != ticket.snapshot ||
                    disposition(target, checked, ticket) !is CuaDisposition.Approved) return@withCurrentWindow false
                flight.localApproval = true
            }
            val nodeClick = ticket != null && operation is CuaOperation.Tap && checked.candidate?.hazard == checked.effect &&
                checked.effect in setOf(CuaActionClass.Send, CuaActionClass.Delete)
            dispatchChecked(flight, operation, if (nodeClick) checked.copy(nodeClick = true) else checked, window, connected)
            true
        }
        if (dispatched != true) {
            if (ticket != null && review === ticket) review = null
            if (manual || ticket != null) finish(flight, CuaEffectState.HandedToUser, manualObservation, CuaBlockReason.NeedsManual)
            else finish(flight, CuaEffectState.NotDispatched, reason = CuaBlockReason.TargetChanged)
        }
        return null
    }

    private fun dispatchChecked(
        flight: Dispatched, operation: CuaOperation, actual: CuaActionTarget,
        window: LocalWindow, connected: NoemaAccessibilityService,
    ) {
        when (operation) {
            is CuaOperation.Tap -> {
                if (actual.nodeClick) {
                    val node = checkNotNull(actual.candidate)
                    flight.attempted = true
                    deliveredAction(flight, runCatching { window.click(node, flight.effect.takeIf { flight.localApproval }) }.getOrDefault(false))
                } else sendGesture(flight, connected, checkNotNull(actual.gesture)) { deliveredAction(flight, it) }
            }
            is CuaOperation.NodeGesture -> {
                if (!flight.localApproval) { finish(flight, CuaEffectState.NotDispatched); return }
                val node = requireNotNull(actual.candidate)
                when (operation.kind) {
                    CuaNodeGesture.ImeNext, CuaNodeGesture.ImePrevious ->
                        actThroughEditor(flight, operation, actual, connected, window.windowId)
                    CuaNodeGesture.LongPress, CuaNodeGesture.ImeAction -> {
                        flight.attempted = true
                        deliveredAction(flight, runCatching { window.nodeGesture(node, operation.kind) }.getOrDefault(false))
                    }
                    CuaNodeGesture.DoubleTap -> sendGesture(flight, connected, requireNotNull(actual.gesture)) { completed ->
                        if (completed) continueNodeGesture(flight, operation, actual, connected, window.windowId)
                        else finish(flight, CuaEffectState.EffectUnknown)
                    }
                    CuaNodeGesture.DragDrop -> {
                        flight.attempted = true
                        val started = runCatching { window.nodeGesture(node, operation.kind) }.getOrDefault(false)
                        if (started) continueNodeGesture(flight, operation, actual, connected, window.windowId)
                        else finish(flight, CuaEffectState.EffectUnknown)
                    }
                }
            }
            is CuaOperation.Swipe -> sendGesture(flight, connected, checkNotNull(actual.gesture)) { deliveredAction(flight, it) }
            is CuaOperation.InputText -> {
                val field = checkNotNull(actual.candidate)
                if (field.addressField && !flight.localApproval) {
                    finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
                    return
                }
                if (actual.boundEditor) actThroughEditor(flight, operation, actual, connected, window.windowId)
                else if (field.focused) sendText(flight, window, field, operation.value)
                else {
                    val targetWindow = window.windowId
                    sendGesture(flight, connected, checkNotNull(actual.gesture)) { completed ->
                        if (completed) handler.postDelayed({
                            synchronized(gate) { afterFocus(flight, field, targetWindow, operation) }
                        }, FOCUS_SETTLE_MS)
                        else finish(flight, CuaEffectState.EffectUnknown)
                    }
                }
            }
            is CuaOperation.SystemAction -> {
                flight.attempted = true
                deliveredAction(flight, runCatching { connected.sendSystemAction(operation.action) }.getOrDefault(false))
            }
            else -> finish(flight, CuaEffectState.NotDispatched)
        }
    }

    private fun actThroughEditor(
        flight: Dispatched, operation: CuaOperation, original: CuaActionTarget,
        service: NoemaAccessibilityService, windowId: Int,
    ) {
        val field = original.candidate
        val pkg = state.value.targetPackage
        if (!flight.localApproval || !canContinue(flight) || field?.resourceId == null || pkg == null) {
            finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
            return
        }
        val lease = runCatching { service.openEditorLease() }.getOrNull()
        if (lease == null) {
            finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
            return
        }
        flight.releaseEditor = lease
        handler.postDelayed({ synchronized(gate) {
            if (inFlight !== flight) return@synchronized
            val covers = overlay?.touchBounds(flight.request.step.sessionId)
            val sent = if (covers == null || !canContinue(flight)) false else service.withCurrentWindow(pkg, windowId, onManual = {}) { window ->
                val tree = collectWindow(window)
                if (!reviewable(window, tree)) return@withCurrentWindow false
                val rebound = rebindNode(operation, field, tree) ?: return@withCurrentWindow false
                val checked = CuaGesturePolicy.evaluate(rebound, tree, window.coverage + covers)
                if (!original.matches(checked) || !canContinue(flight)) return@withCurrentWindow false
                try {
                    service.actOnBoundEditor(pkg, field.resourceId, operation) { flight.attempted = true }
                } catch (_: RuntimeException) { false }
            } == true
            // Editor connection writes do not acknowledge delivery. Never read the field value or blindly retry.
            if (sent || flight.attempted) finish(flight, CuaEffectState.EffectUnknown)
            else finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
        } }, 250L)
    }

    /** Check both endpoints again under the dispatch gate after the first OS action. */
    private fun continueNodeGesture(
        flight: Dispatched, operation: CuaOperation.NodeGesture, original: CuaActionTarget,
        connected: NoemaAccessibilityService, windowId: Int,
    ) {
        val firstEnded = android.os.SystemClock.uptimeMillis()
        handler.postDelayed({ synchronized(gate) {
            if (inFlight !== flight) return@synchronized
            val pkg = state.value.targetPackage
            val covers = overlay?.touchBounds(flight.request.step.sessionId)
            if (pkg == null || covers == null || !canContinue(flight) || !flight.localApproval) {
                finish(flight, CuaEffectState.EffectUnknown)
                return@synchronized
            }
            val completed = connected.withCurrentWindow(pkg, windowId, onManual = {}) { window ->
                val tree = collectWindow(window)
                val rebound = rebindNode(operation, original.candidate, tree, original.destination) ?: return@withCurrentWindow false
                val drag = operation.kind == CuaNodeGesture.DragDrop
                val checked = CuaGesturePolicy.evaluate(rebound, tree, window.coverage + covers, continuingDrag = drag)
                if (!original.matches(checked) || !canContinue(flight)) return@withCurrentWindow false
                if (drag) {
                    val dest = checked.destination ?: return@withCurrentWindow false
                    deliveredAction(flight, runCatching { window.nodeGesture(dest, operation.kind, drop = true) }.getOrDefault(false))
                } else {
                    if (android.os.SystemClock.uptimeMillis() - firstEnded >= android.view.ViewConfiguration.getDoubleTapTimeout()) {
                        return@withCurrentWindow false
                    }
                    sendGesture(flight, connected, requireNotNull(checked.gesture)) { deliveredAction(flight, it) }
                }
                true
            }
            if (completed != true) finish(flight, CuaEffectState.EffectUnknown)
        } }, 60L)
    }

    private fun sendGesture(
        flight: Dispatched, connected: NoemaAccessibilityService, gesture: CuaGesturePlan, after: (Boolean) -> Unit,
    ) {
        if (!canContinue(flight) || !connected.canUseGestureCoordinates()) {
            finish(flight, CuaEffectState.NotDispatched, reason = CuaBlockReason.PolicyDenied)
            return
        }
        flight.attempted = true
        val sent = runCatching { connected.sendGesture(gesture) { completed ->
            synchronized(gate) { if (inFlight === flight) after(completed) }
        } }.getOrDefault(false)
        if (!sent) finish(flight, CuaEffectState.EffectUnknown)
    }

    private fun sendText(flight: Dispatched, window: LocalWindow, field: LocalWindow.Candidate, value: String) {
        if (!canContinue(flight)) {
            finish(flight, if (flight.attempted) CuaEffectState.EffectUnknown else CuaEffectState.NotDispatched)
            return
        }
        flight.attempted = true
        deliveredAction(flight, runCatching { window.setText(field, value) }.getOrDefault(false))
    }

    private fun afterFocus(
        flight: Dispatched, field: LocalWindow.Candidate, windowId: Int, operation: CuaOperation.InputText,
    ) {
        if (inFlight !== flight) return
        val pkg = state.value.targetPackage
        val obstruction = overlay?.touchBounds(flight.request.step.sessionId)
        if (pkg != null && obstruction != null && canContinue(flight)) {
            var manual = false
            val rebound = service?.withCurrentWindow(pkg, windowId, onManual = { manual = true }) { window ->
                val fresh = collectWindow(window)
                if (fresh.hasPassword) {
                    manual = true
                    return@withCurrentWindow false
                }
                val ref = fresh.rebound(field) ?: return@withCurrentWindow false
                val checked = CuaGesturePolicy.evaluate(CuaOperation.InputText(ref, operation.value), fresh, window.coverage + obstruction)
                if (checked.effect in manualActions) {
                    manual = true
                    return@withCurrentWindow false
                }
                val appeared = checked.candidate ?: return@withCurrentWindow false
                if (checked.effect != CuaActionClass.Edit || !appeared.focused) return@withCurrentWindow false
                sendText(flight, window, appeared, operation.value)
                true
            }
            if (rebound == true) return
            if (manual) {
                finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
                return
            }
        }
        finish(flight, CuaEffectState.EffectUnknown)
    }

    private fun deliveredAction(flight: Dispatched, accepted: Boolean) {
        if (!accepted) {
            finish(flight, CuaEffectState.EffectUnknown)
            return
        }
        flight.acknowledged = true
        handler.postDelayed({ synchronized(gate) {
            if (inFlight !== flight) return@synchronized
            if (!canContinue(flight)) {
                finish(flight, CuaEffectState.Dispatched, reason = CuaBlockReason.TargetChanged)
                return@synchronized
            }
            var manual = false
            val captured = collectCurrent { manual = true }
            if (captured?.tree?.hasPassword == true ||
                (flight.request.scriptId != null && captured?.tree?.screenHazard != null)
            ) {
                finish(flight, CuaEffectState.HandedToUser, captured, CuaBlockReason.NeedsManual)
                return@synchronized
            }
            if (manual && flight.request.scriptId != null) {
                finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
                return@synchronized
            }
            val reason = when {
                manual -> CuaBlockReason.NeedsManual
                captured == null -> CuaBlockReason.TargetNotVisible
                else -> null
            }
            finish(flight, CuaEffectState.Dispatched, captured, reason)
        } }, if (flight.request.scriptId == null) ACTION_SETTLE_MS else SCRIPT_ACTION_SETTLE_MS)
    }

    private fun launch(
        request: CuaStepRequest, source: Activity?, started: Long, completion: CompletableDeferred<CuaToolReceipt>,
    ): CuaToolReceipt? {
        val target = installed
        val local = platform
        if (source == null || target == null || local == null || source.packageName != local.context.packageName ||
            !source.hasWindowFocus() || source.isFinishing || source.isDestroyed
        ) return receipt(request, started, reason = CuaBlockReason.PolicyDenied)
        val intent = local.launchIntent(target) ?: return receipt(request, started, reason = CuaBlockReason.PolicyDenied)
        val flight = begin(request, CuaActionClass.Observe, text(R.string.cua_overlay_open_target), CuaOverlayText(R.string.cua_overlay_open_target), started, completion, LAUNCH_TIMEOUT_MS)
        if (!canContinue(flight) || !source.hasWindowFocus() || source.isFinishing || source.isDestroyed) {
            finish(flight, CuaEffectState.NotDispatched)
            return null
        }
        flight.attempted = true
        if (runCatching { source.startActivity(intent) }.isFailure) finish(flight, CuaEffectState.EffectUnknown)
        else awaitLaunchedWindow(flight)
        return null
    }

    private fun awaitLaunchedWindow(
        flight: Dispatched, previous: Pair<Int, NodeBounds?>? = null, since: Long = 0,
    ) {
        handler.postDelayed({
            synchronized(gate) {
                if (!canContinue(flight)) return@synchronized
                val target = state.value.targetPackage ?: return@synchronized
                var manual = false
                val observed = service?.withCurrentWindow(target, onManual = { manual = true }) {
                    it.windowId to it.bounds.toNodeBounds()
                }
                if (manual) {
                    finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
                    return@synchronized
                }
                val now = SystemClock.uptimeMillis()
                if (observed != null && observed == previous && now - since >= ACTION_SETTLE_MS) {
                    val captured = collectCurrent { manual = true }
                    if (captured != null) {
                        if (captured.tree.hasPassword) {
                            finish(flight, CuaEffectState.HandedToUser, captured, CuaBlockReason.NeedsManual)
                        } else finish(flight, CuaEffectState.Verified, captured)
                        return@synchronized
                    }
                    if (manual) {
                        finish(flight, CuaEffectState.HandedToUser, reason = CuaBlockReason.NeedsManual)
                        return@synchronized
                    }
                }
                awaitLaunchedWindow(flight, observed, if (observed == previous) since else now)
            }
        }, LAUNCH_POLL_MS)
    }

    private fun ownsRequest(request: CuaStepRequest, phase: CuaPhase): Boolean =
        request.scriptId == activeScript?.id && request.isCurrent(state.value, task, phase)

    private fun canContinue(flight: Dispatched): Boolean = inFlight === flight &&
        ownsRequest(flight.request, CuaPhase.Executing) && dispatchReady(flight.request.step.sessionId)

    private fun begin(
        request: CuaStepRequest, effect: CuaActionClass, label: String, stepLabel: CuaOverlayText, started: Long,
        completion: CompletableDeferred<CuaToolReceipt>, timeoutMs: Long = RECEIPT_TIMEOUT_MS,
    ): Dispatched {
        val flight = Dispatched(request, effect, label, started, completion)
        inFlight = flight
        mutableState.value = state.value.copy(phase = CuaPhase.Executing, stepLabel = stepLabel, stepNumber = state.value.stepNumber + 1)
        handler.postDelayed({ synchronized(gate) {
            if (inFlight === flight) finish(flight, flight.stopEffect())
        } }, timeoutMs)
        return flight
    }

    private fun finish(
        flight: Dispatched, effect: CuaEffectState, captured: Observation? = null, reason: CuaBlockReason? = null,
    ) {
        if (inFlight !== flight) return
        inFlight?.closeEditor()
        inFlight = null
        val result = receipt(
            flight.request, flight.started, if (effect == CuaEffectState.HandedToUser) CuaActionClass.Handoff else flight.effect,
            flight.label, effect, captured?.record, reason, flight.localApproval,
        )
        when {
            effect == CuaEffectState.EffectUnknown -> closeLocked(StopReason.UnknownEffect, CuaPhase.Paused)
            reason == CuaBlockReason.NeedsManual -> closeLocked(StopReason.HandedOff, CuaPhase.HandedOff)
            else -> {
                if (effect == CuaEffectState.Dispatched || effect == CuaEffectState.Verified) delivered = captured?.tree
                if (captured == null) advanceWindow()
                mutableState.value = state.value.copy(phase = CuaPhase.Observing, stepLabel = CuaOverlayText(R.string.cua_overlay_checking))
                if (pauseAfterStep) {
                    pauseAfterStep = false
                    setOverlayPaused(flight.request.step.sessionId, true)
                } else if (captured == null) scheduleCollection()
            }
        }
        flight.completion.complete(result)
    }

    private fun receipt(
        request: CuaStepRequest, started: Long, action: CuaActionClass = CuaActionClass.Unknown,
        label: String = text(R.string.cua_hidden_target), effect: CuaEffectState = CuaEffectState.NotDispatched,
        record: CuaAuditRecord? = null, reason: CuaBlockReason? = null, approvedLocally: Boolean = false,
    ): CuaToolReceipt {
        val risk = when {
            effect == CuaEffectState.HandedToUser || approvedLocally -> CuaRisk.High
            effect == CuaEffectState.NotDispatched -> CuaRisk.Blocked
            action == CuaActionClass.Observe -> CuaRisk.ReadOnly
            else -> CuaRisk.Low
        }
        val decision = when (effect) {
            CuaEffectState.HandedToUser -> DecisionKind.Ask
            CuaEffectState.NotDispatched -> DecisionKind.Deny
            else -> if (approvedLocally) DecisionKind.Ask else DecisionKind.Allow
        }
        val result = CuaStepResult(record?.snapshotId ?: request.snapshotId, request.step, action, label, risk, decision,
            effect, (SystemClock.uptimeMillis() - started).coerceAtLeast(0), reason)
        val updated = record?.copy(result = result)
        if (updated != null) {
            mutableAudit.value = (audit.value.filterNot { it.snapshotId == updated.snapshotId } + updated).takeLast(MAX_AUDIT)
        }
        return CuaToolReceipt(result, updated)
    }

    private fun collectCurrent(onManual: () -> Unit = {}): Observation? {
        val current = state.value
        val id = current.sessionId ?: return null
        val pkg = current.targetPackage ?: return null
        if (!dispatchReady(id)) return null
        val captured = service?.withCurrentWindow(pkg, onManual = onManual) { window ->
            publishCollection(collectWindow(window), window.coverage + listOfNotNull(overlay?.touchBounds(id)))
        }
        if (captured == null) {
            if (windowId != null) {
                windowId = null
                advanceWindow()
            }
            return null
        }
        return captured
    }

    private fun collectWindow(window: LocalWindow): LocalWindow.Collection {
        val current = state.value
        if (window.windowId != windowId) {
            windowId = window.windowId
            advanceWindow()
        }
        return window.collect(checkNotNull(current.sessionId), current.epoch, windowVersion)
    }

    private fun publishCollection(captured: LocalWindow.Collection, coverage: List<NodeBounds> = emptyList()): Observation {
        val shot = captured.snapshot
        val report = CuaAuditRecord(shot.snapshotId, shot.packageName, shot.epoch, System.currentTimeMillis(),
            captured.redactedCount, captured.snapshot)
        live = captured
        mutableSnapshot.value = captured.snapshot
        mutableAudit.value = (audit.value + report).takeLast(MAX_AUDIT)
        return Observation(captured, report, coverage)
    }

    private fun rememberSelector(request: CuaStepRequest, sourceRef: String, currentRef: String, tree: LocalWindow.Collection) {
        val index = request.scriptIndex ?: return
        val script = activeScript?.takeIf { it.id == request.scriptId } ?: return
        tree.stableSelector(currentRef)?.let { script.selectors[index to sourceRef] = it }
    }

    private fun LocalWindow.Collection.stableSelector(ref: String): ElementSelector? {
        val node = candidates[ref] ?: return null
        if (node.hazard != null || (node.resourceId == null && node.text == null && node.contentDesc == null)) return null
        val selector = runCatching {
            ElementSelector(text = node.text, contentDesc = node.contentDesc, id = node.resourceId, role = node.role.name)
        }.getOrNull() ?: return null
        return selector.takeIf { CuaViewFinder(snapshot.roots).findAll(it).singleOrNull()?.nodeRef == ref }
    }

    private fun Observation.matches(target: CuaScriptTarget): Boolean = when (target) {
        is CuaScriptTarget.Element -> {
            val fields = CuaViewFinder(tree.snapshot.roots).findFirst(target.selector)
            fields?.bounds?.let { box -> coverage.none { it.contains(box.center) } } == true
        }
        is CuaScriptTarget.Node -> {
            val original = activeScript?.initial
            val expected = original?.candidates?.get(target.nodeId)
            val current = expected?.let(tree::rebound)?.let(tree.candidates::get)
            original?.snapshot?.windowId == tree.snapshot.windowId && current?.fingerprint == expected?.fingerprint &&
                current?.bounds?.let { box -> coverage.none { it.contains(box.center) } } == true
        }
        is CuaScriptTarget.Point -> CuaGesturePolicy.evaluate(CuaOperation.Tap(null, target.point), tree, coverage)
            .effect == CuaActionClass.Select
    }

    @RequiresApi(30)
    private suspend fun appendScreenshot(request: CuaStepRequest, started: Long, outcome: CuaToolReceipt): CuaToolReceipt {
        val shot = outcome.record?.snapshot ?: return outcome
        val connected = synchronized(gate) {
            if (!canCaptureScreenshot(request, shot)) return outcome
            service ?: return outcome
        }
        repeat(2) { attempt ->
            val wait = synchronized(gate) { screenshotDelayMs(lastScreenshotRequestAt, SystemClock.uptimeMillis()) }
            if (wait > 0) delay(wait)
            var preflight: ScreenshotObservation? = null
            var requestedAt = 0L
            var manual: CuaToolReceipt? = null
            var retryInterval = false
            val onManual: (LocalWindow.Collection?) -> Unit = { tree ->
                manual = handoff(request, started, record = tree?.let(::publishCollection)?.record)
            }
            val capture = withTimeoutOrNull(SCREENSHOT_TIMEOUT_MS) {
                when (val read = connected.readDisplayScreenshot { take ->
                    synchronized(gate) {
                        if (service !== connected) return@synchronized false
                        preflight = captureProof(request, shot, connected, onManual) ?: return@synchronized false
                        requestedAt = SystemClock.uptimeMillis()
                        if (screenshotDelayMs(lastScreenshotRequestAt, requestedAt) > 0) return@synchronized false
                        lastScreenshotRequestAt = requestedAt
                        take()
                        true
                    }
                }) {
                    is CuaScreenshotRead.Frame -> {
                        try {
                            val before = preflight ?: return@withTimeoutOrNull null
                            val after = synchronized(gate) { captureProof(request, shot, connected, onManual) }
                            if (after == null || before.plan != after.plan || read.timestamp < requestedAt ||
                                before.tree.snapshot.windowVersion != after.tree.snapshot.windowVersion
                            ) return@withTimeoutOrNull null
                            val jpeg = withContext(Dispatchers.Default) {
                                runCatching { encodeCuaScreenshot(read.bitmap, after.plan) }.getOrNull()
                            } ?: return@withTimeoutOrNull null
                            synchronized(gate) {
                                if (service !== connected || !canCaptureScreenshot(request, shot) ||
                                    windowVersion != after.tree.snapshot.windowVersion
                                ) return@synchronized null
                                delivered = after.tree
                                val refreshed = publishCollection(after.tree).record
                                receipt(request, started, outcome.result.effectiveClass, outcome.result.safeTargetLabel,
                                    outcome.result.effectState, refreshed, outcome.result.reason, outcome.result.decision == DecisionKind.Ask).copy(screenshotJpeg = jpeg)
                            }
                        } finally {
                            read.bitmap.recycle()
                        }
                    }
                    CuaScreenshotRead.IntervalTooShort -> {
                        retryInterval = attempt == 0
                        null
                    }
                    CuaScreenshotRead.Unavailable -> null
                }
            }
            manual?.let { return it }
            if (capture != null) return capture
            if (!retryInterval) return outcome
        }
        return outcome
    }

    private fun canCaptureScreenshot(request: CuaStepRequest, shot: UiTreeSnapshot): Boolean =
        ownsRequest(request, CuaPhase.Observing) && dispatchReady(request.step.sessionId) &&
            delivered?.snapshot?.snapshotId == shot.snapshotId && state.value.targetPackage == shot.packageName

    private fun captureProof(
        request: CuaStepRequest, shot: UiTreeSnapshot, connected: NoemaAccessibilityService,
        onManual: (LocalWindow.Collection?) -> Unit,
    ): ScreenshotObservation? {
        if (!canCaptureScreenshot(request, shot)) return null
        val overlayBounds = overlay?.touchBounds(request.step.sessionId) ?: return null
        return connected.withCurrentWindow(shot.packageName, shot.windowId, forScreenshot = true, onManual = { onManual(null) }) { window ->
            val fresh = collectWindow(window)
            if (fresh.hasPassword || (request.scriptId != null && fresh.screenHazard != null)) {
                onManual(fresh)
                return@withCurrentWindow null
            }
            val plan = screenshotPlan(window, fresh, overlayBounds) ?: return@withCurrentWindow null
            ScreenshotObservation(fresh, plan)
        }
    }

    private fun baseFailure(): StopReason? {
        val local = platform ?: return StopReason.PermissionLost
        if (!local.unlocked()) return StopReason.Locked
        val target = installed ?: return StopReason.PermissionLost
        return if (service == null || !local.overlayAllowed() || !local.notificationsAvailable() ||
            local.targetIdentity(target.packageName) != target) StopReason.PermissionLost else null
    }

    private fun dispatchReady(id: String): Boolean =
        baseFailure() == null && platform?.notificationVisible() == true && overlay?.ready(id) == true

    private fun armed(): Boolean = state.value.phase in listeningPhases ||
        state.value.phase == CuaPhase.Arming || (state.value.phase == CuaPhase.HandedOff && task != null)

    private fun closeLocked(reason: StopReason, finalPhase: CuaPhase): Boolean {
        val current = state.value
        if (!armed()) return false
        val id = checkNotNull(current.sessionId)
        cancelReview()
        val owner = task?.owner
        val dispatched = inFlight
        pauseAfterStep = false
        val keepPrompt = finalPhase == CuaPhase.Completed || finalPhase == CuaPhase.HandedOff
        inFlight?.closeEditor()
        inFlight = null
        activeScript = null
        if (finalPhase != CuaPhase.HandedOff) task = null
        installed = null
        approvedApps = emptyMap()
        delivered = null
        windowId = null
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(collector)
        mutableState.value = current.copy(phase = finalPhase, epoch = current.epoch + 1, stopReason = reason, allowedPackages = emptySet(), recentsHandoff = false,
            stepLabel = when (finalPhase) {
                CuaPhase.Completed -> CuaOverlayText(R.string.cua_overlay_completed)
                CuaPhase.HandedOff -> CuaOverlayText(R.string.cua_overlay_handed_off)
                else -> null
            })
        advanceWindow()
        if (dispatched != null) {
            dispatched.completion.complete(receipt(dispatched.request, dispatched.started, dispatched.effect,
                dispatched.label, dispatched.stopEffect(), approvedLocally = dispatched.localApproval))
        }
        val cleanup = Runnable {
            synchronized(gate) {
                if (state.value.sessionId == id && finalPhase != CuaPhase.HandedOff) platform?.dismiss()
            }
            val listeners = synchronized(gate) { stopListeners.toList() }
            listeners.forEach { callback -> runCatching { callback(id, reason) } }
            if (!keepPrompt) runCatching { overlay?.stop(id) }
            if (owner != null && reason in emergencyReasons) overlay?.stopOwnedTurn(owner)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run() else handler.post(cleanup)
        return true
    }

    private fun advanceWindow() {
        windowVersion++
        live = null
        mutableSnapshot.value = null
    }

    private fun scheduleCollection() {
        handler.removeCallbacks(collector)
        handler.postDelayed(collector, COLLECT_MS)
    }

    private val collector = Runnable { synchronized(gate) {
        if (state.value.phase == CuaPhase.Observing && !state.value.userPaused && live == null) collectCurrent()
    } }
    private val watchdog = object : Runnable {
        override fun run() = synchronized(gate) {
            val current = state.value
            if (current.phase !in listeningPhases) return@synchronized
            val failure = baseFailure()
            if (failure != null || overlay?.ready(checkNotNull(current.sessionId)) != true ||
                (SystemClock.uptimeMillis() - notificationStarted > NOTIFICATION_GRACE_MS && platform?.notificationVisible() != true)
            ) closeLocked(failure ?: StopReason.PermissionLost, CuaPhase.Stopped)
            else {
                if (current.phase == CuaPhase.Observing && !current.userPaused && live == null) scheduleCollection()
                handler.postDelayed(this, WATCHDOG_MS)
            }
            Unit
        }
    }

    private class Dispatched(
        val request: CuaStepRequest, val effect: CuaActionClass, val label: String, val started: Long,
        val completion: CompletableDeferred<CuaToolReceipt>,
    ) {
        var releaseEditor: (() -> Unit)? = null
        fun closeEditor() {
            val release = releaseEditor ?: return
            releaseEditor = null
            runCatching { release() }
        }
        var localApproval = false
        var attempted = false
        var acknowledged = false

        fun stopEffect() = when {
            acknowledged -> CuaEffectState.Dispatched
            attempted -> CuaEffectState.EffectUnknown
            else -> CuaEffectState.NotDispatched
        }
    }

    private data class ActiveScript(
        val id: String, val initial: LocalWindow.Collection?, val targetPackage: String, val signerSetSha256: String,
        val selectors: MutableMap<Pair<Int, String>, ElementSelector> = mutableMapOf(),
    )
    private data class Observation(val tree: LocalWindow.Collection, val record: CuaAuditRecord, val coverage: List<NodeBounds>)
    private data class ScreenshotObservation(val tree: LocalWindow.Collection, val plan: CuaScreenshotPlan)
    private data class WindowEvaluation(val immediate: CuaToolReceipt?)

    private val listeningPhases = setOf(CuaPhase.Observing, CuaPhase.Executing)
    private val manualActions = setOf(CuaActionClass.Pay, CuaActionClass.Transfer, CuaActionClass.GrantSensitivePermission,
        CuaActionClass.Handoff, CuaActionClass.Send, CuaActionClass.Delete)
    private val emergencyReasons = setOf(StopReason.User, StopReason.Notification, StopReason.VolumeKey,
        StopReason.PermissionLost, StopReason.Locked, StopReason.ProjectionRevoked)
    private const val MAX_STEPS = 256
    private const val MAX_AUDIT = 16
    private const val COLLECT_MS = 70L
    private const val WATCHDOG_MS = 450L
    private const val ARM_TIMEOUT_MS = 120_000L
    private const val NOTIFICATION_GRACE_MS = 500L
    private const val RECEIPT_TIMEOUT_MS = 3_500L
    private const val FOCUS_SETTLE_MS = 250L
    private const val ACTION_SETTLE_MS = 600L
    private const val SCRIPT_ACTION_SETTLE_MS = 140L
    private const val SCREENSHOT_TIMEOUT_MS = 1_500L
    private const val LAUNCH_POLL_MS = 100L
    private const val LAUNCH_TIMEOUT_MS = 5_000L
}
