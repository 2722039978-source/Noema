package dev.noema.app

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import dev.noema.cua.CuaEligibleTarget
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun CuaTargetPicker(
    targets: List<CuaEligibleTarget>,
    loading: Boolean,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
    onOpenPermissions: () -> Unit,
    onRefresh: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val matches = remember(targets, query) {
        val term = query.trim()
        targets.filter { it.label.contains(term, ignoreCase = true) || it.packageName.contains(term, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择本次观察的应用") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it.take(200) },
                    label = { Text("按名称或包名搜索") },
                    leadingIcon = { IconGlyph(NoemaIcon.Search) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                when {
                    loading && targets.isEmpty() -> Row(
                        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("正在读取应用列表…", style = NoemaTypography.BodySmall)
                    }
                    targets.isEmpty() -> Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        Text("暂无可选择的应用", style = NoemaTypography.Action)
                        Text("如果系统限制了「获取应用列表」，请在 Noema 的应用权限中允许访问，再返回刷新。")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            TextButton(onClick = onOpenPermissions) { Text("打开系统应用权限设置") }
                            TextButton(onClick = onRefresh) { Text("刷新") }
                        }
                    }
                    matches.isEmpty() -> Text("没有匹配的应用", style = NoemaTypography.BodySmall)
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 340.dp)) {
                        items(matches, key = CuaEligibleTarget::packageName) { item ->
                            CuaTargetRow(item, onSelect)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun CuaTargetRow(item: CuaEligibleTarget, onSelect: (String) -> Unit) {
    val context = LocalContext.current
    val iconSize = 36.dp
    val pixels = with(LocalDensity.current) { iconSize.roundToPx() }
    val icon by produceState<ImageBitmap?>(null, context, item.packageName, pixels) {
        value = withContext(Dispatchers.IO) {
            runCatching { context.packageManager.getApplicationIcon(item.packageName).toBitmap(pixels, pixels).asImageBitmap() }
                .getOrNull()
        }
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.SettingsRow)
            .clickable(role = Role.Button) { onSelect(item.packageName) }
            .padding(vertical = NoemaSpacing.Small),
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(iconSize).background(NoemaColors.Surface, NoemaShapes.Control),
            contentAlignment = Alignment.Center,
        ) {
            val loaded = icon
            if (loaded != null) Image(loaded, contentDescription = null, modifier = Modifier.size(iconSize))
            else IconGlyph(NoemaIcon.Model)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(item.label, style = NoemaTypography.Action, color = NoemaColors.Ink)
            Text(item.packageName, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }
    }
}
