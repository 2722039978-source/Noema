package dev.noema.app

import android.app.Activity
import android.content.Intent
import androidx.lifecycle.Lifecycle
import dev.noema.agent.ModelProfile
import dev.noema.agent.canonicalCallArguments
import dev.noema.cua.CuaAuditRecord
import dev.noema.cua.CuaOverlayControl
import dev.noema.cua.CuaOverlayReview
import dev.noema.cua.CuaOverlayController
import dev.noema.cua.CuaOperation
import dev.noema.cua.CuaPhase
import dev.noema.cua.CuaProjectionAuthority
import dev.noema.cua.CuaProjectionBinding
import dev.noema.cua.CuaProjectionPort
import dev.noema.cua.CuaRuntime
import dev.noema.cua.CuaReplayableScript
import dev.noema.cua.CuaScript
import dev.noema.cua.CuaScriptReceipt
import dev.noema.cua.CuaStepKey
import dev.noema.cua.CuaStepRequest
import dev.noema.cua.CuaToolReceipt
import dev.noema.cua.OverlayStatus
import dev.noema.cua.StopReason
import dev.noema.cua.UiNodeSnapshot
import dev.noema.skills.SessionScope
import dev.noema.skills.CuaEffectState
import dev.noema.skills.TurnRef
import dev.noema.storage.CuaAuditEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID

internal class AppFlavorHost(private val app: NoemaApplication, private val scope: CoroutineScope) : CuaSkillHost {
    override val strings = FullStrings { id, args -> app.inAppLocale().getString(id, *args) }
    val linux by lazy { LinuxEnvironment(app, scope) }
    val localMcp by lazy { LocalMcpRuntime(linux, app.artifacts) }

    val projection = CuaProjectionPort(app, object : CuaProjectionAuthority {
        override fun isCurrent(binding: CuaProjectionBinding) = CuaRuntime.isCurrent(binding)
        override fun currentWindow(binding: CuaProjectionBinding) = CuaRuntime.currentWindow(binding)
        override fun onProjectionRevoked(binding: CuaProjectionBinding) = CuaRuntime.onProjectionRevoked(binding)
    }, R.drawable.ic_noema_notification) { it.inAppLocale().resources }

    private val overlay = CuaOverlayController(
        app,
        stop = { CuaRuntime.stopNow(it) },
        confirmVisible = { CuaRuntime.confirmVisibleControls(app, it) },
        returnToNoema = ::returnToNoema,
        pauseTask = { id, paused -> CuaRuntime.setOverlayPaused(id, paused) },
        darkTheme = {
            when (app.appearancePreferences().getString("theme", "system")) {
                "dark" -> true
                "light" -> false
                else -> null
            }
        },
        localizedResources = { it.inAppLocale().resources },
    )
    // API 26–32 language changes recreate the Activity while its independent overlay can remain attached.
    private val overlayLanguageListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "language" || key == "theme") overlay.refreshLanguage()
    }
    private var captureBinding: CuaProjectionBinding? = null
    private val scripts by lazy { CuaScriptStore(File(app.noBackupFilesDir, "cua-scripts")) }
    private val mutableOfferedScript = MutableStateFlow<CuaReplayableScript?>(null)
    val offeredScript = mutableOfferedScript.asStateFlow()
    private val mutableReplay = MutableStateFlow(CuaLocalReplayView())
    val replay = mutableReplay.asStateFlow()

    init {
        app.appearancePreferences().registerOnSharedPreferenceChangeListener(overlayLanguageListener)
        CuaRuntime.initialize(app, R.drawable.ic_noema_notification) { it.inAppLocale().resources }
        CuaRuntime.installOverlayControl(object : CuaOverlayControl {
            override fun review(sessionId: String, review: CuaOverlayReview, decide: (Boolean) -> Unit) =
                overlay.offer(sessionId, review, decide)
            override fun clearReview(sessionId: String, reviewId: String) = overlay.clearReview(sessionId, reviewId)
            override fun ownsWindow(sessionId: String, windowId: Int) = overlay.ownsWindow(sessionId, windowId)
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
                overlay.setStatus(id, status, active.stepLabel, active.userPaused, active.stepNumber)
            }
        }
    }

    fun installSkills(registry: AppSkillRuntime) {
        registry.installCua(this)
        registry.installLinux(linux, app.artifacts)
        localMcp.attach(registry)
    }

    fun onAppHidden() = linux.onHidden()

    fun arm(targetPackage: String, origin: VisibleConversationPage, profile: ModelProfile, allowedPackages: Set<String> = setOf(targetPackage)): Boolean {
        visibleActivity() ?: return false
        val session = CuaRuntime.prepare(app, targetPackage, origin.id, origin.conversationId, profile.cuaBinding(), allowedPackages = allowedPackages) ?: return false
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
                (request.operation == CuaOperation.LaunchTarget || request.operation is CuaOperation.SwitchApp) && it.lifecycle.currentState == Lifecycle.State.RESUMED
            })
    }

    override suspend fun runScript(script: CuaScript, request: CuaStepRequest): CuaScriptReceipt {
        val pinned = profile(request.owner)
        val vision = app.conversations.state.value.modelChoices.any { it.capabilities.profile == pinned && it.capabilities.supportsImages }
        return CuaRuntime.runScript(script, request.copy(modelBinding = pinned?.cuaBinding(), captureImage = vision))
    }

    override suspend fun runMacro(name: String, values: Map<String, String>, request: CuaStepRequest): CuaScriptReceipt? {
        val active = currentTask(request.owner) ?: return null
        val saved = withContext(Dispatchers.IO) {
            scripts.list().singleOrNull { it.name == name && it.draft.targetPackage == active.targetPackage }
        } ?: return null
        val bound = saved.draft.script.bindInputs(values) ?: return null
        val pinned = profile(request.owner) ?: return null
        val vision = app.conversations.state.value.modelChoices.any { it.capabilities.profile == pinned && it.capabilities.supportsImages }
        return CuaRuntime.runScript(bound, request.copy(modelBinding = pinned.cuaBinding(), captureImage = vision), saved.draft)
    }

    override fun offerScript(script: CuaReplayableScript) {
        mutableOfferedScript.value = script
    }

    suspend fun savedScripts() = withContext(Dispatchers.IO) { scripts.list() }

    suspend fun saveScript(draft: CuaReplayableScript, name: String, description: String, parameters: Map<Int, String>): Boolean {
        if (visibleActivity() == null || mutableOfferedScript.value !== draft) return false
        val template = draft.script.parameterizeInputs(parameters) ?: return false
        val saved = withContext(Dispatchers.IO) {
            scripts.save(CuaReplayableScript(draft.targetPackage, draft.signerSetSha256, template), name, description)
        }
        if (saved != null) mutableOfferedScript.compareAndSet(draft, null)
        return saved != null
    }

    suspend fun removeScript(id: String): Boolean {
        if (visibleActivity() == null) return false
        return withContext(Dispatchers.IO) { scripts.remove(id) }
    }

    /** The gesture on the visible settings page is the local authorization for this single replay. */
    fun startReplay(id: String, values: Map<String, String> = emptyMap()): Boolean {
        if (visibleActivity() == null || mutableReplay.value.running ||
            CuaRuntime.state.value.phase in activePhases
        ) return false
        mutableReplay.value = CuaLocalReplayView(running = true, label = R.string.runtime_check_macro)
        val parameters = values.toMap()
        scope.launch { replaySavedScript(id, parameters) }
        return true
    }

    private suspend fun replaySavedScript(id: String, values: Map<String, String>) {
        var sessionId: String? = null
        var completed = false
        try {
            val saved = withContext(Dispatchers.IO) { scripts.load(id) } ?: return replayUnavailable(R.string.runtime_unreadable_macro)
            val script = saved.draft.script.bindInputs(values) ?: return replayUnavailable(R.string.cua_invalid_parameters)
            visibleActivity() ?: return replayUnavailable(R.string.runtime_restart_here)
            val page = UUID.randomUUID().toString()
            val owner = SessionScope.Persistent(TurnRef(page, page, page))
            val session = CuaRuntime.prepare(app, saved.draft.targetPackage, page, page, LOCAL_REPLAY_BINDING,
                expectedSignerSetSha256 = saved.draft.signerSetSha256)
                ?: return replayUnavailable(R.string.runtime_cannot_start)
            sessionId = session
            if (!overlay.show(session, CuaRuntime.state.value.displayId, confirmOnVisible = true)) {
                return replayUnavailable(R.string.runtime_no_overlay)
            }
            val ready = withTimeoutOrNull(5_000L) {
                CuaRuntime.state.first { it.sessionId != session || it.phase != CuaPhase.Arming }
            }?.takeIf { it.sessionId == session && it.phase == CuaPhase.Observing }
                ?: return replayUnavailable(R.string.runtime_no_stop_control)
            val activity = visibleActivity() ?: return replayUnavailable(R.string.runtime_restart_here)
            if (!CuaRuntime.bindVisibleTurn(page, page, owner, LOCAL_REPLAY_BINDING)) {
                return replayUnavailable(R.string.runtime_replay_stale)
            }
            val job = currentCoroutineContext().job
            val digest = canonicalCallArguments(CuaScriptJson.encode(saved.draft.script)).sha256
            val key = CuaStepKey(session, owner.turn.runId, UUID.randomUUID().toString(), UUID.randomUUID().toString(), digest)
            val request = CuaStepRequest(null, key, CuaOperation.LaunchTarget, owner, ready.epoch,
                modelBinding = LOCAL_REPLAY_BINDING, captureImage = false) {
                job.isActive && CuaRuntime.canDisclose(owner, session, LOCAL_REPLAY_BINDING)
            }
            val launched = CuaRuntime.perform(request, activity)
            if (launched.result.effectState != CuaEffectState.Verified) {
                return replayUnavailable(when (launched.result.reason) {
                    dev.noema.cua.CuaBlockReason.TargetNotVisible -> R.string.runtime_target_background
                    dev.noema.cua.CuaBlockReason.NeedsManual -> R.string.runtime_handed_off
                    dev.noema.cua.CuaBlockReason.TargetChanged -> R.string.runtime_target_changed
                    dev.noema.cua.CuaBlockReason.PolicyDenied -> R.string.runtime_blocked
                    dev.noema.cua.CuaBlockReason.SelectorNotFound -> R.string.runtime_target_missing
                    else -> R.string.runtime_session_unavailable
                })
            }
            val run = request.copy(step = key.copy(callId = UUID.randomUUID().toString()), operation = CuaOperation.Observe,
                captureImage = true)
            mutableReplay.value = CuaLocalReplayView(running = true, label = R.string.runtime_replaying)
            val receipt = CuaRuntime.runScript(script, run)
            completed = receipt.completed
            mutableReplay.value = CuaLocalReplayView(result = receipt)
        } finally {
            sessionId?.let { CuaRuntime.finishLocalReplay(it, completed) }
            if (mutableReplay.value.running) replayUnavailable(R.string.runtime_replay_stopped)
        }
    }

    private fun replayUnavailable(@androidx.annotation.StringRes label: Int) {
        mutableReplay.value = CuaLocalReplayView(label = label)
    }

    private fun visibleActivity(): MainActivity? = app.foregroundActivity?.takeIf {
        it.lifecycle.currentState == Lifecycle.State.RESUMED && it.hasWindowFocus() && !it.isFinishing && !it.isDestroyed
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

    private companion object {
        const val LOCAL_REPLAY_BINDING = "user-started-local-cua-replay"
        val activePhases = setOf(CuaPhase.Arming, CuaPhase.Observing, CuaPhase.Executing)
    }
}

internal data class CuaLocalReplayView(
    val running: Boolean = false, @param:androidx.annotation.StringRes val label: Int? = null, val result: CuaScriptReceipt? = null,
)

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
    result?.let { "${it.decision.name} · ${it.effectState.name}" } ?: "LocallyRedacted",
    createdAtUtcMs,
    redactedNodeCount.coerceIn(0, 200),
    snapshot.truncated,
    snapshot.safeRows(),
)

private fun dev.noema.cua.UiTreeSnapshot.safeRows(): List<CuaAuditNode> = buildList {
    fun visit(node: UiNodeSnapshot, depth: Int) {
        if (size >= 200 || depth > 12) return
        when (node) {
            UiNodeSnapshot.Redacted -> add(CuaAuditNode(depth, "Redacted", ""))
            is UiNodeSnapshot.Visible -> {
                add(CuaAuditNode(depth, node.fields.role, node.fields.safeLabel))
                node.children.forEach { visit(it, depth + 1) }
            }
        }
    }
    roots.forEach { visit(it, 0) }
}

internal const val ShowDeviceWelcome = true
