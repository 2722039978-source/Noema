package dev.noema.app

import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.design.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WenKaiFallbackTest {
    @Test fun rareHanGlyphRendersThroughAndroidFallbackOnBothWenKaiFaces() {
        // The pinned font recipe verifies both bundled faces lack U+9F98.
        val rare = "\u9F98"
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        assertTrue("The system fallback must provide U+9F98", paint.hasGlyph(rare))
        for (fontId in listOf(R.font.wenkai_regular, R.font.wenkai_medium)) {
            paint.typeface = resources.getFont(fontId)
            assertTrue("The shipped WenKai face must fall back for U+9F98", paint.hasGlyph(rare))
            assertTrue("The shipped WenKai face must render the common UI text", paint.hasGlyph("\u4ECA"))
        }
    }
}
