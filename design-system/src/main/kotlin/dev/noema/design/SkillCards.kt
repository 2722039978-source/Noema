package dev.noema.design

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import dev.noema.skills.CalendarEntry
import dev.noema.skills.CalendarOperation
import dev.noema.skills.CalendarOutcome
import dev.noema.skills.CardEnvelope
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.DiffStatus
import dev.noema.skills.GalleryImage
import dev.noema.skills.LocationState
import dev.noema.skills.PreviewKind
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.TurnRef
import dev.noema.skills.Verification
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Scoped resource lookup belongs to the host. This renderer exposes only stable destinations and user actions. */
@Composable
fun SkillCard(
    card: CardEnvelope,
    owner: TurnRef,
    onOpen: (DeepLinkTarget) -> Unit,
    modifier: Modifier = Modifier,
    galleryThumbnail: (@Composable (String, GalleryImage, Modifier) -> Unit)? = null,
    onOpenCuaCenter: (() -> Unit)? = null,
    onOpenCalendar: ((String) -> Unit)? = null,
) {
    if (card.turnId != owner.turnId || card.runId != owner.runId) return
    val payload = card.payload
    val primary = { onOpen(payload.primaryTarget(owner, card.callId)) }
    val audit = { onOpen(DeepLinkTarget.TurnAudit(card.turnId, card.callId)) }
    when (payload) {
        is SkillUiPayload.ImageGallery -> GalleryCard(payload, onOpen, galleryThumbnail, modifier)
        is SkillUiPayload.VectorChart -> {
            CardContainer(modifier) {
                CardBody(primary) { VectorChartDisplay(payload) }
                TextButton(onClick = audit) { Text("本轮审计") }
            }
        }
        is SkillUiPayload.DeliverableFile -> {
            CardContainer(modifier) {
                CardBody(primary) { FileSummary(payload) }
                TextButton(onClick = audit) { Text("本轮回执") }
            }
        }
        is SkillUiPayload.CodeDiffSummary -> {
            CardContainer(modifier) {
                CardBody(primary) { DiffSummary(payload) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { onOpen(DeepLinkTarget.WorkspaceFiles(payload.workspaceId, card.turnId)) }) {
                        Text("草稿队列")
                    }
                    TextButton(onClick = audit) { Text("审计与撤销") }
                }
            }
        }
        is SkillUiPayload.CalendarReceipt -> {
            CardContainer(modifier) {
                val openEntry = onOpenCalendar?.takeIf {
                    payload.operation != CalendarOperation.Delete &&
                        payload.outcome in setOf(CalendarOutcome.Observed, CalendarOutcome.Verified)
                }
                CardBody(primary) { CalendarSummary(payload, openEntry) }
            }
        }
        is SkillUiPayload.CuaStepPreview -> {
            CardContainer(modifier) {
                CardBody(primary) { CuaSummary(payload) }
                if (onOpenCuaCenter != null) TextButton(onClick = onOpenCuaCenter) { Text("读屏与操控") }
            }
        }
    }
}

@Composable
private fun GalleryCard(
    gallery: SkillUiPayload.ImageGallery,
    onOpen: (DeepLinkTarget) -> Unit,
    thumbnail: (@Composable (String, GalleryImage, Modifier) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        for (pair in gallery.items.chunked(2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                pair.forEach { image ->
                    Box(
                        Modifier.weight(1f).aspectRatio(if (pair.size == 1) 1.85f else 1.15f).clip(NoemaShapes.Card)
                            .background(NoemaColors.Surface).border(NoemaSpacing.Hairline, NoemaColors.Hairline, NoemaShapes.Card)
                            .clickable(role = Role.Button, onClickLabel = "查看大图") {
                                onOpen(DeepLinkTarget.Lightbox(gallery.galleryId, image.assetId))
                            },
                    ) {
                        if (thumbnail != null) thumbnail(gallery.galleryId, image, Modifier.matchParentSize())
                        else Text(
                            "图像预览不可用",
                            Modifier.align(Alignment.Center),
                            style = NoemaTypography.Micro,
                            color = NoemaColors.InkMuted,
                        )
                        if (image.alt.isNotBlank()) {
                            Text(
                                image.alt,
                                Modifier.align(Alignment.BottomStart).padding(NoemaSpacing.Small)
                                    .background(NoemaColors.Canvas, NoemaShapes.Pill)
                                    .padding(horizontal = NoemaSpacing.Small, vertical = NoemaSpacing.ExtraSmall),
                                style = NoemaTypography.Micro,
                                color = NoemaColors.Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        TextButton(onClick = { onOpen(DeepLinkTarget.Library) }) { Text("全部图像 · ${gallery.totalCount} 张") }
    }
}

@Composable
private fun CardContainer(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(modifier.fillMaxWidth(), color = NoemaColors.Surface, shape = NoemaShapes.Card) {
        Column { content() }
    }
}

@Composable
private fun CardBody(onClick: () -> Unit, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
            .clickable(role = Role.Button, onClick = onClick).padding(NoemaSpacing.Content),
        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
    ) {
        content()
    }
}

@Composable
private fun FileSummary(payload: SkillUiPayload.DeliverableFile) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
        Badge(fileKind(payload.previewKind), NoemaColors.Canvas, NoemaColors.Ink)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall)) {
            Text(payload.displayName, style = NoemaTypography.BodySmall, color = NoemaColors.Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                "${fileSize(payload.byteCount)} · ${locationLabel(payload.locationState)} · ${verificationLabel(payload.verification)}",
                color = if (payload.verification == Verification.Failed) NoemaColors.Danger else NoemaColors.InkMuted,
                style = NoemaTypography.Micro,
            )
        }
        Text("›", color = NoemaColors.InkMuted)
    }
}

@Composable
private fun DiffSummary(payload: SkillUiPayload.CodeDiffSummary) {
    Text("文件变更", style = NoemaTypography.Body, color = NoemaColors.Ink)
    val added = payload.addedLines
    val removed = payload.removedLines
    Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        if (added != null && removed != null) {
            Badge("+$added 增行", NoemaColors.DiffAddInk, NoemaColors.DiffAddSurface)
            Badge("−$removed 删行", NoemaColors.DiffRemoveInk, NoemaColors.DiffRemoveSurface)
        } else {
            Badge("摘要对照", NoemaColors.InkMuted, NoemaColors.Canvas)
        }
    }
    Text(diffLabel(payload.status), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
}

@Composable
private fun CalendarSummary(payload: SkillUiPayload.CalendarReceipt, onOpenCalendar: ((String) -> Unit)?) {
    Text(calendarTitle(payload.operation), style = NoemaTypography.Body, color = NoemaColors.Ink)
    for (entry in payload.entries) {
        Text(entry.title, style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
        val time = calendarTime(entry)
        Text(time, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        if (onOpenCalendar != null) {
            TextButton(onClick = { onOpenCalendar(entry.eventRef) }, modifier = Modifier.semantics {
                contentDescription = "在日历中看 ${entry.title}"
            }) { Text("在日历中看") }
        }
    }
    val state = when (payload.outcome) {
        CalendarOutcome.Observed -> "查询结果"
        CalendarOutcome.Verified -> "回读已核验"
        CalendarOutcome.Mismatch -> "回读与预期不符"
        CalendarOutcome.EffectUnknown -> "等待核对结果"
    }
    Text("$state · ${payload.totalCount} 项", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
}

@Composable
private fun CuaSummary(payload: SkillUiPayload.CuaStepPreview) {
    Text(payload.targetAppLabel, style = NoemaTypography.Body, color = NoemaColors.Ink)
    Text("${cuaAction(payload.actionClass)} · ${payload.safeTargetLabel}", style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
    val decision = when (payload.decision) {
        DecisionKind.Allow -> "允许"
        DecisionKind.Ask -> "需确认"
        DecisionKind.Deny -> "已拦截"
    }
    val outcome = when (payload.effectState) {
        CuaEffectState.Proposed -> "预览"
        CuaEffectState.AwaitingApproval -> "等待本机确认"
        CuaEffectState.NotDispatched -> "尚未分发"
        CuaEffectState.Dispatched -> "已分发"
        CuaEffectState.Verified -> "效果已核验"
        CuaEffectState.HandedToUser -> "等待用户操作"
        CuaEffectState.EffectUnknown -> "等待核对结果"
    }
    Text(
        "$decision · $outcome · ${payload.elapsedMs} ms",
        style = NoemaTypography.Micro,
        color = if (payload.risk == CuaRisk.Blocked) NoemaColors.Danger else NoemaColors.InkMuted,
    )
}

@Composable
private fun Badge(label: String, ink: Color, background: Color) {
    Box(
        Modifier.sizeIn(minWidth = NoemaSpacing.ExtraLarge, minHeight = NoemaSpacing.Large)
            .background(background, NoemaShapes.Control).padding(NoemaSpacing.Small),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = ink, style = NoemaTypography.Action) }
}

fun verificationLabel(value: Verification): String = when (value) {
    Verification.Pending -> "待回读"
    Verification.Verified -> "SHA-256 已核验"
    Verification.Failed -> "回读校验失败"
}

fun fileKind(value: PreviewKind): String = when (value) {
    PreviewKind.Slides -> "PPTX"
    PreviewKind.Document -> "DOCX"
    PreviewKind.Workbook -> "XLSX"
    PreviewKind.Text -> "文本"
    PreviewKind.Image -> "图像"
    PreviewKind.Binary -> "文件"
}

fun fileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes 字节"
}

private fun locationLabel(value: LocationState): String = when (value) {
    LocationState.Memory -> "内存"
    LocationState.Draft -> "草稿"
    LocationState.Copy -> "副本"
    LocationState.Committed -> "已发布"
}

private fun diffLabel(status: DiffStatus): String = when (status) {
    DiffStatus.Draft -> "草稿"
    DiffStatus.ReadyForApproval -> "待确认"
    DiffStatus.Applying -> "正在写入"
    DiffStatus.AppliedVerified -> "已回读核验"
    DiffStatus.Conflict -> "版本冲突"
    DiffStatus.Skipped -> "已跳过"
    DiffStatus.Undone -> "已撤销"
    DiffStatus.EffectUnknown -> "等待对账"
}

private fun calendarTitle(operation: CalendarOperation): String = when (operation) {
    CalendarOperation.Query -> "日历查询"
    CalendarOperation.Create -> "新建日历事件"
    CalendarOperation.Update -> "日历事件变更"
    CalendarOperation.Delete -> "日历事件删除"
}

private fun calendarTime(entry: CalendarEntry): String = runCatching {
    val start = Instant.ofEpochMilli(entry.startUtc)
    val end = Instant.ofEpochMilli(entry.endUtc)
    if (entry.allDay) {
        val date = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC)
        "${date.format(start)} 至 ${date.format(end)}（全天，结束日不含）"
    } else {
        val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.of(entry.zoneId))
        "${format.format(start)} 至 ${format.format(end)} · ${entry.zoneId}"
    }
}.getOrElse { "时区或日期无法解析 · ${entry.zoneId}" }

private fun cuaAction(value: CuaActionClass): String = when (value) {
    CuaActionClass.Observe -> "观察"
    CuaActionClass.Scroll -> "滚动"
    CuaActionClass.Select -> "选择"
    CuaActionClass.Edit -> "编辑"
    CuaActionClass.Send -> "发送"
    CuaActionClass.Pay -> "支付"
    CuaActionClass.Transfer -> "转账"
    CuaActionClass.Delete -> "删除"
    CuaActionClass.GrantSensitivePermission -> "授予敏感权限"
    CuaActionClass.Handoff -> "人工接管"
    CuaActionClass.Unknown -> "未知操作"
}
