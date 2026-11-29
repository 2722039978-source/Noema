package dev.noema.cua

import kotlin.math.roundToInt

internal data class OverlayScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = (right - left).coerceAtLeast(0)
    val height get() = (bottom - top).coerceAtLeast(0)
}

internal data class OverlayPixels(val x: Int, val y: Int)

internal class OverlayGeometry(private val usable: OverlayScreenRect, width: Int, height: Int) {
    private val horizontal = (usable.width - width).coerceAtLeast(0)
    private val vertical = (usable.height - height).coerceAtLeast(0)

    fun place(position: OverlayPosition) = OverlayPixels(
        usable.left + (position.x * horizontal).roundToInt(),
        usable.top + (position.y * vertical).roundToInt(),
    )

    fun move(position: OverlayPosition, dx: Float, dy: Float): OverlayPosition = OverlayPosition(
        if (horizontal == 0) position.x else (position.x + dx / horizontal).coerceIn(0f, 1f),
        if (vertical == 0) position.y else (position.y + dy / vertical).coerceIn(0f, 1f),
    )
}
