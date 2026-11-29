package dev.noema.cua

import org.junit.Assert.*
import org.junit.Test

class CuaProjectionEligibilityTest {
    @Test fun onlyExactDebugTemplateWithSameSignerCanReachThePlatform() {
        val fixture = ProjectionFixtureTemplate.PackageName
        assertTrue(isDebugProjectionTemplate(true, fixture) { true })
        assertFalse(isDebugProjectionTemplate(true, fixture) { false })
        assertFalse(isDebugProjectionTemplate(false, fixture) { error("release must not query signer") })
        assertFalse(isDebugProjectionTemplate(true, "$fixture.copy") { error("lookalike must not query signer") })
        assertFalse(isDebugProjectionTemplate(true, "unreviewed.application") { error("unknown app must not query signer") })
    }
}
