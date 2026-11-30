package dev.noema.cua

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class AccessibilityScreenshotPixelsDeviceTest {
    @Test fun jpegMasksOtherWindowsAndPrivateRegionsBeforeEncoding() {
        val raw = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        try {
            raw.eraseColor(Color.MAGENTA)
            Canvas(raw).drawRect(20f, 30f, 220f, 300f, Paint().apply { color = Color.GREEN })
            val plan = CuaScreenshotPlan(
                NodeBounds(0, 0, 240, 320), 0, listOf(NodeBounds(20, 30, 220, 300)),
                setOf(NodeBounds(20, 240, 220, 300), NodeBounds(30, 60, 110, 120), NodeBounds(140, 60, 210, 125)),
            )
            val jpeg = checkNotNull(encodeCuaScreenshot(raw, plan))
            val decoded = checkNotNull(BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size))
            try {
                assertEquals(240, decoded.width)
                assertEquals(320, decoded.height)
                assertTrue(Color.green(decoded.getPixel(115, 170)) >= 220)
                for ((x, y) in listOf(7 to 130, 120 to 15, 110 to 270, 70 to 95, 171 to 96)) {
                    val color = decoded.getPixel(x, y)
                    assertTrue("Masked pixel $x,$y", Color.red(color) <= 8 && Color.green(color) <= 8 && Color.blue(color) <= 8)
                }
            } finally {
                decoded.recycle()
            }
        } finally {
            raw.recycle()
        }
    }

    @Test fun noisyFramesHaveA1080PixelLongEdgeAndABoundedJpeg() {
        val width = 1_260
        val height = 1_680
        val raw = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val random = Random(712)
            val pixels = IntArray(width * height) { random.nextInt() or Color.BLACK }
            raw.setPixels(pixels, 0, width, 0, 0, width, height)
            val display = NodeBounds(0, 0, width, height)
            val jpeg = checkNotNull(encodeCuaScreenshot(raw, CuaScreenshotPlan(display, 0, listOf(display), emptySet())))
            assertTrue(jpeg.size in 1..180_000)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            assertTrue(bounds.outHeight in 1..1080)
            assertEquals(bounds.outHeight * 3 / 4, bounds.outWidth)
        } finally {
            raw.recycle()
        }
    }
}
