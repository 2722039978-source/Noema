package dev.noema.app

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaTypography

@Composable
internal fun TaskNotificationSettings() {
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
    Text("任务通知", style = NoemaTypography.Title, color = NoemaColors.Ink)
    Text(
        if (enabled) "已开启进度通知和停止入口" else "系统任务通知已关闭",
        style = NoemaTypography.BodySmall,
        color = NoemaColors.InkMuted,
    )
    if (Build.VERSION.SDK_INT >= 33 && !permission) {
        Button(onClick = { request.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("允许通知") }
    }
    TextButton(onClick = {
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
    }) { Text("打开系统通知设置") }
}
