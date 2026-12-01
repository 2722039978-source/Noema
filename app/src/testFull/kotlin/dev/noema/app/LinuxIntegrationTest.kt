package dev.noema.app

import dev.noema.agent.LlmProtocol
import dev.noema.agent.LocalPermissionEngine
import dev.noema.agent.ModelDisclosure
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelProfile
import dev.noema.agent.PermissionDecision
import dev.noema.agent.ProviderCall
import dev.noema.agent.ToolPreparation
import dev.noema.linux.LinuxFileInfo
import dev.noema.linux.LinuxFileType
import dev.noema.linux.LinuxSftpWorkspace
import dev.noema.linux.SshCredentials
import dev.noema.skills.ArtifactWriter
import dev.noema.skills.DiffStatus
import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.LocationState
import dev.noema.skills.ManagedWorkspaceWriteReceipt
import dev.noema.skills.PayloadKind
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillTool
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef
import dev.noema.skills.Verification
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.WorkspaceTreeEntry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.net.URI
import java.util.Base64

class LinuxIntegrationTest {
    private val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
    @get:Rule val temp = TemporaryFolder()

    @Test fun networkPackagesAndExternalSshRequireApprovalEvenWithOfflineOptionEnabled() = runBlocking {
        for ((builtIn, net, install, optIn, ask) in listOf(
            Case(true, false, false, true, false), Case(true, false, false, false, true),
            Case(true, true, false, true, true), Case(true, false, true, true, true),
            Case(false, false, false, true, true),
        )) {
            val policy = linuxActionPolicy(builtIn, net, install, optIn)
            var revision = "one"
            val runtime = registry(policy) { revision }
            val disclosure = disclosure(owner)
            val session = runtime.session(owner, "Linux", disclosure, setOf("ws"), null,
                workspaceIsManaged = true, workspaceUsesAutomaticApproval = true) { 1 }
            assertNotNull(session.systemMessage())
            val select = session.tools().single()
            session.resolve(ProviderCall("select", select.wireName, json("""{"ids":["linux.exec"]}"""), setOf("user")),
                select, owner, 1)
            val tool = session.tools().single { it.key.skillId == "linux.exec" }
            val prepared = session.resolve(ProviderCall("call", tool.wireName, json("""{"command":"echo before | cut -c1"}"""),
                setOf("user")), tool, owner, 1) as ToolPreparation.Valid
            val engine = LocalPermissionEngine(session::permissionFacts)
            val decision = engine.evaluate(prepared.request, null)
            assertEquals(ask, decision is PermissionDecision.Ask)
            if (decision is PermissionDecision.Ask) assertTrue(decision.challenge.humanSummary.contains("echo before | cut -c1"))
            revision = "two"
            assertTrue(engine.evaluate(prepared.request, null) is PermissionDecision.Deny)
        }
    }

    @Test fun offlineOptInStillRespectsManualWorkspaceApproval() = runBlocking {
        val session = registry(linuxActionPolicy(true, false, false, true)) { "one" }
            .session(owner, "Linux", disclosure(owner), setOf("ws"), null, workspaceIsManaged = true) { 1 }
        session.systemMessage()
        val select = session.tools().single()
        session.resolve(ProviderCall("select", select.wireName, json("""{"ids":["linux.exec"]}"""), setOf("user")),
            select, owner, 1)
        val tool = session.tools().single { it.key.skillId == "linux.exec" }
        val prepared = session.resolve(ProviderCall("call", tool.wireName, json("""{"command":"pwd"}"""), setOf("user")),
            tool, owner, 1) as ToolPreparation.Valid
        assertTrue(LocalPermissionEngine(session::permissionFacts).evaluate(prepared.request, null) is PermissionDecision.Ask)
    }

    @Test fun temporarySessionsHaveNoLinuxIndexOrTextArtifactSink() = runBlocking {
        val temporary = SessionScope.Ephemeral(owner.turn)
        val session = registry(linuxActionPolicy(true, false, false, true)) { "one" }
            .session(temporary, "Linux SSH MCP", disclosure(temporary), emptySet(), null) { 1 }
        assertNull(session.systemMessage())
        assertTrue(session.tools().isEmpty())
        val writer = ArtifactWriter { _, _, _, _, _ -> error("Temporary session reached disk writer") }
        assertNull(localMcpTextCard(writer, execution(temporary), listOf("private")))
    }

    @Test fun localMcpTextBecomesAReadBackVerifiedFile() = runBlocking {
        val value = "SQLite 查询结果\n表 \uD83D\uDCCA"
        val expected = value.encodeToByteArray()
        val writer = ArtifactWriter { context, name, mime, kind, bytes ->
            assertEquals(owner, context.scope)
            assertArrayEquals(expected, bytes)
            SkillUiPayload.DeliverableFile("asset", name, mime, bytes.size.toLong(), bytes.linuxSha256(),
                LocationState.Draft, Verification.Verified, kind)
        }
        val result = requireNotNull(localMcpTextCard(writer, execution(owner), listOf(value)))
        val file = result.cards.single().payload as SkillUiPayload.DeliverableFile
        assertEquals(PreviewKind.Text, file.previewKind)
        assertEquals(expected.linuxSha256(), file.sha256)
        assertTrue(result.modelResult.facts.contains(value))
    }

    @Test fun bridgeKeepsConflictAndProducesManagedDiffWithPerFileBaseline() = runBlocking {
        val baselineBytes = "original\n".encodeToByteArray()
        val updated = "edit\n".encodeToByteArray()
        val files = mutableMapOf("doc.txt" to baselineBytes, "later.txt" to baselineBytes)
        val managed = object : ToolWorkspaceAccess<SessionScope.Persistent> {
            override val scope = owner
            override suspend fun read(file: WorkspaceFileRef) = files.getValue(file.resourceId).inputStream()
            override suspend fun list(workspaceId: String, directoryId: String?) =
                files.map { (name, bytes) -> WorkspaceTreeEntry(name, name, false, bytes.size.toLong()) }
            override suspend fun stage(opId: String, target: WorkspaceFileRef, content: InputStream): ToolDraftRef =
                error("Managed write reached SAF draft")
            override suspend fun writeTextIfUnchanged(
                workspaceId: String, path: String, bytes: ByteArray, callId: String, expectedSha256: String?,
            ): ManagedWorkspaceWriteReceipt? {
                val sha = files[path]?.linuxSha256()
                if (sha != expectedSha256) return null
                files[path] = bytes
                return ManagedWorkspaceWriteReceipt("op-$path", "receipt", bytes.linuxSha256(), sha)
            }
        }
        val remote = MemorySftp()
        val bridge = LinuxWorkspaceBridge()
        val before = bridge.capture(managed, "ws")
        bridge.materialize(remote, "job", before) { }
        assertArrayEquals(baselineBytes, remote.read("job/doc.txt", 100))
        assertArrayEquals(baselineBytes, remote.read("job/later.txt", 100))
        remote.put("job/doc.txt", updated)
        remote.put("job/later.txt", updated)
        remote.entries["job/link.txt"] = LinuxFileType.SymbolicLink
        files["later.txt"] = "edited on phone".encodeToByteArray()
        val result = bridge.collect(remote, "job", before, managed, "ws", true, "call", emptyList(), true) { }
        assertArrayEquals(updated, files.getValue("doc.txt"))
        assertEquals("edited on phone", files.getValue("later.txt").decodeToString())
        val diff = result.diffs.single()
        assertEquals(DiffStatus.AppliedVerified, diff.status)
        assertEquals(baselineBytes.linuxSha256(), diff.baseHash)
        assertEquals(updated.linuxSha256(), diff.proposedHash)
        assertEquals("later.txt", result.files.single().path)
        assertTrue(result.notes.any { "link.txt" in it })
    }

    @Test fun sshEnvelopePreservesPrivateKeyNewlinesAndPassphraseBytes() {
        val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nkey\n-----END OPENSSH PRIVATE KEY-----\n".encodeToByteArray()
        val password = "短语 pass".encodeToByteArray()
        val envelope = encodeLinuxSshSecret(true, key, password)
        val encoded = envelope.decodeToString()
        assertFalse(encoded.contains("OPENSSH"))
        val fields = encoded.split('.')
        assertArrayEquals(key, Base64.getDecoder().decode(fields[1]))
        assertArrayEquals(password, Base64.getDecoder().decode(fields[2]))
        assertTrue(decodeLinuxSshSecret(encoded) { true } is SshCredentials.PrivateKey)
    }

    @Test fun ninePJobDetachesOnlyItsExportedTree() {
        val ws = "w-" + "a".repeat(32)
        val run = "run-" + "b".repeat(16)
        val exchange = temp.newFolder("exchange")
        val directory = File(exchange, "$ws/$run").apply { assertTrue(mkdirs()) }
        val input = File(directory, "snapshot.txt").apply { writeText("private workspace") }
        val keep = File(exchange, "$ws/keep.txt").apply { writeText("unrelated") }
        assertTrue(LinuxWorkspaceBridge().detach9p(exchange, MemorySftp("/workspace/$ws"), run))
        assertFalse(input.exists())
        assertFalse(directory.exists())
        assertEquals("unrelated", keep.readText())
        assertTrue(LinuxWorkspaceBridge().detach9p(exchange, MemorySftp("/workspace/$ws"), run))
    }

    private data class Case(val builtIn: Boolean, val net: Boolean, val install: Boolean, val optIn: Boolean, val ask: Boolean)

    private fun registry(policy: LinuxActionPolicy, revision: () -> String) = AppSkillRuntime().apply {
        install("linux", listOf(packSkill(
            "linux", "linux.exec", "Linux", "执行命令", setOf("Linux"), SkillEffect.Unknown, setOf(PayloadKind.DeliverableFile),
            json("""{"type":"object","properties":{"command":{"type":"string"}},"required":["command"]}"""), "Linux",
            AppToolPolicy("LinuxExecute", { _, _, _ -> "SSH example · ${revision()}" },
                externalDispatch = { _, execute -> execute() }, sharesWithExternalDestination = { _, _ -> policy.external },
                allowsWithoutConfirmation = { _, _ -> policy.withoutConfirmation }, showCompleteArguments = true,
                indexWhenAvailable = true, workspaceInput = { _, roots -> roots.single() }),
        ) { key ->
            object : SkillTool<JsonObject> {
                override val key = key
                override val arguments = JsonObject.serializer()
                override suspend fun execute(arguments: JsonObject, context: ToolExecutionContext<*>): SkillResult =
                    error("This test only prepares the call")
            }
        }))
    }

    private fun execution(scope: SessionScope) =
        ToolExecutionContext(scope, "call", SkillKey("mcp.local.test.tool", "1", "0".repeat(64)),
            ExecutionGrantRef("grant", "call", 1), 1, null)

    private fun disclosure(scope: SessionScope) = ModelDisclosureScope(
        scope, ModelProfile("profile", "1", "model", URI("https://example.com/v1/chat"), LlmProtocol.OpenAiChat),
    ) { 1 }.apply { register("user", ModelDisclosure.AlreadyAuthorized) }

    private fun json(value: String) = Json.parseToJsonElement(value).jsonObject

    private class MemorySftp(override val rootPath: String = "/workspace") : LinuxSftpWorkspace {
        val entries = linkedMapOf<String, LinuxFileType>()
        private val data = mutableMapOf<String, ByteArray>()
        override suspend fun stat(path: String) = entries[path]?.let { LinuxFileInfo(path, it, data[path]?.size?.toLong() ?: 0, 0) }
        override suspend fun list(path: String, maxEntries: Int) = entries.keys.filter { it.substringBeforeLast('/', "") == path }
            .mapNotNull { stat(it) }
        override suspend fun read(path: String, maxBytes: Int) = data.getValue(path).also { require(it.size <= maxBytes) }
        override suspend fun put(path: String, bytes: ByteArray) {
            entries[path] = LinuxFileType.File
            data[path] = bytes.copyOf()
        }
        override suspend fun mkdirs(path: String) { entries[path] = LinuxFileType.Directory }
        override suspend fun remove(path: String) { entries.remove(path); data.remove(path) }
    }
}
