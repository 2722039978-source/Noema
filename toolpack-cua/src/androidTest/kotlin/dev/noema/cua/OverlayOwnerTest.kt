package dev.noema.cua

import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.savedstate.findViewTreeSavedStateRegistryOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OverlayOwnerTest {
    @Test
    fun composeViewGetsIndependentOwnersAndReleasesThem() {
        val test = InstrumentationRegistry.getInstrumentation()
        test.runOnMainSync {
            val view = ComposeView(test.targetContext)
            val owner = OverlayOwner()
            owner.install(view)
            assertSame(owner, view.findViewTreeLifecycleOwner())
            assertSame(owner, view.findViewTreeSavedStateRegistryOwner())
            assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
            owner.destroy(view)
            assertEquals(Lifecycle.State.DESTROYED, owner.lifecycle.currentState)
            assertNull(view.findViewTreeLifecycleOwner())
            assertNull(view.findViewTreeSavedStateRegistryOwner())
        }
    }
}
