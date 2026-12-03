package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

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
    val labelContext = LocalContext.current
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
                        error = result.reason.label(labelContext)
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
            status.label(labelContext),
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
            Text(if (status == CredentialStatus.Missing) labelContext.getString(R.string.label_enter_api_key) else labelContext.getString(R.string.label_enter_api_key_again))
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
            title = { Text(stringResource(R.string.ui_enter_api_key)) },
            text = { confirmation ->
                Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    Text(binding.origin, style = NoemaTypography.Hash)
                    SecureCredentialField(field, enabled = !saving)
                    val previous = (status as? CredentialStatus.Available)?.choice
                    if (previous is KeyStorageChoice.HardwareProtected || previous is KeyStorageChoice.DebugDegraded) {
                        Text(stringResource(R.string.ui_using_memory_disables_the_saved_key_enter), style = NoemaTypography.BodySmall)
                    }
                    TextButton(
                        enabled = !saving && field.text.isNotEmpty(),
                        onClick = { confirmation.approve { submitEnteredKey { store.storeMemoryOnly(binding, it) } } },
                    ) { Text(stringResource(R.string.ui_use_in_memory_only)) }
                }
            },
            confirmButton = { confirmation ->
                TextButton(
                    enabled = !saving && field.text.isNotEmpty(),
                    onClick = {
                        confirmation.approve { submitEnteredKey { store.storeHardware(binding, it) } }
                    },
                ) { Text(stringResource(R.string.ui_save)) }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate, enabled = !saving) { Text(stringResource(R.string.ui_cancel)) }
            },
        )
    }
    CredentialFallbackDialogs(dialog, store, saving, onCancel = ::clearDialog, onChooseDebug = { approval ->
        if (approval == null) {
            error = CredentialWriteFailure.ApprovalExpired.label(labelContext)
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
    val labelContext = LocalContext.current
    when (dialog) {
        null, CredentialDialog.Entry -> Unit
        is CredentialDialog.Choose -> TrustedAlertDialog(
            challenge = dialog.offer,
            onInvalidated = onCancel,
            dismissEnabled = !saving,
            title = { Text(stringResource(R.string.ui_hardware_key_protection_could_not_be_verified)) },
            text = { confirmation ->
                Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    Text(
                        if (dialog.offer.debugAvailable) {
                            labelContext.getString(R.string.label_use_this_key_in_memory_for_this)
                        } else {
                            labelContext.getString(R.string.label_android_keystore_could_not_create_a_fallback)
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
                        ) { Text(stringResource(R.string.ui_use_debug_fallback)) }
                    }
                }
            },
            confirmButton = { confirmation ->
                TextButton(
                    onClick = { confirmation.approve { onWrite { store.chooseMemoryOnly(dialog.offer, it) } } },
                    enabled = !saving,
                ) { Text(stringResource(R.string.ui_in_memory_for_this_session)) }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate, enabled = !saving) { Text(stringResource(R.string.ui_cancel)) }
            },
        )
        is CredentialDialog.Debug -> TrustedAlertDialog(
            challenge = dialog.approval,
            onInvalidated = onCancel,
            dismissEnabled = !saving,
            title = { Text(stringResource(R.string.ui_confirm_debug_storage_fallback)) },
            text = { Text(labelContext.getString(R.string.detail_software_storage_has_weaker_protection_than_tee, secretLabel)) },
            confirmButton = { confirmation ->
                TextButton(
                    onClick = { confirmation.approve { onWrite { store.confirmDebug(dialog.approval, it) } } },
                    enabled = !saving,
                ) { Text(stringResource(R.string.ui_accept_risk_and_save)) }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate, enabled = !saving) { Text(stringResource(R.string.ui_cancel)) }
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
    val labelContext = LocalContext.current
    val (label, tone) = when (status) {
        null -> labelContext.getString(R.string.label_verifying) to StatusTone.Neutral
        CredentialStatus.Missing -> labelContext.getString(R.string.label_key_missing) to StatusTone.Pending
        CredentialStatus.Invalidated -> labelContext.getString(R.string.label_key_invalidated) to StatusTone.Danger
        is CredentialStatus.Available -> when (val choice = status.choice) {
            KeyStorageChoice.MemoryOnly -> labelContext.getString(R.string.label_memory_only) to StatusTone.Neutral
            is KeyStorageChoice.DebugDegraded -> labelContext.getString(R.string.label_software_encryption) to StatusTone.Pending
            is KeyStorageChoice.HardwareProtected -> when (choice.level) {
                HardwareSecurity.Tee -> labelContext.getString(R.string.label_tee_hardware_encryption) to StatusTone.Ready
                HardwareSecurity.StrongBox -> labelContext.getString(R.string.label_strongbox_hardware_encryption) to StatusTone.Ready
            }
        }
    }
    StatusPill(label, tone)
}

private fun CredentialStatus?.label(context: android.content.Context): String = when (this) {
    null -> context.getString(R.string.state_checking_key_protection)
    CredentialStatus.Missing -> context.getString(R.string.state_no_api_key_configured)
    CredentialStatus.Invalidated -> context.getString(R.string.state_key_invalidated_enter_the_api_key_again)
    is CredentialStatus.Available -> when (val mode = choice) {
        KeyStorageChoice.MemoryOnly -> context.getString(R.string.state_in_memory_until_the_process_exits)
        is KeyStorageChoice.DebugDegraded -> context.getString(R.string.state_degraded_debug_storage_enabled)
        is KeyStorageChoice.HardwareProtected -> when (mode.level) {
            HardwareSecurity.Tee -> context.getString(R.string.state_tee_protection_verified)
            HardwareSecurity.StrongBox -> context.getString(R.string.state_strongbox_protection_verified)
        }
    }
}

internal fun CredentialWriteFailure.label(context: android.content.Context): String = when (this) {
    CredentialWriteFailure.InvalidKey -> context.getString(R.string.state_the_api_key_is_empty_too_long_or_contains_invalid_characters)
    CredentialWriteFailure.ApprovalExpired -> context.getString(R.string.state_confirmation_expired_enter_the_key_again)
    CredentialWriteFailure.StorageUnavailable -> context.getString(R.string.state_unable_to_verify_the_stored_key_check_available_storage)
}
