package dev.noema.app

import android.content.ClipboardManager
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.compose.foundation.text.selection.LocalTextClassifierCoroutineContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.semantics.copyText
import androidx.compose.ui.semantics.cutText
import androidx.compose.ui.semantics.pasteText
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun TemporaryInputPrivacy(modifier: Modifier, content: @Composable (Modifier) -> Unit) {
    val disabledTextClassification = remember { Job().apply { cancel() } }
    val ime = remember {
        PlatformTextInputInterceptor { request, nextHandler ->
            nextHandler.startInputMethod(PlatformTextInputMethodRequest { info ->
                val connection = request.createInputConnection(info)
                info.imeOptions = info.imeOptions or
                    EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                TemporaryInputConnection(connection)
            })
        }
    }
    CompositionLocalProvider(
        LocalClipboard provides UnavailableClipboard,
        LocalTextClassifierCoroutineContext provides disabledTextClassification,
    ) {
        InterceptPlatformTextInput(ime) {
            content(
                modifier.onPreviewKeyEvent { it.nativeKeyEvent.isClipboardShortcut() }.semantics {
                    copyText { false }
                    cutText { false }
                    pasteText { false }
                },
            )
        }
    }
}

private object UnavailableClipboard : Clipboard {
    override suspend fun getClipEntry(): ClipEntry? = null

    override suspend fun setClipEntry(clipEntry: ClipEntry?) = Unit

    override val nativeClipboard: ClipboardManager
        // Compose checks platform clipboard metadata in the menu-opening coroutine before showing
        // any items. Cancel that operation before the platform can read even the clip description.
        get() = throw CancellationException("Temporary input does not have a system clipboard")
}

private class TemporaryInputConnection(target: InputConnection) : InputConnectionWrapper(target, false) {
    override fun performContextMenuAction(id: Int): Boolean =
        id == android.R.id.selectAll && super.performContextMenuAction(id)

    override fun sendKeyEvent(event: KeyEvent): Boolean =
        event.isClipboardShortcut() || super.sendKeyEvent(event)
}

private fun KeyEvent.isClipboardShortcut(): Boolean = when (keyCode) {
    KeyEvent.KEYCODE_COPY, KeyEvent.KEYCODE_CUT, KeyEvent.KEYCODE_PASTE -> true
    KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_V -> isCtrlPressed || isMetaPressed
    KeyEvent.KEYCODE_INSERT -> isCtrlPressed || isShiftPressed
    KeyEvent.KEYCODE_FORWARD_DEL -> isShiftPressed
    else -> false
}
