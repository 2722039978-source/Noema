package dev.noema.cua

import org.junit.Assert.assertEquals
import org.junit.Test

class CuaTargetDiscoveryTest {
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
