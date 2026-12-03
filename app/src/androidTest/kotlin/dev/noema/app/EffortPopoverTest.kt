package dev.noema.app

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.EffortTier
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelProfile
import dev.noema.agent.ReasoningEffort
import dev.noema.design.NoemaTheme
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class EffortPopoverTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun accessibilityCanSetEachBoundaryAndBackDismissesThePopup() {
        var last = ReasoningEffort()
        compose.setContent {
            NoemaTheme {
                var open by remember { mutableStateOf(false) }
                var effort by remember { mutableStateOf(ReasoningEffort()) }
                Box(Modifier.fillMaxWidth()) {
                    TextButton(onClick = { open = true }) { Text("打开推理强度") }
                    if (open) {
                        EffortPopover(
                            effort = effort,
                            modelLabel = "测试模型",
                            effectiveLabel = testLabel(R.string.state_endpoint_default),
                            onEffortChange = { value -> last = value; effort = value },
                            onDismissRequest = { open = false },
                        )
                    }
                }
            }
        }
        val slider = compose.onNodeWithContentDescription(testLabel(R.string.effort_slider))
        slider.assertDoesNotExist()
        compose.onNodeWithText("打开推理强度").performClick()
        compose.onNodeWithText("测试模型").assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.state_endpoint_default)).assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.ui_select_reasoning_effort)).assertIsDisplayed()
        slider.assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("StardustTrack", useUnmergedTree = true).assertHeightIsEqualTo(36.dp)
        for ((value, tier) in listOf(
            0.249f to EffortTier.Light,
            0.250f to EffortTier.Standard,
            0.559f to EffortTier.Standard,
            0.560f to EffortTier.High,
            0.839f to EffortTier.High,
            0.840f to EffortTier.Ultra,
            1f to EffortTier.Ultra,
        )) {
            slider.performSemanticsAction(SemanticsActions.SetProgress) { setValue -> setValue(value) }
            compose.runOnIdle {
                assertEquals(value, last.value, 0.0001f)
                assertEquals(tier, last.tier)
            }
        }
        compose.onNodeWithText(testLabel(R.string.ui_reset)).performClick()
        compose.runOnIdle { assertEquals(ReasoningEffort(), last) }
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        slider.assertDoesNotExist()
        compose.onNodeWithTag("StardustTrack", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("打开推理强度").assertIsDisplayed()
    }

    @Test
    fun compactRailAndModelSwitchKeepTheGivenSelectionList() {
        var selected = ""
        val model = ConversationModelChoice(
            "approved", "已授权模型", ModelCapabilities(
                ModelProfile("approved", "1", "model", URI("https://api.example.invalid/chat"), LlmProtocol.OpenAiChat),
                windowTokens = 8192, maxOutputTokens = 1024, supportsTools = false,
            ),
        )
        compose.setContent {
            NoemaTheme {
                Box(Modifier.fillMaxWidth()) {
                    EffortPopover(
                        effort = ReasoningEffort(),
                        modelLabel = testLabel(R.string.ui_current_model),
                        effectiveLabel = testLabel(R.string.state_endpoint_default),
                        onEffortChange = {},
                        onDismissRequest = {},
                        compact = true,
                        modelChoices = listOf(model),
                        onSelectModel = { selected = it },
                    )
                }
            }
        }
        compose.onNodeWithContentDescription(testLabel(R.string.effort_slider)).assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("StardustTrack", useUnmergedTree = true).assertHeightIsEqualTo(32.dp)
        compose.onNodeWithText("已授权模型").assertDoesNotExist()
        compose.onNodeWithText(testLabel(R.string.ui_current_model)).performClick()
        compose.onNodeWithText("未授权模型").assertDoesNotExist()
        compose.onNodeWithText("已授权模型").performClick()
        compose.runOnIdle { assertEquals("approved", selected) }
        compose.onNodeWithText("已授权模型").assertDoesNotExist()
    }
}
