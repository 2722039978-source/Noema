package dev.noema.app

import androidx.core.content.edit

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge

class MainActivity : ComponentActivity() {
    private val intake by lazy { androidx.lifecycle.ViewModelProvider(this)[ConversationIntake::class.java] }

    private fun receive(input: Intent) {
        try {
            readConversationEntry(this, input)?.let { entry ->
                if (entry.action == EntryAction.Private) startActivity(Intent(this, TemporaryChatActivity::class.java))
                else {
                    intake.receive(entry)
                    when (entry.action) {
                        EntryAction.Photo, EntryAction.Voice, EntryAction.New -> runCatching {
                            getSystemService(android.content.pm.ShortcutManager::class.java)
                                ?.reportShortcutUsed(entry.action.name.lowercase(java.util.Locale.ROOT))
                        }
                        else -> Unit
                    }
                }
                setIntent(Intent(Intent.ACTION_MAIN))
            }
        } catch (_: RuntimeException) {
            android.widget.Toast.makeText(this, R.string.sys_share_bad, android.widget.Toast.LENGTH_SHORT).show()
            setIntent(Intent(Intent.ACTION_MAIN))
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) = super.attachBaseContext(newBase.inAppLocale())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferHighestRefreshRate()
        useNoemaEdgeToEdge()
        val app = application as NoemaApplication
        openTaskNotice(intent, app)
        if (savedInstanceState == null) receive(intent)
        runCatching { installVoicePhotoShortcuts() }
        setContent {
            ApplicationTheme {
                val appearance = androidx.compose.runtime.remember { appearancePreferences() }
                val guide = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(!appearance.getBoolean("guide_seen", false)) }
                if (guide.value) FirstUseGuide {
                    appearance.edit { putBoolean("guide_seen", true) }
                    guide.value = false
                }
                NoemaNavigation(app, app.conversations, intake) {
                    startActivity(Intent(this, TemporaryChatActivity::class.java))
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
        openTaskNotice(intent, application as NoemaApplication)
    }

    private fun openTaskNotice(intent: Intent, app: NoemaApplication) {
        val lease = TaskNoticeIntents.lease(this, intent, TaskNoticeIntents.OPEN, "open") ?: return
        app.taskForeground.openFromNotification(lease)
    }

    override fun onStart() {
        super.onStart()
        (application as NoemaApplication).foregroundActivity = this
    }

    override fun onResume() {
        super.onResume()
        preferHighestRefreshRate()
        (application as NoemaApplication).foregroundActivity = this
    }

    override fun onStop() {
        val app = application as NoemaApplication
        if (app.foregroundActivity === this) {
            app.foregroundActivity = null
            if (!isChangingConfigurations) app.flavorHost.onAppHidden()
        }
        super.onStop()
    }
}

internal fun ComponentActivity.useNoemaEdgeToEdge() = enableEdgeToEdge(
    statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
    navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.BLACK),
)
