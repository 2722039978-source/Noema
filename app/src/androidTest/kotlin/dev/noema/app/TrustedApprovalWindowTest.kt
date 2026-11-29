package dev.noema.app

import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.window.DialogWindowProvider
import dev.noema.design.NoemaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class TrustedApprovalWindowTest {
    @get:Rule val compose = createComposeRule()
    private val window = AtomicReference<Window>()
    private var approved = 0
    private var invalidated = 0

    @Test fun focusedRealDialogAcceptsAccessibleApprovalAtMostOnce() {
        showDialog()
        repeat(2) {
            compose.onNodeWithText("确认").performSemanticsAction(SemanticsActions.OnClick)
        }
        compose.runOnIdle {
            assertEquals(1, approved)
            assertEquals(0, invalidated)
        }
    }

    @Test fun fullyObscuredTouchRevokesGestureAndAccessibleReplay() {
        rejectObscuredTouch(MotionEvent.FLAG_WINDOW_IS_OBSCURED)
    }

    @Test fun partiallyObscuredTouchRevokesGestureAndAccessibleReplayOnRecognizingPlatforms() {
        assumeTrue(Build.VERSION.SDK_INT >= 29)
        rejectObscuredTouch(MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)
    }

    @Test fun aDialogThatLosesWindowFocusCannotApproveEvenAfterFocusReturns() {
        showDialog()
        compose.runOnIdle { window.get().callback.onWindowFocusChanged(false) }
        compose.onNodeWithText("确认").performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(0, approved)
            assertEquals(1, invalidated)
        }
    }

    private fun rejectObscuredTouch(flags: Int) {
        showDialog()
        compose.runOnIdle {
            val now = SystemClock.uptimeMillis()
            val touch = MotionEvent.obtain(
                now, now, MotionEvent.ACTION_DOWN, 1,
                arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }),
                arrayOf(MotionEvent.PointerCoords().apply { x = 12f; y = 12f; pressure = 1f; size = 1f }),
                0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, flags,
            )
            try {
                assertTrue(window.get().callback.dispatchTouchEvent(touch))
            } finally {
                touch.recycle()
            }
        }
        compose.onNodeWithText("确认").performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle {
            assertEquals(0, approved)
            assertEquals(1, invalidated)
        }
    }

    private fun showDialog() {
        compose.setContent {
            NoemaTheme {
                TrustedAlertDialog(
                    challenge = "device-proof",
                    onInvalidated = { invalidated++ },
                    title = { Text("测试本机确认") },
                    text = {
                        val actual = (LocalView.current.parent as DialogWindowProvider).window
                        SideEffect { window.set(actual) }
                    },
                    confirmButton = { confirmation ->
                        TextButton(onClick = { confirmation.approve { approved++ } }) { Text("确认") }
                    },
                    dismissButton = {},
                )
            }
        }
        compose.waitUntil(5_000) { window.get()?.decorView?.hasWindowFocus() == true }
    }
}
