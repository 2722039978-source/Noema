package dev.noema.workspace

import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.DiffStatus
import dev.noema.skills.LocationState
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef
import dev.noema.skills.Verification
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceTreeEntry
import dev.noema.skills.ManagedWorkspaceWriteReceipt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream

class WorkspaceToolsTest {
    private val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val key = SkillKey("workspace.test", "1", "a".repeat(64))
    private val file = WorkspaceFileRef("root", "resource")
    private val original = "对照\n现有记录\n".encodeToByteArray()

    @Test fun stagesOnlyPrivateBytesAndBuildsCardFromActualStoredComparison() = runBlocking {
        val ports = Ports()
        val result = WorkspaceDraftTool(key, ports).execute(
            WorkspaceDraftArguments(file.workspaceId, file.resourceId, "对照\n新内容\n"), context(ports),
        ) as SkillResult.Success
        val card = result.cards.single().payload as SkillUiPayload.CodeDiffSummary
        assertEquals(0, ports.readCalls)
        assertEquals("对照\n新内容\n", ports.staged?.decodeToString())
        assertEquals(original.digest().sha256, card.baseHash)
        assertEquals(1, card.addedLines)
        assertEquals(1, card.removedLines)
        assertEquals("turn", result.cards.single().turnId)
    }

    @Test fun readChecksArtifactDigestAndWrongRevisionNeverTouchesResource() = runBlocking {
        val ports = Ports()
        val read = WorkspaceReadTool(key, ports)
        val args = WorkspaceReadArguments(file.workspaceId, file.resourceId)
        val rejected = read.execute(args, context(ports, key.copy(revision = "2"))) as SkillResult.Failure
        assertEquals(SkillFailureCode.Denied, rejected.code)
        assertEquals(0, ports.readCalls)
        ports.wrongDigest = true
        val failed = read.execute(args, context(ports)) as SkillResult.Failure
        assertEquals(SkillFailureCode.VerificationFailed, failed.code)
        assertEquals(1, ports.readCalls)
    }

    @Test fun selectedLanguageSuppliesReceiptsAndRefusals() = runBlocking {
        val ports = Ports(WorkspaceStrings { id, _ -> "localized/${id.name}" })
        val draft = WorkspaceDraftTool(key, ports).execute(
            WorkspaceDraftArguments(file.workspaceId, file.resourceId, "revised"), context(ports),
        ) as SkillResult.Success
        assertEquals("localized/DraftStaged", draft.modelResult.facts)
        val failed = WorkspaceReadTool(key, ports).execute(WorkspaceReadArguments(file.workspaceId, file.resourceId),
            context(ports, key.copy(revision = "2"))) as SkillResult.Failure
        assertEquals("localized/StaleSkill", failed.userMessage)
    }

    @Test fun searchCreatesRealTextArtifactWithStableLineNumbersAndScopedSources() = runBlocking {
        val ports = Ports()
        val result = WorkspaceSearchTool(key, ports).execute(
            WorkspaceSearchArguments(file.workspaceId, "现有"), context(ports),
        ) as SkillResult.Success
        assertTrue(ports.lastArtifact.orEmpty().contains("source.txt:2  现有记录"))
        assertEquals(listOf(WorkspaceContentSource(file, original.digest().sha256)), ports.lastSources)
        assertEquals(ports.lastSources, result.modelResult.workspaceParents)
        assertEquals(file.workspaceId, ports.lastWorkspaceId)
        assertEquals(setOf("exact-input"), ports.lastInputs)
        assertEquals(listOf("source"), result.modelResult.sourceRefs)
        assertNull(ports.staged)
    }

    @Test fun listingReturnsScopedTreeWithStableIdsRelativePathsAndSizes() = runBlocking {
        val ports = Ports()
        val result = WorkspaceListTool(key, ports).execute(WorkspaceListArguments("root"), context(ports)) as SkillResult.Success
        assertTrue(result.modelResult.facts.contains("pages/source.txt"))
        assertTrue(result.modelResult.facts.contains("\"resourceId\":\"resource\""))
        assertTrue(result.modelResult.facts.contains("\"byteCount\":${original.size}"))
        assertEquals(result.modelResult.facts, ports.lastArtifact)
        assertEquals(0, ports.readCalls)
    }

    @Test fun managedWriteUsesStableCallAndReportsVerifiedDiff() = runBlocking {
        val ports = Ports()
        val command = WorkspaceWriteArguments("root", "pages/index.html", "<p>one</p>")
        val result = WorkspaceWriteTool(key, ports).execute(command, context(ports)) as SkillResult.Success
        val diff = result.cards.single().payload as SkillUiPayload.CodeDiffSummary
        assertEquals(DiffStatus.AppliedVerified, diff.status)
        assertEquals(command.content.encodeToByteArray().digest().sha256, diff.proposedHash)
        assertEquals("call", ports.writeCall)
    }

    @Test fun managedWriteRejectsTraversalBinaryContentAndOversizedUtf8BeforeDispatch() = runBlocking {
        val ports = Ports()
        val tool = WorkspaceWriteTool(key, ports)
        for ((path, text) in listOf("../private.txt" to "text", "index.html" to "unsafe\u0000", "index.html" to "字".repeat(44_000))) {
            assertTrue(tool.execute(WorkspaceWriteArguments("root", path, text), context(ports)) is SkillResult.Failure)
        }
        assertNull(ports.writeCall)
    }

    private fun context(ports: Ports, key: SkillKey = this.key) =
        ToolExecutionContext(scope, "call", key, ExecutionGrantRef("grant", "call", 1), 1, ports, setOf("exact-input"))

    private inner class Ports(override val strings: WorkspaceStrings = WorkspaceStrings.Default) : ToolWorkspaceAccess<SessionScope.Persistent>, WorkspaceToolOutput {
        override val scope = this@WorkspaceToolsTest.scope
        var readCalls = 0
        var staged: ByteArray? = null
        var wrongDigest = false
        var lastArtifact: String? = null
        var lastSources = emptyList<WorkspaceContentSource>()
        var lastWorkspaceId: String? = null
        var lastInputs = emptySet<String>()
        var writeCall: String? = null

        override suspend fun read(file: WorkspaceFileRef): InputStream {
            check(file == this@WorkspaceToolsTest.file)
            readCalls++
            return original.inputStream()
        }

        override suspend fun stage(opId: String, target: WorkspaceFileRef, content: InputStream): ToolDraftRef {
            check(target == file)
            val bytes = content.readBytes()
            staged = bytes
            return ToolDraftRef(opId, bytes.digest().sha256, "preview")
        }

        override suspend fun list(workspaceId: String, directoryId: String?) =
            if (directoryId == null) listOf(WorkspaceTreeEntry("pages", "pages", true, null))
            else listOf(WorkspaceTreeEntry(file.resourceId, "source.txt", false, original.size.toLong()))

        override suspend fun writeText(workspaceId: String, path: String, bytes: ByteArray, callId: String): ManagedWorkspaceWriteReceipt {
            writeCall = callId
            staged = bytes
            return ManagedWorkspaceWriteReceipt("op", "receipt", bytes.digest().sha256, original.digest().sha256)
        }

        override suspend fun describe(scope: SessionScope, ref: WorkspaceFileRef) = SearchableWorkspaceFile(ref, "source.txt")

        override suspend fun searchFiles(scope: SessionScope, workspaceId: String, limit: Int) =
            listOf(SearchableWorkspaceFile(file, "source.txt"))

        override suspend fun recordArtifact(
            context: ToolExecutionContext<*>,
            workspaceId: String,
            displayName: String,
            mime: String,
            bytes: ByteArray,
            sources: List<WorkspaceContentSource>,
        ): WorkspaceToolArtifact {
            lastArtifact = bytes.decodeToString()
            lastSources = sources
            lastWorkspaceId = workspaceId
            lastInputs = context.inputSourceRefs
            return WorkspaceToolArtifact(
                SkillUiPayload.DeliverableFile(
                    "artifact", displayName, mime, bytes.size.toLong(),
                    if (wrongDigest) "0".repeat(64) else bytes.digest().sha256,
                    LocationState.Draft, Verification.Verified, PreviewKind.Text,
                ),
                "receipt", "source",
            )
        }

        override suspend fun compareDraft(scope: SessionScope, draft: ToolDraftRef) =
            WorkspaceDiff.compare(original, staged)
    }
}
