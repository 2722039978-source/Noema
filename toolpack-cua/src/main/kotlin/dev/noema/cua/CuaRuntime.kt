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
    private var task: CuaTaskAuthorization? = null
    private var taskExercised = false
    private var windowId: Int? = null
    private var windowVersion = 0L
    private var live: LocalWindow.Collection? = null
    private var notificationStarted = 0L
    private var volumeObserved = false
    private var inFlight: Dispatched? = null
    private val seenCalls = mutableSetOf<String>()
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

    fun prepare(
        context: Context, targetPackage: String, pageId: String, conversationId: String?, modelBinding: String,
    ): String? = synchronized(gate) {
        if (Looper.myLooper() != Looper.getMainLooper()) return null
        val local = platform?.takeIf { it.context.packageName == context.packageName } ?: return null
        if (service == null || overlay == null || !local.unlocked() || !local.overlayAllowed() ||
            !local.notificationsAvailable()) return null
        val target = local.targetIdentity(targetPackage) ?: return null
        if (armed() || pageId.isBlank() || modelBinding.isBlank() || conversationId?.isBlank() == true) return null
        state.value.sessionId?.let { overlay?.stop(it) }
        installed = target
        task = CuaTaskAuthorization(pageId, conversationId, modelBinding = modelBinding)
        taskExercised = false
        windowId = null
        seenCalls.clear()
        advanceWindow()
        val id = UUID.randomUUID().toString()
        mutableState.value = CuaSessionView(CuaPhase.Arming, id, targetPackage, 0, state.value.epoch + 1)
        handler.postDelayed({ synchronized(gate) {
            if (state.value.sessionId == id && task?.owner == null && armed()) {
                closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
            }
        } }, ARM_TIMEOUT_MS)
        id
    }

    fun bindVisibleTurn(pageId: String, conversationId: String?, owner: SessionScope.Persistent, modelBinding: String): Boolean =
        synchronized(gate) {
            if (state.value.phase != CuaPhase.Observing) return@synchronized false
            val bound = task?.bind(pageId, conversationId, owner, modelBinding) ?: return@synchronized false
            task = bound
            mutableState.value = state.value.copy(stepLabel = "准备目标应用")
            true
        }

    fun abandonVisiblePage(pageId: String): Unit = synchronized(gate) {
        if (task?.let { it.pageId == pageId && it.owner == null } == true) {
            closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
        }
    }

    fun finishOwnedTurn(owner: SessionScope.Persistent, delivered: Boolean): Unit = synchronized(gate) {
        if (task?.owns(owner) != true) return@synchronized
        if (state.value.phase == CuaPhase.HandedOff) {
            task = null
            platform?.dismiss()
        } else if (delivered && taskExercised && state.value.phase == CuaPhase.Observing) {
            closeLocked(StopReason.Completed, CuaPhase.Completed)
        } else closeLocked(StopReason.HostCancelled, CuaPhase.Stopped)
    }

    fun currentTask(scope: SessionScope): CuaSessionView? = synchronized(gate) {
        state.value.takeIf { it.phase == CuaPhase.Observing && it.targetPackage != null && task?.owns(scope) == true }
    }

    fun canDisclose(scope: SessionScope, sessionId: String, modelBinding: String): Boolean = synchronized(gate) {
        sessionId == state.value.sessionId && task?.let { it.owns(scope) && it.modelBinding == modelBinding } == true &&
            state.value.phase in setOf(CuaPhase.Observing, CuaPhase.Executing, CuaPhase.HandedOff)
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
        mutableState.value = staged.copy(phase = CuaPhase.Observing, stepLabel = "等待对话任务")
        scheduleCollection()
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_MS)
        true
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
        val windowChange = event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val targetEvent = event.packageName?.toString() == state.value.targetPackage && event.windowId == windowId
        if (windowChange || targetEvent) {
            advanceWindow()
            if (state.value.phase == CuaPhase.Observing) scheduleCollection()
        }
    }

    suspend fun perform(request: CuaStepRequest, launchFrom: Activity? = null): CuaToolReceipt =
        withContext(Dispatchers.Main.immediate) {
            val completion = CompletableDeferred<CuaToolReceipt>()
            val started = SystemClock.uptimeMillis()
            try {
                synchronized(gate) { evaluate(request, launchFrom, started, completion) } ?: completion.await()
            } finally {
                synchronized(gate) {
                    if (inFlight?.request === request) closeLocked(StopReason.HostCancelled, CuaPhase.Paused)
                }
            }
        }

    private fun evaluate(
        request: CuaStepRequest, launchFrom: Activity?, started: Long, completion: CompletableDeferred<CuaToolReceipt>,
    ): CuaToolReceipt? {
        fun blocked(reason: CuaBlockReason = CuaBlockReason.TargetChanged, record: CuaAuditRecord? = null) =
            receipt(request, started, record = record, reason = reason)
        if (!ownsRequest(request, CuaPhase.Observing) || seenCalls.size >= MAX_STEPS || !seenCalls.add(request.step.callId)) return blocked()
        if (!dispatchReady(request.step.sessionId)) return blocked(CuaBlockReason.PolicyDenied)
        val current = state.value
        val pkg = current.targetPackage ?: return blocked()
        val connected = service ?: return blocked()
        if (request.operation == CuaOperation.Observe || request.operation == CuaOperation.LaunchTarget) {
            if (request.snapshotId != null) return blocked(CuaBlockReason.PolicyDenied)
            mutableState.value = current.copy(stepLabel = "读取目标界面")
            if (!ownsRequest(request, CuaPhase.Observing) || !dispatchReady(request.step.sessionId)) return blocked()
            val captured = collectCurrent()
            if (captured != null) {
                val label = if (request.operation == CuaOperation.LaunchTarget) "目标应用已在前台" else "脱敏节点"
                return receipt(request, started, CuaActionClass.Observe, label, CuaEffectState.Verified, captured)
            }
            if (request.operation == CuaOperation.Observe) return blocked()
            return launch(request, launchFrom, started, completion)
        }
        val latest = live ?: return blocked()
        val target = CuaDispatchTarget(request, latest.snapshot)
        if (!target.matches(current, task, CuaPhase.Observing, windowId, windowVersion)) return blocked()
        val initialRecord = audit.value.lastOrNull { it.snapshotId == latest.snapshot.snapshotId } ?: return blocked()
        val overlayBounds = overlay?.touchBounds(request.step.sessionId) ?: return blocked(CuaBlockReason.PolicyDenied)
        val evaluated = connected.withCurrentWindow(pkg, latest.snapshot.windowId) { window ->
            val first = CuaGesturePolicy.evaluate(request.operation, latest, window.coverage + overlayBounds)
            val fresh = window.collect(request.step.sessionId, request.epoch, windowVersion)
            val actual = CuaGesturePolicy.evaluate(request.operation, fresh, window.coverage + overlayBounds)
            if (!first.matches(actual) || !target.matches(state.value, task, CuaPhase.Observing, windowId, windowVersion) ||
                !dispatchReady(request.step.sessionId)) return@withCurrentWindow WindowEvaluation(blocked(record = initialRecord))
            WindowEvaluation(when (val disposition = disposition(target, actual)) {
                is CuaDisposition.HumanOnly, is CuaDisposition.Ask -> {
                    val outcome = receipt(request, started, actual.effect, actual.label, CuaEffectState.HandedToUser, initialRecord)
                    closeLocked(StopReason.HandedOff, CuaPhase.HandedOff)
                    outcome
                }
                is CuaDisposition.Eligible -> {
                    dispatch(request, target, actual, connected, started, initialRecord, completion)
                }
                is CuaDisposition.Blocked -> blocked(disposition.reason, initialRecord)
                is CuaDisposition.Approved -> blocked(CuaBlockReason.InvalidApproval, initialRecord)
            })
        } ?: return blocked(record = initialRecord)
        return evaluated.immediate
    }

    private fun disposition(target: CuaDispatchTarget, actual: CuaActionTarget): CuaDisposition {
        val request = target.request
        val local = CuaTarget(target.snapshot.packageName, target.snapshot.windowId,
            actual.candidate?.identity ?: "window", target.snapshot.windowVersion.toString() + ":" +
                (actual.candidate?.fingerprint ?: target.snapshot.snapshotId), request.epoch)
        if (actual.effect == CuaActionClass.Handoff) return CuaDisposition.HumanOnly(local, HumanFinalStep.SensitiveInput)
        val offered = when (actual.effect) {
            CuaActionClass.Send -> CuaAction.Send(local)
            CuaActionClass.Delete -> CuaAction.Delete(local)
            else -> when (request.operation) {
                is CuaOperation.Tap, is CuaOperation.SystemAction -> CuaAction.Select(local)
                is CuaOperation.Swipe -> CuaAction.Scroll(local, true)
                is CuaOperation.InputText -> CuaAction.Edit(local, request.step.argsDigest)
                else -> CuaAction.Observe(local)
            }
        }
        return CuaSafetyInterceptor.intercept(offered, ObservedCuaTarget(local, actual.effect, request.step),
            CuaSafetyInterceptor { _, observed ->
                if (observed.effectiveClass == CuaActionClass.Unknown) LocalDecision.Deny else LocalDecision.Allow
            })
    }

    private fun dispatch(
        request: CuaStepRequest, target: CuaDispatchTarget, actual: CuaActionTarget,
        connected: NoemaAccessibilityService, started: Long, record: CuaAuditRecord,
        completion: CompletableDeferred<CuaToolReceipt>,
    ): CuaToolReceipt? {
        val name = when (request.operation) {
            is CuaOperation.Tap -> "点击「" + actual.label.take(22) + "」"
            is CuaOperation.Swipe -> "滑动页面"
            is CuaOperation.InputText -> "输入文字"
            is CuaOperation.SystemAction -> if (request.operation.action == CuaSystemAction.Back) "返回上一级" else "回到主屏幕"
            else -> return receipt(request, started, record = record, reason = CuaBlockReason.PolicyDenied)
        }
        val flight = begin(request, actual.effect, actual.label, name, started, record, completion)
        if (inFlight !== flight || !target.matches(state.value, task, CuaPhase.Executing, windowId, windowVersion) ||
            !dispatchReady(request.step.sessionId)) {
            finish(flight, CuaEffectState.NotDispatched)
            return null
        }
        val dispatched = connected.withCurrentWindow(target.snapshot.packageName, target.snapshot.windowId) { window ->
            val overlayBounds = overlay?.touchBounds(request.step.sessionId) ?: return@withCurrentWindow false
            val checked = CuaGesturePolicy.evaluate(request.operation, window.collect(request.step.sessionId,
                request.epoch, windowVersion), window.coverage + overlayBounds)
            if (!actual.matches(checked) || !canContinue(flight) ||
                !target.matches(state.value, task, CuaPhase.Executing, windowId, windowVersion)
            ) return@withCurrentWindow false
            dispatchChecked(flight, request.operation, checked, window, connected)
            true
        }
        if (dispatched != true) finish(flight, CuaEffectState.NotDispatched)
        return null
    }

    private fun dispatchChecked(
        flight: Dispatched, operation: CuaOperation, actual: CuaActionTarget,
        window: LocalWindow, connected: NoemaAccessibilityService,
    ) {
        when (operation) {
            is CuaOperation.Tap, is CuaOperation.Swipe -> {
                val gesture = checkNotNull(actual.gesture)
                if (!connected.canUseGestureCoordinates()) finish(flight, CuaEffectState.NotDispatched)
                else sendGesture(flight, connected, gesture) { completed ->
                    finish(flight, if (completed) CuaEffectState.Dispatched else CuaEffectState.EffectUnknown)
                }
            }
            is CuaOperation.InputText -> {
                val field = checkNotNull(actual.candidate)
                if (field.focused) sendText(flight, window, field, operation.value)
                else {
                    val point = checkNotNull(field.bounds).center
                    sendGesture(flight, connected, CuaGesturePlan(point, point)) { completed ->
                        if (completed) handler.postDelayed({
                            synchronized(gate) { afterFocus(flight, field, window.windowId, operation) }
                        }, FOCUS_SETTLE_MS)
                        else finish(flight, CuaEffectState.EffectUnknown)
                    }
                }
            }
            is CuaOperation.SystemAction -> {
                flight.attempted = true
                val sent = runCatching { connected.sendSystemAction(operation.action) }.getOrDefault(false)
                finish(flight, if (sent) CuaEffectState.Dispatched else CuaEffectState.EffectUnknown)
            }
            else -> finish(flight, CuaEffectState.NotDispatched)
        }
    }

    private fun sendGesture(
        flight: Dispatched, connected: NoemaAccessibilityService, gesture: CuaGesturePlan, after: (Boolean) -> Unit,
    ) {
        if (!canContinue(flight) || !connected.canUseGestureCoordinates()) {
            finish(flight, CuaEffectState.NotDispatched)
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
        val sent = runCatching { window.setText(field, value) }.getOrDefault(false)
        finish(flight, if (sent) CuaEffectState.Dispatched else CuaEffectState.EffectUnknown)
    }

    private fun afterFocus(
        flight: Dispatched, field: LocalWindow.Candidate, windowId: Int, operation: CuaOperation.InputText,
    ) {
        if (inFlight !== flight) return
        val pkg = state.value.targetPackage
        val obstruction = overlay?.touchBounds(flight.request.step.sessionId)
        if (pkg != null && obstruction != null && canContinue(flight)) {
            val rebound = service?.withCurrentWindow(pkg, windowId) { window ->
                val fresh = window.collect(flight.request.step.sessionId, flight.request.epoch, windowVersion)
                val ref = fresh.rebound(field) ?: return@withCurrentWindow false
                val checked = CuaGesturePolicy.evaluate(CuaOperation.InputText(ref, operation.value), fresh, window.coverage + obstruction)
                val appeared = checked.candidate ?: return@withCurrentWindow false
                if (checked.effect != CuaActionClass.Edit || !appeared.focused) return@withCurrentWindow false
                sendText(flight, window, appeared, operation.value)
                true
            }
            if (rebound == true) return
        }
        finish(flight, CuaEffectState.EffectUnknown)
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
        val flight = begin(request, CuaActionClass.Observe, "打开目标应用", "打开目标应用", started, null, completion, LAUNCH_TIMEOUT_MS)
        if (!canContinue(flight) || !source.hasWindowFocus() || source.isFinishing || source.isDestroyed) {
            finish(flight, CuaEffectState.NotDispatched)
            return null
        }
        flight.attempted = true
        if (runCatching { source.startActivity(intent) }.isFailure) finish(flight, CuaEffectState.EffectUnknown)
        else awaitLaunchedWindow(flight)
        return null
    }

    private fun awaitLaunchedWindow(flight: Dispatched) {
        handler.postDelayed({
            synchronized(gate) {
                if (canContinue(flight)) {
                    val captured = collectCurrent()
                    if (captured != null) finish(flight, CuaEffectState.Verified, captured) else awaitLaunchedWindow(flight)
                }
            }
        }, LAUNCH_POLL_MS)
    }

    private fun ownsRequest(request: CuaStepRequest, phase: CuaPhase): Boolean {
        val current = state.value
        return current.phase == phase && current.sessionId == request.step.sessionId && current.epoch == request.epoch &&
            task?.owns(request.owner) == true && request.step.runId == request.owner.turn.runId && request.callerActive()
    }

    private fun canContinue(flight: Dispatched): Boolean = inFlight === flight &&
        ownsRequest(flight.request, CuaPhase.Executing) && dispatchReady(flight.request.step.sessionId)

    private fun begin(
        request: CuaStepRequest, effect: CuaActionClass, label: String, stepLabel: String, started: Long,
        record: CuaAuditRecord?, completion: CompletableDeferred<CuaToolReceipt>, timeoutMs: Long = RECEIPT_TIMEOUT_MS,
    ): Dispatched {
        val flight = Dispatched(request, effect, label, started, record, completion)
        inFlight = flight
        mutableState.value = state.value.copy(phase = CuaPhase.Executing, stepLabel = stepLabel)
        handler.postDelayed({ synchronized(gate) {
            if (inFlight === flight) finish(flight, if (flight.attempted) CuaEffectState.EffectUnknown else CuaEffectState.NotDispatched)
        } }, timeoutMs)
        return flight
    }

    private fun finish(flight: Dispatched, effect: CuaEffectState, captured: CuaAuditRecord? = null) {
        if (inFlight !== flight) return
        inFlight = null
        val result = receipt(flight.request, flight.started, flight.effect, flight.label, effect, captured ?: flight.record)
        if (effect == CuaEffectState.EffectUnknown) closeLocked(StopReason.UnknownEffect, CuaPhase.Paused)
        else {
            if (captured == null) advanceWindow()
            mutableState.value = state.value.copy(phase = CuaPhase.Observing, stepLabel = "核对目标窗口")
            if (captured == null) scheduleCollection()
        }
        flight.completion.complete(result)
    }

    private fun receipt(
        request: CuaStepRequest, started: Long, action: CuaActionClass = CuaActionClass.Unknown,
        label: String = "已屏蔽目标", effect: CuaEffectState = CuaEffectState.NotDispatched,
        record: CuaAuditRecord? = null, reason: CuaBlockReason? = null,
    ): CuaToolReceipt {
        val risk = when {
            effect == CuaEffectState.HandedToUser -> CuaRisk.High
            effect == CuaEffectState.NotDispatched -> CuaRisk.Blocked
            action == CuaActionClass.Observe -> CuaRisk.ReadOnly
            else -> CuaRisk.Low
        }
        val decision = when (effect) {
            CuaEffectState.HandedToUser -> DecisionKind.Ask
            CuaEffectState.NotDispatched -> DecisionKind.Deny
            else -> DecisionKind.Allow
        }
        if (effect == CuaEffectState.Verified || effect == CuaEffectState.Dispatched) taskExercised = true
        val result = CuaStepResult(record?.snapshotId ?: request.snapshotId, request.step, action, label, risk, decision,
            effect, (SystemClock.uptimeMillis() - started).coerceAtLeast(0), reason)
        val updated = record?.copy(result = result)
        if (updated != null) {
            mutableAudit.value = (audit.value.filterNot { it.snapshotId == updated.snapshotId } + updated).takeLast(MAX_AUDIT)
        }
        return CuaToolReceipt(result, updated)
    }

    private fun collectCurrent(): CuaAuditRecord? {
        val current = state.value
        val id = current.sessionId ?: return null
        val pkg = current.targetPackage ?: return null
        if (!dispatchReady(id)) return null
        val captured = service?.withCurrentWindow(pkg) { window ->
            if (window.windowId != windowId) {
                windowId = window.windowId
                advanceWindow()
            }
            window.collect(id, current.epoch, windowVersion)
        } ?: return null
        val report = CuaAuditRecord(captured.snapshot.snapshotId, pkg, current.epoch, System.currentTimeMillis(),
            captured.redactedCount, captured.snapshot)
        live = captured
        mutableSnapshot.value = captured.snapshot
        mutableAudit.value = (audit.value + report).takeLast(MAX_AUDIT)
        return report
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
        val owner = task?.owner
        val dispatched = inFlight
        val keepPrompt = finalPhase == CuaPhase.Completed || finalPhase == CuaPhase.HandedOff
        inFlight = null
        if (finalPhase != CuaPhase.HandedOff) task = null
        installed = null
        windowId = null
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(collector)
        mutableState.value = current.copy(phase = finalPhase, epoch = current.epoch + 1, stopReason = reason,
            stepLabel = when (finalPhase) {
                CuaPhase.Completed -> "任务已完成"
                CuaPhase.HandedOff -> "请在目标应用手动完成"
                else -> null
            })
        advanceWindow()
        if (dispatched != null) {
            val effect = if (dispatched.attempted) CuaEffectState.EffectUnknown else CuaEffectState.NotDispatched
            dispatched.completion.complete(receipt(dispatched.request, dispatched.started, dispatched.effect,
                dispatched.label, effect, dispatched.record))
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
        if (state.value.phase == CuaPhase.Observing && live == null) collectCurrent()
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
                if (current.phase == CuaPhase.Observing && live == null) scheduleCollection()
                handler.postDelayed(this, WATCHDOG_MS)
            }
            Unit
        }
    }

    private class Dispatched(
        val request: CuaStepRequest, val effect: CuaActionClass, val label: String, val started: Long,
        val record: CuaAuditRecord?, val completion: CompletableDeferred<CuaToolReceipt>, var attempted: Boolean = false,
    )

    private data class WindowEvaluation(val immediate: CuaToolReceipt?)

    private val listeningPhases = setOf(CuaPhase.Observing, CuaPhase.Executing)
    private val emergencyReasons = setOf(StopReason.User, StopReason.Notification, StopReason.VolumeKey,
        StopReason.PermissionLost, StopReason.Locked, StopReason.ProjectionRevoked)
    private const val MAX_STEPS = 256
    private const val MAX_AUDIT = 16
    private const val COLLECT_MS = 70L
    private const val WATCHDOG_MS = 450L
    private const val ARM_TIMEOUT_MS = 120_000L
    private const val NOTIFICATION_GRACE_MS = 500L
    private const val RECEIPT_TIMEOUT_MS = 1_500L
    private const val FOCUS_SETTLE_MS = 70L
    private const val LAUNCH_POLL_MS = 100L
    private const val LAUNCH_TIMEOUT_MS = 5_000L
}
