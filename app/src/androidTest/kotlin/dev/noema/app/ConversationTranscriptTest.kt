package dev.noema.app

import android.content.ClipboardManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import dev.noema.agent.AgentTurnState
import dev.noema.agent.DeliveryOutcome
import dev.noema.agent.ReasoningEffort
import dev.noema.design.NoemaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ConversationTranscriptTest {
    @get:Rule val compose = createComposeRule()

    @Test fun temporaryTranscriptHasNoReplyOrCodeClipboardAction() {
        val temporary = mutableStateOf(true)
        val copied = mutableListOf<String>()
        val clipboard = object : Clipboard {
            override val nativeClipboard: ClipboardManager get() = error("Unexpected platform clipboard access")
            override suspend fun getClipEntry(): ClipEntry? = error("Unexpected clipboard read")
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                copied += requireNotNull(clipEntry?.clipData?.getItemAt(0)?.text).toString()
            }
        }
        val markdown = "## 示例\n\n```kotlin\nprintln(1)\n```"
        val turn = ConversationTurn(
            "turn", "看示例", ReasoningEffort(), modelId = "provider-model",
            state = AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList()), assistantText = markdown,
        )
        compose.setContent {
            NoemaTheme {
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    ConversationTranscriptView(listOf(turn), temporary.value, "chat", onOpen = {})
                }
            }
        }
        compose.onNodeWithText("示例").assertIsDisplayed()
        compose.onNodeWithText("provider-model").assertIsDisplayed()
        compose.onNodeWithContentDescription(testLabel(R.string.sys_speak)).assertDoesNotExist()
        compose.onNodeWithContentDescription(testLabel(R.string.label_copy_code)).assertDoesNotExist()
        compose.onNodeWithContentDescription(testLabel(R.string.label_copy_reply)).assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(emptyList<String>(), copied)
            temporary.value = false
        }
        compose.onNodeWithContentDescription(testLabel(R.string.sys_speak)).assertIsDisplayed()
        compose.onNodeWithContentDescription(testLabel(R.string.label_copy_code)).performClick()
        compose.onNodeWithContentDescription(testLabel(R.string.label_copy_reply)).performClick()
        compose.runOnIdle { assertEquals(listOf("println(1)", markdown), copied) }
    }

    @Test fun steeringSeparatesTheEarlierAnswerAndTheNewLiveAnswer() {
        val display = kotlinx.coroutines.flow.MutableStateFlow("beforeafter")
        val turn = ConversationTurn("turn", "initial", ReasoningEffort(), assistantText = "before",
            streamingAnswer = display, steering = listOf(dev.noema.agent.AgentEvent.UserSteering("correction", 6)))
        compose.setContent { NoemaTheme { ConversationTranscriptView(listOf(turn), true, "chat", onOpen = {}) } }
        compose.onNodeWithText("before").assertIsDisplayed()
        compose.onNodeWithText("correction").assertIsDisplayed()
        compose.onNodeWithText("after").assertIsDisplayed()
        compose.onNodeWithText("beforeafter").assertDoesNotExist()
    }

    @Test fun anOlderScrollPositionDoesNotFollowTheStreamingTailUntilRequested() {
        val base = "开头\n\n" + (1..70).joinToString("\n") { "段落 $it" }
        val turn = mutableStateOf(ConversationTurn("turn", "继续", ReasoningEffort(), assistantText = "$base\n\n开始尾部"))
        compose.setContent {
            NoemaTheme { ConversationTranscriptView(listOf(turn.value), false, "chat", onOpen = {}) }
        }
        compose.onNodeWithText("开始尾部").assertIsDisplayed()
        compose.runOnIdle { turn.value = turn.value.copy(assistantText = "$base\n\n流式尾部") }
        compose.onNodeWithText("流式尾部").assertIsDisplayed()

        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.onNodeWithText(testLabel(R.string.ui_back_to_latest)).assertIsDisplayed()
        compose.runOnIdle { turn.value = turn.value.copy(assistantText = "$base\n\n更新尾部") }
        compose.onNodeWithText("更新尾部").assertIsNotDisplayed()

        compose.onNodeWithText(testLabel(R.string.ui_back_to_latest)).performClick()
        compose.onNodeWithText("更新尾部").assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.ui_back_to_latest)).assertDoesNotExist()
    }
}
