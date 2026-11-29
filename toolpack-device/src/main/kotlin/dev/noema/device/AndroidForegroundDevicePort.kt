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
class AndroidForegroundDevicePort(private val visibleActivity: () -> Activity?) {
    internal suspend fun readClipboard(): ForegroundDeviceResult<String> = inForeground { activity ->
        val manager = activity.getSystemService(ClipboardManager::class.java) ?: return@inForeground unavailable()
        val description = manager.primaryClipDescription ?: return@inForeground emptyClipboard()
        if (!plainDescription(description)) return@inForeground unsuitableClipboard()
        val clip = manager.primaryClip ?: return@inForeground emptyClipboard()
        if (!plainDescription(clip.description) || clip.itemCount != 1) return@inForeground unsuitableClipboard()
        val item = clip.getItemAt(0)
        val text = item.text ?: return@inForeground unsuitableClipboard()
        if (item.uri != null || item.intent != null || item.htmlText != null || text !is String) return@inForeground unsuitableClipboard()
        if (!validUserText(text) || text.encodeToByteArray().size > 1_800) {
            return@inForeground ForegroundDeviceResult.Failed(
                SkillFailureCode.LimitExceeded, "剪贴板文本超出一次读取的内容限额", ToolEffectState.NotDispatched,
            )
        }
        ForegroundDeviceResult.Ready(text, ToolEffectState.Verified)
    }

    internal suspend fun writeClipboard(text: String): ForegroundDeviceResult<Unit> = inForeground { activity ->
        if (!validUserText(text)) return@inForeground invalidText()
        val manager = activity.getSystemService(ClipboardManager::class.java) ?: return@inForeground unavailable()
        val clip = ClipData.newPlainText("Noema", text).apply {
            description.extras = PersistableBundle().apply { putBoolean(SENSITIVE_CLIP, true) }
        }
        try {
            manager.setPrimaryClip(clip)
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
            SkillFailureCode.InvalidArguments, "共享文件未绑定到应用已核验的只读交付入口", ToolEffectState.NotDispatched,
        )
        val intent = Intent(Intent.ACTION_SEND).setType(file.mime)
            .putExtra(Intent.EXTRA_STREAM, file.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .apply { clipData = ClipData.newRawUri("Noema", file.uri) }
        launchChooser(activity, intent)
    }

    private fun launchChooser(activity: Activity, intent: Intent): ForegroundDeviceResult<Unit> = try {
        activity.startActivity(Intent.createChooser(intent, "分享"))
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
                SkillFailureCode.Unavailable, "请保持 Noema 在解锁的前台窗口", ToolEffectState.NotDispatched,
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
        SkillFailureCode.Unavailable, "剪贴板中没有文本", ToolEffectState.NotDispatched,
    )

    private fun unsuitableClipboard() = ForegroundDeviceResult.Failed(
        SkillFailureCode.Denied, "剪贴板当前内容不是可授权读取的单条普通文本", ToolEffectState.NotDispatched,
    )

    private fun unavailable() = ForegroundDeviceResult.Failed(
        SkillFailureCode.Unavailable, "系统操作当前不可用", ToolEffectState.NotDispatched,
    )

    private fun invalidText() = ForegroundDeviceResult.Failed(
        SkillFailureCode.InvalidArguments, "文本为空、过长或含不可用字符", ToolEffectState.NotDispatched,
    )

    private fun unknown() = ForegroundDeviceResult.Failed(
        SkillFailureCode.EffectUnknown, "剪贴板结果无法核验", ToolEffectState.EffectUnknown,
    )

    private fun plainDescription(value: ClipDescription): Boolean =
        value.mimeTypeCount == 1 && value.getMimeType(0) == ClipDescription.MIMETYPE_TEXT_PLAIN &&
            value.extras?.getBoolean(SENSITIVE_CLIP, false) != true

    private companion object {
        const val SENSITIVE_CLIP = "android.content.extra.IS_SENSITIVE"
        val mimeType = Regex("[a-zA-Z0-9!#&^_.+-]{1,65}/[a-zA-Z0-9!#&^_.+-]{1,128}")
    }
}

internal fun validUserText(text: String): Boolean = text.isNotBlank() && text.length <= 16_384 &&
    text.none { it.isISOControl() && it !in "\r\n\t" } && text.encodeToByteArray().size <= 16_384
