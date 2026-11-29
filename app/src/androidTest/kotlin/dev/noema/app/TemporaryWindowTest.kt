package dev.noema.app

import android.os.Build
import android.view.View
import android.view.WindowManager
import android.view.contentcapture.ContentCaptureManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TemporaryWindowTest {
    @Test fun secureWindowAndInputPrivacySurviveActivityRecreation() {
        ActivityScenario.launch(TemporaryChatActivity::class.java).use { scenario ->
            scenario.onActivity(::verifyWindow)
            scenario.recreate()
            scenario.onActivity(::verifyWindow)
        }
    }

    private fun verifyWindow(activity: TemporaryChatActivity) {
        val window = activity.window
        assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        assertEquals(
            View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
            window.decorView.importantForAutofill,
        )
        if (Build.VERSION.SDK_INT >= 29) {
            assertFalse(activity.getSystemService(ContentCaptureManager::class.java)?.isContentCaptureEnabled ?: false)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            assertEquals(
                View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS,
                window.decorView.importantForContentCapture,
            )
        }
    }
}
