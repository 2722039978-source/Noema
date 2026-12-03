package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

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
    val foreground = AndroidForegroundDevicePort(app) { app.foregroundActivity }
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
    val tags = if (calendar) setOf("日历", "提醒", "calendar") else setOf("设备", binding.title, key.skillId.substringAfter("device."))
    val index = SkillIndexEntry(key, binding.title, binding.purpose, tags, binding.effect, Availability.Available)
    val manifest = SkillManifest(index, 1, "device", setOf(key.skillId), setOf(binding.effect),
        setOf(SessionMode.Persistent), setOf(binding.resultKind), key.skillId)
    val policy = AppToolPolicy(
        action = key.skillId.substringAfter("device."),
        verifyTarget = { args, _, scope ->
            val labels = app.inAppLocale()
            if (!calendar) {
                when (key.skillId) {
                    "device.share_file" -> args.string("artifactId")?.let { labels.getString(R.string.device_target_file, it) }
                    "device.share_text" -> labels.getString(R.string.device_target_share)
                    "device.dial_draft", "device.compose_sms" -> args.string("number")?.let { labels.getString(R.string.device_target_number, it) }
                    "device.compose_email" -> args.string("address")?.let { labels.getString(R.string.device_target_email, it) }
                    "device.alarm_timer" -> labels.getString(R.string.device_target_clock)
                    "device.open_url" -> args.string("url")
                    "device.contacts_search" -> args.string("query")?.let { labels.getString(R.string.device_target_contact, it) }
                    "device.system_status" -> labels.getString(R.string.device_target_status)
                    else -> labels.getString(R.string.device_target_clipboard)
                }
            } else app.calendar.selectedCalendar?.takeIf { it.ref == args.string("calendarRef") }?.let {
                val eventRef = args.string("eventRef")
                val label = eventRef?.let { ref -> app.calendar.confirmationLabel(ref, scope.turn.conversationId) }
                if (eventRef != null && label == null) null
                else listOfNotNull(labels.getString(R.string.device_target_calendar, it.title), labels.getString(R.string.device_target_account, it.accountLabel), label).joinToString(" · ")
            }
        },
        osAvailable = {
            if (calendar) app.calendar.hasReadPermission() && app.calendar.selectedCalendar != null &&
                (!changesCalendar || app.calendar.hasWritePermission() && app.calendar.selectedCalendar?.writable == true)
            else app.foregroundActivity?.let {
                (key.skillId != "device.contacts_search" || it.checkSelfPermission(Manifest.permission.READ_CONTACTS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED) && it.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                    it.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
            } == true
        },
        confirm = changesCalendar || !calendar,
        resultPermitsOtherDestinations = key.skillId !in setOf("device.contacts_search", "device.clipboard_read"),
        sessionHint = {
            if (calendar) app.calendar.selectedCalendar?.ref?.let { "本轮选定的日历标识 $it" } else null
        },
    )
    return PackSkill(InstalledSkill(manifest, binding.tool) {
        SkillDetail(key, rules, binding.schema, JsonObject(emptyMap()), "设备验证结果和内部引用", key.skillId, if (calendar) 24_000 else 12_000)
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
    val context = LocalContext.current
    val contactsAllowed = remember(generation) {
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    val needsPermission = !calendar.hasReadPermission() || !calendar.hasWritePermission()
    NoemaSettingsGroup(stringResource(R.string.ui_system_calendar), modifier) {
        if (!contactsAllowed) {
            NoemaSettingsRow(stringResource(R.string.device_contact_disclosure))
            NoemaAction(stringResource(R.string.ui_allow_contact_search), { permissions.launch(arrayOf(Manifest.permission.READ_CONTACTS)) },
                NoemaActionVariant.Outlined, modifier = Modifier.padding(horizontal = NoemaSpacing.Content))
        }
        if (needsPermission) {
            NoemaSettingsRow(stringResource(R.string.device_calendar_disclosure))
            NoemaSettingsRow(stringResource(R.string.ui_calendar_access), icon = NoemaIcon.Calendar) {
                StatusPill(stringResource(R.string.ui_permission_required), StatusTone.Pending)
            }
            NoemaAction(
                stringResource(R.string.ui_allow_calendar_access),
                { permissions.launch(arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)) },
                NoemaActionVariant.Primary,
                modifier = Modifier.padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.ExtraSmall),
            )
        } else if (visibleCalendars.isEmpty()) {
            NoemaSettingsRow(stringResource(R.string.ui_no_calendar_available), icon = NoemaIcon.Calendar)
        }
        visibleCalendars.forEachIndexed { index, account ->
            if (index > 0 || needsPermission) NoemaSettingsDivider()
            NoemaSettingsRow(
                account.title,
                if (account.writable) account.accountLabel else stringResource(R.string.device_read_only_account, account.accountLabel),
                NoemaIcon.Calendar,
                onClick = {
                    scope.launch {
                        if (calendar.select(account.ref)) selected = account
                        generation++
                    }
                },
            ) {
                if (selected?.ref == account.ref) StatusPill(stringResource(R.string.ui_selected), StatusTone.Active)
            }
        }
    }
}
