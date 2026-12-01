package dev.noema.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedSecureTextField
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.CredentialBinding
import dev.noema.storage.CredentialDebugConfirmation
import dev.noema.storage.CredentialFallbackOffer
import dev.noema.storage.CredentialStatus
import dev.noema.storage.CredentialWrite
import dev.noema.storage.CredentialWriteFailure
import dev.noema.storage.HardwareSecurity
import dev.noema.storage.KeyStorageChoice
import kotlinx.coroutines.launch

@Composable
internal fun CredentialEditor(
    binding: CredentialBinding,
    store: AndroidCredentialStore,
    modifier: Modifier = Modifier,
    onCredentialChanged: () -> Unit = {},
) = key(binding, store) {
    CredentialEditorContent(binding, store, onCredentialChanged, modifier)
}

internal sealed interface CredentialDialog {
    data object Entry : CredentialDialog
    data class Choose(val offer: CredentialFallbackOffer) : CredentialDialog
    data class Debug(val approval: CredentialDebugConfirmation) : CredentialDialog
}

@Composable
private fun CredentialEditorContent(
    binding: CredentialBinding,
    store: AndroidCredentialStore,
    onCredentialChanged: () -> Unit,
    modifier: Modifier,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val callback by rememberUpdatedState(onCredentialChanged)
    var field by remember { mutableStateOf(TextFieldState()) }
    var dialog by remember { mutableStateOf<CredentialDialog?>(null) }
    var pendingSecret by remember { mutableStateOf<ByteArray?>(null) }
    var status by remember { mutableStateOf<CredentialStatus?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { status = store.status(binding) }

    fun clearDialog() {
        dialog.cancel(store)
        field.edit { replace(0, length, "") }
        field = TextFieldState()
        pendingSecret?.fill(0)
        pendingSecret = null
        dialog = null
    }
    DisposableEffect(Unit) {
        onDispose { clearDialog() }
    }
    LifecycleResumeEffect(binding) { onPauseOrDispose { clearDialog() } }

    fun storeSecret(write: suspend (ByteArray) -> CredentialWrite) {
        val secret = pendingSecret ?: return
        saving = true
        scope.launch {
            try {
                when (val result = write(secret)) {
                    is CredentialWrite.Stored -> {
                        status = CredentialStatus.Available(result.choice)
                        clearDialog()
                        callback()
                    }
                    is CredentialWrite.NeedsChoice -> {
                        if (lifecycle.currentState == Lifecycle.State.RESUMED && pendingSecret === secret) {
                            dialog = CredentialDialog.Choose(result.offer)
                        } else {
                            store.cancel(result.offer)
                            clearDialog()
                        }
                    }
                    is CredentialWrite.Failed -> {
                        error = result.reason.label()
                        clearDialog()
                        status = store.status(binding)
                    }
                }
            } finally {
                saving = false
            }
        }
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        val choice = (status as? CredentialStatus.Available)?.choice
        Text(
            status.label(),
            style = NoemaTypography.BodySmall,
            color = if (choice is KeyStorageChoice.DebugDegraded || status == CredentialStatus.Invalidated) {
                NoemaColors.Attention
            } else {
                NoemaColors.Ink
            },
        )
        error?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.Danger) }
        Button(enabled = !saving, onClick = {
            error = null
            dialog = CredentialDialog.Entry
        }) {
            Text(if (status == CredentialStatus.Missing) "录入 API Key" else "重新录入 API Key")
        }
    }

    fun submitEnteredKey(write: suspend (ByteArray) -> CredentialWrite) {
        pendingSecret = field.text.toString().encodeToByteArray()
        field.edit { replace(0, length, "") }
        field = TextFieldState()
        storeSecret(write)
    }

    if (dialog == CredentialDialog.Entry) {
        TrustedAlertDialog(
            challenge = CredentialDialog.Entry,
            onInvalidated = ::clearDialog,
            dismissEnabled = !saving,
            title = { Text("录入 API Key") },
            text = { confirmation ->
                Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    Text(binding.origin, style = NoemaTypography.Hash)
                    SecureCredentialField(field, enabled = !saving)
                    val previous = (status as? CredentialStatus.Available)?.choice
                    if (previous is KeyStorageChoice.HardwareProtected || previous is KeyStorageChoice.DebugDegraded) {
                        Text("仅在内存使用会停用已保存的密钥，退出进程后需重新录入。", style = NoemaTypography.BodySmall)
                    }
                    TextButton(
                        enabled = !saving && field.text.isNotEmpty(),
                        onClick = { confirmation.approve { submitEnteredKey { store.storeMemoryOnly(binding, it) } } },
                    ) { Text("仅在内存使用") }
                }
            },
            confirmButton = { confirmation ->
                TextButton(
                    enabled = !saving && field.text.isNotEmpty(),
                    onClick = {
                        confirmation.approve { submitEnteredKey { store.storeHardware(binding, it) } }
                    },
                ) { Text("保存") }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate, enabled = !saving) { Text("取消") }
            },
        )
    }
    CredentialFallbackDialogs(dialog, store, saving, onCancel = ::clearDialog, onChooseDebug = { approval ->
        if (approval == null) {
            error = CredentialWriteFailure.ApprovalExpired.label()
            clearDialog()
        } else {
            dialog = CredentialDialog.Debug(approval)
        }
    }, onWrite = ::storeSecret)
}

internal fun CredentialDialog?.cancel(store: AndroidCredentialStore) {
    when (this) {
        is CredentialDialog.Choose -> store.cancel(offer)
        is CredentialDialog.Debug -> store.cancel(approval)
        else -> Unit
    }
}

@Composable
internal fun CredentialFallbackDialogs(
    dialog: CredentialDialog?,
    store: AndroidCredentialStore,
    saving: Boolean,
    onCancel: () -> Unit,
    onChooseDebug: (CredentialDebugConfirmation?) -> Unit,
    onWrite: (suspend (ByteArray) -> CredentialWrite) -> Unit,
    secretLabel: String = "API Key",
) {
    when (dialog) {
        null, CredentialDialog.Entry -> Unit
        is CredentialDialog.Choose -> TrustedAlertDialog(
            challenge = dialog.offer,
            onInvalidated = onCancel,
            dismissEnabled = !saving,
            title = { Text("无法证实硬件密钥保护") },
            text = { confirmation ->
                Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    Text(
                        if (dialog.offer.debugAvailable) {
                            "本次可仅在内存使用密钥。也可另行确认 Debug 降级，允许 Android Keystore 使用软件级保护。"
                        } else {
                            "Android Keystore 无法建立可用的降级密钥。本次可在内存中使用密钥。"
                        },
                    )
                    if (dialog.offer.debugAvailable) {
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                confirmation.approve {
                                    onChooseDebug(store.requestDebugConfirmation(dialog.offer))
                                }
                            },
                        ) { Text("选择 Debug 降级") }
                    }
                }
            },
            confirmButton = { confirmation ->
                TextButton(
                    onClick = { confirmation.approve { onWrite { store.chooseMemoryOnly(dialog.offer, it) } } },
                    enabled = !saving,
                ) { Text("仅本次内存") }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate, enabled = !saving) { Text("取消") }
            },
        )
        is CredentialDialog.Debug -> TrustedAlertDialog(
            challenge = dialog.approval,
            onInvalidated = onCancel,
            dismissEnabled = !saving,
            title = { Text("确认 Debug 降级存储") },
            text = { Text("软件级密钥保护弱于 TEE 或 StrongBox。确认后，Noema 会将加密后的 $secretLabel 保存在本机，并显示降级状态。") },
            confirmButton = { confirmation ->
                TextButton(
                    onClick = { confirmation.approve { onWrite { store.confirmDebug(dialog.approval, it) } } },
                    enabled = !saving,
                ) { Text("接受风险并保存") }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate, enabled = !saving) { Text("取消") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SecureCredentialField(field: TextFieldState, enabled: Boolean, label: String = "API Key") {
    OutlinedSecureTextField(
        state = field,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        textObfuscationMode = TextObfuscationMode.Hidden,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
    )
}

@Composable
internal fun CredentialStatusPill(status: CredentialStatus?) {
    val (label, tone) = when (status) {
        null -> "核验中" to StatusTone.Neutral
        CredentialStatus.Missing -> "缺少密钥" to StatusTone.Pending
        CredentialStatus.Invalidated -> "密钥失效" to StatusTone.Danger
        is CredentialStatus.Available -> when (val choice = status.choice) {
            KeyStorageChoice.MemoryOnly -> "仅内存" to StatusTone.Neutral
            is KeyStorageChoice.DebugDegraded -> "软件加密" to StatusTone.Pending
            is KeyStorageChoice.HardwareProtected -> when (choice.level) {
                HardwareSecurity.Tee -> "TEE 硬件加密" to StatusTone.Ready
                HardwareSecurity.StrongBox -> "StrongBox 硬件加密" to StatusTone.Ready
            }
        }
    }
    StatusPill(label, tone)
}

private fun CredentialStatus?.label(): String = when (this) {
    null -> "正在核验密钥状态"
    CredentialStatus.Missing -> "未配置 API Key"
    CredentialStatus.Invalidated -> "凭据已失效，请重新录入 API Key"
    is CredentialStatus.Available -> when (val mode = choice) {
        KeyStorageChoice.MemoryOnly -> "仅内存 · 退出进程后清除"
        is KeyStorageChoice.DebugDegraded -> "Debug 降级存储已启用"
        is KeyStorageChoice.HardwareProtected -> when (mode.level) {
            HardwareSecurity.Tee -> "已核验 TEE 硬件加密"
            HardwareSecurity.StrongBox -> "已核验 StrongBox 硬件加密"
        }
    }
}

internal fun CredentialWriteFailure.label(): String = when (this) {
    CredentialWriteFailure.InvalidKey -> "API Key 为空、过长或包含无效字符"
    CredentialWriteFailure.ApprovalExpired -> "确认已失效，请重新录入密钥"
    CredentialWriteFailure.StorageUnavailable -> "无法从本机存储核验密钥，请检查设备空间"
}
