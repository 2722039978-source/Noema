package dev.noema.skills

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

enum class PayloadKind { ImageGallery, VectorChart, DeliverableFile, CodeDiffSummary, CalendarReceipt, CuaStepPreview }
enum class ChartType { Line, Bar }
enum class AxisKind { Number, UtcTime, Category }
enum class LocationState { Memory, Draft, Copy, Committed }
enum class Verification { Pending, Verified, Failed }
enum class PreviewKind { Slides, Document, Workbook, Text, Image, Binary }
enum class ChangeKind { Create, Replace, Delete }
enum class DiffRepresentation { Text, Binary }
enum class DiffStatus { Draft, ReadyForApproval, Applying, AppliedVerified, Conflict, Skipped, Undone, EffectUnknown }
enum class CalendarOperation { Query, Create, Update, Delete }
enum class CalendarOutcome { Observed, Verified, Mismatch, EffectUnknown }
enum class CuaActionClass { Observe, Scroll, Select, Edit, Send, Pay, Transfer, Delete, GrantSensitivePermission, Handoff, Unknown }
enum class CuaRisk { ReadOnly, Low, High, Blocked }
enum class DecisionKind { Allow, Ask, Deny }
enum class CuaEffectState { Proposed, AwaitingApproval, NotDispatched, Dispatched, Verified, HandedToUser, EffectUnknown }

@Serializable
data class GalleryImage(val assetId: String, val thumbRef: String, val widthPx: Int, val heightPx: Int, val alt: String) {
    init { require(widthPx > 0 && heightPx > 0) }
}

@Serializable
data class ChartAxis(val kind: AxisKind, val label: String, val unit: String, val categories: List<String> = emptyList()) {
    init { require((kind == AxisKind.Category) == categories.isNotEmpty()) }
    internal fun accepts(value: Double) = kind != AxisKind.Category ||
        (value == kotlin.math.floor(value) && value >= 0 && value < categories.size)
}

@Serializable
data class ChartPoint(val x: Double, val y: Double) {
    init { require(x.isFinite() && y.isFinite()) }
}

@Serializable
data class ChartSeries(val label: String, val points: List<ChartPoint>) {
    init { require(points.size in 1..64) }
}

@Serializable
data class CalendarEntry(
    val eventRef: String, val title: String, val startUtc: Long, val endUtc: Long,
    val zoneId: String, val allDay: Boolean,
    val description: String? = null, val location: String? = null, val recurrence: String? = null,
) {
    init { require(endUtc >= startUtc && zoneId.isNotBlank()) }
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface SkillUiPayload {
    val kind: PayloadKind

    @Serializable @SerialName("ImageGallery")
    data class ImageGallery(val galleryId: String, val items: List<GalleryImage>, val totalCount: Int) : SkillUiPayload {
        override val kind get() = PayloadKind.ImageGallery
        init { require(items.size in 1..8 && totalCount >= items.size && items.distinctBy { it.assetId }.size == items.size) }
    }

    @Serializable @SerialName("VectorChart")
    data class VectorChart(
        val artifactId: String, val chartType: ChartType, val title: String, val xAxis: ChartAxis,
        val yAxis: ChartAxis, val series: List<ChartSeries>, val accessibleSummary: String,
    ) : SkillUiPayload {
        override val kind get() = PayloadKind.VectorChart
        init {
            require(series.size in 1..8)
            require(series.all { s -> s.points.all { xAxis.accepts(it.x) && yAxis.accepts(it.y) } })
        }
    }

    @Serializable @SerialName("DeliverableFile")
    data class DeliverableFile(
        val artifactId: String, val displayName: String, val mime: String, val byteCount: Long,
        val sha256: String, val locationState: LocationState, val verification: Verification, val previewKind: PreviewKind,
    ) : SkillUiPayload {
        override val kind get() = PayloadKind.DeliverableFile
        init { require(byteCount >= 0 && SHA256_HEX.matches(sha256)) }
    }

    @Serializable @SerialName("CodeDiffSummary")
    data class CodeDiffSummary(
        val workspaceId: String, val opId: String, val changeKind: ChangeKind, val baseHash: String?,
        val proposedHash: String?, val addedLines: Int?, val removedLines: Int?,
        val representation: DiffRepresentation, val status: DiffStatus,
    ) : SkillUiPayload {
        override val kind get() = PayloadKind.CodeDiffSummary
        init {
            require((baseHash == null) == (changeKind == ChangeKind.Create))
            require((proposedHash == null) == (changeKind == ChangeKind.Delete))
            require(listOfNotNull(baseHash, proposedHash).all(SHA256_HEX::matches))
            if (representation == DiffRepresentation.Binary) require(addedLines == null && removedLines == null)
            else require(addedLines != null && addedLines >= 0 && removedLines != null && removedLines >= 0)
        }
    }

    @Serializable @SerialName("CalendarReceipt")
    data class CalendarReceipt(
        val operation: CalendarOperation, val entries: List<CalendarEntry>, val totalCount: Int,
        val verifiedAt: Long?, val outcome: CalendarOutcome, val receiptRef: String,
    ) : SkillUiPayload {
        override val kind get() = PayloadKind.CalendarReceipt
        init {
            require(entries.size <= 3 && totalCount >= entries.size)
            if (outcome == CalendarOutcome.Verified) require(verifiedAt != null && entries.isNotEmpty())
        }
    }

    @Serializable @SerialName("CuaStepPreview")
    data class CuaStepPreview(
        val sessionId: String, val stepId: String, val snapshotId: String, val targetAppLabel: String,
        val actionClass: CuaActionClass, val safeTargetLabel: String, val risk: CuaRisk,
        val decision: DecisionKind, val effectState: CuaEffectState, val elapsedMs: Long,
    ) : SkillUiPayload {
        override val kind get() = PayloadKind.CuaStepPreview
        init {
            require(elapsedMs >= 0)
            if (actionClass in setOf(CuaActionClass.Pay, CuaActionClass.Transfer, CuaActionClass.GrantSensitivePermission)) {
                require(effectState != CuaEffectState.Dispatched && effectState != CuaEffectState.Verified)
            }
        }
    }

    fun primaryTarget(turn: TurnRef, callId: String): DeepLinkTarget = when (this) {
        is ImageGallery -> DeepLinkTarget.Lightbox(galleryId, items.first().assetId)
        is VectorChart -> DeepLinkTarget.ArtifactPreview(artifactId)
        is DeliverableFile -> DeepLinkTarget.ArtifactPreview(artifactId)
        is CodeDiffSummary -> DeepLinkTarget.Diff(opId)
        is CalendarReceipt -> DeepLinkTarget.TurnAudit(turn.turnId, callId)
        is CuaStepPreview -> DeepLinkTarget.NodeAudit(snapshotId)
    }
}

internal val SHA256_HEX = Regex("[0-9a-f]{64}")

@Serializable
data class CardEnvelope(
    val major: Int, val minor: Int, val kind: PayloadKind, val cardId: String, val revision: Long,
    val turnId: String, val runId: String, val callId: String, val skillId: String, val payload: SkillUiPayload,
) {
    init { require(major == 1 && minor >= 0 && revision >= 0 && kind == payload.kind) }
}
