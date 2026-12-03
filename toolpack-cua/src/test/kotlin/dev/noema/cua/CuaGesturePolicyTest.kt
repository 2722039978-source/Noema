package dev.noema.cua

import dev.noema.skills.CuaActionClass
import org.junit.Assert.*
import org.junit.Test

class CuaGesturePolicyTest {
    private val box = NodeBounds(12, 12, 180, 100)
    private val point = CuaPoint(60, 60)
    private val tap = CuaOperation.Tap(null, point)
    private val publicButton = candidate(listOf(0), "ordinary", box, "打开详情")

    @Test fun marksAreBoundToPublicNodesOutsideAllOcclusions() {
        val view = listOf(NodeBounds(0, 0, 1080, 1920))
        val tree = snapshot("n1" to publicButton, "n2" to publicButton.copy(editable = true),
            "n3" to publicButton.copy(hazard = CuaActionClass.Pay))
        assertTrue(tree.screenshotAllowed)
        assertFalse(tree.copy(hasSensitiveContent = true).screenshotAllowed)
        assertFalse(tree.copy(hasPassword = true).screenshotAllowed)
        assertFalse(tree.copy(screenHazard = CuaActionClass.GrantSensitivePermission).screenshotAllowed)
        assertEquals(listOf("n1"), publicMarks(tree, view, emptySet()).map { it.id })
        assertTrue(publicMarks(tree, view, setOf(NodeBounds(25, 30, 45, 50))).isEmpty())
        assertTrue(publicMarks(tree, listOf(NodeBounds(25, 30, 45, 50)), emptySet()).isEmpty())
    }

    @Test fun incompleteAndOverlappingTreesStillAllowOrdinaryCoordinateTaps() {
        val shot = snapshot("n1" to publicButton)
        val resolved = CuaGesturePolicy.evaluate(tap, shot, emptyList())
        assertEquals(CuaActionClass.Select, resolved.effect)
        assertEquals(CuaGesturePlan(point, point), resolved.gesture)
        val named = CuaGesturePolicy.evaluate(CuaOperation.Tap("n1", null), shot, emptyList())
        assertTrue(named.nodeClick)
        assertEquals(publicButton, named.candidate)
        assertNull(named.gesture)
        assertEquals(CuaActionClass.Select,
            CuaGesturePolicy.evaluate(tap, snapshot("n1" to publicButton.copy(label = "")), emptyList()).effect)
        assertEquals(CuaActionClass.Select,
            CuaGesturePolicy.evaluate(tap, snapshot("n1" to publicButton, "n2" to
                candidate(listOf(2), "occluding", box, "打开选项")), emptyList()).effect)
        val overlappingLabel = candidate(listOf(2), "label", box, "说明", clickable = false, role = CuaNodeRole.Text)
        assertEquals(CuaActionClass.Select,
            CuaGesturePolicy.evaluate(tap, snapshot("n1" to publicButton, "n2" to overlappingLabel), emptyList()).effect)
        assertEquals(CuaActionClass.Select,
            CuaGesturePolicy.evaluate(tap, snapshot("n1" to publicButton, "n2" to overlappingLabel.copy(path = listOf(0, 1))),
                emptyList()).effect)
        assertEquals(CuaActionClass.Select,
            CuaGesturePolicy.evaluate(tap, shot.copy(proofComplete = false), emptyList()).effect)
        assertEquals(CuaActionClass.Unknown,
            CuaGesturePolicy.evaluate(tap, shot, listOf(NodeBounds(55, 55, 65, 65))).effect)
    }

    @Test fun aTapNeedsFreshVisibleCoverageAndUsesKnownClickThroughAnOmittedBranch() {
        val masked = NodeBounds(30, 30, 100, 80)
        val shot = snapshot("n1" to publicButton).copy(proofComplete = false, pixelOnlyMasks = setOf(masked))
        val coordinateClick = CuaGesturePolicy.evaluate(tap, shot, emptyList())
        assertTrue(coordinateClick.nodeClick)
        assertEquals(publicButton, coordinateClick.candidate)
        assertNull(coordinateClick.gesture)
        val named = CuaGesturePolicy.evaluate(CuaOperation.Tap("n1", null), shot, emptyList())
        assertTrue(named.nodeClick)
        assertNull(named.gesture)

        val image = publicButton.copy(role = CuaNodeRole.Image, clickable = false)
        val imageOnly = snapshot("n1" to image).copy(proofComplete = false, pixelOnlyMasks = setOf(masked))
        assertEquals(CuaActionClass.Unknown, CuaGesturePolicy.evaluate(tap, imageOnly, emptyList()).effect)
        val visiblePoint = CuaPoint(150, 60)
        assertEquals(CuaGesturePlan(visiblePoint, visiblePoint),
            CuaGesturePolicy.evaluate(CuaOperation.Tap(null, visiblePoint), imageOnly, emptyList()).gesture)
        assertEquals(CuaActionClass.Unknown, CuaGesturePolicy.evaluate(tap, snapshot(), emptyList()).effect)
        val container = image.copy(role = CuaNodeRole.Container, isLeaf = false)
        assertEquals(CuaActionClass.Unknown,
            CuaGesturePolicy.evaluate(tap, snapshot("n1" to container), emptyList()).effect)
    }

    @Test fun visualCoordinatesUseTheInclusiveEdgesOfTheFullDisplay() {
        val rightEdge = candidate(listOf(0), "right", NodeBounds(300, 560, 401, 601), "公开图标")
        val original = snapshot("n1" to rightEdge)
        val shot = original.copy(snapshot = original.snapshot.copy(displayBounds = NodeBounds(0, 0, 401, 601)))
        val actual = CuaGesturePolicy.evaluate(CuaOperation.Tap(null, CuaPoint(1000, 1000)), shot, emptyList())
        assertEquals(CuaActionClass.Select, actual.effect)
        assertEquals(CuaGesturePlan(CuaPoint(400, 600), CuaPoint(400, 600)), actual.gesture)
    }

    @Test fun provedWindowAllowsCustomDrawnCoordinatesButNeverAnOcclusionOrPrivateRegion() {
        val canvas = snapshot().copy(coordinateWindowProven = true)
        val region = NodeBounds(55, 55, 65, 65)
        assertEquals(CuaGesturePlan(point, point), CuaGesturePolicy.evaluate(tap, canvas, emptyList()).gesture)
        assertEquals(CuaActionClass.Unknown, CuaGesturePolicy.evaluate(tap, canvas, listOf(region)).effect)
        assertEquals(CuaActionClass.Unknown, CuaGesturePolicy.evaluate(tap,
            canvas.copy(proofComplete = false, pixelOnlyMasks = setOf(region)), emptyList()).effect)
        assertEquals(CuaActionClass.Handoff, CuaGesturePolicy.evaluate(tap,
            canvas.copy(masked = listOf(CuaMaskedRegion(region, listOf(0), true))), emptyList()).effect)
        assertEquals(CuaActionClass.Pay,
            CuaGesturePolicy.evaluate(tap, canvas.copy(screenHazard = CuaActionClass.Pay), emptyList()).effect)
    }

    @Test fun platformSensitivityBoundaryControlsUnmappedCoordinatesAndScreenshotExpansion() {
        val viewport = listOf(NodeBounds(0, 0, 500, 600))
        val shot = snapshot("n1" to publicButton.copy(publicPixelBounds = box))
        for (sdk in listOf(26, 30, 33, 34, 36)) {
            val safe = canAccountForHiddenSensitivity(sdk)
            assertEquals(sdk <= 33, safe)
            val counted = shot.copy(coordinateWindowProven = safe)
            assertEquals(if (safe) viewport else listOf(box), screenshotVisibleAreas(viewport, counted))
            assertEquals(listOf(box), screenshotVisibleAreas(viewport, counted.copy(proofComplete = false)))
            val custom = snapshot().copy(coordinateWindowProven = safe)
            assertEquals(if (safe) CuaActionClass.Select else CuaActionClass.Unknown,
                CuaGesturePolicy.evaluate(tap, custom, emptyList()).effect)
        }
    }

    @Test fun explicitSwipeUsesItsActualPathAndAvoidsOverlayAndPasswordRegions() {
        val shot = snapshot()
        val swipe = CuaOperation.Swipe(start = CuaPoint(100, 100), end = CuaPoint(800, 800))
        val beside = NodeBounds(150, 730, 190, 780)
        val crossed = NodeBounds(440, 440, 450, 450)
        assertEquals(CuaGesturePlan(CuaPoint(100, 100), CuaPoint(800, 800)),
            CuaGesturePolicy.evaluate(swipe, shot, listOf(beside)).gesture)
        assertEquals(CuaActionClass.Unknown, CuaGesturePolicy.evaluate(swipe, shot, listOf(crossed)).effect)
        assertEquals(CuaActionClass.Unknown,
            CuaGesturePolicy.evaluate(swipe, shot.copy(proofComplete = false, pixelOnlyMasks = setOf(crossed)),
                emptyList()).effect)
        assertEquals(CuaActionClass.Handoff,
            CuaGesturePolicy.evaluate(swipe, shot.copy(masked = listOf(CuaMaskedRegion(crossed, listOf(0), true))),
                emptyList()).effect)
    }

    @Test fun hiddenSensitiveAndAmbiguousControlsHaveNoCoordinateBypass() {
        val shot = snapshot("n1" to publicButton)
        val masked = CuaMaskedRegion(NodeBounds(55, 55, 65, 65), listOf(1), false)
        assertEquals(CuaActionClass.Unknown, CuaGesturePolicy.evaluate(tap, shot.copy(masked = listOf(masked)), emptyList()).effect)
        val password = masked.copy(sensitive = true)
        assertEquals(CuaActionClass.Handoff,
            CuaGesturePolicy.evaluate(tap, shot.copy(masked = listOf(password)), emptyList()).effect)
        val riskyText = candidate(listOf(0, 0), "confirm", box, "确认", clickable = false,
            hazard = CuaActionClass.Pay, role = CuaNodeRole.Text)
        for (action in listOf(CuaActionClass.Pay, CuaActionClass.Transfer, CuaActionClass.GrantSensitivePermission,
            CuaActionClass.Delete, CuaActionClass.Send)) {
            val result = CuaGesturePolicy.evaluate(CuaOperation.Tap("n1", null),
                snapshot("n1" to publicButton, "n2" to riskyText.copy(hazard = action)), emptyList())
            assertEquals(action, result.effect)
            assertNull(result.gesture)
        }
    }

    @Test fun swipeKeepsBothEndpointsAndPathInsideAProvenPublicScrollRegion() {
        val region = candidate(listOf(0), "list", NodeBounds(0, 0, 200, 600), "",
            clickable = false, role = CuaNodeRole.ScrollArea, scrollDirections = CuaSwipeDirection.entries.toSet())
        val shot = snapshot("n1" to region)
        val paths = mapOf(
            CuaSwipeDirection.Up to CuaGesturePlan(CuaPoint(100, 450), CuaPoint(100, 150)),
            CuaSwipeDirection.Down to CuaGesturePlan(CuaPoint(100, 150), CuaPoint(100, 450)),
            CuaSwipeDirection.Left to CuaGesturePlan(CuaPoint(150, 300), CuaPoint(50, 300)),
            CuaSwipeDirection.Right to CuaGesturePlan(CuaPoint(50, 300), CuaPoint(150, 300)),
        )
        for ((direction, expected) in paths) {
            assertEquals(expected, CuaGesturePolicy.evaluate(CuaOperation.Swipe(direction, "n1"), shot, emptyList()).gesture)
        }
        val up = CuaOperation.Swipe(CuaSwipeDirection.Up, "n1")
        val obstruction = NodeBounds(0, 290, 200, 310)
        assertNull(CuaGesturePolicy.evaluate(up, shot, listOf(obstruction)).gesture)
        val crossingLabel = candidate(listOf(1), "label", obstruction, "说明", clickable = false, role = CuaNodeRole.Text)
        assertNotNull(CuaGesturePolicy.evaluate(up, snapshot("n1" to region, "n2" to crossingLabel), emptyList()).gesture)
        assertNull(CuaGesturePolicy.evaluate(up,
            shot.copy(masked = listOf(CuaMaskedRegion(obstruction, listOf(0, 1), true))), emptyList()).gesture)
        assertNull(CuaGesturePolicy.evaluate(up, shot.copy(screenHazard = CuaActionClass.Transfer), emptyList()).gesture)
    }

    @Test fun ordinaryInputExcludesCredentialsAndRefocusRequiresTheSameFieldSemantics() {
        val field = candidate(listOf(0), "field", box, "搜索", editable = true, role = CuaNodeRole.Input)
        val shot = snapshot("n1" to field)
        assertEquals(CuaActionClass.Edit,
            CuaGesturePolicy.evaluate(CuaOperation.InputText("n1", "nearby museums"), shot, emptyList()).effect)
        assertEquals(CuaGesturePlan(point, point),
            CuaGesturePolicy.evaluate(CuaOperation.InputText(null, "nearby museums", point), shot, emptyList()).gesture)
        assertEquals(CuaActionClass.Unknown,
            CuaGesturePolicy.evaluate(CuaOperation.InputText(null, "nearby museums", CuaPoint(900, 900)), shot,
                emptyList()).effect)
        val opaqueOverlap = shot.copy(proofComplete = false, pixelOnlyMasks = setOf(NodeBounds(45, 45, 70, 70)))
        assertEquals(CuaActionClass.Unknown,
            CuaGesturePolicy.evaluate(CuaOperation.InputText(null, "nearby museums", point), opaqueOverlap, emptyList()).effect)
        val focused = snapshot("n1" to field.copy(focused = true))
            .copy(proofComplete = false, pixelOnlyMasks = opaqueOverlap.pixelOnlyMasks)
        val focusedEdit = CuaGesturePolicy.evaluate(CuaOperation.InputText(null, "nearby museums", point), focused, emptyList())
        assertEquals(CuaActionClass.Edit, focusedEdit.effect)
        assertNull(focusedEdit.gesture)
        assertEquals(CuaActionClass.Handoff,
            CuaGesturePolicy.evaluate(CuaOperation.InputText("n1", "238126"), shot, emptyList()).effect)
        val moved = field.copy(bounds = NodeBounds(12, 12, 150, 80), focused = true, fingerprint = "moved")
        assertEquals("n2", snapshot("n2" to moved).rebound(field))
        assertNull(snapshot("n2" to moved.copy(semanticKey = "message-editor", label = "撰写消息")).rebound(field))
    }

    @Test fun addressBarUsesPhysicalApprovalForTheCompleteUrl() {
        val field = publicButton.copy(editable = true, focused = true, role = CuaNodeRole.Input, addressField = true)
        val url = CuaOperation.InputText("n1", "https://example.org/path?q=report#section")
        val shot = snapshot("n1" to field)
        val checked = CuaGesturePolicy.evaluate(url, shot, emptyList())
        assertEquals(CuaActionClass.Edit, checked.effect)
        assertTrue(checked.needsUrlApproval)
        assertFalse(CuaGesturePolicy.evaluate(url, snapshot("n1" to field.copy(addressField = false)), emptyList()).needsUrlApproval)
        for (value in listOf("file:/local", "data:,value", "javascript:blank", "content://target", "intent:test"))
            assertEquals(CuaActionClass.Handoff, CuaGesturePolicy.evaluate(CuaOperation.InputText("n1", value), shot, emptyList()).effect)
    }

    @Test fun eligibleTargetPackagePolicyExcludesPrivateAndSystemEntryPoints() {
        assertTrue(CuaTargetPackagePolicy.allows("dev.noema.app", "com.example.browsing"))
        for (packageName in listOf("dev.noema.app", "com.android.systemui", "com.android.settings",
            "com.google.android.permissioncontroller", "com.bitwarden.android", "com.vendor.inputmethod.alpha", "android",
            "com.example.bank.mobile", "com.chinamworld.main", "com.bankcomm.Bankcomm")) {
            assertFalse(packageName, CuaTargetPackagePolicy.allows("dev.noema.app", packageName))
        }
    }

    @Test fun namedGesturesRequireSeparateEndpointIdentityAndPublicSurface() {
        val first = publicButton.copy(longClickable = true, canDrag = true, publicPixelBounds = box)
        val second = candidate(listOf(1), "drop", NodeBounds(220, 12, 380, 100), "Target").copy(canDrop = true)
        val safe = snapshot("n1" to first, "n2" to second).copy(coordinateWindowProven = true)
        val press = CuaOperation.NodeGesture(CuaNodeGesture.LongPress, "n1")
        val taps = CuaOperation.NodeGesture(CuaNodeGesture.DoubleTap, "n1")
        val drag = CuaOperation.NodeGesture(CuaNodeGesture.DragDrop, "n1", "n2")
        assertTrue(CuaGesturePolicy.evaluate(press, safe, emptyList()).nodeClick)
        assertNotNull(CuaGesturePolicy.evaluate(taps, safe, emptyList()).gesture)
        val checked = CuaGesturePolicy.evaluate(drag, safe, emptyList())
        assertEquals(second, checked.destination)
        assertEquals(CuaActionClass.Select, CuaGesturePolicy.evaluate(drag, safe, emptyList(), continuingDrag = true).effect)
        assertFalse(checked.matches(checked.copy(destination = second.copy(fingerprint = "changed"))))
        assertEquals(CuaActionClass.Handoff, CuaGesturePolicy.evaluate(drag, safe.copy(hasSensitiveContent = true), emptyList()).effect)
        assertNull(CuaGesturePolicy.evaluate(taps, safe.copy(pixelOnlyMasks = setOf(box)), emptyList()).gesture)
        assertEquals(CuaActionClass.Unknown, CuaGesturePolicy.evaluate(press, safe.copy(proofComplete = false), emptyList()).effect)
        assertTrue(runCatching { CuaOperation.NodeGesture(CuaNodeGesture.DragDrop, "n1", "n1") }.isFailure)
        assertTrue(runCatching { CuaOperation.NodeGesture(CuaNodeGesture.LongPress, "0,0") }.isFailure)
        assertEquals(CuaActionClass.Handoff, CuaGesturePolicy.evaluate(CuaOperation.Recents, safe, emptyList()).effect)
    }

    @Test fun unavailableTextActionCanOnlyUseBoundApprovedOrdinaryEditor() {
        val field = publicButton.copy(ordinaryField = true, canBindEditor = true, focused = true, editable = false,
            resourceId = "sample.target:id/title", role = CuaNodeRole.Input, canIme = true)
        val tree = snapshot("n1" to field)
        val input = CuaOperation.InputText("n1", "ordinary note")
        val edit = CuaGesturePolicy.evaluate(input, tree, emptyList())
        assertTrue(edit.boundEditor)
        assertEquals(CuaActionClass.Edit, edit.effect)
        assertEquals(CuaActionClass.Handoff, CuaGesturePolicy.evaluate(input, snapshot("n1" to field.copy(canBindEditor = false)), emptyList()).effect)
        assertEquals(CuaActionClass.Handoff, CuaGesturePolicy.evaluate(input, tree.copy(hasSensitiveContent = true), emptyList()).effect)
        assertEquals(CuaActionClass.Send, CuaGesturePolicy.evaluate(CuaOperation.NodeGesture(CuaNodeGesture.ImeAction, "n1"), tree, emptyList()).effect)
        val next = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
        assertEquals(next, navigationImeAction(CuaNodeGesture.ImeNext, next, 0, false))
        assertNull(navigationImeAction(CuaNodeGesture.ImePrevious, next, 0, false))
        assertNull(navigationImeAction(CuaNodeGesture.ImeNext, android.view.inputmethod.EditorInfo.IME_ACTION_SEND, 0, false))
        assertNull(navigationImeAction(CuaNodeGesture.ImeNext, next, 1, true))
        assertNull(navigationImeAction(CuaNodeGesture.ImeNext, android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH, 0, false))
    }

    private fun snapshot(vararg nodes: Pair<String, LocalWindow.Candidate>) = LocalWindow.Collection(
        UiTreeSnapshot("snapshot", "session", 2L, "sample.target", 4, 1L, emptyList(), false,
            displayBounds = NodeBounds(0, 0, 1001, 1001)),
        nodes.toMap(), nodes.map { it.second }, emptyList(), 0, true, null,
    )
}
