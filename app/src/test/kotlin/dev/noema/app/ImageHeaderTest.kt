package dev.noema.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

class ImageHeaderTest {
    @Test fun readsPngBoundsAndAccountsForTheFirstPixelAcrossATileBoundary() {
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII=")
        assertEquals(1 to 1, imageHeaderSize(png, "image/png"))
        assertEquals(255L, estimatedImageTokens(512, 512))
        assertEquals(425L, estimatedImageTokens(513, 512))
        assertNull(imageHeaderSize(png.copyOf(16), "image/png"))
        assertNull(imageHeaderSize(png, "image/jpeg"))
    }
}
