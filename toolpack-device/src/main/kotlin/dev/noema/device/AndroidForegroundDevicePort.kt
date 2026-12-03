package dev.noema.device

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.ToolEffectState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class VerifiedShareFile(val uri: Uri, val mime: String)

internal sealed interface ForegroundDeviceResult<out T> {
    data class Ready<T>(val value: T, val effect: ToolEffectState) : ForegroundDeviceResult<T>
    data class Failed(val code: SkillFailureCode, val message: String, val effect: ToolEffectState) : ForegroundDeviceResult<Nothing>
}

/** This adapter only acts in the app's current focused, unlocked Activity. */
class AndroidForegroundDevicePort(private val context: android.content.Context, private val visibleActivity: () -> Activity?) {
    private val labelContext get() = visibleActivity() ?: context

    private var ownClipToken: String? = null
    private var ownClipText: String? = null

    internal suspend fun readClipboard(): ForegroundDeviceResult<String> = inForeground { activity ->
        val manager = activity.getSystemService(ClipboardManager::class.java) ?: return@inForeground unavailable()
        val description = manager.primaryClipDescription ?: return@inForeground emptyClipboard()
        if (!plainDescription(description)) return@inForeground unsuitableClipboard()
        val clip = manager.primaryClip ?: return@inForeground emptyClipboard()
        if (!plainDescription(clip.description) || clip.itemCount != 1) return@inForeground unsuitableClipboard()
        val item = clip.getItemAt(0)
        if (item.uri != null || item.intent != null) return@inForeground unsuitableClipboard()
        val html = item.htmlText
        val text = if (html != null) {
            if (html.length > MAX_CLIP_BYTES || html.encodeToByteArray().size > MAX_CLIP_BYTES) return@inForeground unsuitableClipboard()
            android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_COMPACT).toString()
        } else item.text?.toString() ?: return@inForeground unsuitableClipboard()
        if (clip.description.extras?.getBoolean(SENSITIVE_CLIP, false) == true && text != ownClipText) return@inForeground unsuitableClipboard()
        if (!validUserText(text)) {
            return@inForeground ForegroundDeviceResult.Failed(
                SkillFailureCode.LimitExceeded, labelContext.getString(R.string.device_clip_limit), ToolEffectState.NotDispatched,
            )
        }
        ForegroundDeviceResult.Ready(text, ToolEffectState.Verified)
    }

    internal suspend fun writeClipboard(text: String): ForegroundDeviceResult<Unit> = inForeground { activity ->
        if (!validUserText(text)) return@inForeground invalidText()
        val manager = activity.getSystemService(ClipboardManager::class.java) ?: return@inForeground unavailable()
        val token = java.util.UUID.randomUUID().toString()
        val clip = ClipData.newPlainText("Noema", text).apply {
            description.extras = PersistableBundle().apply { putBoolean(SENSITIVE_CLIP, true); putString(OWN_CLIP, token) }
        }
        try {
            manager.setPrimaryClip(clip)
            ownClipToken = token
            ownClipText = text
            if (trustedActivity() !== activity) return@inForeground unknown()
            val actual = manager.primaryClip ?: return@inForeground unknown()
            if (actual.itemCount != 1 || actual.getItemAt(0).text?.toString() != text ||
                actual.description.label?.toString() != "Noema"
            ) return@inForeground unknown()
            ForegroundDeviceResult.Ready(Unit, ToolEffectState.Verified)
        } catch (_: RuntimeException) {
            unknown()
        }
    }

    internal suspend fun shareText(text: String): ForegroundDeviceResult<Unit> = inForeground { activity ->
        if (!validUserText(text)) return@inForeground invalidText()
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        launchChooser(activity, intent)
    }

    internal suspend fun shareFile(file: VerifiedShareFile): ForegroundDeviceResult<Unit> = inForeground { activity ->
        if (file.uri.scheme != "content" || file.uri.authority != "${activity.packageName}.files" ||
            !file.mime.matches(mimeType)
        ) return@inForeground ForegroundDeviceResult.Failed(
            SkillFailureCode.InvalidArguments, labelContext.getString(R.string.device_share_unverified), ToolEffectState.NotDispatched,
        )
        val intent = Intent(Intent.ACTION_SEND).setType(file.mime)
            .putExtra(Intent.EXTRA_STREAM, file.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("Noema", file.uri) }
        launchChooser(activity, intent)
    }

    internal suspend fun searchContacts(args: ContactQueryArgs): ForegroundDeviceResult<String> {
        val activity = withContext(Dispatchers.Main.immediate) { trustedActivity() } ?: return unavailable()
        if (activity.checkSelfPermission(android.Manifest.permission.READ_CONTACTS) != android.content.pm.PackageManager.PERMISSION_GRANTED ||
            args.query.isBlank() || args.query.length > 80 || args.offset !in 0..1_000_000) return unavailable()
        val result = withContext(Dispatchers.IO) {
            val phone = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI
            val uri = Uri.withAppendedPath(phone, Uri.encode(args.query))
            val name = android.provider.ContactsContract.Contacts.DISPLAY_NAME
            val number = android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
            val id = android.provider.ContactsContract.Data._ID
            try {
                activity.contentResolver.query(uri, arrayOf(name, number), null, null, "$name ASC,$id ASC")?.use { rows ->
                    val hits = kotlinx.serialization.json.buildJsonArray {
                        var emitted = 0
                        if (args.offset < rows.count && rows.moveToPosition(args.offset)) {
                            do {
                                add(kotlinx.serialization.json.buildJsonObject {
                                    put("name", kotlinx.serialization.json.JsonPrimitive(rows.getString(0).orEmpty().take(60)))
                                    put("number", kotlinx.serialization.json.JsonPrimitive(rows.getString(1).orEmpty().take(40)))
                                })
                                emitted++
                            } while (emitted < 10 && rows.moveToNext())
                        }
                    }
                    kotlinx.serialization.json.buildJsonObject {
                        put("entries", hits)
                        if (args.offset + hits.size < rows.count) put("nextOffset", kotlinx.serialization.json.JsonPrimitive(args.offset + hits.size))
                    }.toString()
                }
            } catch (_: RuntimeException) { null }
        }
        return withContext(Dispatchers.Main.immediate) {
            if (result == null || trustedActivity() !== activity) unavailable() else ForegroundDeviceResult.Ready(result, ToolEffectState.Verified)
        }
    }

    internal suspend fun dialDraft(number: String) = inForeground { activity ->
        if (!number.matches(phoneNumber)) return@inForeground invalidText()
        handoff(activity, Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))
    }

    internal suspend fun composeSms(args: SmsDraftArgs) = inForeground { activity ->
        if (!args.number.matches(phoneNumber) || !validUserText(args.text)) return@inForeground invalidText()
        handoff(activity, Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", args.number, null)).putExtra("sms_body", args.text))
    }

    internal suspend fun composeEmail(args: EmailDraftArgs) = inForeground { activity ->
        if (!android.util.Patterns.EMAIL_ADDRESS.matcher(args.address).matches() || args.subject.any(Char::isISOControl) ||
            !validUserText(args.text)) return@inForeground invalidText()
        val uri = Uri.parse("mailto:" + Uri.encode(args.address, "@") + "?subject=" + Uri.encode(args.subject) + "&body=" + Uri.encode(args.text))
        handoff(activity, Intent(Intent.ACTION_SENDTO, uri))
    }

    internal suspend fun openTimer(args: TimerArgs) = inForeground { activity ->
        if (args.seconds !in 1..86400 || args.label.any(Char::isISOControl)) return@inForeground invalidText()
        handoff(activity, Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
            .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, args.seconds)
            .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, args.label)
            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false))
    }

    internal suspend fun openUrl(url: String) = inForeground { activity ->
        val uri = runCatching { java.net.URI(url) }.getOrNull()
        if (uri == null || uri.scheme != "https" || uri.host.isNullOrEmpty() || uri.userInfo != null) return@inForeground invalidText()
        handoff(activity, Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE))
    }

    internal suspend fun systemStatus() = inForeground { activity ->
        val battery = activity.getSystemService(android.os.BatteryManager::class.java)
        val power = activity.getSystemService(android.os.PowerManager::class.java)
        val level = battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val unknown = activity.getString(R.string.device_unknown)
        val saver = when (power?.isPowerSaveMode) {
            true -> activity.getString(R.string.device_on)
            false -> activity.getString(R.string.device_off)
            null -> unknown
        }
        ForegroundDeviceResult.Ready(activity.getString(R.string.device_status, android.os.Build.VERSION.SDK_INT,
            level?.let { "$it%" } ?: unknown, saver),
            ToolEffectState.Verified)
    }

    private fun handoff(activity: Activity, intent: Intent): ForegroundDeviceResult<Unit> = try {
        activity.startActivity(intent)
        ForegroundDeviceResult.Ready(Unit, ToolEffectState.HandedToUser)
    } catch (_: ActivityNotFoundException) {
        unavailable()
    } catch (_: SecurityException) {
        unavailable()
    }

    private fun launchChooser(activity: Activity, intent: Intent): ForegroundDeviceResult<Unit> = try {
        activity.startActivity(Intent.createChooser(intent, labelContext.getString(R.string.device_share)))
        ForegroundDeviceResult.Ready(Unit, ToolEffectState.HandedToUser)
    } catch (_: ActivityNotFoundException) {
        unavailable()
    } catch (_: SecurityException) {
        unavailable()
    }

    private fun trustedActivity(): Activity? {
        val activity = visibleActivity() ?: return null
        val locked = activity.getSystemService(KeyguardManager::class.java)?.isDeviceLocked ?: true
        return activity.takeIf { it.hasWindowFocus() && !it.isFinishing && !it.isDestroyed && !locked }
    }

    private suspend fun <T> inForeground(block: (Activity) -> ForegroundDeviceResult<T>): ForegroundDeviceResult<T> =
        withContext(Dispatchers.Main.immediate) {
            val activity = trustedActivity() ?: return@withContext ForegroundDeviceResult.Failed(
                SkillFailureCode.Unavailable, labelContext.getString(R.string.device_foreground), ToolEffectState.NotDispatched,
            )
            try {
                block(activity)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                unavailable()
            }
        }

    private fun emptyClipboard() = ForegroundDeviceResult.Failed(
        SkillFailureCode.Unavailable, labelContext.getString(R.string.device_clip_empty), ToolEffectState.NotDispatched,
    )

    private fun unsuitableClipboard() = ForegroundDeviceResult.Failed(
        SkillFailureCode.Denied, labelContext.getString(R.string.device_clip_type), ToolEffectState.NotDispatched,
    )

    private fun unavailable() = ForegroundDeviceResult.Failed(
        SkillFailureCode.Unavailable, labelContext.getString(R.string.device_unavailable), ToolEffectState.NotDispatched,
    )

    private fun invalidText() = ForegroundDeviceResult.Failed(
        SkillFailureCode.InvalidArguments, labelContext.getString(R.string.device_invalid), ToolEffectState.NotDispatched,
    )

    private fun unknown() = ForegroundDeviceResult.Failed(
        SkillFailureCode.EffectUnknown, labelContext.getString(R.string.device_clip_unknown), ToolEffectState.EffectUnknown,
    )

    private fun plainDescription(value: ClipDescription): Boolean =
        value.mimeTypeCount in 1..2 && (0 until value.mimeTypeCount).all {
            value.getMimeType(it) in setOf(ClipDescription.MIMETYPE_TEXT_PLAIN, ClipDescription.MIMETYPE_TEXT_HTML)
        } && (value.extras?.getBoolean(SENSITIVE_CLIP, false) != true ||
            ownClipToken != null && value.extras?.getString(OWN_CLIP) == ownClipToken)

    private companion object {
        const val OWN_CLIP = "dev.noema.clip.token"
        const val SENSITIVE_CLIP = "android.content.extra.IS_SENSITIVE"
        val phoneNumber = Regex("""[+]?[0-9][0-9 ()-]{0,30}[0-9]|[0-9]""")
        val mimeType = Regex("[a-zA-Z0-9!#&^_.+-]{1,65}/[a-zA-Z0-9!#&^_.+-]{1,128}")
    }
}

internal const val MAX_CLIP_BYTES = 64 * 1024

internal fun validUserText(text: String): Boolean = text.isNotBlank() && text.length <= MAX_CLIP_BYTES &&
    text.none { it.isISOControl() && it !in "\r\n\t" } && text.encodeToByteArray().size <= MAX_CLIP_BYTES
