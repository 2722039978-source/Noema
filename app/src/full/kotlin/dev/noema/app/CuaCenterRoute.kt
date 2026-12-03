package dev.noema.app

import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.res.stringResource

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import android.text.format.DateFormat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.agent.httpsOrigin
import dev.noema.cua.CuaEligibleTarget
import dev.noema.cua.CuaPhase
import dev.noema.cua.CuaProjectionFailure
import dev.noema.cua.CuaProjectionState
import dev.noema.cua.CuaRuntime
import dev.noema.cua.StopReason
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
import dev.noema.skills.DeepLinkTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date

@Composable
internal fun CuaCenterRoute(
    app: NoemaApplication,
    onBack: () -> Unit,
    onOpen: (DeepLinkTarget) -> Unit,
    origin: VisibleConversationPage?,
) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    val host = app.flavorHost
    val state by CuaRuntime.state.collectAsStateWithLifecycle()
    val records by CuaRuntime.audit.collectAsStateWithLifecycle()
    val projection by host.projection.state.collectAsStateWithLifecycle()
    val model by app.conversations.state.collectAsStateWithLifecycle()
    val profile = model.model?.profile
    val supportsTools = model.model?.supportsTools == true
    var readiness by remember { mutableStateOf(CuaRuntime.readiness(app)) }
    var targets by remember { mutableStateOf<List<CuaEligibleTarget>>(emptyList()) }
    var refreshingTargets by remember { mutableStateOf(true) }
    var targetRefresh by remember { mutableIntStateOf(0) }
    var choices by remember { mutableStateOf(state.allowedPackages) }
    val selected = choices.firstOrNull()
    var profileHandoffs by remember { mutableStateOf(emptyList<dev.noema.cua.ProfileHandoff>()) }
    var showTargets by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var recentsPrompt by remember(state.sessionId) { mutableStateOf(false) }
    var consentId by remember { mutableStateOf<String?>(null) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }

    val notification = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        readiness = CuaRuntime.readiness(app)
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val id = consentId
        consentId = null
        if (id != null) host.projection.finishConsent(id, result.resultCode, result.data)
    }
    fun endCapture() {
        consentId = null
        image = null
        host.stopProjection()
    }
    val leave = { endCapture(); onBack() }
    BackHandler(onBack = leave)

    val owner = LocalLifecycleOwner.current
    val lifecycleState by owner.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    DisposableEffect(owner, app) {
        val listener = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) readiness = CuaRuntime.readiness(app)
        }
        owner.lifecycle.addObserver(listener)
        onDispose { owner.lifecycle.removeObserver(listener) }
    }
    LaunchedEffect(state.phase) { readiness = CuaRuntime.readiness(app) }
    LaunchedEffect(lifecycleState, targetRefresh) {
        if (lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
        refreshingTargets = true
        try {
            profileHandoffs = withContext(Dispatchers.IO) { CuaRuntime.profileHandoffs(app) }
            targets = withContext(Dispatchers.IO) {
                runCatching { CuaRuntime.launchableTargets(app) }.getOrDefault(emptyList())
            }
        } finally {
            refreshingTargets = false
        }
    }
    LaunchedEffect(projection) {
        val ready = projection as? CuaProjectionState.Ready
        image = ready?.let { shown ->
            val safe = host.projection.takeFrame(shown.frameRef) ?: return@let null
            val png = safe.copyPng()
            withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(png, 0, png.size)?.asImageBitmap() }
        }
    }
    LaunchedEffect(state.sessionId, state.epoch) {
        if (state.phase in setOf(CuaPhase.Stopped, CuaPhase.Idle)) image = null
    }

    val target = targets.firstOrNull { it.packageName == selected }
    val currentRecord = records.lastOrNull { it.snapshot.sessionId == state.sessionId && it.epoch == state.epoch }
    val running = state.phase in setOf(CuaPhase.Arming, CuaPhase.Observing, CuaPhase.Executing)
    val foreground = app.foregroundActivity
    val canShowProjection = state.targetPackage?.let(host.projection::supportsTarget) == true

    fun openSystem(intent: Intent) {
        val activity = app.foregroundActivity ?: return
        if (activity.lifecycle.currentState != Lifecycle.State.RESUMED) return
        try { activity.startActivity(intent) } catch (_: ActivityNotFoundException) {
            status = ui.getString(R.string.full_this_setting_is_unavailable_on_this_device)
        } catch (_: SecurityException) {
            status = ui.getString(R.string.full_the_system_could_not_open_this_setting)
        }
    }

    SettingsPage(ui.getString(R.string.full_screen_access_and_control), leave) {
        NoemaSettingsGroup {
            NoemaSettingsRow(
                ui.getString(R.string.full_control_the_apps_you_select),
                ui.getString(R.string.full_this_grant_applies_to_later_messages_in_this_conversation),
                NoemaIcon.Shield,
            )
            Text(ui.getString(R.string.full_model_destination, profile?.endpoint?.let(::httpsOrigin) ?: ui.getString(R.string.full_unselected)),
                Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Medium),
                style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }

        CuaPermission(ui.getString(R.string.full_1_accessibility), ui.getString(R.string.full_enable_the_noema_screen_service_in_accessibility_settings),
            NoemaIcon.Search, readiness.accessibilityConnected, ui.getString(R.string.full_open_accessibility_settings)) {
            openSystem(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        CuaPermission(ui.getString(R.string.full_2_overlay), ui.getString(R.string.full_keep_a_visible_stop_button_over_the_target_app),
            NoemaIcon.Model, readiness.overlayAllowed, ui.getString(R.string.full_open_overlay_settings)) {
            openSystem(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${app.packageName}".toUri()))
        }
        CuaPermission(
            ui.getString(R.string.full_3_emergency_stop),
            if (readiness.volumeKeyObserved) ui.getString(R.string.full_stop_from_the_notification_volume_down_emergency_stop_has)
            else ui.getString(R.string.full_stop_from_the_notification_volume_down_emergency_stop_has_1cf8f),
            NoemaIcon.Bell, readiness.notificationsAvailable, ui.getString(R.string.full_enable_notifications),
        ) {
            if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) notification.launch(Manifest.permission.POST_NOTIFICATIONS)
            else openSystem(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
        }
        NoemaSettingsGroup(ui.getString(R.string.full_4_authorize_this_conversation)) {
            NoemaSettingsRow(
                target?.label ?: ui.getString(R.string.full_select_up_to_five_apps),
                choices.joinToString(" · ").ifBlank { ui.getString(R.string.full_send_a_message_in_this_conversation_to_start) },
                NoemaIcon.Folder,
                onClick = if (running) null else {
                    {
                        refreshingTargets = true
                        targetRefresh++
                        showTargets = true
                    }
                },
            )
            Column(
                Modifier.padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    NoemaAction(
                        label = ui.getString(R.string.full_authorize_and_show_stop_button),
                        variant = NoemaActionVariant.Primary,
                        enabled = lifecycleState == Lifecycle.State.RESUMED && origin != null && target != null && profile != null && supportsTools &&
                            !running && readiness.accessibilityConnected && readiness.overlayAllowed &&
                            readiness.notificationsAvailable && readiness.unlocked,
                        onClick = {
                            if (owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@NoemaAction
                            val chosen = target ?: return@NoemaAction
                            val source = origin ?: return@NoemaAction
                            val destination = profile ?: return@NoemaAction
                            status = if (host.arm(chosen.packageName, source, destination, choices)) ui.getString(R.string.full_confirm_the_overlay_then_return_to_the_conversation_to)
                            else ui.getString(R.string.full_check_system_permissions_and_whether_the_selected_app_has)
                        },
                    )
                    if (running) NoemaAction(ui.getString(R.string.full_stop), { CuaRuntime.stopNow(StopReason.User) }, NoemaActionVariant.Danger)
                }
                if (state.recentsHandoff && state.phase == CuaPhase.HandedOff) {
                    NoemaAction(stringResource(R.string.cua_recent_apps), { recentsPrompt = true })
                }
                Text(cuaPhaseLabel(ui, state.phase), style = NoemaTypography.BodySmall)
                if (state.targetPackage != null && selected != state.targetPackage && running) {
                    Text(ui.getString(R.string.full_session_package, state.targetPackage.orEmpty()), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                if (origin == null && !running) {
                    Text(ui.getString(R.string.full_start_from_the_task_drawer_of_a_persistent_conversation), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                if (profile != null && !supportsTools && !running) {
                    Text(ui.getString(R.string.full_enable_tool_calling_for_this_model), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                status?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.InkMuted) }
            }
        }
        if (state.phase == CuaPhase.Observing) state.targetPackage?.let { active ->
            OutlinedButton(onClick = { app.packageManager.getLaunchIntentForPackage(active)?.let(::openSystem) }) {
                Text(ui.getString(R.string.full_open_target_app_manually))
            }
        }

        CuaSavedScripts(
            app, host, lifecycleState,
            canReplay = !running && readiness.accessibilityConnected && readiness.overlayAllowed &&
                readiness.notificationsAvailable && readiness.unlocked,
        )

        if (canShowProjection) {
            HorizontalDivider(color = NoemaColors.Hairline)
            Text(ui.getString(R.string.full_screen_capture), style = NoemaTypography.Title)
            Text(projectionLabel(ui, projection), style = NoemaTypography.BodySmall)
            OutlinedButton(
                enabled = lifecycleState == Lifecycle.State.RESUMED && foreground != null &&
                    state.phase == CuaPhase.Observing && currentRecord != null &&
                    projection !is CuaProjectionState.AwaitingConsent && projection !is CuaProjectionState.Capturing,
                onClick = {
                    if (owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@OutlinedButton
                    val activity = app.foregroundActivity ?: return@OutlinedButton
                    val prepared = host.projectionConsent(activity)
                    if (prepared == null) status = ui.getString(R.string.full_cannot_request_a_single_frame_from_this_window)
                    else {
                        consentId = prepared.requestId
                        try {
                            consent.launch(prepared.intent)
                        } catch (_: RuntimeException) {
                            endCapture()
                            status = ui.getString(R.string.full_the_system_could_not_open_the_screen_capture_consent)
                        }
                    }
                },
            ) { Text(ui.getString(R.string.full_request_one_frame)) }
            if (projection is CuaProjectionState.AwaitingConsent || projection is CuaProjectionState.Capturing) {
                TextButton(onClick = ::endCapture) { Text(ui.getString(R.string.full_end_capture)) }
            }
            image?.let { Image(it, contentDescription = ui.getString(R.string.full_redacted_frame_with_locally_verified_pixels), Modifier.fillMaxWidth().heightIn(max = 480.dp)) }
        }
        currentRecord?.let { record ->
            OutlinedButton(onClick = { endCapture(); onOpen(DeepLinkTarget.NodeAudit(record.snapshotId)) }) { Text(ui.getString(R.string.full_view_controls_and_safety_decisions)) }
        }
    }

    if (recentsPrompt && state.recentsHandoff) {
        val session = state.sessionId
        TrustedAlertDialog(session.orEmpty(), onInvalidated = { recentsPrompt = false },
            title = { Text(stringResource(R.string.cua_recent_apps)) },
            text = { Text(stringResource(R.string.cua_recents_handoff)) },
            confirmButton = { proof -> NoemaAction(stringResource(R.string.cua_recent_apps), {
                proof.approve {
                    recentsPrompt = false
                    endCapture()
                    val activity = app.foregroundActivity
                    if (session != null && activity != null) CuaRuntime.openRecentsFromCenter(activity, session)
                }
            }) }, dismissButton = { proof -> NoemaAction(stringResource(R.string.full_cancel), proof::invalidate) })
    }

    if (showTargets) CuaTargetPicker(
        targets, refreshingTargets, choices, profileHandoffs,
        onOpenProfile = { target ->
            endCapture()
            showTargets = false
            if (!CuaRuntime.openProfileHandoff(app, target)) android.widget.Toast.makeText(app, ui.getString(R.string.full_profile_unavailable),
                android.widget.Toast.LENGTH_SHORT).show()
        },
        onDismiss = { showTargets = false },
        onSelect = { packageName ->
            choices = if (packageName in choices) choices - packageName
                else if (choices.size < 5) choices + packageName else choices
        },
        onOpenPermissions = {
            openSystem(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${app.packageName}".toUri()))
        },
        onRefresh = {
            refreshingTargets = true
            targetRefresh++
        },
    )
}

@Composable
private fun CuaSavedScripts(app: NoemaApplication, host: AppFlavorHost, lifecycle: Lifecycle.State, canReplay: Boolean) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    val offered by host.offeredScript.collectAsStateWithLifecycle()
    val replay by host.replay.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf<List<SavedCuaScript>>(emptyList()) }
    var revision by remember { mutableIntStateOf(0) }
    var message by remember { mutableStateOf<String?>(null) }
    var remove by remember { mutableStateOf<SavedCuaScript?>(null) }
    var showReceipt by remember(replay.result) { mutableStateOf(false) }
    var preview by remember(replay.result) { mutableStateOf<ImageBitmap?>(null) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(lifecycle, revision) {
        if (lifecycle == Lifecycle.State.RESUMED) saved = host.savedScripts()
    }
    LaunchedEffect(replay.result, showReceipt) {
        preview = if (showReceipt) replay.result?.terminal?.screenshotJpeg?.let { jpeg ->
            withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.asImageBitmap() }
        } else null
    }
    NoemaSettingsGroup(ui.getString(R.string.full_saved_macros)) {
        val modifier = Modifier.padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small)
        offered?.let { draft ->
            var name by remember(draft) { mutableStateOf(draft.targetPackage) }
            val parameters = remember(draft) { androidx.compose.runtime.mutableStateMapOf<Int, String>() }
            var description by remember(draft) { mutableStateOf("") }
            OutlinedTextField(name, { if (it.length <= 80) name = it }, modifier.fillMaxWidth(),
                singleLine = true, label = { Text(stringResource(R.string.cua_macro_name)) })
            OutlinedTextField(description, { if (it.length <= 400) description = it }, modifier.fillMaxWidth(),
                singleLine = true, label = { Text(stringResource(R.string.cua_macro_description)) })
            draft.script.steps.forEachIndexed { index, step ->
                if (step is dev.noema.cua.InputTextCommand) {
                    OutlinedTextField(parameters[index].orEmpty(), { value ->
                        if (value.length <= 32) {
                            if (value.isEmpty()) parameters.remove(index) else parameters[index] = value
                        }
                    }, modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(stringResource(R.string.cua_input_parameter, index + 1)) })
                }
            }
            NoemaSettingsRow(ui.getString(R.string.full_last_verified_script),
                ui.getString(R.string.full_save_macro_scope, draft.script.steps.size, draft.targetPackage),
                NoemaIcon.Folder)
            NoemaAction(ui.getString(R.string.full_save_macro), {
                saving = true
                scope.launch {
                    try {
                        message = if (host.saveScript(draft, name, description, parameters.toMap())) ui.getString(R.string.full_saved_on_this_device) else ui.getString(R.string.full_could_not_save_script)
                        revision++
                    } finally {
                        saving = false
                    }
                }
            }, enabled = name.isNotBlank() && !saving && lifecycle == Lifecycle.State.RESUMED, modifier = modifier)
        }
        if (saved.isEmpty()) Text(ui.getString(R.string.full_saved_macros_can_be_replayed_on_this_device), modifier, style = NoemaTypography.BodySmall)
        for (item in saved) {
            val arguments = remember(item.id) { androidx.compose.runtime.mutableStateMapOf<String, String>() }
            for (key in item.draft.script.parameterNames) {
                OutlinedTextField(arguments[key].orEmpty(), { if (it.length <= 1_000) arguments[key] = it },
                    modifier.fillMaxWidth(), singleLine = true, label = { Text(key) })
            }
            val timestamp = remember(item.savedAt) {
                val date = Date(item.savedAt)
                "${DateFormat.getDateFormat(app).format(date)} ${DateFormat.getTimeFormat(app).format(date)}"
            }
            NoemaSettingsRow(item.name, listOf(item.description, item.draft.targetPackage, ui.getString(R.string.full_step_count_time, item.draft.script.steps.size, timestamp)).filter { it.isNotBlank() }.joinToString(" · "), NoemaIcon.Folder)
            FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                NoemaAction(ui.getString(R.string.full_replay), {
                    message = if (host.startReplay(item.id, arguments.toMap()).also { if (it) arguments.clear() }) null else ui.getString(R.string.full_replay_is_currently_unavailable)
                }, enabled = lifecycle == Lifecycle.State.RESUMED && canReplay && !replay.running)
                TextButton(onClick = { remove = item }, enabled = !replay.running) { Text(ui.getString(R.string.full_delete)) }
            }
        }
        message?.let { Text(it, modifier, style = NoemaTypography.BodySmall) }
        replay.label?.let { Text(ui.getString(it), modifier, style = NoemaTypography.BodySmall) }
        replay.result?.let { result ->
            val outcome = when (result.stop) {
                null -> R.string.runtime_complete
                dev.noema.cua.CuaScriptStop.Stopped -> R.string.runtime_stopped
                dev.noema.cua.CuaScriptStop.Blocked -> R.string.runtime_blocked
                dev.noema.cua.CuaScriptStop.TargetNotVisible -> R.string.runtime_target_background
                dev.noema.cua.CuaScriptStop.TargetMissing -> R.string.runtime_target_missing
                dev.noema.cua.CuaScriptStop.TimedOut -> R.string.runtime_timed_out
                dev.noema.cua.CuaScriptStop.HandedToUser -> R.string.runtime_handed_off
                dev.noema.cua.CuaScriptStop.EffectUnknown -> R.string.runtime_unknown_effect
            }
            Text(ui.getString(R.string.runtime_replay_progress, result.steps.size, result.totalSteps, ui.getString(outcome)),
                modifier, style = NoemaTypography.BodySmall)
        }
        replay.result?.let { result ->
            TextButton(onClick = { showReceipt = !showReceipt }, modifier = modifier) {
                Text(if (showReceipt) ui.getString(R.string.full_hide_receipt) else ui.getString(R.string.full_view_receipt))
            }
            if (showReceipt) {
                Text(result.summary(host.strings, display = true), modifier, style = NoemaTypography.BodySmall)
                preview?.let { Image(it, ui.getString(R.string.full_final_replay_screen), modifier.fillMaxWidth().heightIn(max = 440.dp)) }
            }
        }
    }
    remove?.let { item ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text(ui.getString(R.string.full_delete_macro)) },
            text = { Text(item.draft.targetPackage) },
            confirmButton = {
                TextButton(onClick = {
                    remove = null
                    scope.launch {
                        if (!host.removeScript(item.id)) message = ui.getString(R.string.full_could_not_delete_macro)
                        revision++
                    }
                }) { Text(ui.getString(R.string.full_delete)) }
            },
            dismissButton = { TextButton(onClick = { remove = null }) { Text(ui.getString(R.string.full_cancel)) } },
        )
    }
}

@Composable
private fun CuaPermission(
    label: String,
    instructions: String,
    icon: NoemaIcon,
    available: Boolean,
    action: String,
    open: () -> Unit,
) {
    val ui = androidx.compose.ui.platform.LocalResources.current
    NoemaSettingsGroup(label) {
        NoemaSettingsRow(instructions, icon = icon) {
            StatusPill(if (available) ui.getString(R.string.full_ready) else ui.getString(R.string.full_setup_required), if (available) StatusTone.Ready else StatusTone.Pending)
        }
        if (!available) NoemaAction(action, open,
            modifier = Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Small))
    }
}

private fun cuaPhaseLabel(ui: android.content.res.Resources, phase: CuaPhase) = when (phase) {
    CuaPhase.Idle -> ui.getString(R.string.full_no_active_session)
    CuaPhase.Arming -> ui.getString(R.string.full_confirm_that_the_overlay_is_visible)
    CuaPhase.Observing -> ui.getString(R.string.full_authorized_to_observe_selected_app)
    CuaPhase.Executing -> ui.getString(R.string.full_verifying_the_current_window)
    CuaPhase.HandedOff -> ui.getString(R.string.full_complete_this_step_in_the_target_app)
    CuaPhase.Completed -> ui.getString(R.string.full_task_complete)
    CuaPhase.Paused -> ui.getString(R.string.full_session_paused)
    CuaPhase.Stopped -> ui.getString(R.string.full_session_stopped)
}

private fun projectionLabel(ui: android.content.res.Resources, state: CuaProjectionState) = when (state) {
    CuaProjectionState.Idle -> ui.getString(R.string.full_screen_capture_has_not_been_requested)
    is CuaProjectionState.AwaitingConsent -> ui.getString(R.string.full_waiting_for_system_consent)
    is CuaProjectionState.Capturing -> ui.getString(R.string.full_waiting_for_a_verified_frame_from_the_target_window)
    is CuaProjectionState.Ready -> ui.getString(R.string.full_frame_verified_and_capture_released)
    is CuaProjectionState.Unavailable -> when (state.reason) {
        CuaProjectionFailure.Declined -> ui.getString(R.string.full_screen_capture_declined_redacted_controls_remain_available)
        CuaProjectionFailure.NotificationUnavailable -> ui.getString(R.string.full_notification_stop_is_unavailable)
        CuaProjectionFailure.Revoked -> ui.getString(R.string.full_the_system_ended_screen_capture)
        CuaProjectionFailure.UnsupportedTemplate -> ui.getString(R.string.full_no_capture_template_is_available_for_this_app)
        CuaProjectionFailure.StaleScope, CuaProjectionFailure.NoWindow, CuaProjectionFailure.UnsafeFrame,
        CuaProjectionFailure.Unavailable, CuaProjectionFailure.Timeout -> ui.getString(R.string.full_frame_verification_failed_only_redacted_controls_are_available)
    }
}
