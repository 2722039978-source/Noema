package dev.noema.app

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
    var selected by remember { mutableStateOf(state.targetPackage) }
    var showTargets by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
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
            status = "系统未提供此设置入口"
        } catch (_: SecurityException) {
            status = "当前系统拒绝打开此入口"
        }
    }

    SettingsPage("读屏与操控", leave) {
        NoemaSettingsGroup {
            NoemaSettingsRow(
                "只在你选择的应用内操控",
                "授权可用于当前普通对话的后续提交。脱敏界面和经核验的截图会发给本轮选定的模型。敏感操作由你在目标应用完成。",
                NoemaIcon.Shield,
            )
            Text("模型目的地 ${profile?.endpoint?.let(::httpsOrigin) ?: "尚未选择"}",
                Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Medium),
                style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }

        CuaPermission("1. 无障碍", "在无障碍设置中启用 Noema 读屏服务。",
            NoemaIcon.Search, readiness.accessibilityConnected, "打开无障碍设置") {
            openSystem(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        CuaPermission("2. 悬浮窗", "在目标应用上保留可见的停止按钮。",
            NoemaIcon.Model, readiness.overlayAllowed, "打开悬浮窗设置") {
            openSystem(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${app.packageName}".toUri()))
        }
        CuaPermission(
            "3. 通知急停",
            if (readiness.volumeKeyObserved) "可从通知停止，已收到音量减键急停事件。"
            else "可从通知停止，音量减键急停尚未在此设备验证。",
            NoemaIcon.Bell, readiness.notificationsAvailable, "开启通知",
        ) {
            if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) notification.launch(Manifest.permission.POST_NOTIFICATIONS)
            else openSystem(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
        }
        NoemaSettingsGroup("4. 授权当前对话") {
            NoemaSettingsRow(
                target?.label ?: "选择本次观察的应用",
                target?.packageName ?: "从当前对话提交消息后启用操控。",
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
                        label = "授权并显示停止键",
                        variant = NoemaActionVariant.Primary,
                        enabled = lifecycleState == Lifecycle.State.RESUMED && origin != null && target != null && profile != null && supportsTools &&
                            !running && readiness.accessibilityConnected && readiness.overlayAllowed &&
                            readiness.notificationsAvailable && readiness.unlocked,
                        onClick = {
                            if (owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@NoemaAction
                            val chosen = target ?: return@NoemaAction
                            val source = origin ?: return@NoemaAction
                            val destination = profile ?: return@NoemaAction
                            status = if (host.arm(chosen.packageName, source, destination)) "在悬浮窗确认后，返回对话提交任务"
                            else "无法开启，请核对系统授权与所选应用的分身状态"
                        },
                    )
                    if (running) NoemaAction("停止", { CuaRuntime.stopNow(StopReason.User) }, NoemaActionVariant.Danger)
                }
                Text(cuaPhaseLabel(state.phase), style = NoemaTypography.BodySmall)
                if (state.targetPackage != null && selected != state.targetPackage && running) {
                    Text("当前会话绑定 ${state.targetPackage}", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                if (origin == null && !running) {
                    Text("请从普通对话的任务抽屉进入后启动。", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                if (profile != null && !supportsTools && !running) {
                    Text("当前模型需要启用工具调用。", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                status?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.InkMuted) }
            }
        }
        if (state.phase == CuaPhase.Observing) state.targetPackage?.let { active ->
            OutlinedButton(onClick = { app.packageManager.getLaunchIntentForPackage(active)?.let(::openSystem) }) {
                Text("手动打开目标应用")
            }
        }

        CuaSavedScripts(
            app, host, lifecycleState,
            canReplay = !running && readiness.accessibilityConnected && readiness.overlayAllowed &&
                readiness.notificationsAvailable && readiness.unlocked,
        )

        if (canShowProjection) {
            HorizontalDivider(color = NoemaColors.Hairline)
            Text("投屏关键帧", style = NoemaTypography.Title)
            Text(projectionLabel(projection), style = NoemaTypography.BodySmall)
            OutlinedButton(
                enabled = lifecycleState == Lifecycle.State.RESUMED && foreground != null &&
                    state.phase == CuaPhase.Observing && currentRecord != null &&
                    projection !is CuaProjectionState.AwaitingConsent && projection !is CuaProjectionState.Capturing,
                onClick = {
                    if (owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@OutlinedButton
                    val activity = app.foregroundActivity ?: return@OutlinedButton
                    val prepared = host.projectionConsent(activity)
                    if (prepared == null) status = "当前窗口无法发起单帧同意"
                    else {
                        consentId = prepared.requestId
                        try {
                            consent.launch(prepared.intent)
                        } catch (_: RuntimeException) {
                            endCapture()
                            status = "系统未能打开投屏同意界面"
                        }
                    }
                },
            ) { Text("申请一次抓帧") }
            if (projection is CuaProjectionState.AwaitingConsent || projection is CuaProjectionState.Capturing) {
                TextButton(onClick = ::endCapture) { Text("退出抓帧") }
            }
            image?.let { Image(it, contentDescription = "经本机像素校验的脱敏关键帧", Modifier.fillMaxWidth().heightIn(max = 480.dp)) }
        }
        currentRecord?.let { record ->
            OutlinedButton(onClick = { endCapture(); onOpen(DeepLinkTarget.NodeAudit(record.snapshotId)) }) { Text("查看节点树与安全护栏") }
        }
    }

    if (showTargets) CuaTargetPicker(
        targets, refreshingTargets,
        onDismiss = { showTargets = false },
        onSelect = { packageName ->
            selected = packageName
            showTargets = false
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
    NoemaSettingsGroup("快捷脚本") {
        val modifier = Modifier.padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small)
        offered?.let { draft ->
            NoemaSettingsRow("最近通过核验的脚本",
                "${draft.script.steps.size} 步 · ${draft.targetPackage}。保存后，步骤与输入文字会留在此设备上。",
                NoemaIcon.Folder)
            NoemaAction("保存至快捷脚本", {
                saving = true
                scope.launch {
                    try {
                        message = if (host.saveScript(draft)) "已保存到此设备" else "无法保存脚本"
                        revision++
                    } finally {
                        saving = false
                    }
                }
            }, enabled = !saving && lifecycle == Lifecycle.State.RESUMED, modifier = modifier)
        }
        if (saved.isEmpty()) Text("已保存的脚本可在本机直接回放。", modifier, style = NoemaTypography.BodySmall)
        for (item in saved) {
            val timestamp = remember(item.savedAt) {
                val date = Date(item.savedAt)
                "${DateFormat.getDateFormat(app).format(date)} ${DateFormat.getTimeFormat(app).format(date)}"
            }
            NoemaSettingsRow(item.draft.targetPackage, "${item.draft.script.steps.size} 步 · $timestamp", NoemaIcon.Folder)
            FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                NoemaAction("本地回放", {
                    message = if (host.startReplay(item.id)) null else "当前无法启动回放"
                }, enabled = lifecycle == Lifecycle.State.RESUMED && canReplay && !replay.running)
                TextButton(onClick = { remove = item }, enabled = !replay.running) { Text("删除") }
            }
        }
        message?.let { Text(it, modifier, style = NoemaTypography.BodySmall) }
        replay.message?.let { Text(it, modifier, style = NoemaTypography.BodySmall) }
        replay.result?.let { result ->
            TextButton(onClick = { showReceipt = !showReceipt }, modifier = modifier) {
                Text(if (showReceipt) "收起回执" else "查看回执")
            }
            if (showReceipt) {
                Text(result.summary(), modifier, style = NoemaTypography.BodySmall)
                preview?.let { Image(it, "本地回放终态", modifier.fillMaxWidth().heightIn(max = 440.dp)) }
            }
        }
    }
    remove?.let { item ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("删除快捷脚本") },
            text = { Text(item.draft.targetPackage) },
            confirmButton = {
                TextButton(onClick = {
                    remove = null
                    scope.launch {
                        if (!host.removeScript(item.id)) message = "无法删除脚本"
                        revision++
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { remove = null }) { Text("取消") } },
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
    NoemaSettingsGroup(label) {
        NoemaSettingsRow(instructions, icon = icon) {
            StatusPill(if (available) "已就绪" else "需设置", if (available) StatusTone.Ready else StatusTone.Pending)
        }
        if (!available) NoemaAction(action, open,
            modifier = Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Small))
    }
}

private fun cuaPhaseLabel(phase: CuaPhase) = when (phase) {
    CuaPhase.Idle -> "未开启会话"
    CuaPhase.Arming -> "等待确认悬浮窗可见"
    CuaPhase.Observing -> "已授权观察所选应用"
    CuaPhase.Executing -> "核对当前窗口并执行"
    CuaPhase.HandedOff -> "请在目标应用手动完成"
    CuaPhase.Completed -> "任务已完成"
    CuaPhase.Paused -> "会话已暂停"
    CuaPhase.Stopped -> "会话已停止"
}

private fun projectionLabel(state: CuaProjectionState) = when (state) {
    CuaProjectionState.Idle -> "尚未请求系统投屏"
    is CuaProjectionState.AwaitingConsent -> "等待系统同意"
    is CuaProjectionState.Capturing -> "等待当前目标窗口的可信单帧"
    is CuaProjectionState.Ready -> "单帧已核验，投屏已释放"
    is CuaProjectionState.Unavailable -> when (state.reason) {
        CuaProjectionFailure.Declined -> "未授权投屏，仍可使用脱敏节点"
        CuaProjectionFailure.NotificationUnavailable -> "通知急停不可用"
        CuaProjectionFailure.Revoked -> "系统已结束投屏"
        CuaProjectionFailure.UnsupportedTemplate -> "此应用没有可用的投屏模板"
        CuaProjectionFailure.StaleScope, CuaProjectionFailure.NoWindow, CuaProjectionFailure.UnsafeFrame,
        CuaProjectionFailure.Unavailable, CuaProjectionFailure.Timeout -> "没有通过同帧校验，只显示脱敏节点"
    }
}
