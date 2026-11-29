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

        compose.onNodeWithContentDescription("模型设置").performClick()
        compose.onNodeWithText("生成 Word / PPT").performClick()
        compose.onNodeWithContentDescription("输入任务").assertTextContains("帮我生成一份可编辑的 Word 文档或 PPT。")
        compose.runOnIdle {
            assertEquals(listOf(DeepLinkTarget.Connections), opened)
            assertEquals(emptyList<String>(), sent)
        }

        compose.onNodeWithContentDescription("新对话").performClick()
        val resetDraft = compose.onNodeWithContentDescription("输入任务").fetchSemanticsNode().config[SemanticsProperties.EditableText]
        assertEquals("", resetDraft.text)
        compose.onNodeWithText("开启无痕临时对话").performClick()
        compose.onNodeWithContentDescription("模型设置").assertDoesNotExist()
        compose.onNodeWithText("生成 Word / PPT").assertDoesNotExist()
        compose.onNodeWithText("临时对话 · 不写入历史").assertIsDisplayed()
    }
}
