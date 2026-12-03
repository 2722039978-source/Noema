package dev.noema.app

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.ReasoningEffort
import dev.noema.design.NoemaTheme
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class TemporaryClipboardTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun temporaryComposerCannotOfferSystemDictation() {
        val temporary = androidx.compose.runtime.mutableStateOf(true)
        val draft = TextFieldState()
        val photos = DraftPhotos()
        compose.setContent {
            NoemaTheme { VoiceComposerAction(draft, photos, null, temporary.value, true, false, {}) }
        }
        compose.onNodeWithContentDescription(testLabel(R.string.sys_mic_menu)).assertDoesNotExist()
        compose.runOnIdle { temporary.value = false }
        compose.onNodeWithContentDescription(testLabel(R.string.sys_mic_menu)).assertExists()
    }

    @Test fun temporaryInputNeverReadsOrWritesTheSystemClipboard() {
        val marker = "temporary-draft-${UUID.randomUUID()}"
        val sentinel = "existing-clipboard-${UUID.randomUUID()}"
        val draft = TextFieldState()
        val platform = requireNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        var previous: ClipData? = null
        val changes = AtomicInteger()
        val listener = ClipboardManager.OnPrimaryClipChangedListener { changes.incrementAndGet() }
        compose.runOnUiThread {
            previous = platform.primaryClip
            platform.setPrimaryClip(ClipData.newPlainText("test", sentinel))
            platform.addPrimaryClipChangedListener(listener)
        }
        val counter = CountingClipboard(platform)
        try {
            showComposer(draft, counter, temporary = true)
            val input = compose.onNodeWithContentDescription(testLabel(R.string.label_temporary_task_input))
            input.performTextInput(marker)
            input.performTouchInput { longClick() }
            input.performSemanticsAction(SemanticsActions.SetSelection) { it(0, marker.length, false) }
            for (action in listOf(SemanticsActions.CopyText, SemanticsActions.CutText, SemanticsActions.PasteText)) {
                val callback = input.fetchSemanticsNode().config.getOrNull(action)?.action
                compose.runOnIdle { assertFalse(callback?.invoke() ?: false) }
            }
            input.performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.C)
                pressKey(Key.X)
                pressKey(Key.V)
                pressKey(Key.Insert)
                keyUp(Key.CtrlLeft)
                keyDown(Key.MetaLeft)
                pressKey(Key.C)
                pressKey(Key.X)
                pressKey(Key.V)
                keyUp(Key.MetaLeft)
                keyDown(Key.ShiftLeft)
                pressKey(Key.Insert)
                pressKey(Key.Delete)
                keyUp(Key.ShiftLeft)
                pressKey(Key.Copy)
                pressKey(Key.Cut)
                pressKey(Key.Paste)
            }
            compose.runOnIdle {
                assertEquals(marker, draft.text.toString())
                assertEquals(0, counter.reads)
                assertEquals(0, counter.writes)
                assertEquals(0, changes.get())
                assertEquals(sentinel, platform.primaryClip?.getItemAt(0)?.text?.toString())
            }
        } finally {
            compose.runOnUiThread {
                platform.removePrimaryClipChangedListener(listener)
                restoreClip(platform, previous)
            }
        }
    }

    @Test fun clipboardCounterDetectsRegularComposerCopyAndPaste() {
        val marker = "regular-draft-${UUID.randomUUID()}"
        val draft = TextFieldState()
        val platform = requireNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        var previous: ClipData? = null
        compose.runOnUiThread { previous = platform.primaryClip }
        val counter = CountingClipboard(platform)
        try {
            showComposer(draft, counter, temporary = false)
            val input = compose.onNodeWithContentDescription(testLabel(R.string.label_task_input))
            input.performTextInput(marker)
            input.performSemanticsAction(SemanticsActions.SetSelection) { it(0, marker.length, false) }
            input.performSemanticsAction(SemanticsActions.CopyText)
            compose.runOnIdle {
                assertTrue(counter.writes > 0)
                assertEquals(marker, platform.primaryClip?.getItemAt(0)?.text?.toString())
                draft.edit { replace(0, length, "") }
            }
            input.performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.V)
                keyUp(Key.CtrlLeft)
            }
            compose.runOnIdle {
                assertTrue(counter.reads > 0)
                assertEquals(marker, draft.text.toString())
            }
        } finally {
            compose.runOnUiThread { restoreClip(platform, previous) }
        }
    }

    private fun showComposer(draft: TextFieldState, clipboard: Clipboard, temporary: Boolean) {
        compose.setContent {
            NoemaTheme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    ConversationComposer(
                        draft = draft, effort = ReasoningEffort(), model = null, temporary = temporary,
                        enabled = true, busy = false, onEffortChange = {}, onSubmit = {}, onStop = {},
                    )
                }
            }
        }
    }

    private class CountingClipboard(private val platform: ClipboardManager) : Clipboard {
        var reads = 0
            private set
        var writes = 0
            private set

        override val nativeClipboard: ClipboardManager
            get() {
                reads++
                return platform
            }

        override suspend fun getClipEntry(): ClipEntry? {
            reads++
            return platform.primaryClip?.let(::ClipEntry)
        }

        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            writes++
            restoreClip(platform, clipEntry?.clipData)
        }
    }
}

class TemporaryDraftLifecycleTest {
    @get:Rule val compose = createAndroidComposeRule<TemporaryChatActivity>()

    @Test fun temporaryDraftLeavesNoSavedStateOrLocalMarkerAfterRecreationAndExit() {
        val marker = "private-draft-${UUID.randomUUID()}"
        val appData = compose.activity.dataDir
        val input = compose.onNodeWithContentDescription(testLabel(R.string.label_temporary_task_input))
        input.performTextInput(marker)
        assertEquals(marker, input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        val savedState = Bundle()
        compose.activityRule.scenario.onActivity { activity ->
            InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(activity, savedState)
        }
        assertTrue(savedState.isEmpty)
        compose.activityRule.scenario.recreate()
        assertEquals("", input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        input.performTextInput("新的输入")
        compose.onNodeWithContentDescription(testLabel(R.string.label_temporary_chat)).performClick()
        compose.waitForIdle()

        val utf16Marker = marker.toByteArray(Charsets.UTF_16LE).toString(Charsets.ISO_8859_1)
        listOf("databases", "files", "cache", "no_backup", "shared_prefs").forEach { directory ->
            File(appData, directory).walkTopDown().filter(File::isFile).forEach { file ->
                val bytes = file.readText(Charsets.ISO_8859_1)
                assertFalse("Private draft reached ${file.relativeTo(appData)}",
                    bytes.contains(marker) || bytes.contains(utf16Marker))
            }
        }
    }
}

private fun restoreClip(platform: ClipboardManager, previous: ClipData?) {
    when {
        previous != null -> platform.setPrimaryClip(previous)
        Build.VERSION.SDK_INT >= 28 -> platform.clearPrimaryClip()
        else -> platform.setPrimaryClip(ClipData.newPlainText("", ""))
    }
}
