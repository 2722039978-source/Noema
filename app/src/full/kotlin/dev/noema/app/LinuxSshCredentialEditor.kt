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
import androidx.lifecycle.compose.LifecycleResumeEffect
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
        LifecycleResumeEffect(binding) { onPauseOrDispose { clear() } }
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
                    error = if (result.reason == dev.noema.storage.CredentialWriteFailure.InvalidKey) "SSH 凭据为空或过长"
                        else result.reason.label()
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
                            ?: error("无法读取私钥")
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
                    error = "无法读取或保存 SSH 凭据"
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
            }) { Text("录入密码") }
            TextButton(enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) { Text("导入私钥") }
        }
        error?.let { Text(it, color = NoemaColors.Danger) }

        if (dialog == CredentialDialog.Entry) {
            val importing = selectedKey != null
            TrustedAlertDialog(challenge = selectedKey ?: binding, onInvalidated = ::clear, dismissEnabled = !busy,
                title = { Text(if (importing) "保存 SSH 私钥" else "保存 SSH 密码") },
                text = { trusted ->
                    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        Text(binding.origin)
                        SecureCredentialField(field, !busy, if (importing) "私钥口令（可留空）" else "SSH 密码")
                        TextButton(enabled = !busy && (importing || field.text.isNotEmpty()),
                            onClick = { trusted.approve { submit(memory = true) } }) { Text("仅在内存使用") }
                    }
                },
                confirmButton = { trusted ->
                    TextButton(enabled = !busy && (importing || field.text.isNotEmpty()),
                        onClick = { trusted.approve { submit(memory = false) } }) { Text("保存") }
                },
                dismissButton = { trusted -> TextButton(enabled = !busy, onClick = trusted::invalidate) { Text("取消") } })
        }
        CredentialFallbackDialogs(dialog, store, busy, onCancel = ::clear, onChooseDebug = { approval ->
            if (approval == null) {
                clear()
                error = "确认已过期，请重新录入凭据"
            } else dialog = CredentialDialog.Debug(approval)
        }, onWrite = ::write, secretLabel = "SSH 凭据")
    }
