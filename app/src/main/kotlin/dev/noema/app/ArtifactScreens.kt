package dev.noema.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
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
    DestinationPage("图像与产物库", onBack) {
        if (supported.isEmpty()) {
            ArtifactMessage("暂无图像或产物", Modifier.padding(NoemaSpacing.Content))
            return@DestinationPage
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(144.dp),
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                NoemaSettingsGroup("格式") {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = NoemaSpacing.Medium),
                        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                    ) {
                        LibraryCategory.entries.forEach { entry ->
                            if (entry == LibraryCategory.All || supported.any { it.payload.category() == entry }) {
                                ArtifactFilter(entry.label, entry == category, { category = entry })
                            }
                        }
                    }
                }
            }
            if (availableTasks.size > 1) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    NoemaSettingsGroup("所属任务") {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = NoemaSpacing.Medium),
                            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                        ) {
                            ArtifactFilter("全部任务", task == null, { task = null })
                            availableTasks.forEach { label ->
                                ArtifactFilter(label, label == task, { task = if (task == label) null else label })
                            }
                        }
                    }
                }
            }
            if (visible.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                ArtifactMessage("没有符合筛选条件的产物")
            }
            items(visible, key = LibraryCardItem::id) { entry ->
                val target = artifactTarget(entry.payload)
                if (target != null) {
                    Surface(
                        onClick = { onOpen(target) }, color = NoemaColors.Canvas, shape = NoemaShapes.Card,
                        border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Hairline),
                    ) {
                        Column {
                            val gallery = entry.payload as? SkillUiPayload.ImageGallery
                            val image = gallery?.items?.firstOrNull()
                            if (gallery != null && image != null) {
                                ArtifactThumbnail(gallery.galleryId, image, Modifier.fillMaxWidth().aspectRatio(1.45f), onImage)
                            } else {
                                Box(
                                    Modifier.fillMaxWidth().aspectRatio(1.45f).background(StatusTone.Active.background),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    val format = entry.payload.category()
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                                    ) {
                                        IconGlyph(format.icon, Modifier.size(28.dp), color = StatusTone.Active.foreground)
                                        Text(format.label, style = NoemaTypography.Micro, color = StatusTone.Active.foreground)
                                    }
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
    DestinationPage("产物预览", onBack) {
        if (model == null) {
            ArtifactMessage("产物已删除或当前会话无权查看", Modifier.padding(NoemaSpacing.Content))
            return@DestinationPage
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Large),
        ) {
            item {
                val file = model.file
                val details = file?.let { "${fileKind(it.previewKind)} · ${fileSize(it.byteCount)}" }
                val icon = file?.category()?.icon ?: NoemaIcon.Image
                val openExternal = model.canOpenExternally && file?.verification == Verification.Verified
                NoemaSettingsGroup("产物信息") {
                    NoemaSettingsRow(model.title, details, icon) {
                        file?.let { StatusPill(verificationLabel(it.verification), it.verification.tone()) }
                    }
                    file?.let {
                        Text(
                            it.sha256,
                            Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Medium),
                            style = NoemaTypography.Hash,
                            color = NoemaColors.InkMuted,
                        )
                    }
                    feedback?.let { ArtifactHint(it, Modifier.padding(horizontal = NoemaSpacing.Content)) }
                    if (openExternal || model.opId != null || model.audit != null) {
                        FlowRow(
                            Modifier.padding(NoemaSpacing.Medium),
                            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                        ) {
                            if (openExternal) NoemaAction("在系统应用中打开", onExternalOpen, NoemaActionVariant.Primary)
                            model.opId?.let { id -> NoemaAction("查看文件差异", { onOpen(DeepLinkTarget.Diff(id)) }) }
                            model.audit?.let { target -> NoemaAction("本轮审计", { onOpen(target) }) }
                        }
                    }
                }
            }
            when (val content = model.content) {
                is ArtifactPreviewContent.Chart -> {
                    item {
                        NoemaSettingsGroup("图表") {
                            Box(Modifier.padding(NoemaSpacing.Content)) { VectorChartDisplay(content.value) }
                        }
                    }
                    items(content.value.series) { series ->
                        NoemaSettingsGroup(series.label) {
                            ValueTable(
                                listOf(listOf(content.value.xAxis.label, content.value.yAxis.label)) +
                                    series.points.map { point -> listOf(content.value.xAxis.value(point.x), content.value.yAxis.value(point.y)) },
                            )
                        }
                    }
                }
                is ArtifactPreviewContent.Slides -> item {
                    NoemaSettingsGroup("幻灯片") { SlidesPreview(content.pages) }
                }
                is ArtifactPreviewContent.Document -> item {
                    NoemaSettingsGroup("文档预览") {
                        Column(
                            Modifier.padding(NoemaSpacing.Content),
                            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
                        ) {
                            content.paragraphs.forEach { Text(it, style = NoemaTypography.Body, color = NoemaColors.Ink) }
                            content.tables.forEach { rows -> ValueTable(rows) }
                            if (content.paragraphs.isEmpty() && content.tables.isEmpty()) {
                                ArtifactHint("文档没有可显示的段落或表格")
                            }
                        }
                    }
                }
                is ArtifactPreviewContent.Workbook -> item {
                    NoemaSettingsGroup("工作表") { WorkbookPreview(content.sheets) }
                }
                is ArtifactPreviewContent.Text -> item {
                    NoemaSettingsGroup("文件预览") {
                        Text(
                            content.text.ifEmpty { "空文件" },
                            Modifier.padding(NoemaSpacing.Content),
                            style = NoemaTypography.Code,
                            color = NoemaColors.Ink,
                        )
                    }
                }
                is ArtifactPreviewContent.Image -> item {
                    ArtifactImage(
                        content.galleryId, content.assetId, null, "产物图像",
                        Modifier.fillMaxWidth().aspectRatio(1.2f).clip(NoemaShapes.Card), onImage,
                    )
                }
                ArtifactPreviewContent.Binary -> item { ArtifactMessage("此文件没有内置预览") }
            }
        }
    }
}

@Composable
private fun SlidesPreview(pages: List<List<String>>) {
    if (pages.isEmpty()) {
        ArtifactHint("没有可显示的幻灯片", Modifier.padding(NoemaSpacing.Content))
        return
    }
    var page by remember(pages) { mutableIntStateOf(0) }
    Column(Modifier.padding(NoemaSpacing.Content), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Surface(
            Modifier.fillMaxWidth().heightIn(min = 172.dp),
            color = NoemaColors.Surface,
            shape = NoemaShapes.Card,
            border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Hairline),
        ) {
            Column(
                Modifier.padding(NoemaSpacing.Large),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                pages[page].forEachIndexed { index, line ->
                    Text(line, style = if (index == 0) NoemaTypography.Title else NoemaTypography.BodySmall, color = NoemaColors.Ink)
                }
                if (pages[page].isEmpty()) ArtifactHint("空白幻灯片")
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            NoemaAction("上一页", { page-- }, enabled = page > 0)
            NoemaAction("下一页", { page++ }, enabled = page < pages.lastIndex)
        }
        ArtifactHint("${page + 1} / ${pages.size}")
    }
}

@Composable
private fun WorkbookPreview(sheets: List<ArtifactSheet>) {
    if (sheets.isEmpty()) {
        ArtifactHint("没有可显示的工作表", Modifier.padding(NoemaSpacing.Content))
        return
    }
    var sheet by remember(sheets) { mutableIntStateOf(0) }
    var rowsShown by remember(sheet) { mutableIntStateOf(30) }
    val page = sheets[sheet]
    Column(Modifier.padding(NoemaSpacing.Content), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            sheets.forEachIndexed { index, item ->
                ArtifactFilter(item.name, sheet == index, { sheet = index })
            }
        }
        if (page.rows.isEmpty()) ArtifactHint("此工作表没有单元格内容")
        ValueTable(page.rows.take(rowsShown))
        if (page.rows.size > rowsShown) NoemaAction("显示更多行", { rowsShown += 30 })
    }
}

@Composable
private fun ValueTable(rows: List<List<String>>) {
    Column(
        Modifier.fillMaxWidth().clip(NoemaShapes.Control).background(NoemaColors.Canvas)
            .horizontalScroll(rememberScrollState()),
    ) {
        rows.forEachIndexed { index, row ->
            Row(Modifier.background(if (index == 0) NoemaColors.Surface else NoemaColors.Canvas)) {
                row.forEach { value ->
                    Text(value, Modifier.width(132.dp).padding(NoemaSpacing.Small), style = NoemaTypography.Hash, color = NoemaColors.Ink)
                }
            }
            if (index < rows.lastIndex) HorizontalDivider(color = NoemaColors.Hairline)
        }
    }
}

@Composable
private fun ArtifactMessage(text: String, modifier: Modifier = Modifier) {
    NoemaSettingsGroup(modifier = modifier) {
        NoemaSettingsRow(text, icon = NoemaIcon.Image)
    }
}

@Composable
private fun ArtifactFilter(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = Modifier.widthIn(max = 172.dp),
        shape = NoemaShapes.Pill,
        colors = FilterChipDefaults.filterChipColors(
            labelColor = NoemaColors.InkMuted,
            selectedContainerColor = StatusTone.Active.background,
            selectedLabelColor = StatusTone.Active.foreground,
        ),
    )
}

@Composable
private fun ArtifactHint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
}

private enum class LibraryCategory(val label: String, val icon: NoemaIcon) {
    All("全部", NoemaIcon.Folder),
    Images("图像", NoemaIcon.Image),
    Slides("PPTX", NoemaIcon.Document),
    Document("DOCX", NoemaIcon.Document),
    Workbook("XLSX", NoemaIcon.Document),
    Chart("图表", NoemaIcon.Image),
    Other("文件", NoemaIcon.Document),
}

private fun Verification.tone(): StatusTone = when (this) {
    Verification.Pending -> StatusTone.Pending
    Verification.Verified -> StatusTone.Ready
    Verification.Failed -> StatusTone.Danger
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
