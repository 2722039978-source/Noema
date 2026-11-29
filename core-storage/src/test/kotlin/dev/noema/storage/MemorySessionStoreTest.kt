package dev.noema.storage

import dev.noema.skills.WorkspaceFileRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemorySessionStoreTest {
    @Test
    fun draftsAreOwnedAndDiscardClosesEveryScopedPort() = runBlocking {
        val memory = MemorySessionStore(maxDraftBytes = 32)
        val owner = memory.open()
        val foreign = memory.open()
        val target = WorkspaceFileRef(memory.workspaceId(owner), "draft.txt")
        val workspace = memory.workspace(owner)
        val bytes = byteArrayOf(1, 2, 3)
        val draft = workspace.stage("op", target, bytes.inputStream())
        assertArrayEquals(bytes, workspace.read(target).use { it.readBytes() })
        assertArrayEquals(bytes, memory.readDraft(owner, draft.previewRef)?.use { it.readBytes() })
        assertNull(memory.readDraft(foreign, draft.previewRef))
        memory.discard(owner)
        assertNull(memory.readDraft(owner, draft.previewRef))
        assertTrue(runCatching { workspace.read(target) }.isFailure)
    }
}
