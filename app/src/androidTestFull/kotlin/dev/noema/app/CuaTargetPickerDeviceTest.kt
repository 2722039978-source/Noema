package dev.noema.app

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.cua.CuaEligibleTarget
import dev.noema.design.NoemaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CuaTargetPickerDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun anEmptyListOffersPermissionSettingsAndRefresh() {
        var settingsOpened = false
        var refreshed = false
        compose.setContent {
            NoemaTheme {
                CuaTargetPicker(emptyList(), loading = false, onDismiss = {}, onSelect = {},
                    onOpenPermissions = { settingsOpened = true }, onRefresh = { refreshed = true })
            }
        }
        compose.onNodeWithText(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.full_no_eligible_apps)).assertIsDisplayed()
        compose.onNodeWithText(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.full_open_app_permissions)).performClick()
        compose.onNodeWithText(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.getString(R.string.full_refresh)).performClick()
        compose.runOnIdle {
            assertTrue(settingsOpened)
            assertTrue(refreshed)
        }
    }

    @Test fun packageSearchShowsOnlyMatchingAppsAndSelectsTheirStablePackageName() {
        var selected: String? = null
        compose.setContent {
            NoemaTheme {
                CuaTargetPicker(
                    listOf(CuaEligibleTarget("com.example.notes", "本地笔记"), CuaEligibleTarget("com.example.maps", "地图")),
                    loading = false, onDismiss = {}, onSelect = { selected = it },
                    onOpenPermissions = {}, onRefresh = {},
                )
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("example.notes")
        compose.onNodeWithText("地图").assertDoesNotExist()
        compose.onNodeWithText("本地笔记").assertIsDisplayed()
        compose.onNodeWithText("com.example.notes").performClick()
        compose.runOnIdle { assertEquals("com.example.notes", selected) }
    }
}
