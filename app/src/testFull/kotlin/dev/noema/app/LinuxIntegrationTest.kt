package dev.noema.app

import dev.noema.agent.DenyReason
import dev.noema.agent.LlmProtocol
import dev.noema.agent.LocalPermissionEngine
import dev.noema.agent.ModelDisclosure
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelProfile
import dev.noema.agent.PermissionDecision
import dev.noema.agent.ProviderCall
import dev.noema.agent.ToolPreparation
import dev.noema.linux.LinuxExecArgs
import dev.noema.linux.LinuxFileInfo
import dev.noema.linux.LinuxFileType
import dev.noema.linux.LinuxMcpCallResult
import dev.noema.linux.LinuxSftpWorkspace
import dev.noema.linux.LinuxTarget
import dev.noema.linux.SshCredentials
import dev.noema.linux.linuxQuote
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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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

    @Test fun externalCleanupRequiresTheOwnedRunAndVerifiedRemoval() = runBlocking {
        val bridge = LinuxWorkspaceBridge(fullTestStrings())
        val id = "w-" + "a".repeat(32)
        val run = "run-" + "b".repeat(16)
        val remote = MemorySftp("/home/user/.noema-workspace/$id")
        remote.mkdirs(run)
        var commands = 0
        suspend fun retire(code: Int, remove: Boolean) = bridge.cleanExternal(remote, id, run) { command ->
            commands++
            assertTrue(command.contains(linuxQuote(remote.rootPath)))
            if (remove) remote.remove(run)
            code
        }
        assertTrue(runCatching { retire(1, false) }.exceptionOrNull() is java.io.IOException)
        assertTrue(runCatching { retire(0, false) }.exceptionOrNull() is java.io.IOException)
        retire(0, true)
        retire(0, false)
        assertEquals(3, commands)
        for (other in listOf("../work", "run-../", "", "$run/extra")) {
            assertTrue(runCatching { bridge.cleanExternal(remote, id, other) { error("Unexpected dispatch") } }
                .exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { bridge.cleanExternal(MemorySftp("/home/user"), id, run) { error("Unexpected dispatch") } }
            .exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun approvalSummariesNameTheHostWorkspaceAndNetworkExposureInBothLanguages() {
        val ssh = LinuxTarget("test", "Build host", "ssh://example.org:22", false, false)
        val vm = LinuxTarget("builtin", "Linux", "127.0.0.1", true, true)
        for ((folder, terms) in listOf("values" to listOf("SSH host", "VM networking", "stays offline"),
            "values-zh-rCN" to listOf("SSH 主机", "虚拟机 NAT", "保持离线"))) {
            val strings = fullTestStrings(folder)
            val remote = linuxTargetSummary(strings, ssh, false, "work-123")
            assertTrue(remote.contains("ssh://example.org:22") && remote.contains("work-123") && remote.contains(terms[0]))
            assertTrue(linuxTargetSummary(strings, vm, true, null).contains(terms[1]))
            assertTrue(linuxTargetSummary(strings, vm, false, null).contains(terms[2]))
        }
    }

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

    @Test fun offlineExecResultCanRequestPackageInstallInTheSameTurn() = runBlocking {
        val turn = LinuxTurn()
        val resultRefs = turn.execOffline(setOf("user"))
        val install = turn.prepare("linux.packages", "install", json("""{"action":"install","packages":["jq"]}"""),
            resultRefs) as ToolPreparation.Valid
        val decision = turn.engine.evaluate(install.request, null)
        assertTrue(decision.toString(), decision is PermissionDecision.Ask)
        assertTrue(turn.disclosure.canRequestExternalDisclosure(resultRefs))
    }

    @Test fun offlineExecResultWithProtectedScreenParentsCannotReachTheNetworkInTheSameTurn() = runBlocking {
        val turn = LinuxTurn()
        val protected = setOf("cua:snapshot", "ocr:result")
        protected.forEach { turn.disclosure.register(it, ModelDisclosure.ConfirmForRequest, permitsOtherDestinations = false) }
        val resultRefs = turn.execOffline(setOf("user") + protected)
        assertTrue(turn.disclosure.revalidateSources(resultRefs))
        assertFalse(turn.disclosure.canRequestExternalDisclosure(resultRefs))

        val online = turn.prepare("linux.exec", "online", json("""{"command":"jq --version","network":true}"""),
            resultRefs) as ToolPreparation.Valid
        val decision = turn.engine.evaluate(online.request, null) as PermissionDecision.Deny
        assertEquals(DenyReason.Privacy, decision.reason)
    }

    @Test fun pythonUsesTheFullScriptAndReviewBudgets() = runBlocking {
        val turn = LinuxTurn()
        fun python(code: String) = buildJsonObject { put("code", code); put("network", true) }
        val codeBytes = 32 * 1024
        val reviewBytes = 36 * 1024
        val escapes = reviewBytes - python("x".repeat(codeBytes)).toString().encodeToByteArray().size
        val atLimit = python("x".repeat(codeBytes - escapes) + "\n".repeat(escapes))
        assertEquals(reviewBytes, atLimit.toString().encodeToByteArray().size)
        val prepared = turn.prepare("linux.python", "large-script", atLimit, setOf("user"))
        assertTrue(prepared.toString(), prepared is ToolPreparation.Valid)
        val ask = turn.engine.evaluate((prepared as ToolPreparation.Valid).request, null) as PermissionDecision.Ask
        assertTrue(ask.challenge.humanSummary.endsWith(atLimit.toString()))

        for ((call, args) in listOf(
            "unreviewable" to python("x".repeat(codeBytes - escapes - 1) + "\n".repeat(escapes + 1)),
            "oversized" to python("界".repeat(codeBytes / 3 + 1)),
        )) {
            assertTrue(turn.prepare("linux.python", call, args, setOf("user")) is ToolPreparation.Invalid)
        }
    }

    @Test fun temporarySessionsHaveNoLinuxIndexOrTextArtifactSink() = runBlocking {
        val temporary = SessionScope.Ephemeral(owner.turn)
        val session = registry(linuxActionPolicy(true, false, false, true)) { "one" }
            .session(temporary, "Linux SSH MCP", disclosure(temporary), emptySet(), null) { 1 }
        assertNull(session.systemMessage())
        assertTrue(session.tools().isEmpty())
        val writer = ArtifactWriter { _, _, _, _, _ -> error("Temporary session reached disk writer") }
        assertNull(localMcpTextCard(fullTestStrings(), writer, execution(temporary), "private".encodeToByteArray()))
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
        val result = requireNotNull(localMcpTextCard(fullTestStrings(), writer, execution(owner), expected))
        val file = result.cards.single().payload as SkillUiPayload.DeliverableFile
        assertEquals(PreviewKind.Text, file.previewKind)
        assertEquals(expected.linuxSha256(), file.sha256)
        assertTrue(result.modelResult.facts.contains(value))
    }

    @Test fun invalidStructuredOrMixedOutputNeverWritesEvenTheValidPrefix() = runBlocking {
        var writes = 0
        val writer = ArtifactWriter { _, _, _, _, _ -> writes++; error("Invalid batch wrote bytes") }
        val adapter = McpResultCards(writer, toolTestStrings()) { _, _, _, _ -> error("Invalid batch wrote images") }
        val text = Json.parseToJsonElement("""[{"type":"text","text":"valid"}]""").jsonArray
        val invalid = json("""{"name":"wrong","mimeType":"application/pdf","data":""}""")
        val result = adaptLocalMcpResult(fullTestStrings(), writer, adapter, LinuxMcpCallResult.Complete(text, invalid), execution(owner))
        assertTrue(result is SkillResult.Failure)
        val invalidChart = json("""{"chartType":"Line","series":[],"artifactId":"remote"}""")
        assertTrue(adaptLocalMcpResult(fullTestStrings(), writer, adapter, LinuxMcpCallResult.Complete(text, invalidChart),
            execution(owner)) is SkillResult.Failure)
        val content = listOf(dev.noema.mcp.McpContent.Text("valid"),
            dev.noema.mcp.McpContent.Resource("application/x-unsupported", "invalid", null))
        assertTrue(adapter.adapt(dev.noema.mcp.McpCallResult.Complete(null, content), execution(owner)) is SkillResult.Failure)
        val invalidText = Json.parseToJsonElement("""[{"type":"text","text":"\ud800"}]""").jsonArray
        val mixed = LinuxMcpCallResult.Complete(invalidText, json("""{"valid":true}"""))
        assertTrue(adaptLocalMcpResult(fullTestStrings(), writer, adapter, mixed, execution(owner)) is SkillResult.Failure)
        assertEquals(0, writes)
    }

    @Test fun localMcpTextAndChartKeepBothModelReceipts() = runBlocking {
        val writer = ArtifactWriter { _, name, mime, kind, bytes ->
            SkillUiPayload.DeliverableFile("text-asset", name, mime, bytes.size.toLong(), bytes.linuxSha256(),
                LocationState.Draft, Verification.Verified, kind)
        }
        val adapter = McpResultCards(writer, toolTestStrings()) { _, _, _, _ -> error("No images expected") }
        val reply = LinuxMcpCallResult.Complete(
            Json.parseToJsonElement("""[{"type":"text","text":"One observation"}]""").jsonArray,
            json("""{
                "chartType":"Line","title":"Trend","xAxis":{"kind":"Number","label":"Time","unit":"s"},
                "yAxis":{"kind":"Number","label":"Value","unit":"count"},
                "series":[{"label":"One","points":[{"x":1,"y":20}]}],"accessibleSummary":"One observation"
            }"""),
        )
        val result = adaptLocalMcpResult(fullTestStrings(), writer, adapter, reply, execution(owner)) as SkillResult.Success
        assertEquals(listOf(PayloadKind.DeliverableFile, PayloadKind.VectorChart), result.cards.map { it.kind })
        val chart = result.cards.last().payload as SkillUiPayload.VectorChart
        assertEquals(listOf("linux-result:text-asset", "mcp-result:${chart.artifactId}"), result.modelResult.sourceRefs)
        assertTrue(result.modelResult.facts.contains("One observation"))
        assertTrue(result.modelResult.facts.contains("远程数表已通过本机数据校验"))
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
        val bridge = LinuxWorkspaceBridge(fullTestStrings())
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
        for ((locale, label) in listOf("values" to "Skipped a link or special file", "values-zh-rCN" to "已跳过链接或特殊文件")) {
            val links = MemorySftp().apply { mkdirs("job"); entries["job/link.txt"] = LinuxFileType.SymbolicLink }
            val localized = LinuxWorkspaceBridge(fullTestStrings(locale)).collect(links, "job", LinuxWorkspaceSnapshot.Empty,
                managed, "ws", true, "locale", emptyList(), true) { }
            assertTrue(localized.notes.any { label in it && "link.txt" in it })
        }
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

    @Test fun externalSshSelectsAnAvailableShellAndQuotesTheSameScriptForBoth() {
        val script = "printf '%s\\n' \"a'b\""
        val quoted = linuxQuote(script)
        assertEquals("exec bash -c $quoted", linuxShellCommand(script, builtIn = true))
        assertEquals("if command -v bash >/dev/null 2>&1; then exec bash -c $quoted; else exec sh -c $quoted; fi",
            linuxShellCommand(script, builtIn = false))
    }

    @Test fun ninePJobDetachesOnlyItsExportedTree() {
        val ws = "w-" + "a".repeat(32)
        val run = "run-" + "b".repeat(16)
        val exchange = temp.newFolder("exchange")
        val directory = File(exchange, "$ws/$run").apply { assertTrue(mkdirs()) }
        val input = File(directory, "snapshot.txt").apply { writeText("private workspace") }
        val keep = File(exchange, "$ws/keep.txt").apply { writeText("unrelated") }
        assertTrue(LinuxWorkspaceBridge(fullTestStrings()).detach9p(exchange, MemorySftp("/workspace/$ws"), run))
        assertFalse(input.exists())
        assertFalse(directory.exists())
        assertEquals("unrelated", keep.readText())
        assertTrue(LinuxWorkspaceBridge(fullTestStrings()).detach9p(exchange, MemorySftp("/workspace/$ws"), run))
    }

    @Test fun topLevelFilesCanBeMaterializedWithoutCreatingSameNamedDirectories() = runBlocking {
        val remote = MemorySftp()
        val bytes = "input".encodeToByteArray()
        val item = LinuxWorkspaceInput(WorkspaceFileRef("ws", "input.txt"), bytes, bytes.linuxSha256())
        val snapshot = LinuxWorkspaceSnapshot(emptyList(), mapOf("input.txt" to item, "nested/input.txt" to item))

        LinuxWorkspaceBridge(fullTestStrings()).materialize(remote, "", snapshot) { }

        assertArrayEquals(bytes, remote.read("input.txt", 100))
        assertArrayEquals(bytes, remote.read("nested/input.txt", 100))
        assertEquals(setOf("", "nested"), remote.entries.filterValues { it == LinuxFileType.Directory }.keys)
    }

    @Test fun resumeAcceptsOnlyTheRequestedRangeAndRestartsOnFullResponse() {
        assertEquals(512L, imageResponseOffset(206, "bytes 512-1023/1024", 512, 1024))
        assertEquals(0L, imageResponseOffset(200, null, 512, 1024))
        for (range in listOf(null, "bytes 0-511/1024", "bytes 512-1023/2048", "bytes 512-1025/1024")) {
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { imageResponseOffset(206, range, 512, 1024) }
        }
        assertFalse(validLinuxImageTag("../latest"))
        assertTrue(validLinuxImageTag("alpine-3.23.3"))
    }

    @Test fun incrementalMirrorVerifiesSameLengthContentAndSkipsUnchangedUploadsBeyond256() = runBlocking {
        val remote = MemorySftp()
        val bridge = LinuxWorkspaceBridge(fullTestStrings())
        val files = (1..300).associate { n ->
            val bytes = "$n".encodeToByteArray()
            "$n.txt" to LinuxWorkspaceInput(WorkspaceFileRef("ws", "$n"), bytes, bytes.linuxSha256())
        }
        val snapshot = LinuxWorkspaceSnapshot(emptyList(), files)
        bridge.synchronize(remote, "selected", snapshot) { }
        assertEquals(300, remote.writes)
        bridge.synchronize(remote, "selected", snapshot) { }
        assertEquals(300, remote.writes)
        remote.put("selected/123.txt", "xyz".encodeToByteArray())
        remote.put("selected/old.txt", byteArrayOf(1))
        bridge.synchronize(remote, "selected", snapshot) { }
        assertEquals(303, remote.writes)
        assertEquals(null, remote.stat("selected/old.txt"))
        assertArrayEquals("123".encodeToByteArray(), remote.read("selected/123.txt", 4))
    }

    private inner class LinuxTurn {
        private val config = LinuxSettings(allowOfflineExecution = true)
        val disclosure = disclosure(owner)
        private val runtime = AppSkillRuntime().apply {
            installLinux({ config }, { LinuxTarget("builtin", "内置 Linux", "127.0.0.1", true, true) }, { true }, fullTestStrings()) { job, context ->
                val exec = job as LinuxExecArgs
                assertFalse(exec.network)
                assertEquals("command -v jq", exec.command)
                val file = SkillUiPayload.DeliverableFile("offline-log", "执行日志.txt", "text/plain", 0, "0".repeat(64),
                    LocationState.Draft, Verification.Verified, PreviewKind.Text)
                linuxSuccess(context, listOf(file), file.artifactId, "jq is missing", history = "离线执行完成")
            }
        }
        private val session = runtime.session(owner, "Linux", disclosure, emptySet(), null) { 1 }
        val engine = LocalPermissionEngine(session::permissionFacts)

        init { assertNotNull(session.systemMessage()) }

        suspend fun prepare(id: String, call: String, args: JsonObject, refs: Set<String>): ToolPreparation {
            if (session.tools().none { it.key.skillId == id }) {
                val select = session.tools().single { it.key.skillId == "noema.select_skills" }
                assertTrue(session.resolve(ProviderCall("select-$id", select.wireName, json("""{"ids":["$id"]}"""),
                    setOf("user")), select, owner, 1) is ToolPreparation.Selection)
            }
            val tool = session.tools().single { it.key.skillId == id }
            return session.resolve(ProviderCall(call, tool.wireName, args, refs), tool, owner, 1)
        }

        suspend fun execOffline(refs: Set<String>): Set<String> {
            val prepared = prepare("linux.exec", "offline", json("""{"command":"command -v jq"}"""), refs)
                as ToolPreparation.Valid
            val grant = (engine.evaluate(prepared.request, null) as PermissionDecision.Allow).grant
            assertTrue(engine.consumeTool(prepared.request, grant))
            val result = prepared.execute(grant) as SkillResult.Success
            assertEquals("jq is missing", result.modelResult.facts)
            return result.modelResult.sourceRefs.toSet()
        }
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
        var writes = 0
        override suspend fun stat(path: String) = entries[path]?.let { LinuxFileInfo(path, it, data[path]?.size?.toLong() ?: 0, 0) }
        override suspend fun list(path: String, maxEntries: Int) = entries.keys.filter { it.substringBeforeLast('/', "") == path }
            .mapNotNull { stat(it) }
        override suspend fun read(path: String, maxBytes: Int) = data.getValue(path).also { require(it.size <= maxBytes) }
        override suspend fun put(path: String, bytes: ByteArray) {
            check(entries[path] != LinuxFileType.Directory) { "Cannot write a file over directory $path" }
            writes++
            entries[path] = LinuxFileType.File
            data[path] = bytes.copyOf()
        }
        override suspend fun mkdirs(path: String) { entries[path] = LinuxFileType.Directory }
        override suspend fun remove(path: String) { entries.remove(path); data.remove(path) }
    }
}
