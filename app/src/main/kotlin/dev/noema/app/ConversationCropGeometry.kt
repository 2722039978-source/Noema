/*
 * Adapted from Compose-Cropper, Copyright (c) 2022 Smart Tool Factory (MIT).
 * DynamicCropState.kt and CropStateImpl.kt. See NOTICE.
 */
package dev.noema.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

internal fun fitCropImage(image: IntSize, viewport: IntSize): Rect {
    if (image.width <= 0 || image.height <= 0 || viewport.width <= 0 || viewport.height <= 0) return Rect.Zero
    val scale = minOf(viewport.width / image.width.toFloat(), viewport.height / image.height.toFloat())
    val width = (image.width * scale).roundToInt().coerceIn(1, viewport.width)
    val height = (image.height * scale).roundToInt().coerceIn(1, viewport.height)
    val left = ((viewport.width - width) / 2).toFloat()
    val top = ((viewport.height - height) / 2).toFloat()
    return Rect(left, top, left + width, top + height)
}

/** Invert the drawn image's offset and scale before cropping the full-resolution bitmap. */
internal fun sourceCropBounds(drawArea: Rect, overlay: Rect, original: IntSize): IntRect? {
    if (drawArea.isEmpty || overlay.isEmpty || original.width <= 0 || original.height <= 0) return null
    val visible = overlay.intersect(drawArea)
    if (visible.isEmpty) return null
    val widthRatio = original.width / drawArea.width
    val heightRatio = original.height / drawArea.height
    val left = ((visible.left - drawArea.left) * widthRatio).roundToInt().coerceIn(0, original.width - 1)
    val top = ((visible.top - drawArea.top) * heightRatio).roundToInt().coerceIn(0, original.height - 1)
    val right = ((visible.right - drawArea.left) * widthRatio).roundToInt().coerceIn(left + 1, original.width)
    val bottom = ((visible.bottom - drawArea.top) * heightRatio).roundToInt().coerceIn(top + 1, original.height)
    return IntRect(left, top, right, bottom)
}

internal fun beginCropDrag(rect: Rect, position: Offset, handleSize: Float): CropDrag? {
    val range = -handleSize / 2..handleSize
    val region = when {
        position.x - rect.left in range && position.y - rect.top in range -> CropRegion.TopLeft
        rect.right - position.x in range && position.y - rect.top in range -> CropRegion.TopRight
        rect.right - position.x in range && rect.bottom - position.y in range -> CropRegion.BottomRight
        position.x - rect.left in range && rect.bottom - position.y in range -> CropRegion.BottomLeft
        rect.contains(position) -> CropRegion.Inside
        else -> return null
    }
    return CropDrag(rect, region)
}

internal enum class CropRegion(val movesLeft: Boolean, val movesTop: Boolean) {
    TopLeft(true, true), TopRight(false, true), BottomRight(false, false), BottomLeft(true, false), Inside(false, false),
}

internal class CropDrag(private val start: Rect, private val region: CropRegion) {
    fun move(delta: Offset, drawArea: Rect, minimumSize: Float): Rect {
        if (region == CropRegion.Inside) {
            val x = delta.x.coerceIn(drawArea.left - start.left, drawArea.right - start.right)
            val y = delta.y.coerceIn(drawArea.top - start.top, drawArea.bottom - start.bottom)
            return start.translate(x, y)
        }
        // Start-relative movement preserves the upstream handle-to-touch offset.
        val minWidth = minimumSize.coerceAtMost(start.width)
        val minHeight = minimumSize.coerceAtMost(start.height)
        val left = if (region.movesLeft) (start.left + delta.x).coerceIn(drawArea.left, start.right - minWidth) else start.left
        val right = if (!region.movesLeft) (start.right + delta.x).coerceIn(start.left + minWidth, drawArea.right) else start.right
        val top = if (region.movesTop) (start.top + delta.y).coerceIn(drawArea.top, start.bottom - minHeight) else start.top
        val bottom = if (!region.movesTop) (start.bottom + delta.y).coerceIn(start.top + minHeight, drawArea.bottom) else start.bottom
        return Rect(left, top, right, bottom)
    }
}
