package dev.noema.cua

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings
import java.util.Locale
import java.security.MessageDigest

internal class CuaPlatform(val context: Context, private val icon: Int,
    private val localizedResources: (Context) -> android.content.res.Resources) {
    val ui get() = localizedResources(context)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val launcherApps = context.getSystemService(LauncherApps::class.java)

    init {
        notifications?.createNotificationChannel(NotificationChannel(CHANNEL_ID, ui.getString(R.string.cua_notice_channel),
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

    fun showStop(sessionId: String): Boolean {
        val manager = notifications ?: return false
        if (!notificationsAvailable()) return false
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) return false
        val action = Notification.Action.Builder(null, ui.getString(R.string.cua_overlay_stop), CuaRuntime.stopPendingIntent(context, sessionId)).build()
        val notice = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(ui.getString(R.string.cua_notice_title))
            .setContentText(ui.getString(R.string.cua_notice_body))
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(action)
            .build()
        return runCatching { manager.notify(NOTIFICATION_ID, notice) }.isSuccess
    }

    fun dismiss() { notifications?.cancel(NOTIFICATION_ID) }

    fun targets(packageName: String?): List<CuaEligibleTarget> = ownerCandidates(packageName).map { candidate ->
        val name = candidate.application.packageName
        val label = runCatching { candidate.label().toString() }.getOrDefault(name)
        CuaEligibleTarget(name, label.filterNot(Char::isISOControl).take(60).ifBlank { name })
    }.sortedBy(CuaEligibleTarget::label)

    @Suppress("DEPRECATION") // The integer-flags overload is used before API 33.
    fun launchIntent(target: InstalledTarget): Intent? = runCatching {
        val manager = context.packageManager
        val component = packageManagerCandidates(target.packageName, Process.myUserHandle()).firstOrNull()?.component ?: return null
        if (component.packageName != target.packageName) return null
        val info = if (Build.VERSION.SDK_INT >= 33) manager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
            else manager.getActivityInfo(component, 0)
        if (!info.enabled || !info.exported || info.applicationInfo.uid != target.uid) return null
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    }.getOrNull()

    @Suppress("DEPRECATION") // API 26–27 can only query GET_SIGNATURES, and API 28–32 use int flags.
    fun targetIdentity(packageName: String): InstalledTarget? = runCatching {
        if (!eligibleName(context, packageName)) return null
        val app = ownerCandidates(packageName, requireProfileCheck = true).singleOrNull()?.application ?: return null
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags.toLong()))
        } else context.packageManager.getPackageInfo(packageName, flags)
        if (info.applicationInfo?.uid != app.uid) return null
        val signers = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        if (signers.isNullOrEmpty()) return null
        InstalledTarget(packageName, app.uid, info.lastUpdateTime, signers.toSet())
    }.getOrNull()

    private data class LauncherCandidate(
        val application: ApplicationInfo, val component: ComponentName, val label: () -> CharSequence,
    )

    /** Explicit user handoff only. These IDs never enter the model tool registry or a CUA authorization. */
    fun profileHandoffs(): List<ProfileHandoff> {
        val launcher = launcherApps ?: return emptyList()
        val mine = Process.myUserHandle()
        val profiles = runCatching { launcher.profiles }.getOrNull()?.takeIf { mine in it } ?: return emptyList()
        val visible = profiles.flatMap { user ->
            launcherActivities(null, user).mapNotNull { entry ->
                val app = entry.applicationInfo
                val pkg = entry.componentName.packageName
                if (entry.user != user || !eligibleApplication(app, user, pkg)) return@mapNotNull null
                val label = runCatching { context.packageManager.getUserBadgedLabel(entry.label, user).toString() }.getOrDefault(pkg)
                ProfileHandoff(entry.componentName, user, app.uid, entry.firstInstallTime, label.filterNot(Char::isISOControl).take(96))
            }
        }
        val shared = visible.groupBy { it.component.packageName }.filterValues { rows -> rows.distinctBy { it.user }.size > 1 }.keys
        return visible.filter { it.user != mine || it.component.packageName in shared }.distinctBy { it.component to it.user }
    }

    fun openProfileHandoff(target: ProfileHandoff): Boolean {
        val launcher = launcherApps ?: return false
        val allowed = runCatching { target.user in launcher.profiles }.getOrDefault(false)
        if (!allowed) return false
        val current = launcherActivities(target.component.packageName, target.user).singleOrNull { activity ->
            val app = activity.applicationInfo
            eligibleApplication(app, target.user, target.component.packageName) &&
                profileLaunchMatches(target.component.flattenToString(), activity.componentName.flattenToString(),
                    target.uid, app.uid, activity.user == target.user, target.firstInstallAt, activity.firstInstallTime)
        } ?: return false
        return runCatching {
            launcher.startMainActivity(current.componentName, current.user, null, null)
            true
        }.getOrDefault(false)
    }

    private fun ownerCandidates(
        packageName: String? = null,
        requireProfileCheck: Boolean = false,
    ): List<LauncherCandidate> {
        val owner = Process.myUserHandle()
        val launcher = launcherApps
        val declared = packageManagerCandidates(packageName, owner)
        val launchers = declared.mapTo(mutableSetOf()) { it.component }
        val primary = launcherActivities(packageName, owner).mapNotNull { activity ->
            val app = activity.applicationInfo
            if (activity.user == owner && app.packageName == activity.componentName.packageName &&
                eligibleApplication(app, owner, packageName) && activity.componentName in launchers
            ) LauncherCandidate(app, activity.componentName) { activity.label } else null
        }
        val profiles = runCatching { launcher?.profiles }.getOrNull()
            ?: context.getSystemService(UserManager::class.java)?.let { users ->
                runCatching { users.userProfiles }.getOrDefault(emptyList())
            }.orEmpty()
        if (requireProfileCheck && owner !in profiles) return emptyList()
        val otherProfiles = profiles.filter { it != owner }
        val otherLaunchers = otherProfiles.flatMap { profile ->
            launcherActivities(packageName, profile).filter { it.user == profile }.map { it.componentName.packageName }
        }.toSet()
        // Accessibility identifies a package, while matching apps across profiles can expose different content.
        return selectCuaTargets(primary, { declared },
            packageName = { it.application.packageName }) { name ->
            name in otherLaunchers || otherProfiles.any { profile ->
                if (launcher == null) requireProfileCheck
                else installedInProfile(launcher, name, profile, requireProfileCheck)
            }
        }
    }

    private fun launcherActivities(packageName: String?, user: UserHandle): List<LauncherActivityInfo> =
        runCatching { launcherApps?.getActivityList(packageName, user).orEmpty() }.getOrDefault(emptyList())

    @Suppress("DEPRECATION") // Android 26–32 require the int-flags overload.
    private fun packageManagerCandidates(packageName: String?, owner: UserHandle): List<LauncherCandidate> {
        val manager = context.packageManager
        val request = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName)
        val activities = runCatching {
            if (Build.VERSION.SDK_INT >= 33) manager.queryIntentActivities(request, PackageManager.ResolveInfoFlags.of(0))
            else manager.queryIntentActivities(request, 0)
        }.getOrDefault(emptyList())
        return activities.mapNotNull { result ->
            val activity = result.activityInfo ?: return@mapNotNull null
            val app = activity.applicationInfo ?: return@mapNotNull null
            if (activity.enabled && activity.exported && activity.packageName == app.packageName &&
                eligibleApplication(app, owner, packageName)
            ) LauncherCandidate(app, ComponentName(activity.packageName, activity.name)) { result.loadLabel(manager) } else null
        }
    }

    private fun installedInProfile(
        launcher: LauncherApps,
        packageName: String,
        user: UserHandle,
        requireProfileCheck: Boolean,
    ): Boolean = try {
        val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked(user) == true
        if (!unlocked) throw SecurityException("Profile unavailable")
        val app = launcher.getApplicationInfo(packageName, PackageManager.MATCH_DISABLED_COMPONENTS, user)
        app != null && app.packageName == packageName && app.flags and ApplicationInfo.FLAG_INSTALLED != 0 &&
            UserHandle.getUserHandleForUid(app.uid) == user
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: RuntimeException) {
        // A confirmed conflict hides the picker entry. An unverified identity cannot arm or continue a run.
        requireProfileCheck
    }

    private fun eligibleApplication(app: ApplicationInfo, owner: UserHandle, packageName: String?) =
        app.enabled && app.flags and ApplicationInfo.FLAG_INSTALLED != 0 &&
            (packageName == null || app.packageName == packageName) &&
            UserHandle.getUserHandleForUid(app.uid) == owner && eligibleName(context, app.packageName)

    private fun eligibleName(context: Context, pkg: String): Boolean = CuaTargetPackagePolicy.allows(context.packageName, pkg)

    companion object {
        private const val CHANNEL_ID = "noema_cua_stop"
        private const val NOTIFICATION_ID = 5416
    }
}

data class ProfileHandoff(val component: ComponentName, val user: UserHandle, val uid: Int, val firstInstallAt: Long, val label: String)

internal fun profileLaunchMatches(
    expectedComponent: String, foundComponent: String, expectedUid: Int, foundUid: Int, sameUser: Boolean,
    expectedInstall: Long, foundInstall: Long,
): Boolean = sameUser && expectedUid >= 0 && expectedUid == foundUid && expectedComponent == foundComponent &&
    expectedInstall > 0 && expectedInstall == foundInstall

internal object CuaTargetPackagePolicy {
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val launcherSegment = Regex("(?:^|\\.)launcher[0-9]*(?:\\.|$)")
    private val protectedSegment = Regex(
        "(?:^|\\.)(?:settings|systemui|permissioncontroller|packageinstaller|documentsui|devicepolicy|inputmethod|" +
            "credentialmanager|passwordmanager|passwordsafe|keepass|authenticator|bank|banking|[a-z0-9]+bank)(?:\\.|$)",
    )
    private val protectedPackages = setOf(
        "android", "com.android.keychain", "com.google.android.gms", "com.google.android.gsf",
        "com.bitwarden.android", "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.onepassword.android",
        "com.lastpass.lpandroid", "com.dashlane", "com.kunzisoft.keepass.free", "com.microsoft.aad.authenticator",
        "com.google.android.apps.authenticator2", "com.google.android.apps.walletnfcrel", "com.alipay.mobile.alipay",
        "com.eg.android.alipaygphone", "com.paypal.android.p2pmobile", "com.venmo", "com.squareup.cash",
        "com.revolut.revolut", "com.wise.android", "com.chase.sig.android", "com.infonow.bofa",
        "cmb.pb", "com.icbc", "com.chinamworld.main", "com.chinamworld.bocmbci", "com.ccb.longjilife",
        "com.bankcomm.bankcomm", "com.abchina.dnps", "cn.com.cmbc.newmbank", "com.cib.cibmb", "com.android.bankabc",
    )

    fun requiresManual(candidate: String): Boolean {
        val normalized = candidate.lowercase(Locale.ROOT)
        return normalized in protectedPackages || protectedSegment.containsMatchIn(normalized)
    }

    fun allows(host: String, candidate: String): Boolean = candidate != host && candidate.length in 3..200 &&
        packagePattern.matches(candidate) && !requiresManual(candidate) &&
        !launcherSegment.containsMatchIn(candidate.lowercase(Locale.ROOT))
}

internal fun <App> selectCuaTargets(
    launcher: List<App>,
    fallback: () -> List<App>,
    packageName: (App) -> String,
    isConflict: (String) -> Boolean,
): List<App> = launcher.ifEmpty(fallback).distinctBy(packageName).filterNot { isConflict(packageName(it)) }

internal fun <T : Any> pinCuaTargets(primary: String, selected: Set<String>, identity: (String) -> T?): Map<String, T>? {
    if (primary !in selected || selected.size !in 1..5) return null
    return selected.associateWith { identity(it) ?: return null }
}

internal data class InstalledTarget(
    val packageName: String, val uid: Int, val lastUpdateUtcMs: Long, val signers: Set<Signature>,
) {
    val signerSetSha256: String by lazy { cuaSignerSetSha256(signers.map(Signature::toByteArray)) }
}

/** Canonical current APK signer set, independent of query order or APK update time. */
internal fun cuaSignerSetSha256(certificates: Collection<ByteArray>): String {
    require(certificates.isNotEmpty())
    val digest = MessageDigest.getInstance("SHA-256")
    fun hash(bytes: ByteArray) = digest.digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }
    val fingerprints = certificates.map(::hash).toSortedSet()
    return hash(fingerprints.joinToString("\n").encodeToByteArray())
}

class CuaStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == CUA_STOP_ACTION) {
            intent.data?.lastPathSegment?.let { CuaRuntime.stopForNotification(it) }
        }
    }
}

internal const val CUA_STOP_ACTION = "dev.noema.cua.STOP"
