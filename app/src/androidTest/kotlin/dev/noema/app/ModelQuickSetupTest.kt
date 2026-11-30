package dev.noema.app

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.AgentTurnState
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelProfile
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.RunFailure
import dev.noema.design.NoemaTheme
import dev.noema.skills.DeepLinkTarget
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.net.URI

class ModelQuickSetupTest {
    @get:Rule val compose = createComposeRule()

    @Test fun deepSeekPresetStartsWithASelectedModelAndAnAdvancedSection() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NoemaApplication
        compose.setContent {
            NoemaTheme {
                SettingsPage("模型", onBack = {}) {
                    ModelSettingsContent(app.models, app.credentials, onOpenModel = {})
                }
            }
        }

        for (provider in listOf("DeepSeek", "OpenAI", "Claude", "自定义兼容中转")) {
            compose.onNodeWithText(provider).assertIsDisplayed()
        }
        compose.onNodeWithText("DeepSeek").performClick()
        compose.onNode(hasText("deepseek-flash") and isSelected()).assertIsDisplayed()
        compose.onNodeWithText("deepseek-v4-pro").assertIsDisplayed()
        compose.onNodeWithText("粘贴 API Key").assertIsDisplayed()
        compose.onNodeWithText("测试连接并启用").assertIsDisplayed()
        compose.onNodeWithText("跳过测试直接保存").assertIsDisplayed()
        compose.onNodeWithText("模型 ID").assertDoesNotExist()
        compose.onNodeWithText("新密钥存储方式").assertDoesNotExist()
        compose.onNodeWithText("高级选项").performClick()
        compose.onNodeWithText("模型 ID").assertExists()
    }

    @Test fun failedModelCardOpensTheConfigurationForThatTurn() {
        val destinations = mutableListOf<DeepLinkTarget>()
        val failure = AgentTurnState.Failed(RunFailure.Provider, "模型流未成功完成 · Provider")
        compose.setContent {
            NoemaTheme {
                ConversationTranscriptView(
                    turns = listOf(ConversationTurn("turn", "你好", ReasoningEffort(), state = failure,
                        modelProfile = ModelProfile("configured-profile", "1", "deepseek-flash",
                            URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat))),
                    temporary = false, conversationId = "chat", onOpen = { destinations += it }, modifier = Modifier.fillMaxSize(),
                )
            }
        }
        compose.onNodeWithText("模型服务未完成请求，请检查模型配置后重试").assertIsDisplayed()
        compose.onNodeWithText("检查模型配置").performClick()
        compose.runOnIdle { assertEquals(listOf(DeepLinkTarget.ModelDetail("configured-profile")), destinations) }
    }
}
