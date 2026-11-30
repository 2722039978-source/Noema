package dev.noema.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
import dev.noema.storage.MemoryBlockEntity
import dev.noema.storage.RoomMemoryBlockStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.UUID

@Composable
internal fun MemoryBlocksRoute(store: RoomMemoryBlockStore, onBack: () -> Unit) {
    val blocks by store.blocks.collectAsStateWithLifecycle(emptyList())
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    val scope = rememberCoroutineScope()
    var editor by remember { mutableStateOf<MemoryEditorTarget?>(null) }
    var delete by remember { mutableStateOf<MemoryBlockEntity?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun update(action: suspend () -> Boolean, onSuccess: () -> Unit = {}) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                if (action()) onSuccess() else error = "无法更新记忆区块，请检查区块是否存在和输入长度。"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法更新记忆区块，请稍后重试。"
            } finally {
                busy = false
            }
        }
    }

    SettingsPage("记忆区块", onBack) {
        NoemaSettingsGroup {
            NoemaSettingsRow("普通对话的长期记忆", "启用的内容会随普通对话发给当前模型。临时对话始终跳过记忆。", NoemaIcon.Memory)
        }
        NoemaAction("新建记忆区块", { error = null; editor = MemoryEditorTarget(null) }, NoemaActionVariant.Primary,
            enabled = !busy && blocks.size < RoomMemoryBlockStore.MaxBlocks)
        if (blocks.isEmpty()) {
            Text("还没有记忆区块。", style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
        }
        for (block in blocks) {
            NoemaSettingsGroup {
                NoemaSettingsRow(
                    block.title,
                    "${block.content.length} 字符 · ${dateFormat.format(Date(block.updatedAt))}",
                    NoemaIcon.Memory,
                    onClick = { error = null; editor = MemoryEditorTarget(block) },
                ) {
                    StatusPill(if (block.enabled) "已启用" else "已停用", if (block.enabled) StatusTone.Ready else StatusTone.Neutral)
                }
                NoemaSettingsRow("在普通对话中使用") {
                    Switch(
                        checked = block.enabled,
                        onCheckedChange = { enabled -> update({ store.setEnabled(block.blockId, enabled) }) },
                        enabled = !busy,
                        modifier = Modifier.semantics { contentDescription = "使用${block.title}" },
                    )
                }
            }
        }
        if (editor == null && delete == null) {
            error?.let { Text(it, color = StatusTone.Danger.foreground, style = NoemaTypography.BodySmall) }
        }
    }

    editor?.let { target ->
        val block = target.block
        MemoryBlockEditor(block, busy, error, onDismiss = { editor = null; error = null }, onSave = { title, content ->
            val key = block?.key ?: "memory-${UUID.randomUUID()}"
            update({ store.upsert(key, title, content) != null }) { editor = null }
        }, onDelete = block?.let { { editor = null; error = null; delete = it } })
    }
    delete?.let { block ->
        AlertDialog(
            onDismissRequest = { if (!busy) { delete = null; error = null } },
            title = { Text("删除记忆区块？") },
            text = { Text(error ?: "将从本机删除「${block.title}」。") },
            confirmButton = {
                TextButton(onClick = { update({ store.delete(block.key) }) { delete = null } }, enabled = !busy) { Text("确认删除") }
            },
            dismissButton = { TextButton(onClick = { delete = null; error = null }, enabled = !busy) { Text("取消") } },
        )
    }
}

private data class MemoryEditorTarget(val block: MemoryBlockEntity?)

@Composable
private fun MemoryBlockEditor(
    block: MemoryBlockEntity?, busy: Boolean, error: String?, onDismiss: () -> Unit,
    onSave: (String, String) -> Unit, onDelete: (() -> Unit)?,
) {
    var title by remember(block?.blockId) { mutableStateOf(block?.title.orEmpty()) }
    var content by remember(block?.blockId) { mutableStateOf(block?.content.orEmpty()) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (block == null) "新建记忆区块" else "编辑记忆区块") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                OutlinedTextField(title, { title = it.take(RoomMemoryBlockStore.MaxTitle) }, Modifier.fillMaxWidth(),
                    enabled = !busy, label = { Text("标题") }, singleLine = true)
                OutlinedTextField(content, { content = it.take(RoomMemoryBlockStore.MaxContent).trimEnd { char -> char.isHighSurrogate() } },
                    Modifier.fillMaxWidth().heightIn(min = 110.dp), enabled = !busy,
                    label = { Text("记忆内容") }, minLines = 4, maxLines = 8,
                    supportingText = { Text("${content.length} / ${RoomMemoryBlockStore.MaxContent}") })
                onDelete?.let { TextButton(onClick = it, enabled = !busy) { Text("删除记忆区块", color = StatusTone.Danger.foreground) } }
                error?.let { Text(it, color = StatusTone.Danger.foreground, modifier = Modifier.padding(bottom = NoemaSpacing.Small)) }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(title, content) }, enabled = title.isNotBlank() && !busy) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}
