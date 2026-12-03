package dev.noema.app

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.noema.agent.ReasoningEffort
import dev.noema.design.NoemaTheme
import dev.noema.skills.DeepLinkTarget
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ConversationEmptyStateTest {
    @get:Rule val compose = createComposeRule()

    @Test fun welcomeIsVisibleOnlyOnAResolvedEmptyConversation() {
        val state = mutableStateOf(ConversationSessionState(temporary = false))
        val route = mutableStateOf<String?>(null)
        compose.setContent {
            NoemaTheme {
                ConversationScreen(
                    state = state.value, conversationId = route.value, onToggleTemporary = {},
                    onNewConversation = {}, onOpen = {}, onEffortChange = {}, onSubmit = {}, onStop = {},
                )
            }
        }
        val welcome = compose.onNodeWithText(testLabel(R.string.ui_where_would_you_like_to_start))
        welcome.assertIsDisplayed()
        compose.onNodeWithContentDescription(testLabel(R.string.label_open_task_drawer)).assertIsDisplayed()
        compose.onNodeWithContentDescription(testLabel(R.string.label_temporary_chat)).assertIsDisplayed()
        compose.onNodeWithContentDescription(testLabel(R.string.ui_new_chat)).assertIsDisplayed()
        compose.onNodeWithContentDescription(testLabel(R.string.label_task_input)).assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(loadingHistory = true) }
        welcome.assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(loadingHistory = false, historyError = R.string.chat_history_read) }
        welcome.assertDoesNotExist()
        compose.runOnIdle { state.value = ConversationSessionState(temporary = true) }
        welcome.assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.ui_temporary_chat_no_saved_history)).assertIsDisplayed()
        compose.onNodeWithContentDescription(testLabel(R.string.label_temporary_task_input)).assertIsDisplayed()
        compose.runOnIdle {
            route.value = "chat"
            state.value = ConversationSessionState(
                temporary = false,
                transcripts = mapOf("chat" to ConversationTranscript(
                    "chat", "查询", listOf(ConversationTurn("turn", "已有任务", ReasoningEffort())),
                    ReasoningEffort(), 0L,
                )),
            )
        }
        welcome.assertDoesNotExist()
        compose.onNodeWithText("已有任务").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(temporary = true, temporaryConversationId = "chat", modelError = R.string.chat_model_read) }
        compose.onNodeWithText(testLabel(R.string.chat_model_read)).assertIsDisplayed()
        compose.onNodeWithText("已有任务").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(modelError = null) }
        compose.onNodeWithText(testLabel(R.string.chat_model_read)).assertDoesNotExist()
    }

    @Test fun quickIntentsPrefillForReviewAndModelSettingsStayInRegularChat() {
        val state = mutableStateOf(ConversationSessionState(temporary = false))
        val opened = mutableListOf<DeepLinkTarget>()
        val sent = mutableListOf<String>()
        compose.setContent {
            NoemaTheme {
                ConversationScreen(
                    state = state.value, conversationId = null,
                    onToggleTemporary = { state.value = ConversationSessionState(temporary = true) },
                    onNewConversation = {}, onOpen = { opened += it }, onEffortChange = {},
                    onSubmit = { sent += it }, onStop = {},
                )
            }
        }

        compose.onNodeWithContentDescription(testLabel(R.string.detail_model_settings)).performClick()
        compose.onNodeWithText(testLabel(R.string.label_create_word_or_powerpoint_file)).performClick()
        compose.onNodeWithContentDescription(testLabel(R.string.label_task_input)).assertTextContains(testLabel(R.string.label_generate_an_editable_word_document_or_powerpoint))
        compose.runOnIdle {
            assertEquals(listOf(DeepLinkTarget.Connections), opened)
            assertEquals(emptyList<String>(), sent)
        }

        compose.onNodeWithContentDescription(testLabel(R.string.ui_new_chat)).performClick()
        val resetDraft = compose.onNodeWithContentDescription(testLabel(R.string.label_task_input)).fetchSemanticsNode().config[SemanticsProperties.EditableText]
        assertEquals("", resetDraft.text)
        compose.onNodeWithText(testLabel(R.string.label_start_temporary_chat)).performClick()
        compose.onNodeWithContentDescription(testLabel(R.string.detail_model_settings)).assertDoesNotExist()
        compose.onNodeWithText(testLabel(R.string.label_create_word_or_powerpoint_file)).assertDoesNotExist()
        compose.onNodeWithText(testLabel(R.string.ui_temporary_chat_no_saved_history)).assertIsDisplayed()
    }
}
