package dev.noema.app

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.noema.agent.AgentTurnState
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@Composable
internal fun RunApprovalDialog(transcript: ConversationTranscript?, runtime: ConversationRuntime, conversationId: String?) {
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    val challenge = (transcript?.turns?.lastOrNull()?.state as? AgentTurnState.AwaitingApproval)?.challenge ?: return
    val host = LocalContext.current.activity()
    var decided by remember(challenge.id) { mutableStateOf(false) }
    var allowed by remember(challenge.id) { mutableStateOf(false) }
    DisposableEffect(conversationId, challenge.id) {
        onDispose { runtime.resolveLocalApproval(conversationId, challenge.id, false) }
    }
    LaunchedEffect(allowed, challenge.id) {
        if (!allowed) return@LaunchedEffect
        // The approval was taken in the dialog. Device tools need the activity window after it closes.
        val foreground = withTimeoutOrNull(1_000) {
            while (host?.isTrustedApprovalHost() == true && !host.hasWindowFocus()) withFrameNanos { }
            host?.isTrustedApprovalHost() == true && host.hasWindowFocus()
        }
        runtime.resolveLocalApproval(conversationId, challenge.id, foreground == true)
    }
    if (!decided) {
        val until = remember(challenge.expiresAtUtcMs) {
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(challenge.expiresAtUtcMs))
        }
        TrustedAlertDialog(
            challenge = challenge.id,
            onInvalidated = {
                decided = true
                runtime.resolveLocalApproval(conversationId, challenge.id, false)
            },
            title = { Text(stringResource(R.string.ui_confirm_action_for_this_turn)) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    val destination = challenge.request.subject as? dev.noema.agent.PermissionSubject.Egress
                    if (destination != null && challenge.request.gate == dev.noema.agent.PermissionGate.ModelEgress) {
                        Text(stringResource(R.string.model_disclosure_summary, destination.origin, destination.orderedSourceRefs.size))
                    } else if (challenge.humanSummary == "[CONFIRM-ACTION]") {
                        Text(stringResource(R.string.run_diag_confirm_action))
                    } else Text(challenge.humanSummary)
                    Text(labelContext.getString(R.string.detail_valid_until, until))
                }
            },
            confirmButton = { confirmation ->
                TextButton(onClick = {
                    confirmation.approve {
                        decided = true
                        allowed = true
                    }
                }) { Text(stringResource(R.string.ui_allow_once)) }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate) { Text(stringResource(R.string.ui_deny)) }
            },
        )
    }
}
