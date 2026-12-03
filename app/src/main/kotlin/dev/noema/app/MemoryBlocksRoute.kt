package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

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
    val labelContext = LocalContext.current
    val blocks by store.blocks.collectAsStateWithLifecycle(emptyList())
    var query by remember { mutableStateOf("") }
    val matches = if (query.isBlank()) blocks else androidx.compose.runtime.key(query) {
        androidx.compose.runtime.produceState(emptyList<MemoryBlockEntity>(), blocks) { value = store.search(query.trim()) }.value
    }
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
                if (action()) onSuccess() else error = labelContext.getString(R.string.detail_unable_to_update_memory_check_the_block_and_text)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = labelContext.getString(R.string.label_unable_to_update_memory_try_again)
            } finally {
                busy = false
            }
        }
    }

    SettingsPage(stringResource(R.string.ui_memory_blocks), onBack) {
        NoemaSettingsGroup {
            NoemaSettingsRow(stringResource(R.string.ui_long_term_memory_for_ordinary_chats), labelContext.getString(R.string.label_enabled_memories_are_sent_to_this_model), NoemaIcon.Memory)
        }
        NoemaAction(stringResource(R.string.ui_new_memory_block), { error = null; editor = MemoryEditorTarget(null) }, NoemaActionVariant.Primary,
            enabled = !busy && blocks.size < RoomMemoryBlockStore.MaxBlocks)
        if (blocks.isEmpty()) {
            Text(stringResource(R.string.ui_no_memory_blocks_yet), style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
        }
        OutlinedTextField(query, { query = it.take(256) }, label = { Text(stringResource(R.string.search_memory_blocks)) },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        if (query.isNotBlank() && matches.isEmpty()) Text(stringResource(R.string.ui_no_search_results), style = NoemaTypography.BodySmall)
        for (block in matches) {
            NoemaSettingsGroup {
                NoemaSettingsRow(
                    block.title,
                    labelContext.getString(R.string.detail_characters, block.content.length, dateFormat.format(Date(block.updatedAt))),
                    NoemaIcon.Memory,
                    onClick = { error = null; editor = MemoryEditorTarget(block) },
                ) {
                    StatusPill(if (block.enabled) labelContext.getString(R.string.label_enabled) else labelContext.getString(R.string.label_disabled), if (block.enabled) StatusTone.Ready else StatusTone.Neutral)
                }
                NoemaSettingsRow(stringResource(R.string.ui_use_in_ordinary_chat)) {
                    Switch(
                        checked = block.enabled,
                        onCheckedChange = { enabled -> update({ store.setEnabled(block.blockId, enabled) }) },
                        enabled = !busy,
                        modifier = Modifier.semantics { contentDescription = labelContext.getString(R.string.detail_use, block.title) },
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
            title = { Text(stringResource(R.string.ui_delete_memory_block_label)) },
            text = { Text(error ?: labelContext.getString(R.string.detail_delete_from_this_device, block.title)) },
            confirmButton = {
                TextButton(onClick = { update({ store.delete(block.key) }) { delete = null } }, enabled = !busy) { Text(stringResource(R.string.ui_confirm_deletion)) }
            },
            dismissButton = { TextButton(onClick = { delete = null; error = null }, enabled = !busy) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
}

private data class MemoryEditorTarget(val block: MemoryBlockEntity?)

@Composable
private fun MemoryBlockEditor(
    block: MemoryBlockEntity?, busy: Boolean, error: String?, onDismiss: () -> Unit,
    onSave: (String, String) -> Unit, onDelete: (() -> Unit)?,
) {
    val labelContext = LocalContext.current
    var title by remember(block?.blockId) { mutableStateOf(block?.title.orEmpty()) }
    var content by remember(block?.blockId) { mutableStateOf(block?.content.orEmpty()) }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (block == null) labelContext.getString(R.string.label_new_memory_block) else labelContext.getString(R.string.label_edit_memory_block)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                OutlinedTextField(title, { title = it.take(RoomMemoryBlockStore.MaxTitle) }, Modifier.fillMaxWidth(),
                    enabled = !busy, label = { Text(stringResource(R.string.ui_title)) }, singleLine = true)
                OutlinedTextField(content, { content = it.take(RoomMemoryBlockStore.MaxContent).trimEnd { char -> char.isHighSurrogate() } },
                    Modifier.fillMaxWidth().heightIn(min = 110.dp), enabled = !busy,
                    label = { Text(stringResource(R.string.ui_memory_content)) }, minLines = 4, maxLines = 8,
                    supportingText = { Text("${content.length} / ${RoomMemoryBlockStore.MaxContent}") })
                onDelete?.let { TextButton(onClick = it, enabled = !busy) { Text(stringResource(R.string.ui_delete_memory_block), color = StatusTone.Danger.foreground) } }
                error?.let { Text(it, color = StatusTone.Danger.foreground, modifier = Modifier.padding(bottom = NoemaSpacing.Small)) }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(title, content) }, enabled = title.isNotBlank() && !busy) { Text(stringResource(R.string.ui_save)) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.ui_cancel)) } },
    )
}
