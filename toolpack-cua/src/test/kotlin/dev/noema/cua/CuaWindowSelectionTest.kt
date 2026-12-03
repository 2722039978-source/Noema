package dev.noema.cua

import org.junit.Assert.*
import org.junit.Test

class CuaWindowSelectionTest {
    private val target = "sample.target"
    private val activity = CuaWindowFacts(1, 1, CuaWindowKind.Application, true, target, true)
    private val overlay = CuaWindowFacts(2, 12, CuaWindowKind.System, false, null, true)

    @Test fun topVisibleOwnedDialogWinsWithImeAndOemOverlayPresent() {
        val dialog = activity.copy(id = 3, layer = 5, focused = false)
        val keyboard = overlay.copy(id = 4, layer = 7, kind = CuaWindowKind.Keyboard, focused = true)
        assertEquals(CuaWindowSelection.Target(3), selectCuaWindow(listOf(activity, dialog, keyboard, overlay), target))
        assertEquals(CuaWindowSelection.Target(1),
            selectCuaWindow(listOf(activity, dialog.copy(rootVisible = false), keyboard, overlay), target))
    }

    @Test fun focusedProtectedSurfacesRequireManualActionAndLauncherLeavesTarget() {
        assertEquals(CuaWindowSelection.Manual, selectCuaWindow(listOf(activity, overlay.copy(focused = true)), target))
        val protected = activity.copy(id = 5, layer = 20, packageName = "com.google.android.permissioncontroller")
        assertEquals(CuaWindowSelection.Manual, selectCuaWindow(listOf(activity, protected), target))
        assertEquals(CuaWindowSelection.TargetNotVisible,
            selectCuaWindow(listOf(activity, protected.copy(packageName = "com.android.launcher3")), target))
        assertEquals(CuaWindowSelection.ActiveRootFallback, selectCuaWindow(emptyList(), target))
    }

    @Test fun modernActiveRootAlwaysRequiresTheApplicationWindowAndDefaultDisplay() {
        for (sdk in 34..36) {
            assertTrue(provesWindowSource(sdk, 9, 9, true, 0, false))
            assertFalse(provesWindowSource(sdk, 9, null, false, null, false))
            assertFalse(provesWindowSource(sdk, 9, 10, true, 0, false))
            assertFalse(provesWindowSource(sdk, 9, 9, false, 0, false))
            assertFalse(provesWindowSource(sdk, 9, 9, true, 1, true))
        }
        assertTrue(provesWindowSource(26, 9, null, false, null, false))
        assertFalse(provesWindowSource(26, 9, null, false, null, true))
    }

    @Test fun defaultAndInactiveMagnificationPermitCoordinates() {
        assertTrue(magnificationAllowsCoordinates(null, null))
        assertTrue(magnificationAllowsCoordinates(1.5f, false))
        assertTrue(magnificationAllowsCoordinates(1.01f, true))
        assertFalse(magnificationAllowsCoordinates(1.011f, true))
        assertFalse(magnificationAllowsCoordinates(1.2f, null))
        assertFalse(magnificationAllowsCoordinates(Float.NaN, true))
    }

    @Test fun screenshotThrottleUsesMonotonicMillisecondsForEveryAttempt() {
        assertEquals(0L, screenshotDelayMs(null, 100))
        assertEquals(1_100L, screenshotDelayMs(5_000, 5_000))
        assertEquals(1L, screenshotDelayMs(5_000, 6_099))
        assertEquals(0L, screenshotDelayMs(5_000, 6_100))
    }
}
