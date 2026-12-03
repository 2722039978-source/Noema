package dev.noema.cua

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.view.Display
import androidx.annotation.RequiresApi
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

internal const val CUA_SCREENSHOT_INTERVAL_MS = 1_100L

internal fun screenshotDelayMs(previous: Long?, now: Long): Long =
    previous?.let { (CUA_SCREENSHOT_INTERVAL_MS - (now - it)).coerceAtLeast(0L) } ?: 0L

internal data class PublicMark(val id: String, val area: NodeBounds, val label: String)

internal data class CuaScreenshotPlan(
    val display: NodeBounds,
    val rotation: Int,
    val visibleAreas: List<NodeBounds>,
    val masks: Set<NodeBounds>,
    val marks: List<PublicMark> = emptyList(),
)

internal fun screenshotPlan(window: LocalWindow, tree: LocalWindow.Collection, overlay: NodeBounds): CuaScreenshotPlan? {
    val display = window.displayBounds ?: return null
    if (window.screenshotViewport.isEmpty() || !tree.screenshotAllowed) {
        return null
    }
    val visibleAreas = screenshotVisibleAreas(window.screenshotViewport, tree)
    val masks = buildSet {
        add(overlay)
        addAll(window.screenshotOcclusions)
        addAll(tree.pixelOnlyMasks)
        tree.masked.mapTo(this) { it.bounds }
        tree.hitCandidates.filter { it.role == CuaNodeRole.Input || it.hazard != null }.mapNotNullTo(this) { it.bounds }
    }
    val marks = publicMarks(tree, window.screenshotViewport, masks)
    if (visibleAreas.isEmpty() && marks.isEmpty()) return null
    return CuaScreenshotPlan(display, window.rotation, visibleAreas, masks, marks)
}

/** The numbers are snapshot node references. Never draw a label over a clipped or redacted region. */
internal fun publicMarks(tree: LocalWindow.Collection, viewport: List<NodeBounds>, masks: Set<NodeBounds>): List<PublicMark> =
    tree.candidates.mapNotNull { (id, candidate) ->
        val box = candidate.bounds ?: return@mapNotNull null
        if (!candidate.clickable || candidate.editable || candidate.hazard != null ||
            candidate.label.isBlank() || masks.any(box::overlaps) ||
            viewport.none { it.intersection(box) == box }) return@mapNotNull null
        PublicMark(id, box, candidate.label)
    }

internal fun screenshotVisibleAreas(viewport: List<NodeBounds>, tree: LocalWindow.Collection): List<NodeBounds> {
    if (tree.coordinateWindowProven && tree.proofComplete) return viewport
    // When protected branches may be hidden by the platform, only positively identified public leaves lend pixels.
    val leaves = tree.hitCandidates.mapNotNull { it.publicPixelBounds }
    return viewport.flatMap { visible -> leaves.mapNotNull(visible::intersection) }.distinct()
}

internal sealed interface CuaScreenshotRead {
    data class Frame(val bitmap: Bitmap, val timestamp: Long) : CuaScreenshotRead
    data object IntervalTooShort : CuaScreenshotRead
    data object Unavailable : CuaScreenshotRead
}

@RequiresApi(30)
internal suspend fun NoemaAccessibilityService.readDisplayScreenshot(
    allow: (request: () -> Unit) -> Boolean,
): CuaScreenshotRead = suspendCancellableCoroutine { continuation ->
    val callback = object : AccessibilityService.TakeScreenshotCallback {
        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
            val bitmap = screenshot.hardwareBuffer.use { buffer ->
                if (!continuation.isActive) null
                else runCatching {
                    val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace) ?: return@runCatching null
                    try {
                        wrapped.copy(Bitmap.Config.ARGB_8888, true)
                    } finally {
                        wrapped.recycle()
                    }
                }.getOrNull()
            }
            if (bitmap == null) continuation.resume(CuaScreenshotRead.Unavailable)
            else continuation.resume(CuaScreenshotRead.Frame(bitmap, screenshot.timestamp)) { _, frame, _ ->
                (frame as CuaScreenshotRead.Frame).bitmap.recycle()
            }
        }

        override fun onFailure(errorCode: Int) {
            continuation.resume(if (errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT)
                CuaScreenshotRead.IntervalTooShort else CuaScreenshotRead.Unavailable)
        }
    }
    val requested = runCatching {
        allow { takeScreenshot(Display.DEFAULT_DISPLAY, Executor { it.run() }, callback) }
    }.getOrDefault(false)
    if (!requested) continuation.resume(CuaScreenshotRead.Unavailable)
}

/** Mask the software copy before resampling so filter taps cannot read the original private pixels. */
internal fun encodeCuaScreenshot(raw: Bitmap, plan: CuaScreenshotPlan): ByteArray? {
    if (plan.display.left != 0 || plan.display.top != 0 ||
        raw.width != plan.display.width || raw.height != plan.display.height || !raw.isMutable
    ) return null
    val display = Rect(0, 0, raw.width, raw.height)
    val masked = Region(display)
    plan.visibleAreas.forEach { masked.op(it.toRect(), Region.Op.DIFFERENCE) }
    plan.masks.forEach { it.intersection(plan.display)?.let { rect -> masked.op(rect.toRect(), Region.Op.UNION) } }
    if (masked.isRect && masked.bounds == display && plan.marks.isEmpty()) return null

    val canvas = Canvas(raw)
    val pixel = Paint().apply { color = Color.BLACK }
    val bounds = Rect()
    val overlays = RegionIterator(masked)
    while (overlays.next(bounds)) canvas.drawRect(bounds, pixel)
    if (!hasVisiblePixels(raw) && plan.marks.isEmpty()) return null
    val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2f; textSize = 18f }
    plan.marks.forEach { mark ->
        val box = mark.area.toRect()
        val save = canvas.save()
        try {
            canvas.clipRect(box)
            ink.color = Color.WHITE
            ink.style = Paint.Style.STROKE
            canvas.drawRect(box, ink)
            ink.style = Paint.Style.FILL
            val label = mark.id + " " + mark.label
            ink.color = Color.BLACK
            canvas.drawRect(box.left.toFloat(), box.top.toFloat(), box.left + ink.measureText(label) + 6f,
                box.top + 24f, ink)
            ink.color = Color.WHITE
            canvas.drawText(label, box.left + 3f, box.top + 19f, ink)
        } finally { canvas.restoreToCount(save) }
    }

    val longEdge = maxOf(raw.width, raw.height)
    for (limit in intArrayOf(1080, 864, 690, 552, 441)) {
        val scaled = if (longEdge > limit) Bitmap.createScaledBitmap(raw,
            (raw.width.toLong() * limit / longEdge).toInt().coerceAtLeast(1),
            (raw.height.toLong() * limit / longEdge).toInt().coerceAtLeast(1), true) else raw
        try {
            val output = ByteArrayOutputStream()
            for (quality in intArrayOf(84, 74, 64, 54, 44, 34)) {
                output.reset()
                if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, output) && output.size() <= MAX_JPEG_BYTES) {
                    return output.toByteArray()
                }
            }
        } finally {
            if (scaled !== raw) scaled.recycle()
        }
        if (scaled === raw) break
    }
    return null
}

private fun hasVisiblePixels(bitmap: Bitmap): Boolean {
    for (row in 0..16) for (column in 0..16) {
        val pixel = bitmap.getPixel((bitmap.width - 1) * column / 16, (bitmap.height - 1) * row / 16)
        if (Color.red(pixel) > 8 || Color.green(pixel) > 8 || Color.blue(pixel) > 8) return true
    }
    return false
}

private fun NodeBounds.toRect() = Rect(left, top, right, bottom)

private const val MAX_JPEG_BYTES = 180_000
