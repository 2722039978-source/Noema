package dev.noema.storage

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.skills.SessionScope
import dev.noema.skills.PreviewKind
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceFileRef
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AndroidWorkspaceStoreTest {
    @Test fun directoryAndRenameRollbackTogetherWhenOneEndpointChanges() = runBlocking {
        withFixture { database, context ->
            val store = AndroidWorkspaceStore(context, database)
            val sessions = RoomPersistentSessionStore(database, store)
            val root = store.ensureDefaultManaged()
            val id = root.workspaceId
            val first = sessions.open()
            val initial = store.access(first, setOf(id), root)
            val created = requireNotNull(initial.writeText(id, "source.txt", "old".encodeToByteArray(), "create"))
            val turn = sessions.open()
            val access = store.access(turn, setOf(id), root)
            requireNotNull(access.changeManagedPath(id, "folder", "mkdir", null, null, "mkdir"))
            val directory = access.list(id, null).single { it.directory }
            assertTrue(access.list(id, directory.resourceId).isEmpty())
            assertEquals(null, access.changeManagedPath(id, "source.txt", "delete", null, "f".repeat(64), "stale"))
            val source = access.list(id, null).single { !it.directory }
            val revision = requireNotNull(access.managedRevision(WorkspaceFileRef(id, source.resourceId)))
            assertEquals(2, access.changeManagedPath(id, "source.txt", "rename", "folder/dest.txt", created.sha256, "rename", revision)?.size)
            val dest = access.list(id, directory.resourceId).single()
            assertArrayEquals("old".encodeToByteArray(), access.read(WorkspaceFileRef(id,dest.resourceId)).use { it.readBytes() })
            val other = store.access(sessions.open(), setOf(id), root)
            requireNotNull(other.writeText(id, "folder/dest.txt", "new".encodeToByteArray(), "another"))
            val token = UUID.randomUUID().toString()
            val undo = store.undoTurn(turn, token, store.approvals.approveUndo(turn, token, store.turnOperations(turn)))
            assertTrue(undo.items.all { it is UndoItem.Skipped })
            assertTrue(access.list(id, null).none { it.name == "source.txt" })
            assertArrayEquals("new".encodeToByteArray(), access.read(WorkspaceFileRef(id,dest.resourceId)).use { it.readBytes() })
        }
    }

    @Test
    fun managedAgentWritesNestedFilesAndUndoRestoresTheOriginalWithoutReplaying() = runBlocking {
        withFixture { database, context ->
            val workspace = AndroidWorkspaceStore(context, database)
            val sessions = RoomPersistentSessionStore(database, workspace)
            val root = workspace.ensureDefaultManaged()
            assertEquals(root, workspace.ensureDefaultManaged())
            val path = "pages/index.html"
            val firstTurn = sessions.open()
            val first = workspace.access(firstTurn, setOf(root.workspaceId), root)
            val original = "<p>baseline</p>".encodeToByteArray()
            val written = requireNotNull(first.writeText(root.workspaceId, path, original, "create"))
            val directory = first.list(root.workspaceId, null).single()
            assertTrue(directory.directory)
            assertEquals("pages", directory.name)
            val entry = first.list(root.workspaceId, directory.resourceId).single()
            val ref = WorkspaceFileRef(root.workspaceId, entry.resourceId)
            assertEquals(original.size.toLong(), entry.byteCount)
            assertArrayEquals(original, first.read(ref).use { it.readBytes() })

            val owner = sessions.open()
            var authorized = true
            val access = workspace.access(owner, setOf(root.workspaceId), root) { authorized }
            val intermediate = "<p>edit one</p>".encodeToByteArray()
            val last = "<p>edit two</p>".encodeToByteArray()
            val edit = requireNotNull(access.writeText(root.workspaceId, path, intermediate, "edit-one"))
            assertEquals(null, access.writeTextIfUnchanged(root.workspaceId, path, last, "stale", written.sha256))
            assertEquals(null, access.writeTextIfUnchanged(root.workspaceId, path, last, "exists", null))
            val latest = requireNotNull(access.writeTextIfUnchanged(root.workspaceId, path, last, "edit-two", edit.sha256))
            assertEquals(edit.opId, latest.opId)
            assertEquals(written.sha256, latest.baseHash)
            assertEquals(latest, access.writeText(root.workspaceId, path, last, "edit-two"))
            assertTrue(workspace.verifiesSource(owner, root, WorkspaceContentSource(ref, written.sha256)))
            assertArrayEquals(last, access.read(ref).use { it.readBytes() })

            authorized = false
            val revoked = runCatching { access.writeText(root.workspaceId, path, original, "denied") }
            assertTrue(revoked.exceptionOrNull() is SecurityException)
            val token = UUID.randomUUID().toString()
            val plan = workspace.turnOperations(owner)
            val undo = workspace.undoTurn(owner, token, workspace.approvals.approveUndo(owner, token, plan))
            assertTrue(undo.items.single() is UndoItem.Restored)
            assertArrayEquals(original, first.read(ref).use { it.readBytes() })
        }
    }

    @Test
    fun managedAgentWriteRollsBackWhenBindingChangesAtCommit() = runBlocking {
        withFixture { database, context ->
            val workspace = AndroidWorkspaceStore(context, database)
            val sessions = RoomPersistentSessionStore(database, workspace)
            val root = workspace.ensureDefaultManaged()
            val owner = sessions.open()
            var checks = 0
            val access = workspace.access(owner, setOf(root.workspaceId), root) { ++checks < 3 }
            val denied = runCatching { access.writeText(root.workspaceId, "pages/index.html", "<p>late</p>".encodeToByteArray(), "late") }
            assertTrue(denied.exceptionOrNull() is SecurityException)
            assertTrue(workspace.files(root.workspaceId, null).isEmpty())
            assertTrue(workspace.turnOperations(owner).isEmpty())
        }
    }

    @Test
    fun managedNestedPathsRejectFileDirectoryConflictsAndPreserveCurrentVersion() = runBlocking {
        withFixture { database, context ->
            val workspace = AndroidWorkspaceStore(context, database)
            val root = workspace.ensureDefaultManaged()
            val owner = RoomPersistentSessionStore(database, workspace).open()
            val access = workspace.access(owner, setOf(root.workspaceId), root)
            val bytes = "valid text".encodeToByteArray()
            assertTrue(access.writeText(root.workspaceId, "pages/index.html", bytes, "file") != null)
            assertEquals(null, access.writeText(root.workspaceId, "pages", bytes, "folder-conflict"))
            assertEquals(null, access.writeText(root.workspaceId, "pages/index.html/style.css", bytes, "ancestor-conflict"))
            assertTrue(runCatching { access.writeText(root.workspaceId, "/wrong", bytes, "absolute") }.isFailure)
            assertEquals(1, workspace.turnOperations(owner).size)
        }
    }

    @Test
    fun workspaceArtifactKeepsTheActualParentsAndChangedBytesInvalidateTheirProof() = runBlocking {
        withFixture { database, context ->
            val workspace = AndroidWorkspaceStore(context, database)
            val sessions = RoomPersistentSessionStore(database, workspace)
            val root = workspace.addManaged("父源 test")
            val original = "source bytes".encodeToByteArray()
            val owner = sessions.open()
            val published = workspace.publish(owner, workspace.newManagedDraft(owner, root.workspaceId, "source.txt", original))
            val turn = sessions.open()
            val source = WorkspaceContentSource(WorkspaceFileRef(root.workspaceId, requireNotNull(published.after.objectId)),
                requireNotNull(published.after.contentHash).hex)
            assertTrue(workspace.verifiesSource(turn, root, source))
            assertFalse(workspace.verifiesSource(turn, root, source.copy(sha256 = "a".repeat(64))))
            val parents = WorkspaceArtifactParents(root.workspaceId, listOf(source), listOf("user:exact-input"))
            val repository = PersistentArtifactRepository(context, database) { _, _ -> true }
            val artifact = repository.writeOwned(turn, "call", "derived.txt", "text/plain", PreviewKind.Text,
                "derived".encodeToByteArray(), parents = parents)
            val reopened = requireNotNull(repository.open(artifact.artifactId))
            assertEquals(parents, Json.decodeFromString<WorkspaceArtifactParents>(requireNotNull(reopened.entry.parentSourcesJson)))
            val newer = sessions.open()
            workspace.publish(newer, workspace.newManagedDraft(newer, root.workspaceId, "source.txt", "changed".encodeToByteArray()))
            assertFalse(workspace.verifiesSource(turn, root, source))
        }
    }

    @Test
    fun roomPublishesPrivateBlobAndRejectsAbaEvenWhenTheObservedShaMatches() = runBlocking {
        withFixture { database, context ->
            val workspace = AndroidWorkspaceStore(context, database)
            val sessions = RoomPersistentSessionStore(database, workspace)
            val root = workspace.addManaged("仪器测试 · ABA").workspaceId
            val initial = sessions.open()
            val original = "first\r\n".encodeToByteArray()
            val created = workspace.publish(initial, workspace.newManagedDraft(initial, root, "sample.txt", original))
            assertArrayEquals(original, workspace.read(initial, created.after))

            val staleOwner = sessions.open()
            val stale = workspace.newManagedDraft(staleOwner, root, "sample.txt", "stale".encodeToByteArray())
            val pending = workspace.approvals.approveManaged(
                staleOwner, stale.opId, workspace.managedMutation(staleOwner, stale.opId), UUID.randomUUID().toString(),
            )
            val newerOwner = sessions.open()
            workspace.publish(newerOwner, workspace.newManagedDraft(newerOwner, root, "sample.txt", "changed".encodeToByteArray()))
            val returnedOwner = sessions.open()
            val returned = workspace.publish(
                returnedOwner, workspace.newManagedDraft(returnedOwner, root, "sample.txt", original),
            )

            assertEquals(created.after.contentHash, returned.after.contentHash)
            assertEquals(created.after.objectId, returned.after.objectId)
            assertTrue(returned.after.slotGeneration > created.after.slotGeneration)
            assertTrue(requireNotNull(returned.after.objectGeneration) > requireNotNull(created.after.objectGeneration))
            assertEquals(
                CommitResult.Conflict(stale.opId, created.after.contentHash),
                workspace.commitManaged(pending),
            )
            assertEquals(returned.after, workspace.managedVersion(returned.after.slot))
            assertArrayEquals(original, workspace.read(returnedOwner, returned.after))
        }
    }

    @Test
    fun undoRestoresOriginalBytesInReverseOrderAndPreservesALaterEdit() = runBlocking {
        withFixture { database, context ->
            val workspace = AndroidWorkspaceStore(context, database)
            val sessions = RoomPersistentSessionStore(database, workspace)
            val root = workspace.addManaged("仪器测试 · 整轮撤销").workspaceId
            val initial = sessions.open()
            val first = byteArrayOf(1, 0, 4)
            val second = "original\r\nbytes\r\n".encodeToByteArray()
            workspace.publish(initial, workspace.newManagedDraft(initial, root, "changed.bin", first))
            val baselineSecond = workspace.publish(initial, workspace.newManagedDraft(initial, root, "restore.txt", second))

            val owner = sessions.open()
            val changed = workspace.newManagedDraft(owner, root, "changed.bin", byteArrayOf(8, 7))
            val restore = workspace.newManagedDraft(owner, root, "restore.txt", "ours\n".encodeToByteArray())
            workspace.publish(owner, changed)
            val appliedRestore = workspace.publish(owner, restore)
            val external = sessions.open()
            val laterBytes = byteArrayOf(9, 0, 7, -1)
            val later = workspace.publish(external, workspace.newManagedDraft(external, root, "changed.bin", laterBytes))

            val token = UUID.randomUUID().toString()
            val plan = workspace.turnOperations(owner)
            val undo = workspace.undoTurn(owner, token, workspace.approvals.approveUndo(owner, token, plan))
            assertEquals(owner.turn.turnId, undo.turnId)
            assertEquals(listOf(restore.opId, changed.opId), undo.items.map { it.opId })
            val restored = undo.items[0] as UndoItem.Restored
            assertEquals(UndoItem.Skipped(changed.opId, UndoConflict.ExternalChange), undo.items[1])
            assertEquals(baselineSecond.after.contentHash, restored.verified.contentHash)
            assertTrue(restored.verified.slotGeneration > appliedRestore.after.slotGeneration)
            assertEquals(later.after, workspace.managedVersion(later.after.slot))
            assertArrayEquals(laterBytes, workspace.read(external, later.after))
            assertArrayEquals(second, workspace.read(owner, restored.verified))
        }
    }

    private suspend fun AndroidWorkspaceStore.publish(
        scope: SessionScope.Persistent,
        draft: DraftRef,
    ): CommitResult.ManagedApplied {
        val mutation = managedMutation(scope, draft.opId)
        val request = approvals.approveManaged(scope, draft.opId, mutation, UUID.randomUUID().toString())
        val applied = commitManaged(request) as CommitResult.ManagedApplied
        assertEquals(draft.proposedHash, applied.after.contentHash)
        assertEquals(applied, commitManaged(request))
        return applied
    }

    private suspend fun AndroidWorkspaceStore.read(scope: SessionScope.Persistent, version: ManagedVersion): ByteArray {
        val id = version.slot.workspaceId
        val file = WorkspaceFileRef(id, requireNotNull(version.objectId))
        return access(scope, setOf(id)).read(file).use { it.readBytes() }
    }

    @Test fun collectorWaitsForVerifiedArtifactToPublishItsBlobReference() = runBlocking {
        withFixture { db, context ->
            val sessions = RoomPersistentSessionStore(db, AndroidWorkspaceStore(context, db))
            val owner = sessions.open()
            val verifying = kotlinx.coroutines.CompletableDeferred<Unit>()
            val publish = kotlinx.coroutines.CompletableDeferred<Unit>()
            val repository = PersistentArtifactRepository(context, db) { _, _ ->
                verifying.complete(Unit)
                publish.await()
                true
            }
            val data = "in-flight-payload".encodeToByteArray()
            val writer = async {
                repository.writeOwned(owner, "save", "proof.txt", "text/plain", dev.noema.skills.PreviewKind.Text, data)
            }
            verifying.await()
            val collector = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { StorageGc(db).collect() }
            assertFalse(collector.isCompleted)
            publish.complete(Unit)
            val record = writer.await()
            collector.await()
            assertTrue(requireNotNull(repository.open(record.artifactId)).bytes.contentEquals(data))
        }
    }

    @Test fun gcRetainsStandaloneDraftUntilItsOwningConversationIsRemoved() = runBlocking {
        withFixture { db, context ->
            val workspace = AndroidWorkspaceStore(context, db)
            val sessions = RoomPersistentSessionStore(db, workspace)
            val scope = sessions.open()
            val bytes = "awaiting destination".encodeToByteArray()
            val draft = workspace.stage(scope, "standalone", bytes.inputStream())
            val folder = java.io.File(requireNotNull(db.privateFiles), "drafts/${scope.turn.turnId}/${draft.opId}")
            val file = java.io.File(folder, "proposed-${draft.proposedHash.hex}")
            val stale = java.io.File(folder, ".pending-stale.blob").also { it.writeText("unreferenced") }
            StorageGc(db).collect()
            assertTrue(file.readBytes().contentEquals(bytes))
            assertFalse(stale.exists())
            assertTrue(sessions.deleteConversation(scope.turn.conversationId))
            assertFalse(folder.exists())
        }
    }

    @Test fun gcTraversesTheAppDataAliasButNeverFollowsAnUnreferencedWorkspaceLink() = runBlocking {
        withFixture(aliasedFilesDir = true) { db, context ->
            val base = requireNotNull(db.privateFiles)
            val drafts = File(base, "drafts").also { assertTrue(it.mkdirs()) }
            val outside = File(context.filesDir, "outside").also { assertTrue(it.mkdir()) }
            val sentinel = File(outside, "keep.txt").also { it.writeText("kept") }
            val link = File(drafts, "stale-link").also { Files.createSymbolicLink(it.toPath(), outside.toPath()) }
            val stale = File(drafts, "stale.txt").also { it.writeText("stale") }
            StorageGc(db).collect()
            assertEquals("kept", sentinel.readText())
            assertFalse(stale.exists())
            assertFalse(Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        }
    }

    private suspend fun withFixture(aliasedFilesDir: Boolean = false, block: suspend (NoemaDatabase, Context) -> Unit) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val directory = Files.createTempDirectory(app.filesDir.toPath(), "workspace-test-").toFile()
        val alias = if (aliasedFilesDir) File(directory.parentFile, directory.name + "-alias").also {
            Files.createSymbolicLink(it.toPath(), directory.toPath())
        } else null
        val filesContext = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = alias ?: directory
        }
        val name = "workspace-test-${UUID.randomUUID()}.db"
        try {
            val database = NoemaDatabase.open(filesContext, name)
            try {
                block(database, filesContext)
            } finally {
                database.close()
            }
        } finally {
            app.deleteDatabase(name)
            alias?.let { Files.deleteIfExists(it.toPath()) }
            directory.deleteRecursively()
        }
    }
}
