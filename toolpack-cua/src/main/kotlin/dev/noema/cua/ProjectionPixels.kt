package dev.noema.cua

import java.nio.ByteBuffer

internal val MaskedPixel = 0xFF101318.toInt()
internal const val MaxProjectionSide = 1024
internal const val MaxProjectionPng = 512 * 1024

internal data class ProjectionSize(val width: Int, val height: Int) {
    init { require(width in 1..MaxProjectionSide && height in 1..MaxProjectionSide) }
}

internal fun projectionSize(width: Int, height: Int): ProjectionSize {
    require(width > 0 && height > 0)
    val limit = maxOf(width, height, MaxProjectionSide)
    return ProjectionSize(
        (width.toLong() * MaxProjectionSide / limit).toInt().coerceAtLeast(1),
        (height.toLong() * MaxProjectionSide / limit).toInt().coerceAtLeast(1),
    )
}

internal class RgbaProjectionPlane private constructor(
    val size: ProjectionSize,
    private val stride: Int,
    private val data: ByteBuffer,
) {
    fun argb(x: Int, y: Int): Int {
        val start = y * stride + x * 4
        fun channel(offset: Int) = data.get(start + offset).toInt() and 255
        return (channel(3) shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
    }

    companion object {
        fun validate(size: ProjectionSize, rowStride: Int, pixelStride: Int, buffer: ByteBuffer): RgbaProjectionPlane? {
            if (pixelStride != 4 || rowStride < size.width * pixelStride) return null
            val required = (size.height - 1L) * rowStride + size.width * pixelStride
            if (required > buffer.remaining()) return null
            return RgbaProjectionPlane(size, rowStride, buffer.asReadOnlyBuffer().slice())
        }
    }
}

internal data class ProjectionTile(val left: Int, val top: Int, val right: Int, val bottom: Int, val color: Int) {
    init { require(left in 0..999 && top in 0..999 && right in (left + 1)..1000 && bottom in (top + 1)..1000) }

    fun coverage(size: ProjectionSize) = TileCoverage(
        left * size.width / 1000, top * size.height / 1000, right * size.width / 1000, bottom * size.height / 1000,
    )
}

internal data class TileCoverage(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val nonempty get() = right > left && bottom > top
    inline fun visit(visitPixel: (Int, Int) -> Unit) {
        for (y in top until bottom) for (x in left until right) visitPixel(x, y)
    }
}

/** The fixture paints these opaque regions with a margin so uniform system scaling preserves interior pixels. */
internal object ProjectionFixtureTemplate {
    const val PackageName = "dev.noema.cua.test"
    private val anchors = listOf(
        ProjectionTile(143, 186, 194, 217, 0xFF3166CC.toInt()),
        ProjectionTile(242, 186, 293, 217, 0xFFE3A52F.toInt()),
        ProjectionTile(341, 186, 392, 217, 0xFF2B8950.toInt()),
    )
    private val icons = listOf(
        listOf(ProjectionTile(425, 374, 529, 451, 0xFFAA55CC.toInt()), ProjectionTile(539, 374, 604, 451, 0xFFF5D064.toInt())),
        listOf(ProjectionTile(425, 374, 529, 451, 0xFF219EAD.toInt()), ProjectionTile(539, 374, 604, 451, 0xFFFF5566.toInt())),
    )

    fun paintAreas(variant: Int): List<ProjectionTile> = anchors + icons[variant]

    fun mask(frame: RgbaProjectionPlane): IntArray? {
        val size = frame.size
        if (size.width < 160 || size.height < 160 || !anchors.all { matches(frame, it) }) return null
        val pattern = icons.singleOrNull { tiles -> tiles.all { matches(frame, it) } } ?: return null
        val output = IntArray(size.width * size.height) { MaskedPixel }
        (anchors + pattern).forEach { tile ->
            tile.coverage(size).visit { x, y -> output[y * size.width + x] = frame.argb(x, y) }
        }
        return output
    }

    private fun matches(frame: RgbaProjectionPlane, tile: ProjectionTile): Boolean {
        val bounds = tile.coverage(frame.size)
        if (!bounds.nonempty) return false
        bounds.visit { x, y -> if (frame.argb(x, y) != tile.color) return false }
        return true
    }
}
