package dev.noema.app

import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.view.contentcapture.ContentCaptureManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.lifecycle.ViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.noema.skills.DeepLinkTarget
import kotlinx.coroutines.launch

class TemporaryChatActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(newBase.inAppLocale())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(null)
        preferHighestRefreshRate()
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 29) {
            getSystemService(ContentCaptureManager::class.java)?.setContentCaptureEnabled(false)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.decorView.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        useNoemaEdgeToEdge()
        val app = application as NoemaApplication
        val factory = viewModelFactory { initializer { PrivateChatModel(app.privateConversation()) } }
        val runtime = ViewModelProvider(this, factory)[PrivateChatModel::class.java].runtime
        setContent {
            val state by runtime.state.collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            val images = remember(runtime) { runtime.imageLoader() }
            val page = remember {
                VisibleConversationPage("temporary", null) {
                    lifecycle.currentState == Lifecycle.State.RESUMED && hasWindowFocus()
                }
            }
            val exit = {
                runtime.close()
                finish()
            }
            ApplicationTheme {
                BackHandler(onBack = exit)
                CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
                    ConversationScreen(
                        state = state,
                        conversationId = null,
                        onToggleTemporary = exit,
                        onNewConversation = runtime::reset,
                        onOpen = { if (it == DeepLinkTarget.Home) runtime.reset() },
                        onEffortChange = { runtime.setEffort(null, it) },
                        onSubmit = { text -> scope.launch { runtime.submit(null, text, page) } },
                        onSubmitWithImages = { text, photos ->
                            this@TemporaryChatActivity.showSubmission(runtime.submitWithImages(null, text, photos, page))
                        },
                        onConversationImage = images,
                        onRetryTurn = { turnId -> scope.launch {
                            this@TemporaryChatActivity.showSubmission(runtime.retryVisible(null, turnId, page))
                        } },
                        onStop = { runtime.stop(null) },
                        onResumeTurn = { turnId -> scope.launch { runtime.resumeVisible(null, turnId, page) } },
                        onSelectModel = runtime::selectTemporaryModel,
                        onCheckModelConfig = { profileId ->
                            startActivity(ModelSettingsActivity.intent(this@TemporaryChatActivity, profileId))
                        },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.clear()
    }

    override fun onStart() {
        super.onStart()
        (application as NoemaApplication).foregroundTemporaryActivity = this
    }

    override fun onResume() {
        super.onResume()
        preferHighestRefreshRate()
    }

    override fun onStop() {
        val app = application as NoemaApplication
        if (app.foregroundTemporaryActivity === this) app.foregroundTemporaryActivity = null
        super.onStop()
    }
}

private class PrivateChatModel(val runtime: ConversationRuntime) : ViewModel() {
    override fun onCleared() = runtime.close()
}
