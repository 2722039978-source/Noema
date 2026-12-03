package dev.noema.app

import androidx.compose.ui.res.stringResource

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsDivider
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaSpacing
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone

@Composable
internal fun TaskNotificationSettings() {
    val labelContext = LocalContext.current
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var permission by remember { mutableStateOf(false) }
    var enabled by remember { mutableStateOf(false) }
    fun update() {
        permission = Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        enabled = TaskNotifications.actionsAvailable(context)
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { update() }
    DisposableEffect(context, lifecycle) {
        TaskNotifications.channel(context)
        update()
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) update() }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    NoemaSettingsGroup(stringResource(R.string.ui_task_notifications)) {
        NoemaSettingsRow(stringResource(R.string.ui_progress_and_stop_controls), icon = NoemaIcon.Bell) {
            StatusPill(if (enabled) labelContext.getString(R.string.label_on) else labelContext.getString(R.string.label_off), if (enabled) StatusTone.Ready else StatusTone.Neutral)
        }
        if (Build.VERSION.SDK_INT >= 33 && !permission) {
            NoemaAction(
                stringResource(R.string.ui_allow_notifications), { request.launch(Manifest.permission.POST_NOTIFICATIONS) }, NoemaActionVariant.Primary,
                modifier = Modifier.padding(horizontal = NoemaSpacing.Content),
            )
        }
        NoemaSettingsDivider()
        NoemaSettingsRow(stringResource(R.string.ui_open_notification_settings), icon = NoemaIcon.Settings, onClick = {
            val channel = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, TASK_NOTIFICATION_CHANNEL)
            try {
                context.startActivity(channel)
            } catch (_: ActivityNotFoundException) {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                }
            }
        })
    }
}
