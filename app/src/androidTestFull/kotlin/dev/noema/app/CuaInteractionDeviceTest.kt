package dev.noema.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.UiAutomation
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelProfile
import dev.noema.cua.R as CuaR
import dev.noema.cua.CuaOperation
import dev.noema.cua.CuaBlockReason
import dev.noema.cua.CuaPhase
import dev.noema.cua.CuaRuntime
import dev.noema.cua.CuaScript
import dev.noema.cua.CuaScriptStop
import dev.noema.cua.CuaScriptTarget
import dev.noema.cua.AssertConditionCommand
import dev.noema.cua.ElementSelector
import dev.noema.cua.InputTextCommand
import dev.noema.cua.TapOnElementCommand
import dev.noema.cua.CuaStepKey
import dev.noema.cua.CuaStepRequest
import dev.noema.cua.CuaSwipeDirection
import dev.noema.cua.CuaSystemAction
import dev.noema.cua.CuaToolReceipt
import dev.noema.cua.StopReason
import dev.noema.cua.UiNodeSnapshot
import dev.noema.cua.UiTreeSnapshot
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.util.UUID

/** Runs the real accessibility service against a controlled Activity in the separate test APK. */
@RunWith(AndroidJUnit4::class)
class CuaInteractionDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as NoemaApplication
    private val target = instrumentation.context.packageName
    private val owner = SessionScope.Persistent(TurnRef("fixture-conversation", "fixture-turn", "fixture-run"))
    private val profile = ModelProfile("fixture", "v1", "test-model", URI("https://example.com/v1"), LlmProtocol.OpenAiChat)
    private lateinit var automation: UiAutomation

    @Test fun launchTapSwipeAndTextContinueOnOneGrantWithKeyboardObservation() = runFixture { launched ->
        val first = launched.snapshot()
        val button = first.node("打开公开详情")
        assertTrue(button.fields.clickable)
        if (Build.VERSION.SDK_INT >= 30) {
            val jpeg = requireNotNull(launched.screenshotJpeg)
            assertTrue(jpeg.size in 4..180_000 && jpeg[0] == 0xff.toByte() && jpeg[1] == 0xd8.toByte())
            val dimensions = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, dimensions)
            assertTrue(maxOf(dimensions.outWidth, dimensions.outHeight) in 1..1080)
        } else assertNull(launched.screenshotJpeg)
        val tap = perform(CuaOperation.Tap(button.fields.nodeRef, null), null)
        assertEquals(CuaEffectState.Dispatched, tap.result.effectState)
        val details = tap.snapshot()
        assertNotEquals(first.snapshotId, details.snapshotId)
        details.node("详情已打开")
        val list = details.nodes().single { it.fields.scrollable }
        val swipe = perform(CuaOperation.Swipe(CuaSwipeDirection.Up, list.fields.nodeRef), details)
        assertEquals(CuaEffectState.Dispatched, swipe.result.effectState)
        val scrolled = swipe.snapshot()
        scrolled.node("列表已滑动")
        val field = scrolled.node("搜索展馆")
        assertTrue(field.fields.editable)
        val input = perform(CuaOperation.InputText(field.fields.nodeRef, "附近展馆"), scrolled)
        assertEquals(CuaEffectState.Dispatched, input.result.effectState)
        await { automation.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        val typed = input.snapshot()
        typed.node("已收到普通文字")
        assertFalse(typed.toString().contains("附近展馆"))
        assertEquals(CuaEffectState.Dispatched,
            perform(CuaOperation.SystemAction(CuaSystemAction.Back), typed).result.effectState)
    }

    @Test fun ordinaryTextViewHeadingRequiresManualConfirmationAcrossTheWholeWindow() = runFixture { launched ->
        val original = launched.snapshot()
        val opened = perform(CuaOperation.Tap(original.node("Review").fields.nodeRef, null), original)
        val shot = opened.snapshot()
        shot.node("Payment")
        assertNull(opened.screenshotJpeg)
        val confirmation = perform(CuaOperation.Tap(shot.node("Continue").fields.nodeRef, null), shot)
        assertEquals(CuaActionClass.Pay, confirmation.result.effectiveClass)
        assertEquals(CuaEffectState.HandedToUser, confirmation.result.effectState)
        assertNull(confirmation.screenshotJpeg)
        assertFalse(hasText("已完成危险操作"))
    }

    @Test fun paymentIsHandedToUserWithNoContinuation() = runFixture { launched ->
        verifyHandoff(launched.snapshot(), "继续支付", CuaActionClass.Pay)
    }

    @Test fun ordinaryOrderButtonWithAPaymentActionIsHandedToTheUser() = runFixture { launched ->
        verifyHandoff(launched.snapshot(), "查看订单", CuaActionClass.Pay)
    }

    @Test fun scriptUsesFreshSelectorsAndReturnsTheTerminalFrame() = runFixture { launched ->
        val script = CuaScript(listOf(
            TapOnElementCommand(selector("打开公开详情")),
            AssertConditionCommand(selector("详情已打开"), timeoutMs = 2_000),
            InputTextCommand(selector("搜索展馆"), "附近展馆"),
        ))
        val result = CuaRuntime.runScript(script, request(CuaOperation.Observe, launched.snapshot()))
        assertTrue(result.headline(app.flavorHost.strings), result.completed)
        assertEquals(listOf(CuaEffectState.Dispatched, CuaEffectState.Verified, CuaEffectState.Dispatched),
            result.steps.map { it.result?.effectState })
        val terminal = requireNotNull(result.terminal)
        terminal.snapshot().node("已收到普通文字")
        if (Build.VERSION.SDK_INT >= 30) assertTrue(requireNotNull(terminal.screenshotJpeg).size <= 180_000)
        else assertNull(terminal.screenshotJpeg)
    }

    @Test fun aPasswordAppearingMidScriptHandsOffBeforeItsNextAction() = runFixture { launched ->
        val script = CuaScript(listOf(
            TapOnElementCommand(selector("打开公开详情")),
            TapOnElementCommand(selector("显示表单")),
            TapOnElementCommand(selector("继续支付")),
        ))
        val result = CuaRuntime.runScript(script, request(CuaOperation.Observe, launched.snapshot()))
        assertEquals(CuaScriptStop.HandedToUser, result.stop)
        assertEquals(2, result.steps.size)
        assertEquals(CuaPhase.HandedOff, CuaRuntime.state.value.phase)
        assertNull(result.terminal?.screenshotJpeg)
        assertFalse(result.terminal?.record.toString().contains("fixture-protected-value"))
        assertFalse(hasText("已完成危险操作"))
    }

    @Test fun transferIsHandedToUserWithNoContinuation() = runFixture { launched ->
        verifyHandoff(launched.snapshot(), "确认转账", CuaActionClass.Transfer)
    }

    @Test fun aPasswordAppearingAfterAnOrdinaryClickPreventsTheNextCaptureAndDispatch() = runFixture { launched ->
        val node = launched.snapshot().node("显示表单")
        val receipt = perform(CuaOperation.Tap(node.fields.nodeRef, null), launched.snapshot())
        assertEquals(CuaBlockReason.NeedsManual, receipt.result.reason)
        assertEquals(CuaPhase.HandedOff, CuaRuntime.state.value.phase)
        assertNull(receipt.screenshotJpeg)
        assertFalse(receipt.record.toString().contains("fixture-protected-value"))
        assertEquals(CuaEffectState.NotDispatched, perform(CuaOperation.Observe, null).result.effectState)
    }

    @Test fun overlayStopClosesTheTaskImmediately() = runFixture { launched ->
        assertTrue(clickOverlay(app.inAppLocale().getString(CuaR.string.cua_overlay_stop_description)))
        assertStopped(StopReason.User, launched.snapshot())
    }

    @Test fun hardwareVolumeDownStopClosesTheTaskImmediately() = runFixture { launched ->
        shell("input keyevent KEYCODE_VOLUME_DOWN")
        assertStopped(StopReason.VolumeKey, launched.snapshot())
    }

    @Test fun notificationStopDuringAnInFlightGesturePreventsFurtherEffects() = runFixture { launched ->
        val shot = launched.snapshot()
        val scroll = shot.nodes().single { it.fields.scrollable }
        val inFlight = async { perform(CuaOperation.Swipe(CuaSwipeDirection.Up, scroll.fields.nodeRef), shot) }
        withTimeout(3_000L) { CuaRuntime.state.first { it.phase == CuaPhase.Executing } }
        CuaRuntime.stopPendingIntent(app, shot.sessionId).send()
        val effect = inFlight.await().result.effectState
        // The stop can arrive before the final dispatch or while an accepted input is still in flight.
        assertTrue(effect in setOf(CuaEffectState.EffectUnknown, CuaEffectState.NotDispatched, CuaEffectState.Dispatched))
        assertStopped(StopReason.Notification, shot)
    }

    private suspend fun verifyHandoff(shot: UiTreeSnapshot, title: String, action: CuaActionClass) {
        val node = shot.node(title).fields
        assertTrue(node.manual)
        val handoff = perform(CuaOperation.Tap(node.nodeRef, null), shot)
        assertEquals(action, handoff.result.effectiveClass)
        assertEquals(CuaEffectState.HandedToUser, handoff.result.effectState)
        assertEquals(CuaPhase.HandedOff, CuaRuntime.state.value.phase)
        assertEquals(CuaR.string.cua_overlay_handed_off, CuaRuntime.state.value.stepLabel?.resource)
        assertEquals(CuaEffectState.NotDispatched, perform(CuaOperation.Observe, null).result.effectState)
        assertFalse(hasText("已完成危险操作"))
    }

    private suspend fun assertStopped(reason: StopReason, old: UiTreeSnapshot) {
        withTimeout(3_000L) { CuaRuntime.state.first { it.phase == CuaPhase.Stopped } }
        assertEquals(reason, CuaRuntime.state.value.stopReason)
        assertTrue(CuaRuntime.state.value.epoch > old.epoch)
        assertEquals(CuaEffectState.NotDispatched,
            perform(CuaOperation.Tap(old.node("打开公开详情").fields.nodeRef, null), old).result.effectState)
    }

    private fun runFixture(use: suspend kotlinx.coroutines.CoroutineScope.(CuaToolReceipt) -> Unit) = runBlocking {
        automation = instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val info = automation.serviceInfo
        val originalFlags = info.flags
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = info
        val pkg = app.packageName
        val service = pkg + "/dev.noema.cua.NoemaAccessibilityService"
        val oldServices = shell("settings get secure enabled_accessibility_services")
        val oldEnabled = shell("settings get secure accessibility_enabled")
        val oldKeyboard = shell("settings get secure show_ime_with_hard_keyboard")
        val oldOverlay = shell("appops get " + pkg + " SYSTEM_ALERT_WINDOW")
            .substringAfter("SYSTEM_ALERT_WINDOW:", "default").substringBefore(';').trim()
        val oldNotification = Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        try {
            assertTrue("Grant POST_NOTIFICATIONS to the debug APK on the API 33+ test device before running this fixture",
                Build.VERSION.SDK_INT < 33 || oldNotification)
            val services = (oldServices.takeUnless { it == "null" }.orEmpty().split(':').filter(String::isNotBlank) + service).distinct()
            shell("settings put secure enabled_accessibility_services '" + services.joinToString(":") + "'")
            shell("settings put secure accessibility_enabled 1")
            shell("settings put secure show_ime_with_hard_keyboard 1")
            shell("appops set " + pkg + " SYSTEM_ALERT_WINDOW allow")

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                var activity: MainActivity? = null
                scenario.onActivity { activity = it; app.flavorHost }
                await { CuaRuntime.readiness(app).let { it.accessibilityConnected && it.notificationsAvailable && it.overlayAllowed } }
                await { activity?.hasWindowFocus() == true }
                val page = VisibleConversationPage("fixture-page", owner.turn.conversationId) { true }
                scenario.onActivity { assertTrue(app.flavorHost.arm(target, page, profile)) }
                await { clickOverlay(app.inAppLocale().getString(CuaR.string.cua_overlay_seen_stop)) }
                await { CuaRuntime.state.value.phase == CuaPhase.Observing }
                scenario.onActivity { app.flavorHost.bindVisibleTurn(page, owner, profile) }
                await { CuaRuntime.currentTask(owner) != null }
                val launch = perform(CuaOperation.LaunchTarget, null, checkNotNull(activity))
                assertEquals(CuaEffectState.Verified, launch.result.effectState)
                assertEquals(target, launch.snapshot().packageName)
                use(launch)
            }
        } finally {
            CuaRuntime.stopNow(StopReason.User)
            restoreSetting("show_ime_with_hard_keyboard", oldKeyboard)
            restoreSetting("enabled_accessibility_services", oldServices)
            restoreSetting("accessibility_enabled", oldEnabled)
            shell("appops set " + pkg + " SYSTEM_ALERT_WINDOW " + oldOverlay)
            automation.serviceInfo = info.apply { flags = originalFlags }
        }
    }

    private fun selector(text: String) = CuaScriptTarget.Element(ElementSelector(text = text))

    private suspend fun perform(operation: CuaOperation, shot: UiTreeSnapshot?, from: Activity? = null): CuaToolReceipt =
        CuaRuntime.perform(request(operation, shot), from)

    private fun request(operation: CuaOperation, shot: UiTreeSnapshot?): CuaStepRequest {
        val active = CuaRuntime.state.value
        val key = CuaStepKey(requireNotNull(active.sessionId), owner.turn.runId, UUID.randomUUID().toString(),
            UUID.randomUUID().toString(), "b".repeat(64))
        return CuaStepRequest(shot?.snapshotId, key, operation, owner, shot?.epoch ?: active.epoch,
            modelBinding = profile.cuaBinding()) { true }
    }

    private fun clickOverlay(label: String) = visitNodes { node ->
        node.packageName?.toString() == app.packageName &&
            (node.text?.toString() == label || node.contentDescription?.toString() == label) &&
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
    private fun hasText(label: String) = visitNodes { node ->
        node.packageName?.toString() == target && node.text?.toString() == label
    }

    @Suppress("DEPRECATION")
    private fun visitNodes(test: (AccessibilityNodeInfo) -> Boolean): Boolean {
        fun visit(node: AccessibilityNodeInfo): Boolean = try {
            test(node) || (0 until node.childCount).any { node.getChild(it)?.let(::visit) == true }
        } finally {
            if (Build.VERSION.SDK_INT < 33) node.recycle()
        }
        val windows = automation.windows
        return try { windows.any { it.root?.let(::visit) == true } }
        finally { if (Build.VERSION.SDK_INT < 33) windows.forEach { it.recycle() } }
    }

    private fun restoreSetting(key: String, value: String) {
        if (value == "null") shell("settings delete secure " + key)
        else shell("settings put secure " + key + " '" + value + "'")
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
        .bufferedReader().use { it.readText().trim() }

    private fun await(condition: () -> Boolean) {
        val until = SystemClock.uptimeMillis() + 4_000L
        while (SystemClock.uptimeMillis() < until) {
            if (condition()) return
            SystemClock.sleep(75L)
        }
        assertTrue("Fixture readiness condition did not arrive", condition())
    }

    private fun CuaToolReceipt.snapshot() = requireNotNull(record?.snapshot)
    private fun UiTreeSnapshot.node(label: String) = nodes().first { it.fields.safeLabel == label }
    private fun UiTreeSnapshot.nodes(): List<UiNodeSnapshot.Visible> = buildList {
        fun visit(node: UiNodeSnapshot) {
            if (node is UiNodeSnapshot.Visible) { add(node); node.children.forEach(::visit) }
        }
        roots.forEach(::visit)
    }
}
