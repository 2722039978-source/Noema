package dev.noema.cua

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.nio.ByteBuffer

class ProjectionPixelsTest {
    private val size = ProjectionSize(360, 765)
    private val stride = size.width * 4 + 40
    private val secretColor = 0xFFCAF123.toInt()

    @Test fun exactSameFramePixelsShowTwoActualPublicVariantsAndMaskOutside() {
        val frames = (0..1).map { variant ->
            val raw = fixture(variant)
            val reader = RgbaProjectionPlane.validate(size, stride, 4, raw)!!
            val masked = ProjectionFixtureTemplate.mask(reader)!!
            val expected = IntArray(size.width * size.height) { MaskedPixel }
            ProjectionFixtureTemplate.paintAreas(variant).forEach { tile ->
                tile.coverage(size).visit { x, y ->
                    expected[y * size.width + x] = reader.argb(x, y)
                }
            }
            assertArrayEquals(expected, masked)
            assertFalse(secretColor in masked.asIterable())
            masked
        }
        assertFalse(frames[0].contentEquals(frames[1]))
    }

    @Test fun rejectsAnchorMismatchAndIncompleteVariant() {
        val reference = fixture(0)
        val anchor = ProjectionFixtureTemplate.paintAreas(0).first().coverage(size)
        write(reference, anchor.left, anchor.top, MaskedPixel)
        assertNull(ProjectionFixtureTemplate.mask(RgbaProjectionPlane.validate(size, stride, 4, reference)!!))

        val mixed = fixture(0)
        val secondVariant = ProjectionFixtureTemplate.paintAreas(1).last()
        secondVariant.coverage(size).visit { x, y -> write(mixed, x, y, secondVariant.color) }
        assertNull(ProjectionFixtureTemplate.mask(RgbaProjectionPlane.validate(size, stride, 4, mixed)!!))
    }

    @Test fun rejectsShortOrIncorrectStrideButAcceptsAnUnpaddedLastRow() {
        val necessary = (size.height - 1) * stride + size.width * 4
        assertNotNull(RgbaProjectionPlane.validate(size, stride, 4, ByteBuffer.allocate(necessary)))
        assertNull(RgbaProjectionPlane.validate(size, stride, 4, ByteBuffer.allocate(necessary - 1)))
        assertNull(RgbaProjectionPlane.validate(size, stride, 3, ByteBuffer.allocate(necessary)))
        assertEquals(ProjectionSize(460, 1024), projectionSize(1080, 2400))
    }

    private fun fixture(variant: Int): ByteBuffer {
        val frame = ByteBuffer.allocateDirect(stride * size.height)
        for (y in 0 until size.height) for (x in 0 until size.width) write(frame, x, y, secretColor)
        ProjectionFixtureTemplate.paintAreas(variant).forEach { tile ->
            tile.coverage(size).visit { x, y -> write(frame, x, y, tile.color) }
        }
        return frame
    }

    private fun write(buffer: ByteBuffer, x: Int, y: Int, argb: Int) {
        val offset = y * stride + x * 4
        buffer.put(offset, (argb ushr 16).toByte())
        buffer.put(offset + 1, (argb ushr 8).toByte())
        buffer.put(offset + 2, argb.toByte())
        buffer.put(offset + 3, (argb ushr 24).toByte())
    }
}
