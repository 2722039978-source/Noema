package dev.noema.app

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.noema.design.NoemaTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferHighestRefreshRate()
        useNoemaEdgeToEdge()
        val app = application as NoemaApplication
        openTaskNotice(intent, app)
        setContent {
            NoemaTheme {
                NoemaNavigation(app, app.conversations) {
                    startActivity(Intent(this, TemporaryChatActivity::class.java))
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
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
