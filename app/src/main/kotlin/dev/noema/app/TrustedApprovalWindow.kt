package dev.noema.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Looper
import android.view.MotionEvent
import android.view.Window
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner

internal class TrustedConfirmation(private val onInvalidated: () -> Unit) {
    private var resolved = false
    internal var isTrusted: (() -> Boolean)? = null

    fun approve(onApproved: () -> Unit) {
        if (resolved) return
        if (isTrusted?.invoke() != true) {
            invalidate()
            return
        }
        resolved = true
        onApproved()
    }

    fun invalidate() {
        if (resolved) return
        resolved = true
        onInvalidated()
    }
}

internal fun Activity.isTrustedApprovalHost(): Boolean =
    Looper.myLooper() == Looper.getMainLooper() &&
        !isFinishing && !isDestroyed &&
        (this as? LifecycleOwner)?.lifecycle?.currentState == Lifecycle.State.RESUMED &&
        taskInputUnlocked(this)

@Composable
internal fun TrustedAlertDialog(
    challenge: Any,
    onInvalidated: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable (TrustedConfirmation) -> Unit,
    confirmButton: @Composable (TrustedConfirmation) -> Unit,
    dismissButton: @Composable (TrustedConfirmation) -> Unit,
    dismissEnabled: Boolean = true,
    retainOnBackground: Boolean = false,
) = key(challenge) {
    val host = LocalContext.current.activity()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestInvalidated by rememberUpdatedState(onInvalidated)
    val confirmation = remember { TrustedConfirmation { latestInvalidated() } }
    AlertDialog(
        onDismissRequest = confirmation::invalidate,
        title = title,
        text = {
            val view = LocalView.current
            DisposableEffect(view, host, lifecycle) {
                val window = (view.parent as? DialogWindowProvider)?.window
                val delegate = window?.callback
                if (window == null || delegate == null || host == null) {
                    confirmation.invalidate()
                    onDispose { }
                } else {
                    confirmation.isTrusted = { trustedWindow(host, lifecycle, window) }
                    val detach = installTrustedWindow(host, lifecycle, window, delegate,
                        onUntrusted = confirmation::invalidate,
                        onFocusLost = { if (!retainOnBackground) confirmation.invalidate() },
                        invalidateOnBackground = !retainOnBackground)
                    onDispose {
                        detach()
                        confirmation.isTrusted = null
                        confirmation.invalidate()
                    }
                }
            }
            text(confirmation)
        },
        confirmButton = { confirmButton(confirmation) },
        dismissButton = { dismissButton(confirmation) },
        properties = DialogProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            dismissOnBackPress = dismissEnabled,
            dismissOnClickOutside = dismissEnabled,
        ),
    )
}

/** A secure settings surface can regain focus after its own confirmation dialogs close. */
@Composable
internal fun TrustedSettingsDialog(
    onDismiss: () -> Unit,
    onUntrusted: () -> Unit,
    busy: Boolean,
    content: @Composable (isTrusted: () -> Boolean) -> Unit,
) {
    val host = LocalContext.current.activity()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestUntrusted by rememberUpdatedState(onUntrusted)
    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            dismissOnBackPress = !busy,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val view = LocalView.current
        val window = (view.parent as? DialogWindowProvider)?.window
        DisposableEffect(window, host, lifecycle) {
            val delegate = window?.callback
            if (window == null || delegate == null || host == null) {
                latestUntrusted()
                onDispose { }
            } else {
                val detach = installTrustedWindow(host, lifecycle, window, delegate, onUntrusted = { latestUntrusted() })
                onDispose(detach)
            }
        }
        content { host != null && window != null && trustedWindow(host, lifecycle, window) }
    }
}

private fun trustedWindow(host: Activity, lifecycle: Lifecycle, window: Window): Boolean {
    val decor = window.decorView
    return lifecycle.currentState == Lifecycle.State.RESUMED &&
        host.isTrustedApprovalHost() && decor.isAttachedToWindow && decor.isShown && decor.hasWindowFocus()
}

private fun installTrustedWindow(
    host: Activity,
    lifecycle: Lifecycle,
    window: Window,
    delegate: Window.Callback,
    onUntrusted: () -> Unit,
    onFocusLost: () -> Unit = {},
    invalidateOnBackground: Boolean = true,
): () -> Unit {
    val decor = window.decorView
    val callback = object : Window.Callback by delegate {
        private var seenFocus = decor.hasWindowFocus()

        override fun onWindowFocusChanged(hasFocus: Boolean) {
            delegate.onWindowFocusChanged(hasFocus)
            if (hasFocus) seenFocus = true
            else if (seenFocus) onFocusLost()
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0 ||
                Build.VERSION.SDK_INT >= 29 && event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED != 0
            ) {
                onUntrusted()
                return true
            }
            return delegate.dispatchTouchEvent(event)
        }
    }
    window.callback = callback
    val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_DESTROY ||
            (invalidateOnBackground && (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP))
        ) {
            onUntrusted()
        }
    }
    val lifecycles = setOfNotNull(lifecycle, (host as? LifecycleOwner)?.lifecycle)
    lifecycles.forEach { it.addObserver(observer) }
    val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { onUntrusted() }
    }
    if (invalidateOnBackground) {
        ContextCompat.registerReceiver(host, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    return {
        if (window.callback === callback) window.callback = delegate
        lifecycles.forEach { it.removeObserver(observer) }
        if (invalidateOnBackground) host.unregisterReceiver(screenOff)
    }
}
