package dev.noema.app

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
) {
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
        IconButton(onClick = { expanded = true }, modifier = Modifier.semantics { contentDescription = "${item.title}的更多操作" }) {
            IconGlyph(NoemaIcon.More)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem({ Text("重命名") }, onClick = { begin(HistoryAction.Rename) }, leadingIcon = { IconGlyph(NoemaIcon.Pencil) })
            DropdownMenuItem({ Text("删除", color = StatusTone.Danger.foreground) }, onClick = { begin(HistoryAction.Delete) },
                leadingIcon = { IconGlyph(NoemaIcon.Trash, color = StatusTone.Danger.foreground) })
        }
    }
    action?.let { choice ->
        val deleting = choice == HistoryAction.Delete
        AlertDialog(
            onDismissRequest = { if (!working) action = null },
            title = { Text(if (deleting) "删除对话？" else "重命名对话") },
            text = {
                Column {
                    if (deleting) Text("删除「${item.title}」及其消息和运行记录。正在执行的任务会先停止。本轮工作区修改的撤销记录也会清除。")
                    else OutlinedTextField(title, { title = it.take(160).trimEnd { char -> char.isHighSurrogate() } },
                        label = { Text("对话标题") }, singleLine = true, enabled = !working)
                    if (error) Text("无法更新此对话，请重新打开历史记录。", color = StatusTone.Danger.foreground)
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
                }) { Text(if (deleting) "确认删除" else "保存") }
            },
            dismissButton = { TextButton(onClick = { action = null }, enabled = !working) { Text("取消") } },
        )
    }
}

private enum class HistoryAction { Rename, Delete }
