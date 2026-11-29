package dev.noema.app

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
            title = { Text("确认本轮操作") },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    Text(challenge.humanSummary)
                    Text("有效至 $until")
                }
            },
            confirmButton = { confirmation ->
                TextButton(onClick = {
                    confirmation.approve {
                        decided = true
                        allowed = true
                    }
                }) { Text("仅允许这一次") }
            },
            dismissButton = { confirmation ->
                TextButton(onClick = confirmation::invalidate) { Text("拒绝") }
            },
        )
    }
}
