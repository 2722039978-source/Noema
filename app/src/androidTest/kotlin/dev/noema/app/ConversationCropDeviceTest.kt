package dev.noema.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.compose.ui.geometry.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConversationCropDeviceTest {
    @Test fun selectsTheOriginalPixelsAndLeavesTheDraftSourceAvailable() = runBlocking {
        val source = Bitmap.createBitmap(16, 8, Bitmap.Config.ARGB_8888)
        for (y in 0 until source.height) for (x in 0 until source.width) {
            source.setPixel(x, y, if (x < 8) Color.RED else Color.BLUE)
        }
        val original = importConversationImage(source)
        val cropped = cropConversationImage(original, Rect(0f, 100f, 160f, 180f), Rect(80f, 120f, 160f, 150f))
        val decoded = requireNotNull(BitmapFactory.decodeByteArray(cropped.bytes, 0, cropped.bytes.size))
        try {
            assertEquals(8, decoded.width)
            assertEquals(3, decoded.height)
            assertEquals(Color.BLUE, decoded.getPixel(0, 0))
            val originalPreview = requireNotNull(BitmapFactory.decodeByteArray(original.bytes, 0, original.bytes.size))
            try {
                assertEquals(16, originalPreview.width)
                assertEquals(Color.RED, originalPreview.getPixel(0, 0))
            } finally {
                originalPreview.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }
}
