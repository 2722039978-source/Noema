package dev.noema.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.skills.DeepLinkTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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
    var readiness by remember { mutableStateOf(CuaRuntime.readiness(app)) }
    var targets by remember { mutableStateOf<List<CuaEligibleTarget>>(emptyList()) }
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
    LaunchedEffect(state.phase, showTargets) {
        readiness = CuaRuntime.readiness(app)
        targets = withContext(Dispatchers.IO) { CuaRuntime.launchableTargets(app) }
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
    val running = state.phase in setOf(CuaPhase.Arming, CuaPhase.Observing, CuaPhase.Executing, CuaPhase.AwaitingApproval)
    val foreground = app.foregroundActivity
    val canShowProjection = state.targetPackage?.let(host.projection::supportsTarget) == true

    fun openSystem(intent: Intent) {
        val activity = app.foregroundActivity ?: return
        try { activity.startActivity(intent) } catch (_: ActivityNotFoundException) {
            status = "系统未提供此设置入口"
        } catch (_: SecurityException) {
            status = "当前系统拒绝打开此入口"
        }
    }

    SettingsPage("读屏与操控", leave) {
        Column(Modifier.fillMaxWidth().background(NoemaColors.Surface, RoundedCornerShape(20.dp)).padding(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            Text("系统级读屏悬浮窗", style = NoemaTypography.Title)
            Text("只观察你选择的应用。敏感输入和未知控件先在本机裁剪。", style = NoemaTypography.BodySmall)
            Text("本轮模型目的地 ${model.model?.profile?.endpoint?.let(::httpsOrigin) ?: "尚未选择"}",
                style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            Text("向模型发送脱敏节点需要单独确认。", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            Text("从本页开启后，只授权来源对话下一次可见提交的任务。", style = NoemaTypography.Micro,
                color = NoemaColors.InkMuted)
        }

        CuaPermission("无障碍", readiness.accessibilityConnected, "打开无障碍设置") {
            openSystem(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        CuaPermission("悬浮窗", readiness.overlayAllowed, "打开悬浮窗设置") {
            openSystem(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${app.packageName}".toUri()))
        }
        CuaPermission("通知急停", readiness.notificationsAvailable, "开启通知") {
            if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) notification.launch(Manifest.permission.POST_NOTIFICATIONS)
            else openSystem(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName))
        }
        Text(
            if (readiness.volumeKeyObserved) "音量减键急停已收到设备事件" else "音量减键急停尚未在此设备验证",
            style = NoemaTypography.Micro, color = NoemaColors.InkMuted,
        )
        HorizontalDivider(color = NoemaColors.Hairline)
        Text("目标应用", style = NoemaTypography.Title)
        if (target != null) Text("${target.label} · ${target.packageName}", style = NoemaTypography.BodySmall)
        if (state.targetPackage != null && selected != state.targetPackage && running) {
            Text("当前会话仍绑定 ${state.targetPackage}", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            OutlinedButton(enabled = !running, onClick = { showTargets = true }) { Text("选择应用") }
            Button(
                enabled = lifecycleState == Lifecycle.State.RESUMED && origin != null && target != null &&
                    !running && readiness.accessibilityConnected && readiness.overlayAllowed &&
                    readiness.notificationsAvailable && readiness.unlocked,
                onClick = {
                    if (owner.lifecycle.currentState != Lifecycle.State.RESUMED) return@Button
                    val chosen = target ?: return@Button
                    val source = origin ?: return@Button
                    status = if (host.arm(chosen.packageName, source)) "请在悬浮窗确认能看到红色停止键" else "无法开启本次限定会话"
                },
            ) { Text("开启悬浮窗") }
            if (running) OutlinedButton(onClick = { CuaRuntime.stopNow(StopReason.User) }) {
                Text("停止", color = NoemaColors.Danger)
            }
        }
        Text(cuaPhaseLabel(state.phase), style = NoemaTypography.BodySmall)
        status?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.InkMuted) }
        if (state.phase == CuaPhase.Observing) state.targetPackage?.let { active ->
            OutlinedButton(onClick = { app.packageManager.getLaunchIntentForPackage(active)?.let(::openSystem) }) {
                Text("打开目标应用")
            }
        }
        state.pendingApprovalId?.let { id ->
            Button(onClick = { CuaRuntime.approvalIntent(app, id)?.let(::openSystem) }) { Text("查看本机确认") }
        }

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

    if (showTargets) AlertDialog(
        onDismissRequest = { showTargets = false },
        title = { Text("选择本次观察的应用") },
        text = {
            androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(targets.size, key = { targets[it].packageName }) { index ->
                    val item = targets[index]
                    TextButton(onClick = { selected = item.packageName; showTargets = false }) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(item.label)
                            Text(item.packageName, style = NoemaTypography.Micro)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { showTargets = false }) { Text("关闭") } },
    )
}

@Composable
private fun CuaPermission(label: String, available: Boolean, action: String, open: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("$label · ${if (available) "已就绪" else "需设置"}", style = NoemaTypography.Action)
        if (!available) TextButton(onClick = open) { Text(action) }
    }
}

private fun cuaPhaseLabel(phase: CuaPhase) = when (phase) {
    CuaPhase.Idle -> "未开启会话"
    CuaPhase.Arming -> "等待确认悬浮窗可见"
    CuaPhase.Observing -> "已授权观察所选应用"
    CuaPhase.AwaitingApproval -> "等待本机确认"
    CuaPhase.Executing -> "核对当前窗口并执行"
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
