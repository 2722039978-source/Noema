package dev.noema.app

import android.Manifest
import android.app.KeyguardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsDivider
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaSpacing
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
import dev.noema.device.AndroidCalendarPort
import dev.noema.device.AndroidForegroundDevicePort
import dev.noema.device.DeviceCalendar
import dev.noema.device.DeviceToolBinding
import dev.noema.device.DeviceTools
import dev.noema.device.VerifiedShareFile
import dev.noema.device.VerifiedShareResolver
import dev.noema.skills.Availability
import dev.noema.skills.InstalledSkill
import dev.noema.skills.SessionMode
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillDetail
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillIndexEntry
import dev.noema.skills.SkillManifest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

internal fun AppSkillRuntime.installDevice(app: NoemaApplication) {
    val calendar = app.calendar
    val foreground = AndroidForegroundDevicePort { app.foregroundActivity }
    val files = VerifiedShareResolver { context, artifactId ->
        val owner = context.scope as? SessionScope.Persistent ?: return@VerifiedShareResolver null
        val artifact = app.artifacts.open(artifactId) ?: return@VerifiedShareResolver null
        val origin = app.persistentSessions.turnAudit(artifact.entry.turnId)?.scope ?: return@VerifiedShareResolver null
        if (origin.turn.conversationId != owner.turn.conversationId) return@VerifiedShareResolver null
        val share = app.artifacts.exportVerified(artifactId) ?: return@VerifiedShareResolver null
        VerifiedShareFile(app.verifiedFileUri(share.first), share.second)
    }
    val deviceTools = DeviceTools(calendar, foreground, app.artifacts, files)
    install("device", deviceTools.bindings.map { binding -> deviceSkill(binding, app) })
}

private fun <A : Any> deviceSkill(binding: DeviceToolBinding<A>, app: NoemaApplication): PackSkill {
    val key = binding.tool.key
    val calendar = key.skillId.startsWith("device.calendar_")
    val changesCalendar = calendar && binding.effect != SkillEffect.Read
    val rules = if (calendar) "只能操作用户选定的日历；新建、变更和删除需要本机审批。"
    else "设备操作只在已解锁的前台响应。分享面板由用户完成最后一步。"
    val tags = if (calendar) setOf("日历", "提醒", "calendar") else setOf("剪贴板", "分享", "clipboard")
    val index = SkillIndexEntry(key, binding.title, binding.purpose, tags, binding.effect, Availability.Available)
    val manifest = SkillManifest(index, 1, "device", setOf(key.skillId), setOf(binding.effect),
        setOf(SessionMode.Persistent), setOf(binding.resultKind), key.skillId)
    val policy = AppToolPolicy(
        action = key.skillId.substringAfter("device."),
        verifyTarget = { args, _, scope ->
            if (!calendar) {
                when (key.skillId) {
                    "device.share_file" -> args.string("artifactId")?.let { "系统分享面板 · 产物 $it" }
                    "device.share_text" -> "系统分享面板"
                    else -> "当前设备剪贴板"
                }
            } else app.calendar.selectedCalendar?.takeIf { it.ref == args.string("calendarRef") }?.let {
                val eventRef = args.string("eventRef")
                val label = eventRef?.let { ref -> app.calendar.confirmationLabel(ref, scope.turn.conversationId) }
                if (eventRef != null && label == null) null
                else listOfNotNull("日历 ${it.title}", "账户 ${it.accountLabel}", label).joinToString(" · ")
            }
        },
        osAvailable = {
            if (calendar) app.calendar.hasReadPermission() && app.calendar.selectedCalendar != null &&
                (!changesCalendar || app.calendar.hasWritePermission() && app.calendar.selectedCalendar?.writable == true)
            else app.foregroundActivity?.let {
                it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    it.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
            } == true
        },
        confirm = changesCalendar || !calendar,
        sessionHint = {
            if (calendar) app.calendar.selectedCalendar?.ref?.let { "本轮选定的日历标识 $it" } else null
        },
    )
    return PackSkill(InstalledSkill(manifest, binding.tool) {
        SkillDetail(key, rules, binding.schema, JsonObject(emptyMap()), "设备验证结果和内部引用", key.skillId, 8_000)
    }, policy)
}

@Composable
internal fun DeviceSettingsContent(calendar: AndroidCalendarPort, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    var generation by remember { mutableIntStateOf(0) }
    var visibleCalendars by remember { mutableStateOf<List<DeviceCalendar>>(emptyList()) }
    var selected by remember { mutableStateOf(calendar.selectedCalendar) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { generation++ }
    LifecycleResumeEffect(calendar) {
        generation++
        onPauseOrDispose { }
    }
    LaunchedEffect(generation) {
        visibleCalendars = calendar.calendars()
        selected = calendar.selectedCalendar?.takeIf { current -> visibleCalendars.any { it.ref == current.ref } }
    }
    val needsPermission = !calendar.hasReadPermission() || !calendar.hasWritePermission()
    NoemaSettingsGroup("系统日历", modifier) {
        if (needsPermission) {
            NoemaSettingsRow("日历访问", icon = NoemaIcon.Calendar) {
                StatusPill("待授权", StatusTone.Pending)
            }
            NoemaAction(
                "授权日历",
                { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) },
                NoemaActionVariant.Primary,
                modifier = Modifier.padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.ExtraSmall),
            )
        } else if (visibleCalendars.isEmpty()) {
            NoemaSettingsRow("暂无可选日历", icon = NoemaIcon.Calendar)
        }
        visibleCalendars.forEachIndexed { index, account ->
            if (index > 0 || needsPermission) NoemaSettingsDivider()
            NoemaSettingsRow(
                account.title,
                account.accountLabel + if (account.writable) "" else " · 只读",
                NoemaIcon.Calendar,
                onClick = {
                    scope.launch {
                        if (calendar.select(account.ref)) selected = account
                        generation++
                    }
                },
            ) {
                if (selected?.ref == account.ref) StatusPill("已选", StatusTone.Active)
            }
        }
    }
}
