package dev.noema.app

import org.junit.Assert.assertEquals
import org.junit.Test

class TrustedConfirmationTest {
    @Test fun unavailableWindowInvalidatesChallengeAndCannotBeRetriedAfterItBecomesAvailable() {
        var approvals = 0
        var invalidations = 0
        val confirmation = TrustedConfirmation { invalidations++ }
        confirmation.approve { approvals++ }
        confirmation.isTrusted = { true }
        confirmation.approve { approvals++ }
        assertEquals(0, approvals)
        assertEquals(1, invalidations)
    }

    @Test fun verifiedWindowConsumesOnceBeforeCallbackCanReenter() {
        var approvals = 0
        var invalidations = 0
        val confirmation = TrustedConfirmation { invalidations++ }.apply { isTrusted = { true } }
        confirmation.approve {
            approvals++
            confirmation.approve { approvals++ }
        }
        confirmation.invalidate()
        assertEquals(1, approvals)
        assertEquals(0, invalidations)
    }
}
