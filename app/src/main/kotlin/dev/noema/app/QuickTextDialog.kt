package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun QuickTextDialog(item: ConversationHistoryItem, kind: QuickTextKind, actions: QuickTextActions, dismiss: () -> Unit) {
    val labelContext = LocalContext.current
    val kindLabel = stringResource(if (kind == QuickTextKind.Title) R.string.quick_title else R.string.quick_summary)
    var prepared by remember { mutableStateOf<QuickTextRequest?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    var previous by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun failed(message: String) { error = message; busy = false }

    LaunchedEffect(item.conversationId, kind) {
        try {
            if (kind == QuickTextKind.Summary) previous = actions.saved(item.conversationId)
            prepared = actions.prepare(item.conversationId, kind)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed(labelContext.getString(R.string.label_set_up_the_fast_model_and_wait)) }
    }

    val request = prepared
    DisposableEffect(request) { onDispose { request?.cancel?.invoke() } }
    if (request != null && result == null && error == null && !busy) {
        TrustedAlertDialog(
            challenge = request.challenge.id,
            onInvalidated = dismiss,
            title = { Text(labelContext.getString(R.string.detail_generate_chat, kindLabel)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    previous?.let { Text(labelContext.getString(R.string.detail_current_summary_n_n, it)) }
                    Text(labelContext.getString(R.string.detail_send_to, request.destination.modelId, dev.noema.agent.modelOrigin(request.destination.endpoint)))
                    Text(request.preview)
                }
            },
            confirmButton = { confirmation -> TextButton(onClick = {
                confirmation.approve {
                    busy = true
                    scope.launch {
                        try { result = request.generate(); busy = false }
                        catch (cancelled: kotlinx.coroutines.TimeoutCancellationException) { failed(labelContext.getString(R.string.label_fast_model_timed_out)) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { failed(labelContext.getString(R.string.label_the_request_did_not_finish_or_its)) }
                    }
                }
            }) { Text(stringResource(R.string.ui_send_excerpt)) } },
            dismissButton = { confirmation -> TextButton(onClick = confirmation::invalidate) { Text(stringResource(R.string.ui_cancel)) } },
        )
    } else AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(labelContext.getString(R.string.detail_chat, kindLabel)) },
        text = { Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
            Text(error ?: result ?: if (busy) labelContext.getString(R.string.label_generating) else labelContext.getString(R.string.label_reading_excerpt))
            if (error != null) previous?.let { Text(labelContext.getString(R.string.detail_saved_summary_n, it)) }
        } },
        confirmButton = {
            val generated = result
            if (generated != null && request != null && error == null) TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        if (actions.apply(request, generated)) dismiss() else failed(labelContext.getString(R.string.label_the_chat_changed_generate_again))
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed(labelContext.getString(R.string.label_unable_to_save_the_result)) }
                }
            }) { Text(labelContext.getString(R.string.detail_use_quick_result, kindLabel)) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.ui_close)) } },
    )
}
