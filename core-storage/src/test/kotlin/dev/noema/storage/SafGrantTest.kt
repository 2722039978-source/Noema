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

    @Test fun createCapabilityTracksBothTheLiveGrantAndProviderDirectoryFlags() {
        val write = android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val create = android.provider.DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
        assertEquals("SafCreate", safDirectoryCapability(write) { create })
        assertEquals("SafWritable", safDirectoryCapability(write) { 0 })
        assertEquals("ReadOnly", safDirectoryCapability(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) { error("revoked") })
    }

    @Test fun trustedNewDocumentProviderRequiresTheAospPackageAndAuthorityAndSystemFlag() {
        assertTrue(verifiedExternalStorageCreate("com.android.externalstorage.documents", "com.android.externalstorage", true))
        assertFalse(verifiedExternalStorageCreate("com.android.externalstorage.documents", "com.android.externalstorage.documents", true))
        assertFalse(verifiedExternalStorageCreate("com.android.externalstorage", "com.android.externalstorage", true))
        assertFalse(verifiedExternalStorageCreate("com.android.externalstorage.documents", "com.android.externalstorage", false))
    }
}
