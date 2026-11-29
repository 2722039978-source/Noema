package dev.noema.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.VectorChartDisplay
import dev.noema.design.fileKind
import dev.noema.design.fileSize
import dev.noema.design.verificationLabel
import dev.noema.skills.AxisKind
import dev.noema.skills.ChartAxis
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.PreviewKind
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.Verification
import java.time.Instant

internal data class LibraryCardItem(
    val id: String,
    val title: String,
    val taskLabel: String?,
    val payload: SkillUiPayload,
)

internal data class ArtifactPreviewModel(
    val title: String,
    val content: ArtifactPreviewContent,
    val file: SkillUiPayload.DeliverableFile? = null,
    val audit: DeepLinkTarget.TurnAudit? = null,
    val opId: String? = null,
    val canOpenExternally: Boolean = false,
)

internal data class ArtifactSheet(val name: String, val rows: List<List<String>>)

internal sealed interface ArtifactPreviewContent {
    data class Chart(val value: SkillUiPayload.VectorChart) : ArtifactPreviewContent
    data class Slides(val pages: List<List<String>>) : ArtifactPreviewContent
    data class Document(val paragraphs: List<String>, val tables: List<List<List<String>>> = emptyList()) : ArtifactPreviewContent
    data class Workbook(val sheets: List<ArtifactSheet>) : ArtifactPreviewContent
    data class Text(val text: String) : ArtifactPreviewContent
    data class Image(val galleryId: String, val assetId: String) : ArtifactPreviewContent
    data object Binary : ArtifactPreviewContent
}

@Composable
internal fun ArtifactLibraryScreen(
    items: List<LibraryCardItem>,
    onBack: () -> Unit,
    onOpen: (DeepLinkTarget) -> Unit,
    onImage: ArtifactImageLoader,
) {
    val supported = items.filter { artifactTarget(it.payload) != null }.distinctBy(LibraryCardItem::id)
    var category by remember { mutableStateOf(LibraryCategory.All) }
    var task by remember { mutableStateOf<String?>(null) }
    val availableTasks = supported.mapNotNull(LibraryCardItem::taskLabel).distinct()
    val visible = supported.filter { item ->
        (category == LibraryCategory.All || item.payload.category() == category) && (task == null || item.taskLabel == task)
    }
    ArtifactPage("图像与产物库", onBack) {
        if (supported.isEmpty()) {
            ArtifactHint("暂无图像或产物", Modifier.padding(NoemaSpacing.Content))
            return@ArtifactPage
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = NoemaSpacing.Content),
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        ) {
            LibraryCategory.entries.forEach { entry ->
                if (entry == LibraryCategory.All || supported.any { it.payload.category() == entry }) {
                    FilterChip(selected = entry == category, onClick = { category = entry }, label = { Text(entry.label) })
                }
            }
        }
        if (availableTasks.size > 1) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = NoemaSpacing.Content),
                horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                FilterChip(selected = task == null, onClick = { task = null }, label = { Text("全部任务") })
                availableTasks.forEach { label ->
                    FilterChip(
                        selected = label == task,
                        onClick = { task = if (task == label) null else label },
                        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        modifier = Modifier.widthIn(max = 172.dp),
                    )
                }
            }
        }
        if (visible.isEmpty()) ArtifactHint("没有符合筛选条件的产物", Modifier.padding(NoemaSpacing.Content))
        LazyVerticalGrid(
            columns = GridCells.Adaptive(144.dp),
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
        ) {
            items(visible, key = LibraryCardItem::id) { entry ->
                val target = artifactTarget(entry.payload)
                if (target != null) {
                    Surface(onClick = { onOpen(target) }, color = NoemaColors.Surface, shape = NoemaShapes.Card) {
                        Column {
                            val gallery = entry.payload as? SkillUiPayload.ImageGallery
                            val image = gallery?.items?.firstOrNull()
                            if (gallery != null && image != null) {
                                ArtifactThumbnail(gallery.galleryId, image, Modifier.fillMaxWidth().aspectRatio(1.45f), onImage)
                            } else {
                                Box(
                                    Modifier.fillMaxWidth().aspectRatio(1.65f).background(NoemaColors.Ink),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(entry.payload.category().label, style = NoemaTypography.Title, color = NoemaColors.Canvas)
                                }
                            }
                            Column(
                                Modifier.padding(NoemaSpacing.Medium),
                                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                            ) {
                                Text(entry.title, style = NoemaTypography.BodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                entry.taskLabel?.let { ArtifactHint(it) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ArtifactPreviewScreen(
    model: ArtifactPreviewModel?,
    onBack: () -> Unit,
    onOpen: (DeepLinkTarget) -> Unit,
    onExternalOpen: () -> Unit,
    onImage: ArtifactImageLoader,
    feedback: String? = null,
) {
    ArtifactPage("产物预览", onBack) {
        if (model == null) {
            ArtifactHint("产物已删除或当前会话无权查看", Modifier.padding(NoemaSpacing.Content))
            return@ArtifactPage
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Large),
        ) {
            item {
                Text(model.title, style = NoemaTypography.Title, color = NoemaColors.Ink)
                val file = model.file
                if (file != null) {
                    ArtifactHint("${fileKind(file.previewKind)} · ${fileSize(file.byteCount)} · ${verificationLabel(file.verification)}")
                    Text(file.sha256, style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
                }
                feedback?.let { ArtifactHint(it) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    if (model.canOpenExternally && file?.verification == Verification.Verified) {
                        Button(onClick = onExternalOpen) { Text("在系统应用中打开") }
                    }
                    model.opId?.let { id -> TextButton(onClick = { onOpen(DeepLinkTarget.Diff(id)) }) { Text("查看文件差异") } }
                    model.audit?.let { target -> TextButton(onClick = { onOpen(target) }) { Text("本轮审计") } }
                }
            }
            when (val content = model.content) {
                is ArtifactPreviewContent.Chart -> {
                    item { VectorChartDisplay(content.value) }
                    items(content.value.series) { series ->
                        Text(series.label, style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
                        ValueTable(
                            listOf(listOf(content.value.xAxis.label, content.value.yAxis.label)) +
                                series.points.map { point -> listOf(content.value.xAxis.value(point.x), content.value.yAxis.value(point.y)) },
                        )
                    }
                }
                is ArtifactPreviewContent.Slides -> item { SlidesPreview(content.pages) }
                is ArtifactPreviewContent.Document -> {
                    items(content.paragraphs) { Text(it, style = NoemaTypography.Body, color = NoemaColors.Ink) }
                    items(content.tables) { rows -> ValueTable(rows) }
                    if (content.paragraphs.isEmpty() && content.tables.isEmpty()) item { ArtifactHint("文档没有可显示的段落或表格") }
                }
                is ArtifactPreviewContent.Workbook -> item { WorkbookPreview(content.sheets) }
                is ArtifactPreviewContent.Text -> item {
                    Text(content.text.ifEmpty { "空文件" }, style = NoemaTypography.Code, color = NoemaColors.Ink)
                }
                is ArtifactPreviewContent.Image -> item {
                    ArtifactImage(
                        content.galleryId, content.assetId, null, "产物图像",
                        Modifier.fillMaxWidth().aspectRatio(1.2f).clip(NoemaShapes.Card), onImage,
                    )
                }
                ArtifactPreviewContent.Binary -> item { ArtifactHint("此文件没有内置预览") }
            }
        }
    }
}

@Composable
private fun SlidesPreview(pages: List<List<String>>) {
    if (pages.isEmpty()) {
        ArtifactHint("没有可显示的幻灯片")
        return
    }
    var page by remember(pages) { mutableIntStateOf(0) }
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Surface(
            Modifier.fillMaxWidth().heightIn(min = 172.dp),
            color = NoemaColors.Ink,
            shape = NoemaShapes.Card,
        ) {
            Column(
                Modifier.padding(NoemaSpacing.Large),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                pages[page].forEachIndexed { index, line ->
                    Text(line, style = if (index == 0) NoemaTypography.Title else NoemaTypography.BodySmall, color = NoemaColors.Canvas)
                }
                if (pages[page].isEmpty()) Text("空白幻灯片", style = NoemaTypography.Micro, color = NoemaColors.Canvas)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { page-- }, enabled = page > 0) { Text("上一页") }
            ArtifactHint("${page + 1} / ${pages.size}")
            TextButton(onClick = { page++ }, enabled = page < pages.lastIndex) { Text("下一页") }
        }
    }
}

@Composable
private fun WorkbookPreview(sheets: List<ArtifactSheet>) {
    if (sheets.isEmpty()) {
        ArtifactHint("没有可显示的工作表")
        return
    }
    var sheet by remember(sheets) { mutableIntStateOf(0) }
    var rowsShown by remember(sheet) { mutableIntStateOf(30) }
    val page = sheets[sheet]
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            sheets.forEachIndexed { index, item ->
                FilterChip(selected = sheet == index, onClick = { sheet = index }, label = { Text(item.name) })
            }
        }
        if (page.rows.isEmpty()) ArtifactHint("此工作表没有单元格内容")
        ValueTable(page.rows.take(rowsShown))
        if (page.rows.size > rowsShown) TextButton(onClick = { rowsShown += 30 }) { Text("显示更多行") }
    }
}

@Composable
private fun ValueTable(rows: List<List<String>>) {
    Column(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).clip(NoemaShapes.Control).background(NoemaColors.Surface),
        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
    ) {
        rows.forEach { row ->
            Row {
                row.forEach { value ->
                    Text(value, Modifier.width(132.dp).padding(NoemaSpacing.Small), style = NoemaTypography.Hash, color = NoemaColors.Ink)
                }
            }
            HorizontalDivider(color = NoemaColors.Hairline)
        }
    }
}

@Composable
private fun ArtifactPage(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().background(NoemaColors.Canvas).windowInsetsPadding(WindowInsets.safeDrawing),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth().weight(1f)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = NoemaSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = "返回" }) {
                    NavIcon(NavShape.Back)
                }
                Text(title, style = NoemaTypography.Title, color = NoemaColors.Ink)
            }
            HorizontalDivider(color = NoemaColors.Hairline)
            content()
        }
    }
}

@Composable
private fun ArtifactHint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
}

private enum class LibraryCategory(val label: String) {
    All("全部"), Images("图像"), Slides("PPTX"), Document("DOCX"), Workbook("XLSX"), Chart("图表"), Other("文件"),
}

private fun SkillUiPayload.category(): LibraryCategory = when (this) {
    is SkillUiPayload.ImageGallery -> LibraryCategory.Images
    is SkillUiPayload.VectorChart -> LibraryCategory.Chart
    is SkillUiPayload.DeliverableFile -> when (previewKind) {
        PreviewKind.Image -> LibraryCategory.Images
        PreviewKind.Slides -> LibraryCategory.Slides
        PreviewKind.Document -> LibraryCategory.Document
        PreviewKind.Workbook -> LibraryCategory.Workbook
        else -> LibraryCategory.Other
    }
    else -> LibraryCategory.Other
}

private fun artifactTarget(payload: SkillUiPayload): DeepLinkTarget? = when (payload) {
    is SkillUiPayload.ImageGallery -> DeepLinkTarget.Lightbox(payload.galleryId, payload.items.first().assetId)
    is SkillUiPayload.VectorChart -> DeepLinkTarget.ArtifactPreview(payload.artifactId)
    is SkillUiPayload.DeliverableFile -> DeepLinkTarget.ArtifactPreview(payload.artifactId)
    else -> null
}

private fun ChartAxis.value(value: Double): String = when (kind) {
    AxisKind.Category -> categories.getOrNull(value.toInt()) ?: value.toString()
    AxisKind.UtcTime -> Instant.ofEpochMilli(value.toLong()).toString()
    AxisKind.Number -> value.toString()
}
