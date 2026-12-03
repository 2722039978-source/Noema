package dev.noema.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.IntentCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelProfile
import dev.noema.design.NoemaTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.net.URI

class ConversationCameraLifecycleTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val camera = CameraResultFixture(context)
    private val cameraCache = File(context.cacheDir, "conversation-camera")

    @Test fun pendingPhotoIsImportedAfterRecreatingTheNewConversation() = importAcrossRecreation(resultReceived = false)

    @Test fun receivedPhotoIsImportedWhenTheActivityRecreatesBeforeDecoding() = importAcrossRecreation(resultReceived = true)

    private fun importAcrossRecreation(resultReceived: Boolean) {
        val content = conversation(temporary = false)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent(content = content) }
            compose.onNodeWithContentDescription(testLabel(R.string.ui_new_chat)).performClick()
            compose.onNodeWithContentDescription(testLabel(R.string.label_take_photo)).performClick()
            val output = requireNotNull(IntentCompat.getParcelableExtra(
                camera.intent, MediaStore.EXTRA_OUTPUT, android.net.Uri::class.java,
            ))
            val file = File(cameraCache, requireNotNull(output.lastPathSegment))
            try {
                val bitmap = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888)
                try {
                    requireNotNull(context.contentResolver.openOutputStream(output)).use {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally {
                    bitmap.recycle()
                }

                if (resultReceived) compose.mainClock.autoAdvance = false
                try {
                    if (resultReceived) scenario.onActivity { camera.complete() }
                    scenario.recreate()
                    scenario.onActivity { it.setContent(content = content) }
                } finally {
                    compose.mainClock.autoAdvance = true
                }
                if (!resultReceived) compose.runOnIdle { camera.complete() }
                compose.waitUntil(5_000) { hasDraftPhoto() && !file.exists() }
            } finally {
                file.delete()
            }
        }
    }

    @Test fun temporaryCameraImportsABitmapWithoutAnOutputFileOrSavedState() {
        val content = conversation(temporary = true)
        val initialFiles = cameraCache.list()?.toSet().orEmpty()
        ActivityScenario.launch(TemporaryChatActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent(content = content) }
            compose.onNodeWithContentDescription(testLabel(R.string.label_take_photo)).performClick()
            assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, camera.intent.action)
            assertFalse(camera.intent.hasExtra(MediaStore.EXTRA_OUTPUT))
            assertNull(camera.intent.clipData)
            assertEquals(initialFiles, cameraCache.list()?.toSet().orEmpty())

            val bitmap = Bitmap.createBitmap(32, 16, Bitmap.Config.ARGB_8888)
            try {
                compose.runOnIdle { camera.complete(Intent().putExtra("data", bitmap)) }
                compose.waitUntil(5_000) { hasDraftPhoto() }
                assertEquals(initialFiles, cameraCache.list()?.toSet().orEmpty())

                val saved = Bundle()
                scenario.onActivity {
                    InstrumentationRegistry.getInstrumentation().callActivityOnSaveInstanceState(it, saved)
                }
                assertTrue(saved.isEmpty)
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    private fun hasDraftPhoto() = compose.onAllNodes(hasContentDescription("移除图片 1"))
        .fetchSemanticsNodes().size == 1

    private fun conversation(temporary: Boolean): @Composable () -> Unit = {
        CompositionLocalProvider(LocalActivityResultRegistryOwner provides camera) {
            NoemaTheme {
                ConversationScreen(
                    state = ConversationSessionState(temporary = temporary, model = ImageModel),
                    conversationId = null, onToggleTemporary = {}, onNewConversation = {}, onOpen = {},
                    onEffortChange = {}, onSubmit = {}, onStop = {}, onSubmitWithImages = { _, _ -> true },
                )
            }
        }
    }

    private class CameraResultFixture(private val context: Context) : ActivityResultRegistryOwner {
        lateinit var intent: Intent
            private set
        private var requestCode = 0

        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                this@CameraResultFixture.requestCode = requestCode
                intent = contract.createIntent(context, input)
            }
        }

        fun complete(data: Intent? = null) {
            assertTrue(activityResultRegistry.dispatchResult(requestCode, Activity.RESULT_OK, data))
        }
    }

    private companion object {
        val ImageModel = ModelCapabilities(
            ModelProfile("photo-fixture", "1", "fixture", URI("https://example.invalid/v1"), LlmProtocol.OpenAiChat),
            windowTokens = 8192, maxOutputTokens = 1024, supportsTools = false, supportsImages = true,
        )
    }
}
