package dev.noema.app

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.UserManager

internal const val TASK_REPLY_KEY = "dev.noema.app.NEW_USER_TEXT"
internal const val TASK_NOTIFICATION_CHANNEL = "noema_visible_tasks"
internal const val TASK_SERVICE_NOTICE_ID = 6071
internal const val TASK_APPROVAL_NOTICE_ID = 6072

internal object TaskNotifications {
    fun channel(context: Context): NotificationManager {
        val manager = context.getSystemService(NotificationManager::class.java)
        val labels = context.inAppLocale()
        manager.createNotificationChannel(NotificationChannel(TASK_NOTIFICATION_CHANNEL, labels.getString(R.string.notice_channel), NotificationManager.IMPORTANCE_LOW).apply {
            description = labels.getString(R.string.notice_description)
            setShowBadge(false)
        })
        return manager
    }

    fun actionsAvailable(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(TASK_NOTIFICATION_CHANNEL)?.importance?.let { it > NotificationManager.IMPORTANCE_NONE } == true
    }

    fun post(context: Context, manager: NotificationManager, id: Int, notification: Notification, tag: String? = null): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!actionsAvailable(context)) return false
        if (tag == null) manager.notify(id, notification) else manager.notify(tag, id, notification)
        return true
    }

    fun running(context: Context, notice: TaskForegroundNotice, actionsAvailable: Boolean): Notification {
        val labels = context.inAppLocale()
        val copy = taskNoticeContent(notice)
        val stage = labels.getString(copy.stage)
        val builder = basic(context)
            .setContentTitle(labels.getString(copy.title))
            .setContentText(if (copy.verified == 0) stage else labels.getString(R.string.notice_verified, stage, copy.verified))
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setProgress(copy.total, if (copy.indeterminate) 0 else copy.verified, copy.indeterminate)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        if (!notice.temporary) builder.setContentIntent(openApp(context, notice.leaseId))
        if (actionsAvailable) {
            builder.addAction(Notification.Action.Builder(
                null, labels.getString(R.string.notice_stop), TaskNoticeIntents.stop(context, notice.leaseId),
            ).build())
            val nonce = notice.replyNonce?.takeIf(TaskNoticeIntents::validToken)
            if (!notice.temporary && notice.epoch >= 0 && nonce != null) {
                val quickReply = Notification.Action.Builder(
                    null, labels.getString(R.string.notice_steer), TaskNoticeIntents.reply(context, notice.leaseId, notice.epoch, nonce),
                ).setAllowGeneratedReplies(false)
                    .addRemoteInput(RemoteInput.Builder(TASK_REPLY_KEY).setLabel(labels.getString(R.string.notice_message)).build())
                if (Build.VERSION.SDK_INT >= 28) quickReply.setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
                if (Build.VERSION.SDK_INT >= 31) quickReply.setAuthenticationRequired(true)
                builder.addAction(quickReply.build())
            }
        }
        return builder.build()
    }

    fun awaitingApproval(context: Context, leaseId: String): Notification = basic(context)
        .setContentTitle(context.inAppLocale().getString(R.string.notice_pending))
        .setContentText(context.inAppLocale().getString(R.string.ui_return_to_noema_to_review_pending_approvals))
        .setAutoCancel(true)
        .setContentIntent(openApp(context, leaseId))
        .build()

    private fun basic(context: Context): Notification.Builder = Notification.Builder(context, TASK_NOTIFICATION_CHANNEL)
        .setSmallIcon(R.drawable.ic_noema_notification)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setLocalOnly(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .also { if (Build.VERSION.SDK_INT >= 29) it.setAllowSystemGeneratedContextualActions(false) }

    private fun openApp(context: Context, leaseId: String) = PendingIntent.getActivity(
        context, 0,
        Intent(context, MainActivity::class.java)
            .setAction(TaskNoticeIntents.OPEN)
            .setData(TaskNoticeIntents.uri(context, "open", leaseId))
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE,
    )
}

internal object TaskNoticeIntents {
    const val START = "dev.noema.app.START_VISIBLE_TASK"
    const val STOP = "dev.noema.app.STOP_VISIBLE_TASK"
    const val REPLY = "dev.noema.app.REPLY_VISIBLE_TASK"
    const val OPEN = "dev.noema.app.VIEW_TASK_NOTICE"
    private const val SCHEME = "noema-task"
    private val tokenPattern = Regex("[A-Za-z0-9_-]{12,96}")

    data class Reply(val leaseId: String, val epoch: Long, val nonce: String)

    fun validToken(token: String): Boolean = tokenPattern.matches(token)

    fun uri(context: Context, vararg parts: String): Uri = Uri.Builder().scheme(SCHEME).authority(context.packageName)
        .apply { parts.forEach(::appendPath) }.build()

    fun start(context: Context, leaseId: String): Intent = Intent(context, UserTaskForegroundService::class.java)
        .setAction(START).setData(uri(context, "start", leaseId))

    fun stop(context: Context, leaseId: String): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, TaskNotificationReceiver::class.java)
            .setAction(STOP).setData(uri(context, "stop", leaseId)),
        PendingIntent.FLAG_IMMUTABLE,
    )

    fun reply(context: Context, leaseId: String, epoch: Long, nonce: String): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, TaskNotificationReceiver::class.java)
            .setAction(REPLY).setData(uri(context, "reply", leaseId, epoch.toString(), nonce)),
        PendingIntent.FLAG_ONE_SHOT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
    )

    fun lease(context: Context, intent: Intent, action: String, path: String): String? {
        val parts = paths(context, intent, action) ?: return null
        if (parts.size != 2 || parts[0] != path) return null
        return parts[1].takeIf(::validToken)
    }

    fun readReply(context: Context, intent: Intent): Reply? {
        val parts = paths(context, intent, REPLY) ?: return null
        if (parts.size != 4 || parts[0] != "reply" || !validToken(parts[1]) || !validToken(parts[3])) return null
        val epoch = parts[2].toLongOrNull()?.takeIf { it >= 0 } ?: return null
        return Reply(parts[1], epoch, parts[3])
    }

    private fun paths(context: Context, intent: Intent, action: String): List<String>? {
        if (intent.action != action) return null
        val value = intent.data ?: return null
        if (value.scheme != SCHEME || value.encodedAuthority != context.packageName ||
            value.query != null || value.fragment != null
        ) return null
        return value.pathSegments
    }
}

internal fun taskInputUnlocked(context: Context): Boolean {
    val lock = context.getSystemService(KeyguardManager::class.java) ?: return false
    val power = context.getSystemService(PowerManager::class.java) ?: return false
    val user = context.getSystemService(UserManager::class.java) ?: return false
    return power.isInteractive && user.isUserUnlocked && !lock.isDeviceLocked && !lock.isKeyguardLocked
}
