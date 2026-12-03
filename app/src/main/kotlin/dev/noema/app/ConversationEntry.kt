package dev.noema.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Process
import androidx.core.content.IntentCompat
import dev.noema.storage.MaxTurnImages
import java.util.UUID
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel

internal class ConversationIntake : ViewModel() {
    var pending by mutableStateOf<ConversationEntry?>(null)
        private set
    fun receive(entry: ConversationEntry) { pending = entry }
    fun consume(id: String) { if (pending?.id == id) pending = null }
}

internal enum class EntryAction { Draft, New, Private, Photo, Voice }

internal data class ConversationEntry(
    val action: EntryAction,
    val text: String = "",
    val uris: List<Uri> = emptyList(),
    val id: String = UUID.randomUUID().toString(),
)

/** External intents can fill an ordinary draft. URI contents require an explicit read grant. */
internal fun readConversationEntry(context: Context, intent: Intent): ConversationEntry? {
    val action = when (intent.action) {
        "dev.noema.app.shortcut.new" -> EntryAction.New
        "dev.noema.app.shortcut.private" -> EntryAction.Private
        "dev.noema.app.shortcut.photo" -> EntryAction.Photo
        "dev.noema.app.shortcut.voice" -> EntryAction.Voice
        Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_SEND, Intent.ACTION_PROCESS_TEXT -> EntryAction.Draft
        else -> return null
    }
    if (action != EntryAction.Draft) return ConversationEntry(action)
    val selected = intent.action == Intent.ACTION_PROCESS_TEXT
    var plain = intent.getCharSequenceExtra(if (selected) Intent.EXTRA_PROCESS_TEXT else Intent.EXTRA_TEXT)
        ?.toString().orEmpty()
    require(plain.length <= ConversationRuntime.MaxInputChars)
    val uris = linkedSetOf<Uri>()
    fun accept(uri: Uri?) {
        if (uri == null) return
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank() && uri.userInfo == null)
        require(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        val authority = requireNotNull(uri.authority)
        require(!authority.equals(context.packageName, ignoreCase = true) && !authority.startsWith(context.packageName + ".", ignoreCase = true))
        require(context.packageManager.resolveContentProvider(authority, 0)?.applicationInfo?.uid != Process.myUid())
        require(context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
        uris.add(uri)
        require(uris.size <= MaxTurnImages)
    }
    if (!selected) {
        when (intent.action) {
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { values ->
                require(values.size <= MaxTurnImages)
                values.forEach(::accept)
            }
            Intent.ACTION_SEND -> accept(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        }
        val clips = intent.clipData
        if (clips != null) {
            require(clips.itemCount <= MaxTurnImages)
            val clipText = mutableListOf<String>()
            for (i in 0 until clips.itemCount) {
                val item = clips.getItemAt(i)
                require(item.intent == null)
                accept(item.uri)
                if (plain.isBlank()) item.text?.let { value ->
                    require(value.length <= ConversationRuntime.MaxInputChars)
                    clipText += value.toString()
                }
            }
            if (plain.isBlank()) plain = clipText.joinToString("\n")
            require(plain.length <= ConversationRuntime.MaxInputChars)
        }
    }
    require(plain.isNotBlank() || uris.isNotEmpty())
    return ConversationEntry(action, plain, uris.toList())
}

internal fun Context.installVoicePhotoShortcuts() {
    val manager = getSystemService(ShortcutManager::class.java) ?: return
    val choices = listOf("photo" to R.string.sys_photo, "voice" to R.string.sys_voice)
    val slots = (manager.maxShortcutCountPerActivity - manager.manifestShortcuts.size).coerceAtLeast(0)
    val desired = choices.take(slots).map { (id, title) ->
        ShortcutInfo.Builder(this, id).setShortLabel(getString(title))
            .setIcon(Icon.createWithResource(this, R.drawable.ic_noema_foreground))
            .setIntent(Intent(this, MainActivity::class.java).setAction("dev.noema.app.shortcut.$id")).build()
    }
    if (manager.dynamicShortcuts.associate { it.id to it.shortLabel.toString() } !=
        desired.associate { it.id to it.shortLabel.toString() }) manager.dynamicShortcuts = desired
}
