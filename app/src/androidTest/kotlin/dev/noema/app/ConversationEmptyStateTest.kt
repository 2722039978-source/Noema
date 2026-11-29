package dev.noema.app

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import dev.noema.agent.ReasoningEffort
import dev.noema.design.NoemaTheme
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
        val welcome = compose.onNodeWithText("今天想从哪里开始？")
        welcome.assertIsDisplayed()
        compose.onNodeWithContentDescription("打开任务抽屉").assertIsDisplayed()
        compose.onNodeWithContentDescription("临时对话").assertIsDisplayed()
        compose.onNodeWithContentDescription("新对话").assertIsDisplayed()
        compose.onNodeWithContentDescription("输入任务").assertIsDisplayed()
        compose.runOnIdle { state.value = state.value.copy(loadingHistory = true) }
        welcome.assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(loadingHistory = false, historyError = "测试加载失败") }
        welcome.assertDoesNotExist()
        compose.runOnIdle { state.value = ConversationSessionState(temporary = true) }
        welcome.assertIsDisplayed()
        compose.onNodeWithText("临时对话 · 不写入历史").assertIsDisplayed()
        compose.onNodeWithContentDescription("输入临时任务").assertIsDisplayed()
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
    }
}
