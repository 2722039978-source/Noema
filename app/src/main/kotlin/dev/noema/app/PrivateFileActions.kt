package dev.noema.app

import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.skills.SkillUiPayload
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest

@Composable
internal fun PrivateFileActions(app: NoemaApplication, file: SkillUiPayload.DeliverableFile, back: () -> Unit, feedback: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var confirm by remember(file.artifactId) { mutableStateOf(false) }
    var busy by remember(file.artifactId) { mutableStateOf(false) }
    fun perform(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action() }
            catch (c: CancellationException) { throw c }
            catch (_: Exception) { feedback(context.getString(R.string.action_failed)) }
            finally { busy = false }
        }
    }
    suspend fun copy(destination: Uri) = withContext(Dispatchers.IO) {
        val record = requireNotNull(app.artifacts.open(file.artifactId))
        require(record.entry.sha256 == file.sha256)
        val resolver = context.contentResolver
        // Documents providers may return an existing object even for ACTION_CREATE_DOCUMENT.
        requireNotNull(resolver.openInputStream(destination)).use { check(it.read() == -1) }
        requireNotNull(resolver.openOutputStream(destination, "wt")).use { it.write(record.bytes) }
        val digest = MessageDigest.getInstance("SHA-256")
        requireNotNull(resolver.openInputStream(destination)).use { input ->
            val buffer = ByteArray(8192)
            var count = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                require(count <= file.byteCount)
                digest.update(buffer, 0, n)
            }
            require(count == file.byteCount)
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == file.sha256)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(file.mime)) { uri ->
        if (uri != null) perform { copy(uri); feedback(context.getString(R.string.saved)) }
    }
    NoemaAction(stringResource(R.string.share), { perform {
        val (f, mime) = requireNotNull(app.artifacts.exportVerified(file.artifactId))
        val uri = context.verifiedFileUri(f)
        val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = ClipData.newRawUri("Noema", uri) }
        context.startActivity(Intent.createChooser(send, context.getString(R.string.share)))
    } }, enabled = !busy)
    NoemaAction(stringResource(R.string.downloads), {
        if (Build.VERSION.SDK_INT < 29) picker.launch(file.displayName) else perform {
            withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.displayName)
                    put(MediaStore.Downloads.MIME_TYPE, file.mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = requireNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values))
                var published = false
                try {
                    copy(uri)
                    check(resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null) == 1)
                    published = true
                } finally { if (!published) resolver.delete(uri, null, null) }
            }
            feedback(context.getString(R.string.saved))
        }
    }, enabled = !busy)
    NoemaAction(stringResource(R.string.remove_file), { confirm = true }, NoemaActionVariant.Danger, enabled = !busy)
    if (confirm) TrustedAlertDialog(file.artifactId to file.sha256, onInvalidated = { confirm = false },
        title = { Text(stringResource(R.string.remove_file)) }, text = { Text(file.displayName) },
        confirmButton = { ticket -> NoemaAction(stringResource(R.string.remove_file), { ticket.approve {
            confirm = false
            perform { check(app.artifacts.deletePrivateFile(file.artifactId, file.sha256)); back() }
        } }, NoemaActionVariant.Danger) }, dismissButton = { ticket -> NoemaAction(stringResource(R.string.cancel_action), ticket::invalidate) })
}
