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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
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
                TextButton(onClick = audit) { Text(stringResource(R.string.card_turn_audit)) }
            }
        }
        is SkillUiPayload.DeliverableFile -> {
            CardContainer(modifier) {
                CardBody(primary) { FileSummary(payload) }
                TextButton(onClick = audit) { Text(stringResource(R.string.card_turn_receipt)) }
            }
        }
        is SkillUiPayload.CodeDiffSummary -> {
            CardContainer(modifier) {
                CardBody(primary) { DiffSummary(payload) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { onOpen(DeepLinkTarget.WorkspaceFiles(payload.workspaceId, card.turnId)) }) {
                        Text(stringResource(R.string.card_draft_queue))
                    }
                    TextButton(onClick = audit) { Text(stringResource(R.string.card_audit_and_undo)) }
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
                if (onOpenCuaCenter != null) TextButton(onClick = onOpenCuaCenter) { Text(stringResource(R.string.card_screen_controls)) }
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
                            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.card_view_image)) {
                                onOpen(DeepLinkTarget.Lightbox(gallery.galleryId, image.assetId))
                            },
                    ) {
                        if (thumbnail != null) thumbnail(gallery.galleryId, image, Modifier.matchParentSize())
                        else Text(
                            stringResource(R.string.card_image_preview_unavailable),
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
        TextButton(onClick = { onOpen(DeepLinkTarget.Library) }) { Text(stringResource(R.string.card_all_images, gallery.totalCount)) }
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
    Text(stringResource(R.string.card_file_changes), style = NoemaTypography.Body, color = NoemaColors.Ink)
    val added = payload.addedLines
    val removed = payload.removedLines
    Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        if (added != null && removed != null) {
            Badge(stringResource(R.string.card_diff_added, added), NoemaColors.DiffAddInk, NoemaColors.DiffAddSurface)
            Badge(stringResource(R.string.card_diff_removed, removed), NoemaColors.DiffRemoveInk, NoemaColors.DiffRemoveSurface)
        } else {
            Badge(stringResource(R.string.card_compare_digests), NoemaColors.InkMuted, NoemaColors.Canvas)
        }
    }
    Text(diffLabel(payload.status), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
}

@Composable
private fun CalendarSummary(payload: SkillUiPayload.CalendarReceipt, onOpenCalendar: ((String) -> Unit)?) {
    val context = LocalContext.current
    Text(calendarTitle(payload.operation), style = NoemaTypography.Body, color = NoemaColors.Ink)
    for (entry in payload.entries) {
        Text(entry.title, style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
        val time = calendarTime(context, entry)
        Text(time, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        if (onOpenCalendar != null) {
            TextButton(onClick = { onOpenCalendar(entry.eventRef) }, modifier = Modifier.semantics {
                contentDescription = context.getString(R.string.card_calendar_entry, entry.title)
            }) { Text(stringResource(R.string.card_open_in_calendar)) }
        }
    }
    val state = when (payload.outcome) {
        CalendarOutcome.Observed -> stringResource(R.string.card_query_result)
        CalendarOutcome.Verified -> stringResource(R.string.card_result_verified)
        CalendarOutcome.Mismatch -> stringResource(R.string.card_verification_mismatch)
        CalendarOutcome.EffectUnknown -> stringResource(R.string.card_needs_reconciliation)
    }
    Text(stringResource(R.string.card_count_results, state, payload.totalCount), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
}

@Composable
private fun CuaSummary(payload: SkillUiPayload.CuaStepPreview) {
    Text(payload.targetAppLabel, style = NoemaTypography.Body, color = NoemaColors.Ink)
    Text("${cuaAction(payload.actionClass)} · ${payload.safeTargetLabel}", style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
    val decision = when (payload.decision) {
        DecisionKind.Allow -> stringResource(R.string.card_allowed)
        DecisionKind.Ask -> stringResource(R.string.card_confirmation_required)
        DecisionKind.Deny -> stringResource(R.string.card_blocked)
    }
    val outcome = when (payload.effectState) {
        CuaEffectState.Proposed -> stringResource(R.string.card_preview)
        CuaEffectState.AwaitingApproval -> stringResource(R.string.card_waiting_for_confirmation)
        CuaEffectState.NotDispatched -> stringResource(R.string.card_not_dispatched)
        CuaEffectState.Dispatched -> stringResource(R.string.card_dispatched)
        CuaEffectState.Verified -> stringResource(R.string.card_effect_verified)
        CuaEffectState.HandedToUser -> stringResource(R.string.card_waiting_for_user)
        CuaEffectState.EffectUnknown -> stringResource(R.string.card_needs_reconciliation)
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

@Composable
fun verificationLabel(value: Verification): String = when (value) {
    Verification.Pending -> stringResource(R.string.card_awaiting_verification)
    Verification.Verified -> stringResource(R.string.card_sha_256_verified)
    Verification.Failed -> stringResource(R.string.card_verification_failed)
}

@Composable
fun fileKind(value: PreviewKind): String = when (value) {
    PreviewKind.Slides -> "PPTX"
    PreviewKind.Document -> "DOCX"
    PreviewKind.Workbook -> "XLSX"
    PreviewKind.Text -> stringResource(R.string.card_text)
    PreviewKind.Image -> stringResource(R.string.card_image)
    PreviewKind.Binary -> stringResource(R.string.card_file)
}

@Composable
fun fileSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
    bytes >= 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> stringResource(R.string.card_byte_count, bytes)
}

@Composable
private fun locationLabel(value: LocationState): String = when (value) {
    LocationState.Memory -> stringResource(R.string.card_in_memory)
    LocationState.Draft -> stringResource(R.string.card_draft)
    LocationState.Copy -> stringResource(R.string.card_copy)
    LocationState.Committed -> stringResource(R.string.card_published)
}

@Composable
private fun diffLabel(status: DiffStatus): String = when (status) {
    DiffStatus.Draft -> stringResource(R.string.card_draft)
    DiffStatus.ReadyForApproval -> stringResource(R.string.card_awaiting_approval)
    DiffStatus.Applying -> stringResource(R.string.card_writing)
    DiffStatus.AppliedVerified -> stringResource(R.string.card_verified)
    DiffStatus.Conflict -> stringResource(R.string.card_version_conflict)
    DiffStatus.Skipped -> stringResource(R.string.card_skipped)
    DiffStatus.Undone -> stringResource(R.string.card_undone)
    DiffStatus.EffectUnknown -> stringResource(R.string.card_awaiting_reconciliation)
}

@Composable
private fun calendarTitle(operation: CalendarOperation): String = when (operation) {
    CalendarOperation.Query -> stringResource(R.string.card_calendar_query)
    CalendarOperation.Create -> stringResource(R.string.card_create_calendar_event)
    CalendarOperation.Update -> stringResource(R.string.card_change_calendar_event)
    CalendarOperation.Delete -> stringResource(R.string.card_delete_calendar_event)
}

private fun calendarTime(context: android.content.Context, entry: CalendarEntry): String = runCatching {
    val start = Instant.ofEpochMilli(entry.startUtc)
    val end = Instant.ofEpochMilli(entry.endUtc)
    if (entry.allDay) {
        val date = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC)
        context.getString(R.string.card_all_day, date.format(start), date.format(end))
    } else {
        val format = DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.SHORT).withLocale(context.resources.configuration.locales[0]).withZone(ZoneId.of(entry.zoneId))
        context.getString(R.string.card_timed, format.format(start), format.format(end), entry.zoneId)
    }
}.getOrElse { context.getString(R.string.card_invalid_time, entry.zoneId) }

@Composable
private fun cuaAction(value: CuaActionClass): String = when (value) {
    CuaActionClass.Observe -> stringResource(R.string.card_observe)
    CuaActionClass.Scroll -> stringResource(R.string.card_scroll)
    CuaActionClass.Select -> stringResource(R.string.card_select)
    CuaActionClass.Edit -> stringResource(R.string.card_edit)
    CuaActionClass.Send -> stringResource(R.string.card_send)
    CuaActionClass.Pay -> stringResource(R.string.card_pay)
    CuaActionClass.Transfer -> stringResource(R.string.card_transfer)
    CuaActionClass.Delete -> stringResource(R.string.card_delete)
    CuaActionClass.GrantSensitivePermission -> stringResource(R.string.card_grant_sensitive_permission)
    CuaActionClass.Handoff -> stringResource(R.string.card_manual_action)
    CuaActionClass.Unknown -> stringResource(R.string.card_unknown_action)
}
