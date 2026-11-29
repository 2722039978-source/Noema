package dev.noema.cua

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProjectionPreflightDeviceTest {
    @Test fun unknownTemplateDoesNotReachConsentEvenWithCurrentAuthority() {
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.context
        val intent = Intent(context, ProjectionFixtureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ActivityScenario.launch<ProjectionFixtureActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                var authorityChecks = 0
                val port = CuaProjectionPort(activity, object : CuaProjectionAuthority {
                    override fun isCurrent(binding: CuaProjectionBinding): Boolean {
                        authorityChecks++
                        return true
                    }

                    override fun currentWindow(binding: CuaProjectionBinding): CuaProjectionWindowProof? =
                        error("Unknown template should be rejected before any current window query")

                    override fun onProjectionRevoked(binding: CuaProjectionBinding) = Unit
                }, android.R.drawable.ic_dialog_info)
                val binding = CuaProjectionBinding("session", 1L, "unreviewed.application", 1, 0)
                assertFalse(port.supportsTarget(binding.packageName))
                assertNull(port.prepareConsent(activity, binding))
                assertEquals(CuaProjectionState.Unavailable(CuaProjectionFailure.UnsupportedTemplate), port.state.value)
                assertNull(ProjectionInbox.current())
                assertEquals(0, authorityChecks)
            }
        }
    }
}
