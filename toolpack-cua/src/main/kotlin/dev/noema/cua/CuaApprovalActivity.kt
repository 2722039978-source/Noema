package dev.noema.cua

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.noema.skills.CuaActionClass

/** Kept in the full module. This component alone can forward a user's one-use confirmation. */
class CuaApprovalActivity : Activity() {
    private var activeApproval: String? = null
    private var resumed = false
    private var heldFocus = false
    private val timeout = Handler(Looper.getMainLooper())
    private val closeExpired = Runnable { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(null)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 31) window.setHideOverlayWindows(true)
        val id = intent.data?.lastPathSegment?.takeIf { intent.action == CUA_APPROVAL_ACTION }
        val preview = id?.let(CuaRuntime::showTrustedApproval)
        if (id == null || preview == null) {
            finish()
            return
        }
        activeApproval = id
        configureEdgeToEdge()
        val remaining = (preview.deadline - SystemClock.uptimeMillis()).coerceAtLeast(0)
        val padding = (resources.displayMetrics.density * 24).toInt()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            filterTouchesWhenObscured = true
        }
        page.addView(TextView(this).apply {
            setText(R.string.noema_cua_approval_title)
            textSize = 26f
            setTextColor(Color.rgb(14, 15, 18))
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        val action = when (preview.action) {
            CuaActionClass.Scroll -> R.string.noema_cua_action_scroll
            CuaActionClass.Send -> R.string.noema_cua_action_send
            CuaActionClass.Delete -> R.string.noema_cua_action_delete
            else -> R.string.noema_cua_action_change
        }
        page.addView(TextView(this).apply {
            text = getString(R.string.noema_cua_approval_details, preview.packageName, preview.label, getString(action),
                (remaining + 999L) / 1_000L)
            textSize = 16f
            setPadding(0, padding, 0, padding)
        })
        page.addView(button(R.string.noema_cua_approval_allow) { answer(id, true) })
        page.addView(button(R.string.noema_cua_approval_deny) { answer(id, false) })
        page.addView(button(R.string.noema_cua_approval_stop) {
            activeApproval = null
            CuaRuntime.stopNow(StopReason.User)
            finish()
        }.apply { setTextColor(Color.rgb(158, 26, 48)) })
        setContentView(ScrollView(this).apply {
            filterTouchesWhenObscured = true
            setBackgroundColor(Color.WHITE)
            addView(page)
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val safe = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or
                        WindowInsetsCompat.Type.ime(),
                )
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                insets
            }
        })
        timeout.postDelayed(closeExpired, remaining)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0 ||
            Build.VERSION.SDK_INT >= 29 && event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED != 0) {
            rejectAndFinish()
            return false
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
    }

    override fun onPause() {
        resumed = false
        if (activeApproval != null) rejectAndFinish()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && heldFocus && activeApproval != null) rejectAndFinish()
        heldFocus = hasFocus
    }

    override fun onDestroy() {
        timeout.removeCallbacks(closeExpired)
        activeApproval?.let { CuaRuntime.answerTrustedApproval(it, false) }
        activeApproval = null
        super.onDestroy()
    }

    private fun answer(id: String, allow: Boolean) {
        if (activeApproval != id) return
        if (!resumed || !hasWindowFocus() || !window.decorView.isShown || isFinishing) {
            rejectAndFinish()
            return
        }
        activeApproval = null
        CuaRuntime.answerTrustedApproval(id, allow)
        finish()
    }

    private fun rejectAndFinish() {
        val id = activeApproval
        activeApproval = null
        id?.let { CuaRuntime.answerTrustedApproval(it, false) }
        finish()
    }

    private fun button(label: Int, action: () -> Unit) = Button(this).apply {
        setText(label)
        filterTouchesWhenObscured = true
        setOnClickListener { action() }
    }

    @Suppress("DEPRECATION")
    private fun configureEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
        if (Build.VERSION.SDK_INT >= 30) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        } else if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
    }
}
