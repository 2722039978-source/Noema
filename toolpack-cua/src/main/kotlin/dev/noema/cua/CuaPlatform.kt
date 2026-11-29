package dev.noema.cua

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.UserManager
import android.provider.Settings

internal class CuaPlatform(val context: Context, private val icon: Int) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val launcherApps = context.getSystemService(LauncherApps::class.java)

    init {
        notifications?.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Noema 读屏与急停",
            NotificationManager.IMPORTANCE_LOW))
    }

    fun unlocked(): Boolean = context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(KeyguardManager::class.java)?.let { !it.isKeyguardLocked && !it.isDeviceLocked } == true &&
        context.getSystemService(UserManager::class.java)?.isUserUnlocked == true

    fun overlayAllowed(): Boolean = Settings.canDrawOverlays(context)

    fun notificationsAvailable(): Boolean = notifications?.let { manager ->
        manager.areNotificationsEnabled() &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance?.let { it > NotificationManager.IMPORTANCE_NONE } == true
    } ?: false

    fun notificationVisible(): Boolean = runCatching { notifications?.activeNotifications?.any { it.id == NOTIFICATION_ID } == true }
        .getOrDefault(false)

    fun showStop(sessionId: String, approvalId: String? = null): Boolean {
        val manager = notifications ?: return false
        if (!notificationsAvailable()) return false
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        val action = Notification.Action.Builder(null, "停止", CuaRuntime.stopPendingIntent(context, sessionId)).build()
        val pendingApproval = approvalId?.let { id -> CuaRuntime.approvalIntent(context, id) }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle("Noema 读屏中")
            .setContentText(if (pendingApproval != null) "请在 Noema 审批，或停止读屏" else "读屏已开启，点击停止可立即关闸")
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(action)
        if (pendingApproval != null) {
            val pending = PendingIntent.getActivity(context, 0, pendingApproval, PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(null, "查看审批", pending).build()).setContentIntent(pending)
        }
        return runCatching { manager.notify(NOTIFICATION_ID, builder.build()) }.isSuccess
    }

    fun dismiss() { notifications?.cancel(NOTIFICATION_ID) }

    fun targets(): List<CuaEligibleTarget> = runCatching {
        val owner = Process.myUserHandle()
        val launcher = launcherApps ?: return emptyList()
        // Accessibility windows do not disclose the owner Android profile. In a multi-profile environment
        // the same package name can refer to several applications, so refuse an unverifiable owner.
        if (launcher.profiles.any { it != owner }) return emptyList()
        launcher.getActivityList(null, owner).filter {
            it.user == owner && eligibleName(context, it.componentName.packageName) && it.applicationInfo.enabled
        }.map {
            CuaEligibleTarget(it.componentName.packageName,
                it.label.toString().filterNot(Char::isISOControl).take(60).ifBlank { it.componentName.packageName })
        }.distinctBy(CuaEligibleTarget::packageName).sortedBy(CuaEligibleTarget::label)
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION") // API 26–27 can only query GET_SIGNATURES, and API 28–32 use int flags.
    fun targetIdentity(packageName: String): InstalledTarget? = runCatching {
        val owner = Process.myUserHandle()
        val launcher = launcherApps ?: return null
        if (!eligibleName(context, packageName) || launcher.profiles.any { it != owner }) return null
        val items = launcher.getActivityList(packageName, owner)
        val app = items.firstOrNull { it.user == owner && it.componentName.packageName == packageName &&
            it.applicationInfo.enabled }?.applicationInfo ?: return null
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else context.packageManager.getPackageInfo(packageName, flags)
        if (info.applicationInfo?.uid != app.uid) return null
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        if (signers.isNullOrEmpty()) return null
        InstalledTarget(packageName, app.uid, info.lastUpdateTime, signers.toSet())
    }.getOrNull()

    private fun eligibleName(context: Context, pkg: String): Boolean {
        val normalName = pkg.length in 3..200 && pkg.matches(Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+"))
        return normalName && pkg != context.packageName && pkg !in excludedPackages && !pkg.startsWith("com.android.inputmethod")
    }

    companion object {
        private const val CHANNEL_ID = "noema_cua_stop"
        private const val NOTIFICATION_ID = 5416
        private val excludedPackages = setOf("android", "com.android.systemui", "com.android.settings",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.android.documentsui",
            "com.google.android.documentsui", "com.google.android.packageinstaller", "com.android.packageinstaller",
            "com.bitwarden.android", "com.agilebits.onepassword", "com.x8bit.bitwarden")
    }
}

internal data class InstalledTarget(
    val packageName: String, val uid: Int, val lastUpdateUtcMs: Long, val signers: Set<Signature>,
)

class CuaStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == CUA_STOP_ACTION) {
            intent.data?.lastPathSegment?.let { CuaRuntime.stopForNotification(it) }
        }
    }
}

internal const val CUA_STOP_ACTION = "dev.noema.cua.STOP"
internal const val CUA_APPROVAL_ACTION = "dev.noema.cua.APPROVAL"
