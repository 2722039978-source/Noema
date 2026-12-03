package dev.noema.app

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSpacing
import dev.noema.storage.CredentialStatus
import dev.noema.storage.CredentialWrite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LinuxSshCredentialEditor(app: NoemaApplication, profile: LinuxSshProfile, onChange: () -> Unit) =
    key(profile.binding, profile.user) {
    val ui = androidx.compose.ui.platform.LocalResources.current
        val store = app.credentials
        val binding = profile.binding
        val scope = rememberCoroutineScope()
        var status by remember { mutableStateOf<CredentialStatus?>(null) }
        var dialog by remember { mutableStateOf<CredentialDialog?>(null) }
        var selectedKey by remember { mutableStateOf<Uri?>(null) }
        var secret by remember { mutableStateOf<ByteArray?>(null) }
        var field by remember { mutableStateOf(TextFieldState()) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }

        fun clear() {
            dialog.cancel(store)
            dialog = null
            selectedKey = null
            field.edit { replace(0, length, "") }
            field = TextFieldState()
            secret?.fill(0)
            secret = null
        }
        DisposableEffect(Unit) { onDispose { clear() } }
        LaunchedEffect(Unit) { status = store.status(binding) }

        suspend fun handle(result: CredentialWrite) {
            when (result) {
                is CredentialWrite.Stored -> {
                    clear()
                    status = CredentialStatus.Available(result.choice)
                    onChange()
                }
                is CredentialWrite.NeedsChoice -> {
                    if (secret != null) dialog = CredentialDialog.Choose(result.offer)
                    else store.cancel(result.offer)
                }
                is CredentialWrite.Failed -> {
                    clear()
                    error = if (result.reason == dev.noema.storage.CredentialWriteFailure.InvalidKey) ui.getString(R.string.full_ssh_credential_is_empty_or_too_long)
                        else result.reason.label(app.inAppLocale())
                    status = store.status(binding)
                }
            }
        }
        fun write(operation: suspend (ByteArray) -> CredentialWrite) {
            if (busy) return
            val bytes = secret ?: return
            busy = true
            scope.launch {
                try {
                    handle(operation(bytes))
                } finally {
                    busy = false
                }
            }
        }
        fun submit(memory: Boolean) {
            if (busy) return
            val typed = field.text.toString().encodeToByteArray()
            field.edit { replace(0, length, "") }
            val uri = selectedKey
            busy = true
            scope.launch {
                try {
                    val bytes = if (uri == null) encodeLinuxSshSecret(false, typed) else withContext(Dispatchers.IO) {
                        val raw = app.contentResolver.openInputStream(uri)?.use { it.readLinuxBytes(10 * 1024) }
                            ?: error(ui.getString(R.string.full_could_not_read_private_key))
                        try { encodeLinuxSshSecret(true, raw, typed) } finally { raw.fill(0) }
                    }
                    if (dialog != CredentialDialog.Entry) {
                        bytes.fill(0)
                        return@launch
                    }
                    secret = bytes
                    handle(if (memory) store.storeMemoryOnly(binding, bytes) else store.storeHardware(binding, bytes))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    clear()
                    error = ui.getString(R.string.full_could_not_read_or_save_ssh_credential)
                } finally {
                    typed.fill(0)
                    busy = false
                }
            }
        }
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                clear()
                error = null
                selectedKey = uri
                dialog = CredentialDialog.Entry
            }
        }
        CredentialStatusPill(status)
        Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            TextButton(enabled = !busy, onClick = {
                clear()
                error = null
                dialog = CredentialDialog.Entry
            }) { Text(ui.getString(R.string.full_enter_password)) }
            TextButton(enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) { Text(ui.getString(R.string.full_import_private_key)) }
        }
        error?.let { Text(it, color = NoemaColors.Danger) }

        if (dialog == CredentialDialog.Entry) {
            val importing = selectedKey != null
            TrustedAlertDialog(challenge = selectedKey ?: binding, onInvalidated = ::clear, dismissEnabled = !busy,
                retainOnBackground = true,
                title = { Text(if (importing) ui.getString(R.string.full_save_ssh_private_key) else ui.getString(R.string.full_save_ssh_password)) },
                text = { trusted ->
                    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        Text(binding.origin)
                        SecureCredentialField(field, !busy, if (importing) ui.getString(R.string.full_private_key_passphrase_optional) else ui.getString(R.string.full_ssh_password))
                        TextButton(enabled = !busy && (importing || field.text.isNotEmpty()),
                            onClick = { trusted.approve { submit(memory = true) } }) { Text(ui.getString(R.string.full_keep_in_memory_only)) }
                    }
                },
                confirmButton = { trusted ->
                    TextButton(enabled = !busy && (importing || field.text.isNotEmpty()),
                        onClick = { trusted.approve { submit(memory = false) } }) { Text(ui.getString(R.string.full_save)) }
                },
                dismissButton = { trusted -> TextButton(enabled = !busy, onClick = trusted::invalidate) { Text(ui.getString(R.string.full_cancel)) } })
        }
        CredentialFallbackDialogs(dialog, store, busy, onCancel = ::clear, onChooseDebug = { approval ->
            if (approval == null) {
                clear()
                error = ui.getString(R.string.full_confirmation_expired_enter_the_credential_again)
            } else dialog = CredentialDialog.Debug(approval)
        }, onWrite = ::write, secretLabel = ui.getString(R.string.full_ssh_credentials))
    }
