package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaIcon
import dev.noema.design.StatusTone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ConversationHistoryActions(
    item: ConversationHistoryItem,
    onRename: suspend (String, String) -> Boolean,
    onDelete: suspend (String) -> Boolean,
    quickText: QuickTextActions? = null,
) {
    val labelContext = LocalContext.current
    var quick by remember { mutableStateOf<QuickTextKind?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var action by remember { mutableStateOf<HistoryAction?>(null) }
    var title by remember(item.title) { mutableStateOf(item.title) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun begin(next: HistoryAction) {
        expanded = false
        error = false
        title = item.title
        action = next
    }

    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.semantics { contentDescription = labelContext.getString(R.string.detail_more_actions_for, item.title) }) {
            IconGlyph(NoemaIcon.More)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem({ Text(stringResource(R.string.ui_rename)) }, onClick = { begin(HistoryAction.Rename) }, leadingIcon = { IconGlyph(NoemaIcon.Pencil) })
            if (quickText != null) for (kind in QuickTextKind.entries) DropdownMenuItem(
                { Text(if (kind == QuickTextKind.Title) labelContext.getString(R.string.label_generate_title) else labelContext.getString(R.string.label_chat_summary)) },
                onClick = { expanded = false; quick = kind },
            )
            DropdownMenuItem({ Text(stringResource(R.string.ui_delete), color = StatusTone.Danger.foreground) }, onClick = { begin(HistoryAction.Delete) },
                leadingIcon = { IconGlyph(NoemaIcon.Trash, color = StatusTone.Danger.foreground) })
        }
    }
    quick?.let { kind -> quickText?.let { QuickTextDialog(item, kind, it) { quick = null } } }
    action?.let { choice ->
        val deleting = choice == HistoryAction.Delete
        AlertDialog(
            onDismissRequest = { if (!working) action = null },
            title = { Text(if (deleting) labelContext.getString(R.string.label_delete_chat) else labelContext.getString(R.string.label_rename_chat)) },
            text = {
                Column {
                    if (deleting) Text(labelContext.getString(R.string.detail_delete_its_messages_runs_and_workspace_undo_reco, item.title))
                    else OutlinedTextField(title, { title = it.take(160).trimEnd { char -> char.isHighSurrogate() } },
                        label = { Text(stringResource(R.string.ui_chat_title)) }, singleLine = true, enabled = !working)
                    if (error) Text(stringResource(R.string.ui_unable_to_update_the_chat_reopen_its), color = StatusTone.Danger.foreground)
                }
            },
            confirmButton = {
                TextButton(enabled = !working && (deleting || title.isNotBlank()), onClick = {
                    working = true
                    scope.launch {
                        try {
                            val saved = if (deleting) onDelete(item.conversationId) else onRename(item.conversationId, title.trim())
                            if (saved) action = null else error = true
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = true
                        } finally {
                            working = false
                        }
                    }
                }) { Text(if (deleting) labelContext.getString(R.string.label_confirm_deletion) else labelContext.getString(R.string.label_save)) }
            },
            dismissButton = { TextButton(onClick = { action = null }, enabled = !working) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

private enum class HistoryAction { Rename, Delete }
