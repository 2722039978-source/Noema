package dev.noema.app

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConversationCropGeometryTest {
    @Test fun mapsHorizontallyLetterboxedPreviewBackToOriginalPixels() {
        val drawArea = fitCropImage(IntSize(1600, 800), IntSize(400, 400))
        assertEquals(Rect(0f, 100f, 400f, 300f), drawArea)
        assertEquals(IntRect(200, 100, 1400, 700),
            sourceCropBounds(drawArea, Rect(50f, 125f, 350f, 275f), IntSize(1600, 800)))
    }

    @Test fun mapsVerticallyLetterboxedPreviewAndClampsToTheOriginal() {
        val drawArea = fitCropImage(IntSize(500, 1000), IntSize(420, 400))
        assertEquals(Rect(110f, 0f, 310f, 400f), drawArea)
        assertEquals(IntRect(0, 0, 500, 1000),
            sourceCropBounds(drawArea, Rect(20f, -5f, 400f, 410f), IntSize(500, 1000)))
        assertNull(sourceCropBounds(drawArea, Rect(0f, 0f, 40f, 400f), IntSize(500, 1000)))
    }

    @Test fun edgePixelRoundingKeepsTheSelectionWithinAnOddSizedBitmap() {
        val drawArea = fitCropImage(IntSize(413, 311), IntSize(215, 215))
        assertEquals(IntRect(0, 0, 413, 311), sourceCropBounds(drawArea, drawArea, IntSize(413, 311)))
    }

    @Test fun movingCornersPreservesTheOppositeCornerAndDoesNotJumpToTouchPosition() {
        val drawArea = Rect(0f, 0f, 400f, 400f)
        val overlay = Rect(50f, 50f, 350f, 350f)
        val drag = requireNotNull(beginCropDrag(overlay, Offset(57f, 65f), 24f))
        assertEquals(overlay, drag.move(Offset.Zero, drawArea, 32f))
        assertEquals(Rect(100f, 90f, 350f, 350f), drag.move(Offset(50f, 40f), drawArea, 32f))
        assertEquals(Rect(318f, 318f, 350f, 350f), drag.move(Offset(600f, 600f), drawArea, 32f))
    }

    @Test fun draggingInsideClampsTheEntireRectangleToTheImage() {
        val drawArea = Rect(0f, 0f, 400f, 400f)
        val overlay = Rect(50f, 50f, 350f, 350f)
        val drag = requireNotNull(beginCropDrag(overlay, Offset(200f, 200f), 24f))
        assertEquals(Rect(100f, 0f, 400f, 300f), drag.move(Offset(300f, -140f), drawArea, 32f))
        assertNull(beginCropDrag(overlay, Offset(0f, 0f), 24f))
    }
}
