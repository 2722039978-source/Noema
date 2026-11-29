package dev.noema.storage

import org.junit.Assert.*
import org.junit.Test

class SafGrantTest {
    private val stamp = SafGrantStamp("content://documents/tree/root", 3, 100, "provider", 42, 50)

    @Test fun currentGrantStaysStableAndReselectionInvalidatesEvenTheSameGrant() {
        val epochs = SafGrantEpochs()
        val initial = requireNotNull(epochs.observe("workspace", stamp))
        assertTrue(initial > 0)
        assertEquals(initial, epochs.observe("workspace", stamp))
        epochs.invalidate("workspace")
        assertNotEquals(initial, epochs.observe("workspace", stamp))
    }

    @Test fun systemRevocationRegrantProviderAndTreeChangesInvalidateOldGeneration() {
        val epochs = SafGrantEpochs()
        val initial = epochs.observe("workspace", stamp)
        assertNull(epochs.observe("workspace", null))
        val regranted = epochs.observe("workspace", stamp)
        assertNotEquals(initial, regranted)
        val renewed = epochs.observe("workspace", stamp.copy(persistedAt = 200))
        assertNotEquals(regranted, renewed)
        val replaced = epochs.observe("workspace", stamp.copy(providerUpdatedAt = 80))
        assertNotEquals(renewed, replaced)
        assertNotEquals(replaced, epochs.observe("workspace", stamp.copy(treeUri = "content://documents/tree/other")))
    }

    @Test fun trustedNewDocumentProviderRequiresTheAospPackageAndAuthorityAndSystemFlag() {
        assertTrue(verifiedExternalStorageCreate("com.android.externalstorage.documents", "com.android.externalstorage", true))
        assertFalse(verifiedExternalStorageCreate("com.android.externalstorage.documents", "com.android.externalstorage.documents", true))
        assertFalse(verifiedExternalStorageCreate("com.android.externalstorage", "com.android.externalstorage", true))
        assertFalse(verifiedExternalStorageCreate("com.android.externalstorage.documents", "com.android.externalstorage", false))
    }
}
