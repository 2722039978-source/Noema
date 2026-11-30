package dev.noema.app

import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class TaskForegroundVisibilityTest {
    @Test fun aLiveStartedOwnerKeepsTurnsVisibleBeforeAnyCallbacksAreObserved() {
        val activity = Any()

        assertSame(activity, resolveTaskOwner(null, activity, Lifecycle.State.STARTED) { Lifecycle.State.STARTED })
        assertSame(activity, resolveTaskOwner(null, activity, Lifecycle.State.STARTED) { Lifecycle.State.RESUMED })
    }

    @Test fun serviceStartNeedsAResumedOwnerWhenTheResumeCallbackWasMissed() {
        val activity = Any()

        assertNull(resolveTaskOwner(null, activity, Lifecycle.State.RESUMED) { Lifecycle.State.STARTED })
        assertSame(activity, resolveTaskOwner(null, activity, Lifecycle.State.RESUMED) { Lifecycle.State.RESUMED })
    }

    @Test fun aStoppedOrDestroyedActivityCannotKeepAJobHosted() {
        val activity = Any()

        assertNull(resolveTaskOwner(null, activity, Lifecycle.State.STARTED) { Lifecycle.State.CREATED })
        assertNull(resolveTaskOwner(null, activity, Lifecycle.State.STARTED) { Lifecycle.State.DESTROYED })
    }
}
