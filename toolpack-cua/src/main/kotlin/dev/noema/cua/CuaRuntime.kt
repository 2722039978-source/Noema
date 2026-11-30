package dev.noema.cua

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
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.SessionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.util.UUID

/** Process-local safety authority. The same lock closes the epoch and guards the only final OS dispatch. */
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
    private var task: CuaTaskAuthorization? = null
    private var windowId: Int? = null
    private var windowVersion = 0L
    private var live: LocalWindow.Collection? = null
    private var notificationStarted = 0L
    private var overlayRestoreDeadline = 0L
    private var volumeObserved = false
    private val approvalLedger = CuaApprovalLedger()
    private var approval: AwaitingApproval? = null
    private var inFlight: Dispatched? = null
    private val seenSteps = mutableSetOf<CuaStepKey>()
    private val stopListeners = mutableSetOf<(String, StopReason) -> Unit>()

    fun initialize(context: Context, notificationIcon: Int) = synchronized(gate) {
        if (platform != null) return@synchronized
        val app = context.applicationContext
        platform = CuaPlatform(app, notificationIcon).also(CuaPlatform::dismiss)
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

    fun prepare(context: Context, targetPackage: String, pageId: String, conversationId: String?): String? = synchronized(gate) {
        if (Looper.myLooper() != Looper.getMainLooper()) return null
        val local = platform?.takeIf { it.context.packageName == context.packageName } ?: return null
        if (service == null || overlay == null || !local.unlocked() || !local.overlayAllowed() ||
            !local.notificationsAvailable()) return null
        val target = local.targetIdentity(targetPackage) ?: return null
        if (armed() || pageId.isBlank() || conversationId?.isBlank() == true) return null
        installed = target
        task = CuaTaskAuthorization(pageId, conversationId)
        windowId = null
        seenSteps.clear()
        advanceWindow()
        val id = UUID.randomUUID().toString()
        mutableState.value = CuaSessionView(CuaPhase.Arming, id, targetPackage, 0, state.value.epoch + 1)
        handler.postDelayed({ synchronized(gate) {
            if (state.value.phase == CuaPhase.Arming && state.value.sessionId == id) {
                closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
            }
        } }, ARM_TIMEOUT_MS)
        id
    }

    fun bindVisibleTurn(pageId: String, conversationId: String?, owner: SessionScope.Persistent): Unit = synchronized(gate) {
        if (state.value.phase != CuaPhase.Observing) return@synchronized
        task?.bind(pageId, conversationId, owner)?.let { task = it }
    }

    fun abandonVisiblePage(pageId: String): Unit = synchronized(gate) {
        if (task?.let { it.pageId == pageId && it.owner == null } == true) {
            closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
        }
    }

    fun finishOwnedTurn(owner: SessionScope.Persistent): Unit = synchronized(gate) {
        if (task?.owns(owner) == true) closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
    }

    fun currentTask(scope: SessionScope): CuaSessionView? = synchronized(gate) {
        state.value.takeIf { it.phase == CuaPhase.Observing && it.targetPackage != null && task?.owns(scope) == true }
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
        mutableState.value = staged.copy(phase = CuaPhase.Observing)
        scheduleCollection()
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
        true
    }

    fun stopNow(reason: StopReason): Boolean = synchronized(gate) { closeLocked(reason, CuaPhase.Stopped) }

    fun cancelStep(step: CuaStepKey): Unit = synchronized(gate) {
        if (approval?.request?.step == step || inFlight?.result?.step == step) {
            closeLocked(StopReason.HostCancelled, CuaPhase.Paused)
        }
    }

    fun stopPendingIntent(context: Context, sessionId: String): PendingIntent {
        val intent = Intent(context, CuaStopReceiver::class.java).setAction(CUA_STOP_ACTION)
            .setData(Uri.Builder().scheme("noema-cua").authority("stop").appendPath(sessionId).build())
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    fun approvalIntent(context: Context, approvalId: String): Intent? = synchronized(gate) {
        if (state.value.pendingApprovalId != approvalId || approval?.claim?.id != approvalId) return null
        Intent(context, CuaApprovalActivity::class.java).setAction(CUA_APPROVAL_ACTION)
            .setData(Uri.Builder().scheme("noema-cua").authority("approve").appendPath(approvalId).build())
    }

    fun addStopListener(listener: (String, StopReason) -> Unit): AutoCloseable {
        synchronized(gate) { stopListeners.add(listener) }
        return AutoCloseable { synchronized(gate) { stopListeners.remove(listener) } }
    }

    fun captureBinding(sessionId: String): CuaProjectionBinding? = synchronized(gate) {
        val current = state.value
        val id = windowId ?: return null
        val target = current.targetPackage ?: return null
        if (current.sessionId != sessionId || current.phase != CuaPhase.Observing || baseFailure() != null) return null
        CuaProjectionBinding(sessionId, current.epoch, target, id, current.displayId)
    }

    fun isCurrent(binding: CuaProjectionBinding): Boolean = synchronized(gate) {
        val current = state.value
        current.phase == CuaPhase.Observing && current.sessionId == binding.sessionId && current.epoch == binding.epoch &&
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
        if (service !== connected || state.value.phase !in listeningPhases) return@synchronized
        actionReadinessFailure()?.let { closeLocked(it, CuaPhase.Stopped); return@synchronized }
        val current = state.value
        val pkg = event.packageName?.toString()
        val dispatch = inFlight
        if (dispatch != null && event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            pkg == current.targetPackage && event.windowId == windowId && event.eventTime >= dispatch.started &&
            connected.verifiesScroll(event, dispatch.target)) {
            finishDispatch(dispatch, CuaEffectState.Verified)
        }
        val windowChange = event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val targetEvent = pkg == current.targetPackage && event.windowId == windowId
        if (current.phase == CuaPhase.AwaitingApproval) {
            if (targetEvent && !windowChange) advanceWindow()
            scheduleCollection()
        } else if (windowChange || targetEvent) {
            advanceWindow()
            scheduleCollection()
        }
    }

    suspend fun propose(request: CuaStepRequest): CuaStepResult = withContext(Dispatchers.Main.immediate) {
        val started = SystemClock.uptimeMillis()
        val pending = CompletableDeferred<CuaStepResult>()
        val immediate = synchronized(gate) { evaluate(request, started, pending) }
        immediate ?: pending.await()
    }

    private fun evaluate(request: CuaStepRequest, started: Long, completion: CompletableDeferred<CuaStepResult>): CuaStepResult? {
        val current = state.value
        val latest = live ?: return result(request, started, reason = CuaBlockReason.TargetChanged)
        val candidate = latest.candidates[request.nodeRef] ?: return result(request, started, reason = CuaBlockReason.TargetChanged)
        val target = CuaDispatchTarget(request, latest.snapshot, candidate)
        if (!target.matches(current, task, CuaPhase.Observing, windowId, windowVersion) ||
            request.step in seenSteps || seenSteps.size >= MAX_STEPS) return result(request, started, reason = CuaBlockReason.TargetChanged)
        fun blocked(reason: CuaBlockReason) = result(request, started, reason = reason).also(::recordResult)
        actionReadinessFailure()?.let { closeLocked(it, CuaPhase.Stopped); return blocked(CuaBlockReason.PolicyDenied) }
        // Record before opening the window; once evaluated a call never acquires another dispatch opportunity.
        seenSteps.add(request.step)
        val checked = withFinalTarget(target, CuaPhase.Observing) { fresh, _ ->
            val observed = observedTarget(request, latest.snapshot, fresh)
            val action = requestedAction(request, observed.target)
            val disposition = if (action == null) CuaDisposition.Blocked(CuaBlockReason.UnknownEffect)
                else CuaSafetyInterceptor.intercept(action, observed, localPolicy)
            observed to disposition
        } ?: return blocked(CuaBlockReason.TargetChanged)
        val (observed, disposition) = checked
        return when (disposition) {
            is CuaDisposition.Blocked -> blockedWithTarget(request, started, candidate, observed, disposition.reason)
            is CuaDisposition.HumanOnly -> {
                val outcome = result(request, started, disposition.step.effectiveClass, candidate.label,
                    CuaRisk.High, DecisionKind.Ask, CuaEffectState.HandedToUser)
                recordResult(outcome)
                closeLocked(StopReason.User, CuaPhase.Paused)
                outcome
            }
            is CuaDisposition.Ask -> openApproval(target, started, observed, disposition.action.effect)
            is CuaDisposition.Eligible -> when (disposition.action) {
                is CuaAction.Observe -> result(request, started, CuaActionClass.Observe, candidate.label,
                    CuaRisk.ReadOnly, DecisionKind.Allow, CuaEffectState.Verified).also(::recordResult)
                is CuaAction.Scroll -> if (dispatchScroll(target, started, completion)) null else blocked(CuaBlockReason.TargetChanged)
                else -> blocked(CuaBlockReason.UnknownEffect)
            }
            is CuaDisposition.Approved -> blocked(CuaBlockReason.InvalidApproval)
        }
    }

    /** Both the one-use consume and the actual OS action enter here with a new window and node. */
    private fun <T : Any> withFinalTarget(
        target: CuaDispatchTarget, phase: CuaPhase, invalid: (() -> T)? = null,
        use: (LocalWindow.Candidate, (Boolean) -> Boolean) -> T,
    ): T? {
        check(Thread.holdsLock(gate))
        if (!target.matches(state.value, task, phase, windowId, windowVersion)) return invalid?.invoke()
        return service?.withCurrentWindow(target.snapshot.packageName) { window ->
            if (!target.matchesWindow(window.packageName, window.windowId, window.displayId, state.value.displayId,
                    window.unobscured)) return@withCurrentWindow invalid?.invoke()
            window.withFreshCandidate(target.candidate) { fresh, _, scroll ->
                val dispatchReady = target.matchesCandidate(fresh) && baseFailure() == null &&
                    platform?.notificationVisible() == true && overlay?.ready(target.request.step.sessionId) == true &&
                    target.matches(state.value, task, phase, windowId, windowVersion)
                if (dispatchReady) use(fresh, scroll) else null
            } ?: invalid?.invoke()
        }
    }

    private fun observedTarget(request: CuaStepRequest, snapshot: UiTreeSnapshot, fresh: LocalWindow.Candidate) =
        ObservedCuaTarget(CuaTarget(snapshot.packageName, snapshot.windowId, request.nodeRef,
            "${snapshot.windowVersion}:${fresh.fingerprint}", snapshot.epoch), fresh.effective(request.action, request.forward), request.step)

    private fun requestedAction(request: CuaStepRequest, target: CuaTarget): CuaAction? = when (request.action) {
        CuaActionClass.Observe -> CuaAction.Observe(target)
        CuaActionClass.Scroll -> CuaAction.Scroll(target, request.forward)
        CuaActionClass.Select -> CuaAction.Select(target)
        CuaActionClass.Send -> CuaAction.Send(target)
        CuaActionClass.Delete -> CuaAction.Delete(target)
        CuaActionClass.Pay, CuaActionClass.Transfer, CuaActionClass.GrantSensitivePermission ->
            CuaAction.Handoff(target, HumanFinalStep.entries.single { it.effectiveClass == request.action })
        CuaActionClass.Edit, CuaActionClass.Handoff, CuaActionClass.Unknown -> null
    }

    private val localPolicy = CuaSafetyInterceptor { _, observed ->
        when (observed.effectiveClass) {
            CuaActionClass.Scroll -> LocalDecision.Ask
            CuaActionClass.Observe, CuaActionClass.Pay, CuaActionClass.Transfer,
            CuaActionClass.GrantSensitivePermission -> LocalDecision.Allow
            // Generic Android node metadata cannot certify a recipient, an object set or a submit/delete effect.
            else -> LocalDecision.Deny
        }
    }

    private fun dispatchScroll(
        target: CuaDispatchTarget, started: Long, completion: CompletableDeferred<CuaStepResult>,
        approved: AwaitingApproval? = null,
    ): Boolean = withFinalTarget(target, if (approved == null) CuaPhase.Observing else CuaPhase.AwaitingApproval) { fresh, scroll ->
        val request = target.request
        if (fresh.effective(request.action, request.forward) != CuaActionClass.Scroll ||
            approved?.let { approval !== it || SystemClock.uptimeMillis() >= it.deadline } == true) {
            return@withFinalTarget false
        }
        val sent = result(request, started, CuaActionClass.Scroll, fresh.label, CuaRisk.Low, DecisionKind.Allow,
            CuaEffectState.Dispatched)
        val dispatch = Dispatched(sent, fresh, SystemClock.uptimeMillis(), completion)
        approval = null
        inFlight = dispatch
        // No observable state callbacks between the last check and the OS call.
        val accepted = runCatching { scroll(request.forward) }.getOrDefault(false)
        if (inFlight !== dispatch) return@withFinalTarget true
        mutableState.value = state.value.copy(phase = CuaPhase.Executing, pendingApprovalId = null)
        if (inFlight !== dispatch) return@withFinalTarget true
        clearLive()
        if (inFlight !== dispatch) return@withFinalTarget true
        recordResult(sent)
        if (inFlight === dispatch) {
            if (!accepted) finishDispatch(dispatch, CuaEffectState.EffectUnknown)
            else handler.postDelayed({ synchronized(gate) {
                if (inFlight === dispatch) finishDispatch(dispatch, CuaEffectState.EffectUnknown)
            } }, RECEIPT_MS)
        }
        true
    } == true

    private fun finishDispatch(dispatch: Dispatched, outcome: CuaEffectState) {
        inFlight = null
        val finished = dispatch.result.copy(effectState = outcome,
            elapsedMs = dispatch.result.elapsedMs + (SystemClock.uptimeMillis() - dispatch.started).coerceAtLeast(0))
        recordResult(finished)
        if (outcome == CuaEffectState.Verified) {
            mutableState.value = state.value.copy(phase = CuaPhase.Observing)
            scheduleCollection()
        } else closeLocked(StopReason.PermissionLost, CuaPhase.Paused)
        dispatch.completion.complete(finished)
    }

    private fun openApproval(target: CuaDispatchTarget, started: Long, observed: ObservedCuaTarget,
        effect: CuaActionClass): CuaStepResult {
        val request = target.request
        val id = UUID.randomUUID().toString()
        val now = SystemClock.uptimeMillis()
        val claim = CuaApprovalClaim(id, request.step, observed.target, effect)
        val risk = if (effect == CuaActionClass.Scroll) CuaRisk.Low else CuaRisk.High
        val preview = result(request, started, effect, target.candidate.label, risk, DecisionKind.Ask,
            CuaEffectState.AwaitingApproval, approvalId = id)
        val pending = AwaitingApproval(claim, target, preview, now + CUA_APPROVAL_MILLIS)
        approval = pending
        approvalLedger.issue(claim, now)
        mutableState.value = state.value.copy(phase = CuaPhase.AwaitingApproval, pendingApprovalId = id)
        clearLive()
        recordResult(preview)
        if (platform?.showStop(request.step.sessionId, id) != true) {
            closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
            return preview.copy(decision = DecisionKind.Deny, effectState = CuaEffectState.NotDispatched)
        }
        handler.postDelayed({ synchronized(gate) {
            if (approval === pending) closeLocked(StopReason.HostCancelled, CuaPhase.Paused)
        } }, CUA_APPROVAL_MILLIS)
        return preview
    }

    internal fun showTrustedApproval(id: String): TrustedApprovalView? = synchronized(gate) {
        val pending = approval ?: return null
        if (pending.claim.id != id || pending.authorized || SystemClock.uptimeMillis() >= pending.deadline) return null
        if (!pending.hidden) {
            if (overlay?.hideForApproval(pending.request.step.sessionId, id) != true) {
                closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
                return null
            }
            pending.hidden = true
        }
        TrustedApprovalView(pending.preview.effectiveClass, pending.preview.safeTargetLabel, pending.snapshot.packageName,
            pending.deadline)
    }

    internal fun answerTrustedApproval(id: String, allow: Boolean): Boolean = synchronized(gate) {
        val pending = approval ?: return false
        if (pending.claim.id != id || !pending.hidden || pending.authorized ||
            SystemClock.uptimeMillis() >= pending.deadline) return false
        if (allow) {
            val readinessFailure = baseFailure()
            if (readinessFailure != null || platform?.notificationVisible() != true) {
                closeLocked(readinessFailure ?: StopReason.PermissionLost, CuaPhase.Stopped)
                return false
            }
            if (!pending.target.matches(state.value, task, CuaPhase.AwaitingApproval, windowId, windowVersion)) {
                abandonApproval(pending, CuaBlockReason.TargetChanged)
                if (overlay?.restoreAfterApproval(pending.request.step.sessionId, id) != true) {
                    closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
                }
                return false
            }
        }
        if (allow && !approvalLedger.authorize(id, SystemClock.uptimeMillis())) return false
        pending.authorized = allow
        pending.hidden = false
        overlayRestoreDeadline = SystemClock.uptimeMillis() + RESTORE_GRACE_MS
        if (overlay?.restoreAfterApproval(pending.request.step.sessionId, id) != true) {
            closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
            return false
        }
        if (!allow) {
            abandonApproval(pending)
        } else scheduleCollection()
        true
    }

    private fun resumeApproved(pending: AwaitingApproval) {
        // Returning from the trusted Activity is only permission to re-check the exact prior candidate.
        if (approval !== pending || !pending.authorized || pending.hidden) return
        if (!pending.target.matches(state.value, task, CuaPhase.AwaitingApproval, windowId, windowVersion)) {
            abandonApproval(pending, CuaBlockReason.TargetChanged)
            return
        }
        if (overlay?.ready(pending.request.step.sessionId) != true) return
        val disposition = withFinalTarget<CuaDisposition>(pending.target, CuaPhase.AwaitingApproval,
            invalid = { CuaDisposition.Blocked(CuaBlockReason.TargetChanged) }) { fresh, _ ->
            val observed = observedTarget(pending.request, pending.snapshot, fresh)
            val action = requestedAction(pending.request, observed.target)
            if (action == null) CuaDisposition.Blocked(CuaBlockReason.UnknownEffect)
            else CuaSafetyInterceptor.intercept(action, observed, localPolicy, pending.claim, CuaApprovalConsumer { claim ->
                approval === pending && approvalLedger.consume(claim, SystemClock.uptimeMillis())
            })
        } ?: return // The selected target can still be returning to the foreground.
        if (disposition is CuaDisposition.Approved && disposition.action is CuaAction.Scroll) {
            if (platform?.showStop(pending.request.step.sessionId) != true) {
                closeLocked(StopReason.PermissionLost, CuaPhase.Stopped)
            } else if (!dispatchScroll(pending.target, pending.started, CompletableDeferred(), pending) && approval === pending) {
                abandonApproval(pending, CuaBlockReason.TargetChanged)
            }
        } else if (approval === pending) {
            val reason = (disposition as? CuaDisposition.Blocked)?.reason ?: CuaBlockReason.UnknownEffect
            abandonApproval(pending, reason)
        }
    }

    private fun abandonApproval(pending: AwaitingApproval, reason: CuaBlockReason = CuaBlockReason.InvalidApproval) {
        approvalLedger.clear()
        approval = null
        recordResult(pending.preview.copy(decision = DecisionKind.Deny, effectState = CuaEffectState.NotDispatched,
            reason = reason, approvalId = null))
        mutableState.value = state.value.copy(phase = CuaPhase.Observing, pendingApprovalId = null)
        platform?.showStop(pending.request.step.sessionId)
        scheduleCollection()
    }

    private fun blockedWithTarget(request: CuaStepRequest, started: Long, fresh: LocalWindow.Candidate,
        observed: ObservedCuaTarget, reason: CuaBlockReason) = result(request, started, observed.effectiveClass,
        fresh.label, reason = reason).also(::recordResult)

    private fun result(request: CuaStepRequest, started: Long, action: CuaActionClass = CuaActionClass.Unknown,
        label: String = "已屏蔽目标", risk: CuaRisk = CuaRisk.Blocked, decision: DecisionKind = DecisionKind.Deny,
        effect: CuaEffectState = CuaEffectState.NotDispatched, reason: CuaBlockReason? = null,
        approvalId: String? = null) = CuaStepResult(request.snapshotId, request.step, action, label, risk, decision,
        effect, (SystemClock.uptimeMillis() - started).coerceAtLeast(0), reason, approvalId)

    private fun recordResult(result: CuaStepResult) {
        val rows = audit.value
        val row = rows.firstOrNull { it.snapshotId == result.snapshotId } ?: return
        mutableAudit.value = rows.filterNot { it.snapshotId == result.snapshotId } + row.copy(result = result)
    }

    private fun collect() {
        val current = state.value
        if (current.phase !in setOf(CuaPhase.Observing, CuaPhase.AwaitingApproval)) return
        actionReadinessFailure()?.let { closeLocked(it, CuaPhase.Stopped); return }
        if (current.phase == CuaPhase.AwaitingApproval) {
            approval?.let(::resumeApproved)
            return
        }
        val id = current.sessionId ?: return
        val pkg = current.targetPackage ?: return
        if (overlay?.ready(id) != true || platform?.notificationVisible() != true) return
        val captured = service?.withCurrentWindow(pkg) { window ->
            if (window.windowId != windowId) {
                windowId = window.windowId
                advanceWindow()
            }
            window.collect(id, current.epoch, windowVersion)
        }
        if (captured == null) {
            clearLive()
            return
        }
        live = captured
        mutableSnapshot.value = captured.snapshot
        val report = CuaAuditRecord(captured.snapshot.snapshotId, pkg, current.epoch, System.currentTimeMillis(),
            captured.redactedCount, captured.snapshot)
        mutableAudit.value = (audit.value + report).takeLast(MAX_AUDIT)
    }

    private fun baseFailure(): StopReason? {
        val local = platform ?: return StopReason.PermissionLost
        if (!local.unlocked()) return StopReason.Locked
        val target = installed ?: return StopReason.PermissionLost
        return if (service == null || !local.overlayAllowed() || !local.notificationsAvailable() ||
            local.targetIdentity(target.packageName) != target) StopReason.PermissionLost else null
    }

    private fun actionReadinessFailure(): StopReason? {
        baseFailure()?.let { return it }
        if (SystemClock.uptimeMillis() - notificationStarted > NOTIFICATION_GRACE_MS &&
            platform?.notificationVisible() != true) return StopReason.PermissionLost
        val id = state.value.sessionId ?: return StopReason.PermissionLost
        return if (approval?.hidden == true || SystemClock.uptimeMillis() < overlayRestoreDeadline ||
            overlay?.ready(id) == true) null else StopReason.PermissionLost
    }

    private fun armed() = state.value.phase in listeningPhases || state.value.phase == CuaPhase.Arming

    private fun closeLocked(reason: StopReason, finalPhase: CuaPhase): Boolean {
        val current = state.value
        if (!armed()) return false
        val id = checkNotNull(current.sessionId)
        mutableState.value = current.copy(phase = finalPhase, epoch = current.epoch + 1, stopReason = reason,
            pendingApprovalId = null)
        val dispatched = inFlight
        inFlight = null
        if (dispatched != null) {
            val unknown = dispatched.result.copy(effectState = CuaEffectState.EffectUnknown)
            recordResult(unknown)
            dispatched.completion.complete(unknown)
        }
        approval?.let {
            recordResult(it.preview.copy(decision = DecisionKind.Deny, effectState = CuaEffectState.NotDispatched,
                reason = CuaBlockReason.InvalidApproval, approvalId = null))
        }
        approval = null
        approvalLedger.clear()
        advanceWindow()
        installed = null
        task = null
        windowId = null
        overlayRestoreDeadline = 0
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(collector)
        val cleanup = Runnable {
            synchronized(gate) {
                if (state.value.sessionId == id) platform?.dismiss()
            }
            stopListenersSnapshot().forEach { callback -> runCatching { callback(id, reason) } }
            runCatching { overlay?.stop(id) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run() else handler.post(cleanup)
        return true
    }

    private fun stopListenersSnapshot() = synchronized(gate) { stopListeners.toList() }

    private fun advanceWindow() { windowVersion++; clearLive() }
    private fun clearLive() { live = null; mutableSnapshot.value = null }
    private fun scheduleCollection() { handler.removeCallbacks(collector); handler.postDelayed(collector, COLLECT_MS) }

    private val collector = Runnable { synchronized(gate) { collect() } }
    private val watchdog = object : Runnable {
        override fun run() = synchronized(gate) {
            if (state.value.phase !in listeningPhases) return@synchronized
            val failure = actionReadinessFailure()
            if (failure == null) {
                if (state.value.phase == CuaPhase.AwaitingApproval) approval?.let(::resumeApproved)
                if (state.value.phase == CuaPhase.Observing && live == null) scheduleCollection()
                handler.postDelayed(this, WATCHDOG_MS)
            } else closeLocked(failure, CuaPhase.Stopped)
            Unit
        }
    }

    private data class AwaitingApproval(val claim: CuaApprovalClaim, val target: CuaDispatchTarget,
        val preview: CuaStepResult, val deadline: Long, val started: Long = deadline - CUA_APPROVAL_MILLIS,
        var authorized: Boolean = false, var hidden: Boolean = false) {
        val request get() = target.request
        val snapshot get() = target.snapshot
    }
    private data class Dispatched(val result: CuaStepResult, val target: LocalWindow.Candidate, val started: Long,
        val completion: CompletableDeferred<CuaStepResult>)

    private val listeningPhases = setOf(CuaPhase.Observing, CuaPhase.AwaitingApproval, CuaPhase.Executing)
    private const val MAX_STEPS = 256
    private const val MAX_AUDIT = 16
    private const val COLLECT_MS = 70L
    private const val WATCHDOG_MS = 450L
    private const val ARM_TIMEOUT_MS = 60_000L
    private const val NOTIFICATION_GRACE_MS = 500L
    private const val RESTORE_GRACE_MS = 800L
    private const val RECEIPT_MS = 1_250L
}

internal data class TrustedApprovalView(val action: CuaActionClass, val label: String, val packageName: String, val deadline: Long)
