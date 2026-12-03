package dev.noema.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SaveCodeDraft(turnId: String, code: ConversationMarkdownBlock.Code, done: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as NoemaApplication
    val roots by remember(app) { app.workspaces.roots() }.collectAsStateWithLifecycle(emptyList())
    val projects = roots.filter { it.backendKind == "Managed" && it.grantState == "Granted" }
    var chosen by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("snippet." + (code.language?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,12}")) } ?: "txt")) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val root = projects.firstOrNull { it.workspaceId == chosen } ?: projects.firstOrNull()
    TrustedAlertDialog(turnId to code, onInvalidated = done,
        title = { Text(stringResource(R.string.save_workspace)) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                projects.forEach { item -> NoemaSettingsRow(item.displayName, onClick = { chosen = item.workspaceId },
                    trailing = { if (root == item) StatusPill(stringResource(R.string.option_selected), StatusTone.Active) }) }
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text(stringResource(R.string.file_name)) })
                if (failed) Text(stringResource(R.string.action_failed))
            }
        }, confirmButton = { ticket -> NoemaAction(stringResource(R.string.save_draft), { ticket.approve {
            if (root != null && !busy) { busy = true; scope.launch {
                try {
                    val turn = requireNotNull(app.persistentSessions.turnAudit(turnId))
                    app.workspaces.newManagedDraft(turn.scope, root.workspaceId, name, code.text.encodeToByteArray())
                    android.widget.Toast.makeText(context, context.getString(R.string.saved), android.widget.Toast.LENGTH_SHORT).show()
                    done()
                } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { failed = true }
                finally { busy = false }
            } }
        } }, NoemaActionVariant.Primary, enabled = root != null && name.isNotBlank() && !busy) },
        dismissButton = { ticket -> NoemaAction(stringResource(R.string.cancel_action), ticket::invalidate) })
}
