package dev.noema.app

import androidx.compose.ui.res.stringResource

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.noema.agent.ReasoningEffort

/** Opens ordinary model settings without passing any temporary conversation ID or message. */
class ModelSettingsActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(newBase.inAppLocale())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        useNoemaEdgeToEdge()
        val app = application as NoemaApplication
        val initial = intent.getStringExtra(ProfileId)
        setContent {
            var profile by remember { mutableStateOf(initial) }
            val back: () -> Unit = { if (initial == null && profile != null) profile = null else finish() }
            val activated: (Long?) -> Unit = { elapsed ->
                if (elapsed != null) Toast.makeText(this, getString(R.string.detail_connected_ms, elapsed), Toast.LENGTH_SHORT).show()
                finish()
            }
            ApplicationTheme {
                BackHandler(onBack = back)
                val current = profile
                if (current == null) {
                    SettingsPage(stringResource(R.string.ui_model_settings), back) {
                        ModelSettingsContent(app.models, app.credentials, onActivated = activated, onOpenModel = { profile = it })
                    }
                } else {
                    ModelDetailRoute(current, app.models, app.credentials, ReasoningEffort(), back,
                        onProfileReplaced = { profile = it }, onTestedActivation = { activated(it) })
                }
            }
        }
    }

    internal companion object {
        private const val ProfileId = "profileId"
        fun intent(context: Context, profileId: String?) = Intent(context, ModelSettingsActivity::class.java)
            .putExtra(ProfileId, profileId)
    }
}
