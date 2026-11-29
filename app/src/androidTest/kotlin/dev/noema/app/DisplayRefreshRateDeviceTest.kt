package dev.noema.app

import android.app.Activity
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DisplayRefreshRateDeviceTest {
    @Test fun regularWindowRequestsHighestRateAtCurrentResolution() = assertRequestedRate(MainActivity::class.java)

    @Test fun privateWindowRequestsHighestRateAtCurrentResolution() = assertRequestedRate(TemporaryChatActivity::class.java)

    @Suppress("DEPRECATION")
    private fun <T : Activity> assertRequestedRate(activity: Class<T>) {
        ActivityScenario.launch(activity).use { scenario ->
            scenario.onActivity { host ->
                val screen = requireNotNull(if (Build.VERSION.SDK_INT >= 30) host.display else host.windowManager.defaultDisplay)
                val current = screen.mode
                val requested = screen.supportedModes.single { it.modeId == host.window.attributes.preferredDisplayModeId }
                assertEquals(current.physicalWidth, requested.physicalWidth)
                assertEquals(current.physicalHeight, requested.physicalHeight)
                val highest = screen.supportedModes.filter {
                    it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
                }.maxOf { it.refreshRate }
                assertEquals(highest, requested.refreshRate, .001f)
            }
        }
    }
}
