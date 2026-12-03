package dev.noema.app

import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.design.NoemaTheme
import org.junit.Rule
import org.junit.Test

internal fun testLabel(id: Int, vararg args: Any): String =
    InstrumentationRegistry.getInstrumentation().targetContext.inAppLocale().getString(id, *args)

class LocalizedGuideTest {
    @get:Rule val compose = createComposeRule()

    @Test fun nestedThemesKeepCanvasAndMaterialColorsWithinTheirWindow() {
        var lightCanvas = 0L
        var darkCanvas = 0L
        var outerAfter = 0L
        var darkSurface = 0L
        compose.setContent {
            NoemaTheme(dark = false) {
                lightCanvas = dev.noema.design.NoemaColors.Canvas.value.toLong()
                NoemaTheme(dark = true) {
                    darkCanvas = dev.noema.design.NoemaColors.Canvas.value.toLong()
                    darkSurface = androidx.compose.material3.MaterialTheme.colorScheme.surface.value.toLong()
                }
                outerAfter = dev.noema.design.NoemaColors.Canvas.value.toLong()
            }
        }
        compose.runOnIdle {
            org.junit.Assert.assertEquals(androidx.compose.ui.graphics.Color.White.value.toLong(), lightCanvas)
            org.junit.Assert.assertNotEquals(lightCanvas, darkCanvas)
            org.junit.Assert.assertEquals(darkCanvas, darkSurface)
            org.junit.Assert.assertEquals(lightCanvas, outerAfter)
        }
    }

    @Test fun modelSetupErrorsUseTheActiveLocaleAndKeepHttpEvidence() {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        for ((language, sample) in listOf("en" to "catalog", "zh-CN" to "模型列表")) {
            val config = Configuration(base.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(language)) }
            val ui = base.createConfigurationContext(config)
            val rendered = ui.modelSetupLabels().text(dev.noema.agent.SetupMessage.MissingNamedModel, "test-model", 200)
            org.junit.Assert.assertTrue(rendered.contains(sample) && rendered.contains("test-model") && rendered.contains("HTTP 200"))
            org.junit.Assert.assertTrue(ui.getString(R.string.mcp_rejected_tools, 3).contains("3"))
            org.junit.Assert.assertFalse(ui.getString(R.string.mcp_manifest_error).isBlank())
        }
    }

    @Test fun guideDisplaysAllThreeStepsWithLargeChineseText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val locale = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("zh-CN"))
            fontScale = 2f
        }
        val appContext = context.createConfigurationContext(locale)
        val visible = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalConfiguration provides locale, LocalContext provides appContext, LocalResources provides appContext.resources,
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f)) {
                NoemaTheme(dark = true) { if (visible.value) FirstUseGuide { visible.value = false } }
            }
        }
        for (step in listOf(R.string.guide_model, R.string.guide_workspace, R.string.guide_privacy)) {
            compose.onNodeWithText(appContext.getString(step)).assertIsDisplayed()
            val action = if (step == R.string.guide_privacy) R.string.done else R.string.next
            compose.onNodeWithText(appContext.getString(action)).performClick()
        }
        compose.onNodeWithText(appContext.getString(R.string.guide_privacy)).assertDoesNotExist()
    }
}
