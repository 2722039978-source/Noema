package dev.noema.app

import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Promotes only the process-local lease granted by a visible user submission. */
class UserTaskForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val host get() = (application as NoemaApplication).taskForeground
    private var activeLease: String? = null
    private var latestStartId = 0
    private var observe: Job? = null
    private var isForeground = false
    private var childTags = emptySet<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val lease = intent?.let { TaskNoticeIntents.lease(this, it, TaskNoticeIntents.START, "start") }
        if (lease != null && activeLease == lease) return START_NOT_STICKY
        val current = host.notice.value
        if (lease == null || current == null || !host.admitService(lease)) {
            if (activeLease == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // Android can deliver the next valid start before the previous observer sees lease retirement.
        if (activeLease != null) {
            observe?.cancel()
            observe = null
            removeForeground()
        }
        activeLease = lease
        try {
            val manager = TaskNotifications.channel(this)
            val first = TaskNotifications.running(this, current, TaskNotifications.actionsAvailable(this))
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(TASK_SERVICE_NOTICE_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(TASK_SERVICE_NOTICE_ID, first)
            }
            isForeground = true
            if (!host.serviceReady(lease)) {
                closeLease(lease, lost = true)
                return START_NOT_STICKY
            }
            observe = scope.launch {
                host.allNotices.collect { entries ->
                    val status = entries.firstOrNull()
                    if (activeLease != lease) return@collect
                    if (status == null || !host.isServiceCurrent(lease)) {
                        closeLease(lease, lost = false)
                        return@collect
                    }
                    try {
                        val available = TaskNotifications.actionsAvailable(this@UserTaskForegroundService)
                        val secondary = entries.drop(1)
                        val tags = secondary.mapTo(mutableSetOf()) { it.leaseId }
                        for (retired in childTags - tags) manager.cancel(retired, TASK_SERVICE_NOTICE_ID)
                        childTags = tags
                        if (available) for (other in secondary) TaskNotifications.post(
                            this@UserTaskForegroundService, manager, TASK_SERVICE_NOTICE_ID,
                            TaskNotifications.running(this@UserTaskForegroundService, other, true), tag = other.leaseId,
                        )
                        if (available) TaskNotifications.post(
                            this@UserTaskForegroundService, manager, TASK_SERVICE_NOTICE_ID,
                            TaskNotifications.running(this@UserTaskForegroundService, status, actionsAvailable = true),
                        )
                    } catch (_: RuntimeException) {
                        closeLease(lease, lost = true)
                    }
                }
            }
        } catch (_: RuntimeException) {
            closeLease(lease, lost = true)
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        activeLease?.let { closeLease(it, lost = true) }
        super.onTaskRemoved(rootIntent)
    }

    @RequiresApi(35)
    override fun onTimeout(startId: Int, fgsType: Int) {
        activeLease?.let { closeLease(it, lost = true) } ?: stopSelfResult(startId)
    }

    override fun onDestroy() {
        val lease = activeLease
        activeLease = null
        scope.cancel()
        removeForeground()
        if (lease != null) host.serviceLost(lease)
        super.onDestroy()
    }

    private fun closeLease(lease: String, lost: Boolean) {
        if (activeLease != lease) return
        activeLease = null
        observe?.cancel()
        observe = null
        removeForeground()
        if (lost) host.serviceLost(lease)
        stopSelfResult(latestStartId)
    }

    private fun removeForeground() {
        if (isForeground) {
            isForeground = false
            val manager = getSystemService(NotificationManager::class.java)
            childTags.forEach { manager.cancel(it, TASK_SERVICE_NOTICE_ID) }
            childTags = emptySet()
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    companion object {
        internal fun startFromVisible(activity: Activity, leaseId: String): Boolean {
            if (!TaskNoticeIntents.validToken(leaseId) || Looper.myLooper() != Looper.getMainLooper() ||
                activity.isFinishing || activity.isDestroyed ||
                !taskInputUnlocked(activity)
            ) return false
            val lifecycle = (activity as? LifecycleOwner)?.lifecycle ?: return false
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return false
            if (Build.VERSION.SDK_INT >= 28 &&
                activity.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted != false
            ) return false
            return runCatching { activity.startForegroundService(TaskNoticeIntents.start(activity, leaseId)) != null }
                .getOrDefault(false)
        }

        /** Used only for a persistent task released from the foreground service while it waits for local confirmation. */
        internal fun showApprovalNotice(context: Context, leaseId: String): Boolean {
            if (!TaskNoticeIntents.validToken(leaseId)) return false
            return runCatching {
                val manager = TaskNotifications.channel(context)
                TaskNotifications.post(context, manager, TASK_APPROVAL_NOTICE_ID,
                    TaskNotifications.awaitingApproval(context, leaseId), tag = leaseId)
            }.getOrDefault(false)
        }

        internal fun clearApprovalNotice(context: Context, leaseId: String) {
            if (!TaskNoticeIntents.validToken(leaseId)) return
            runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(leaseId, TASK_APPROVAL_NOTICE_ID) }
        }

        internal fun clearStaleApprovalNotices(context: Context) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                manager.activeNotifications.filter {
                    it.id in setOf(TASK_APPROVAL_NOTICE_ID, TASK_SERVICE_NOTICE_ID) && it.tag?.let(TaskNoticeIntents::validToken) == true
                }.forEach { manager.cancel(it.tag, it.id) }
            }
        }
    }
}

class TaskNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? NoemaApplication ?: return
        when (intent.action) {
            TaskNoticeIntents.STOP -> {
                val lease = TaskNoticeIntents.lease(context, intent, TaskNoticeIntents.STOP, "stop") ?: return
                app.taskForeground.stopFromNotification(lease)
            }
            TaskNoticeIntents.REPLY -> {
                if (!taskInputUnlocked(context) || !TaskNotifications.actionsAvailable(context)) return
                val request = TaskNoticeIntents.readReply(context, intent) ?: return
                val payload = runCatching {
                    android.app.RemoteInput.getResultsFromIntent(intent)?.getCharSequence(TASK_REPLY_KEY)
                }.getOrNull()
                val text = taskReplyText(payload) ?: return
                app.taskForeground.enqueueNotificationReply(request.leaseId, request.epoch, request.nonce, text)
            }
        }
    }
}
