package dev.noema.app

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import dev.noema.agent.AgentTurnState
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelProfile
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.RunFailure
import dev.noema.design.NoemaTheme
import dev.noema.skills.DeepLinkTarget
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.CredentialBinding
import dev.noema.storage.CredentialStatus
import dev.noema.storage.CredentialWrite
import dev.noema.storage.ModelProfileEntity
import dev.noema.storage.NoemaDatabase
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.net.URI
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalTestApi::class)
class ModelQuickSetupTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun deepSeekPresetStartsWithASelectedModelAndAnAdvancedSection() {
        val app = compose.activity.application as NoemaApplication
        showSettings(app.models, app.credentials)

        for (provider in listOf("DeepSeek", "OpenAI", "Anthropic Claude", "Google Gemini", testLabel(R.string.custom_endpoint))) {
            compose.onNodeWithText(provider).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("DeepSeek").performScrollTo().performClick()
        compose.onNode(hasText("deepseek-flash") and isSelected()).assertIsDisplayed()
        compose.onNodeWithText("deepseek-v4-pro").assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.label_paste_api_key)).assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.label_test_connection_and_enable)).assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.ui_save_without_testing)).assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.label_model_id)).assertDoesNotExist()
        compose.onNodeWithText(testLabel(R.string.ui_storage_for_new_keys)).assertDoesNotExist()
        compose.onNodeWithText(testLabel(R.string.ui_advanced_options)).performScrollTo().performClick()
        compose.onNodeWithText(testLabel(R.string.label_model_id)).assertExists()
    }

    @Test fun openAiOffersFourModelsWithMiniSelectedOnEntry() {
        val app = compose.activity.application as NoemaApplication
        showSettings(app.models, app.credentials)
        compose.onNodeWithText("OpenAI").performClick()
        compose.onNode(hasText("gpt-5.4-mini") and isSelected()).assertIsDisplayed()
        for (id in listOf("gpt-5.4", "gpt-6.2-sol", "gpt-6.2-astra")) compose.onNodeWithText(id).assertExists()
    }

    @Test fun modelSettingsActivityUsesASecureWindow() {
        ActivityScenario.launch<ModelSettingsActivity>(ModelSettingsActivity.intent(compose.activity, null)).use { settings ->
            settings.onActivity {
                assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
        }
    }

    @Test fun pastedKeySurvivesTheBackgroundAndAnExplicitOriginEditBeforeSave() = withModelStore { store, credentials ->
        val activated = AtomicInteger()
        val clipboard = requireNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        val secret = "model-fixture-${UUID.randomUUID()}"
        var previousClip: ClipData? = null
        val bindings = mutableListOf<CredentialBinding>()
        compose.runOnUiThread { previousClip = clipboard.primaryClip }
        try {
            showSettings(store, credentials) { activated.incrementAndGet() }
            compose.onNodeWithText(testLabel(R.string.custom_endpoint)).performClick()
            field(testLabel(R.string.label_api_base_address)).performTextReplacement("https://before.example/v1")
            field(testLabel(R.string.label_model_id)).performTextReplacement("deepseek-reasoner")
            compose.onNodeWithText(testLabel(R.string.label_test_connection_and_enable)).performClick()
            compose.onNodeWithText(testLabel(R.string.label_paste_an_api_key_for_this_endpoint)).assertIsDisplayed()

            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnUiThread { clipboard.setPrimaryClip(ClipData.newPlainText("测试", secret)) }
            field(testLabel(R.string.label_paste_api_key)).performScrollTo().performClick().performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.V)
                keyUp(Key.CtrlLeft)
            }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            field(testLabel(R.string.label_api_base_address)).performScrollTo().performTextReplacement("https://after.example/v1")
            compose.onNodeWithText(testLabel(R.string.ui_advanced_options)).performScrollTo().performClick()
            compose.onNodeWithText(testLabel(R.string.label_memory_only)).performScrollTo().performClick()
            compose.onNodeWithText(testLabel(R.string.ui_save_without_testing)).performClick()
            compose.waitUntil(5_000) { activated.get() == 1 }

            runBlocking {
                val row = store.profiles.first().single()
                val binding = verifyBinding(row, "https://after.example", secret, credentials)
                bindings += binding
                val oldOrigin = CredentialBinding.forModel(requireNotNull(row.capabilities()).profile.copy(
                    endpoint = URI("https://before.example/v1/chat/completions"),
                ))
                assertNull(credentials.keyFor(oldOrigin))
                assertEquals("deepseek-reasoner", row.modelId)
            }
        } finally {
            compose.runOnUiThread {
                if (previousClip != null) clipboard.setPrimaryClip(requireNotNull(previousClip))
                else if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip()
                else clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            }
            runBlocking { bindings.forEach { credentials.remove(it) } }
        }
    }

    @Test fun blankKeyKeepsSameOriginBindingAndConfirmedListDeletionRemovesPersistentOrMemoryKey() = withModelStore { store, credentials ->
        val draft = ModelProvider.OpenAi.defaultDraft()
        val original = (draft.prepareSave(null) as ModelDraftValidation.Valid).profile
        val binding = CredentialBinding.forModel(requireNotNull(original.capabilities()).profile)
        val secret = "model-fixture-${UUID.randomUUID()}"
        val bytes = secret.encodeToByteArray()
        val activated = AtomicInteger()
        try {
            runBlocking {
                val result = store.saveAndActivate(original, null, resolveCredential = { key ->
                    when (val write = credentials.storeHardware(key, bytes)) {
                        is CredentialWrite.NeedsChoice -> credentials.chooseMemoryOnly(write.offer, bytes)
                        else -> write
                    }
                })
                assertTrue(result is ModelActivation.Activated)
            }
            val lease = runBlocking { requireNotNull(credentials.credentialFor(binding)) }
            showSettings(store, credentials) { activated.incrementAndGet() }
            compose.onNodeWithText(testLabel(R.string.ui_edit)).performScrollTo().performClick()
            compose.onNodeWithText("gpt-6.2-sol").performScrollTo().performClick()
            compose.onNodeWithText(testLabel(R.string.label_new_api_key_leave_empty_to_keep)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(testLabel(R.string.ui_save_without_testing)).performClick()
            compose.waitUntil(5_000) { activated.get() == 1 }
            runBlocking {
                val edited = store.profiles.first().single()
                assertEquals("gpt-6.2-sol", edited.modelId)
                assertEquals(original.profileId, edited.profileId)
                assertNotEquals(original.revision, edited.revision)
                assertEquals(binding, verifyBinding(edited, "https://api.openai.com", secret, credentials))
            }

            compose.onNodeWithText(testLabel(R.string.audit_delete)).performScrollTo().performClick()
            compose.onNodeWithText(testLabel(R.string.ui_confirm_deletion)).performClick()
            compose.waitUntil(5_000) { runBlocking { store.profiles.first().isEmpty() } }
            runBlocking {
                assertFalse(lease.isCurrent())
                assertEquals(CredentialStatus.Missing, credentials.status(binding))
                assertEquals(CredentialStatus.Missing, AndroidCredentialStore(compose.activity).status(binding))
            }
        } finally {
            bytes.fill(0)
            runBlocking { credentials.remove(binding) }
        }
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
        compose.onNodeWithText(testLabel(R.string.model_error_provider)).assertIsDisplayed()
        compose.onNodeWithText(testLabel(R.string.ui_check_model_settings)).performClick()
        compose.runOnIdle { assertEquals(listOf(DeepLinkTarget.ModelDetail("configured-profile")), destinations) }
    }

    private fun field(label: String) = compose.onNode(hasText(label) and hasSetTextAction())

    private fun showSettings(store: ModelProfileStore, credentials: AndroidCredentialStore, activated: (Long?) -> Unit = {}) {
        compose.setContent {
            NoemaTheme {
                SettingsPage("模型", onBack = {}) {
                    ModelSettingsContent(store, credentials, onActivated = activated, onOpenModel = {})
                }
            }
        }
    }

    private fun withModelStore(test: (ModelProfileStore, AndroidCredentialStore) -> Unit) {
        val context = compose.activity.applicationContext
        val name = "model-setup-${UUID.randomUUID()}.db"
        val database = NoemaDatabase.open(context, name)
        try {
            test(ModelProfileStore(database.modelProfileDao()) {}, AndroidCredentialStore(context))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private suspend fun verifyBinding(row: ModelProfileEntity, origin: String, secret: String, credentials: AndroidCredentialStore): CredentialBinding {
        assertEquals(origin, row.origin)
        assertTrue(row.selected)
        val binding = CredentialBinding.forModel(requireNotNull(row.capabilities()).profile)
        assertEquals(secret, credentials.keyFor(binding))
        return binding
    }
}
