package dev.noema.cua

import org.junit.Assert.assertEquals
import org.junit.Test

class CuaTargetDiscoveryTest {
    @Test fun multiAppGrantPinsEveryIdentityAtomicallyAndRejectsAmbiguousTargets() {
        val five = (1..5).map { "fixture.app$it" }.toSet()
        val primary = five.first()
        val pinned = requireNotNull(pinCuaTargets(primary, five) { "$it@v1" })
        org.junit.Assert.assertEquals(five, pinned.keys)
        org.junit.Assert.assertEquals("$primary@v1", pinned[primary])
        org.junit.Assert.assertNull(pinCuaTargets(primary, five + "fixture.six") { it })
        org.junit.Assert.assertNull(pinCuaTargets(primary, emptySet()) { it })
        org.junit.Assert.assertNull(pinCuaTargets("outside", five) { it })
        org.junit.Assert.assertNull(pinCuaTargets(primary, five) { pkg -> pkg.takeUnless { it == five.last() } })
    }

    @Test fun manuallyLaunchingTheSamePackageStillRequiresTheExactComponentProfileUidAndInstall() {
        val component = "sample.app/.Main"
        org.junit.Assert.assertTrue(profileLaunchMatches(component, component, 10123, 10123, true, 20, 20))
        org.junit.Assert.assertFalse(profileLaunchMatches(component, component, 10123, 10123, false, 20, 20))
        org.junit.Assert.assertFalse(profileLaunchMatches(component, component, 10123, 1010123, true, 20, 20))
        org.junit.Assert.assertFalse(profileLaunchMatches(component, component, 10123, 10123, true, 20, 21))
        org.junit.Assert.assertFalse(profileLaunchMatches(component, "sample.app/.Other", 10123, 10123, true, 20, 20))
    }

    @Test fun mixedProfilesHideOnlyPackagesAlsoInstalledOutsideTheOwner() {
        val results = selectCuaTargets(
            listOf("com.example.notes", "com.example.chat", "com.example.maps", "com.example.notes"),
            { error("Launcher candidates were available") },
            packageName = { it },
            isConflict = setOf("com.example.chat", "com.example.work")::contains,
        )

        assertEquals(listOf("com.example.notes", "com.example.maps"), results)
    }

    @Test fun packageManagerFallbackStillRejectsConflictingPackages() {
        val results = selectCuaTargets(
            emptyList(), { listOf("com.example.notes", "com.example.chat") },
            packageName = { it }, isConflict = { it == "com.example.chat" },
        )

        assertEquals(listOf("com.example.notes"), results)
    }

    @Test fun aConflictedLauncherResultDoesNotFallBackToAnotherProvider() {
        val results = selectCuaTargets(
            listOf("com.example.chat"), { error("A conflict is an exclusion, not a query failure") },
            packageName = { it }, isConflict = { true },
        )

        assertEquals(emptyList<String>(), results)
    }
}
