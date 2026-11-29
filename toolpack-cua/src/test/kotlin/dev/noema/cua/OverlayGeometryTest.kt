package dev.noema.cua

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayGeometryTest {
    @Test
    fun dragClampsAtInsetsAndFractionalPositionSurvivesRotation() {
        val portrait = OverlayGeometry(OverlayScreenRect(16, 25, 384, 721), width = 104, height = 56)
        assertEquals(OverlayPixels(280, 665), portrait.place(OverlayPosition(1f, 1f)))
        val clamped = portrait.move(OverlayPosition(.5f, .5f), -1200f, 1200f)
        assertEquals(OverlayPosition(0f, 1f), clamped)
        assertEquals(OverlayPixels(16, 665), portrait.place(clamped))

        val landscape = OverlayGeometry(OverlayScreenRect(62, 12, 720, 368), width = 210, height = 95)
        assertEquals(OverlayPixels(62, 273), landscape.place(clamped))
        assertEquals(OverlayPixels(286, 143), landscape.place(OverlayPosition(.5f, .5f)))
    }

    @Test
    fun expandedPanelKeepsItsPositionWhenNoExtraTravelFits() {
        val cramped = OverlayGeometry(OverlayScreenRect(18, 22, 258, 150), width = 320, height = 200)
        assertEquals(OverlayPixels(18, 22), cramped.place(OverlayPosition(.25f, .75f)))
        assertEquals(OverlayPosition(.25f, .75f), cramped.move(OverlayPosition(.25f, .75f), 999f, -999f))
    }
}
