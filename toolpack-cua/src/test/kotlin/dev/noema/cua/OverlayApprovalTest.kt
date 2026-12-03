package dev.noema.cua

import dev.noema.skills.CuaActionClass
import org.junit.Assert.*
import org.junit.Test

class OverlayApprovalTest {
    @Test fun approvalNeedsOneCompleteGestureFromTheSamePhysicalFinger() {
        val guard = OverlayPressGuard(6f)
        fun up() = guard.up(2, 1, 10f, 10f, 200L, trusted = true)
        fun down() = guard.down(2, 1, 10f, 10f, 100L, trusted = true)
        assertFalse(up())
        down()
        assertTrue(up())
        assertFalse(up())
        down()
        assertFalse(guard.up(3, 1, 10f, 10f, 200L, trusted = true))
        down()
        assertFalse(guard.up(2, 0, 10f, 10f, 200L, trusted = true))
        down()
        assertFalse(guard.up(2, 1, 18f, 10f, 200L, trusted = true))
        down()
        assertFalse(guard.up(2, 1, 10f, 10f, 1700L, trusted = true))
    }

    @Test fun obscurationVirtualSourcesAndCancelledTouchesCannotCompleteAReview() {
        val guard = OverlayPressGuard(6f)
        guard.down(2, 0, 0f, 0f, 100L, trusted = false)
        assertFalse(guard.up(2, 0, 0f, 0f, 120L, trusted = true))
        guard.down(2, 0, 0f, 0f, 100L, trusted = true)
        assertFalse(guard.up(2, 0, 0f, 0f, 120L, trusted = false))
        guard.down(0, 0, 0f, 0f, 100L, trusted = true)
        assertFalse(guard.up(0, 0, 0f, 0f, 120L, trusted = true))
        guard.down(2, 0, 0f, 0f, 100L, trusted = true)
        guard.reset()
        assertFalse(guard.up(2, 0, 0f, 0f, 120L, trusted = true))
    }

    @Test fun sendAndDeleteMustIdentifyTheObservedEntityAndPreserveTheEffect() {
        assertEquals("发送给 Alice", overlayReviewEntity(CuaActionClass.Send, "发送", "发送给 Alice"))
        assertEquals("Delete file notes.txt", overlayReviewEntity(CuaActionClass.Delete, "Delete file notes.txt", null))
        assertNull(overlayReviewEntity(CuaActionClass.Send, "发送", null))
        assertNull(overlayReviewEntity(CuaActionClass.Delete, "Delete file selected", null))
        assertNull(overlayReviewEntity(CuaActionClass.Delete, "Delete file notes.txt…", null))
        assertNull(overlayReviewEntity(CuaActionClass.Delete, "Delete file transfer", null))
        assertNull(overlayReviewEntity(CuaActionClass.Delete, "发送给 Alice", null))
        assertNull(overlayReviewEntity(CuaActionClass.Send, "Send to Alice\\u202e", null))
        assertNull(overlayReviewEntity(CuaActionClass.Send, "Send to Alice\u202e", null))
    }
}
