package dev.noema.app

import dev.noema.agent.DeepSeekReasoning
import dev.noema.agent.AgentTurnState
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelProfile
import dev.noema.agent.ReasoningSupport
import dev.noema.cua.CuaAuditRecord
import dev.noema.cua.CuaBlockReason
import dev.noema.cua.CuaScript
import dev.noema.cua.CuaScriptReceipt
import dev.noema.cua.CuaScriptRunner
import dev.noema.cua.CuaOperation
import dev.noema.cua.CuaPhase
import dev.noema.cua.CuaPoint
import dev.noema.cua.CuaSessionView
import dev.noema.cua.CuaStepRequest
import dev.noema.cua.CuaStepResult
import dev.noema.cua.CuaSwipeDirection
import dev.noema.cua.CuaToolReceipt
import dev.noema.cua.NodeBounds
import dev.noema.cua.UiNodeSnapshot
import dev.noema.cua.UiTreeSnapshot
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.ManagedWorkspaceWriteReceipt
import dev.noema.skills.SessionScope
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceFileRef
import dev.noema.storage.CuaAuditEntity
import dev.noema.storage.WorkspaceEntity
import dev.noema.workspace.WorkspaceToolOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/** Only device/Room effects and the HTTPS server are simulated. The app's run and wire paths are real. */
class ConversationCuaEndToEndTest {
    @Test fun calculatorTwelveKeysAreOneLocalScriptAndOneTerminalImage() = runBlocking {
        val digits = "123456789012"
        val device = SimulatedDevice(calculator = true)
        val steps = digits.map { digit -> """{"action":"tap","selector":{"text":"$digit","role":"Action"}}""" }
        ModelFixture { index, body ->
            require(body.text("reasoning_effort") == "low")
            when (index) {
                0 -> chatCall(body, "cua.run_script", "calculator-script", """{"steps":[${steps.joinToString(",")}]}""")
                1 -> {
                    val reply = body.messages().single { it.text("role") == "tool" }.text("content").orEmpty()
                    require(reply.contains("12/12 步 · 已完成"))
                    require(reply.contains("12 tap · Dispatched"))
                    require(reply.contains("Verified 本机脱敏窗口"))
                    require(body.toString().contains("[最新屏幕画面]"))
                    chatText("已输入全部数字。")
                }
                else -> error("Unexpected model request $index")
            }
        }.use { model ->
            val runtime = runtime(this, device, SimulatedWorkspace())
            try {
                runtime.followModels(MutableStateFlow(model.choices(DeepSeek)))
                awaitModel(runtime, DeepSeek)
                val id = requireNotNull(runtime.submit(null, "在计算器依次输入这 12 位数字",
                    VisibleConversationPage("calculator-page", null) { true }))
                val finished = awaitTurn(runtime, id, 1)
                assertTrue(model.violations.toString(), finished.state is AgentTurnState.Delivered)
                assertEquals(digits, device.digits.toString())
                assertEquals(1, device.scriptCalls)
                assertEquals(1, device.dispatched.count { it.captureImage })
                assertEquals(1, device.audits.size)
                assertEquals(listOf(0, 1), model.screenCounts.toList())
            } finally {
                runtime.close()
            }
        }
    }

    @Test fun scenarioAInterruptedVisualRoundContinuesOnDeepSeekAndAfterSwitchingToOpenAi() = runBlocking {
        for (nextModel in listOf(DeepSeek, OpenAi)) {
            ModelFixture { index, body ->
                when (index) {
                    0 -> {
                        require(body.wireName("workspace.write").isNotEmpty())
                        chatCall(body, "cua.launch_target", "launch")
                    }
                    1 -> {
                        require(body.toString().contains("窗口快照已截断"))
                        chatCall(body, "cua.tap", "tap", """{"x":500,"y":120,"snapshotId":"snapshot-1"}""")
                    }
                    2 -> chatCall(body, "cua.input_text", "input", """{"x":420,"y":160,"text":"附近展馆"}""")
                    3 -> chatCall(body, "cua.swipe", "swipe-1", """{"direction":"up"}""")
                    4 -> chatCall(body, "cua.swipe", "swipe-2", """{"direction":"up"}""")
                    5 -> chatCall(body, "workspace.write", "write",
                        """{"workspaceId":"managed","path":"index.html","content":"<h1>路线</h1>"}""")
                    6 -> chatText("已整理第一批路线，剩余路线待继续。", finish = "length")
                    7 -> {
                        val wire = body.toString()
                        require(wire.contains("继续") && wire.contains(InitialPrompt) && wire.contains("此轮附带 4 张图片"))
                        require(wire.contains("已整理第一批路线"))
                        require(wire.contains("cua.launch_target(高德地图: 已打开)"))
                        require(wire.contains("cua.tap(500,120: 已送达)"))
                        require(wire.contains("workspace.write(index.html: 已写入并核验)"))
                        require(wire.contains("本轮失败"))
                        require(!wire.contains("data:image/"))
                        if (nextModel == DeepSeek) chatCall(body, "cua.observe", "continue")
                        else responsesCall(body, "cua.observe", "continue")
                    }
                    8 -> if (nextModel == DeepSeek) chatText("已继续核对路线。") else responsesText("已继续核对路线。")
                    else -> error("Unexpected model request $index")
                }
            }.use { model ->
                val device = SimulatedDevice()
                val workspace = SimulatedWorkspace()
                val runtime = runtime(this, device, workspace)
                try {
                    val models = MutableStateFlow(model.choices(DeepSeek))
                    runtime.followModels(models)
                    awaitModel(runtime, DeepSeek)
                    val page = VisibleConversationPage("new-page", null) { true }
                    runtime.authorizeNextWorkspace(page, Managed)
                    val first = runtime.submitWithImages(null, InitialPrompt,
                        List(4) { ConversationImage("image/jpeg", jpeg(0)) }, page)
                    val id = requireNotNull((first as ConversationSubmission.Accepted).conversationId)
                    val interrupted = awaitTurn(runtime, id, 1)
                    assertTrue(model.violations.toString(), interrupted.state is AgentTurnState.Failed)
                    assertEquals("已整理第一批路线，剩余路线待继续。", interrupted.assistantText)
                    assertEquals(listOf("<h1>路线</h1>"), workspace.writes)
                    assertEquals(CuaPhase.Observing, device.phase)
                    assertEquals(5, device.dispatched.size)
                    assertEquals(CuaPoint(500, 120), (device.dispatched[1].operation as CuaOperation.Tap).point)
                    assertEquals(listOf(CuaSwipeDirection.Up, CuaSwipeDirection.Up),
                        device.dispatched.mapNotNull { (it.operation as? CuaOperation.Swipe)?.direction })

                    models.value = model.choices(nextModel)
                    awaitModel(runtime, nextModel)
                    assertEquals(id, runtime.submit(id, "继续", VisibleConversationPage("continue-page", id) { true }))
                    val finished = awaitTurn(runtime, id, 2)
                    assertTrue(model.violations.toString(), finished.state is AgentTurnState.Delivered)
                    assertEquals("已继续核对路线。", finished.assistantText)
                    assertEquals(DeepSeek, device.firstModel)
                    assertEquals(nextModel, device.currentModel)
                    assertEquals(CuaOperation.Observe, device.dispatched.last().operation)
                    assertEquals(1, device.dispatched.map { it.step.sessionId }.distinct().size)
                    assertEquals(2, device.dispatched.map { it.owner.turn.runId }.distinct().size)
                    assertEquals(9, model.requests.size)
                    assertTrue(model.violations.toString(), model.violations.isEmpty())
                    assertEquals(7, model.screenCounts.count { it == 1 })
                    assertTrue(model.screenCounts.all { it in 0..1 })
                    assertTrue(device.audits.all { !it.toString().contains("data:image") })
                } finally {
                    runtime.close()
                }
            }
        }
    }

    @Test fun scenarioBProtectedUiHandsOffWithoutSendingItsPixelsAndStopRejectsTheNextCall() = runBlocking {
        for (effect in listOf(CuaActionClass.Handoff, CuaActionClass.Pay, CuaActionClass.Transfer, null)) {
            val device = SimulatedDevice(protectedAction = effect)
            ModelFixture { index, body ->
                when (index) {
                    0 -> chatCall(body, "cua.launch_target", "launch")
                    1 -> {
                        if (effect == CuaActionClass.Handoff) {
                            require(body.messages().last { it.text("role") == "tool" }.text("content")?.contains("HandedToUser") == true)
                            require(!body.toString().contains("data:image/"))
                            chatText("请在手机上核对。")
                        } else {
                            if (effect == null) device.phase = CuaPhase.Stopped
                            chatCall(body, "cua.tap", "blocked", """{"x":520,"y":990}""")
                        }
                    }
                    2 -> {
                        require(effect == CuaActionClass.Pay || effect == CuaActionClass.Transfer)
                        val toolReply = body.messages().last { it.text("role") == "tool" }.text("content")
                        require(toolReply?.contains("HandedToUser") == true && toolReply.contains(effect.name))
                        require(body.tools().none { it.text("description").orEmpty().startsWith("cua.") })
                        chatText("请在手机上核对。")
                    }
                    else -> error("Unexpected model request")
                }
            }.use { model ->
                val runtime = runtime(this, device, SimulatedWorkspace())
                try {
                    runtime.followModels(MutableStateFlow(model.choices(DeepSeek)))
                    awaitModel(runtime, DeepSeek)
                    val page = VisibleConversationPage("safety-page", null) { true }
                    // Keep a non-CUA tool available for the final DeepSeek continuation request.
                    runtime.authorizeNextWorkspace(page, Managed)
                    val id = requireNotNull(runtime.submit(null, "检查当前界面", page))
                    val finished = awaitTurn(runtime, id, 1)
                    if (effect == null) {
                        assertEquals(CuaPhase.Stopped, device.phase)
                        assertEquals(1, device.dispatched.size)
                        assertTrue(finished.state is AgentTurnState.Paused)
                    } else {
                        assertTrue(model.violations.toString(), finished.state is AgentTurnState.Delivered)
                        assertEquals(CuaPhase.HandedOff, device.phase)
                        assertEquals(if (effect == CuaActionClass.Handoff) 0 else 1, device.dispatched.size)
                        assertEquals(0, model.screenCounts.last())
                    }
                    assertTrue(model.violations.toString(), model.violations.isEmpty())
                } finally {
                    runtime.close()
                }
            }
        }
    }

    private fun runtime(parent: CoroutineScope, device: SimulatedDevice, workspace: SimulatedWorkspace): ConversationRuntime {
        val tools = AppSkillRuntime().apply {
            installCua(device)
            installWorkspace(workspace)
        }
        return ConversationRuntime(false, parent, localTools = tools, workspaceRoot = { Managed },
            workspaceSession = { owner, _, canWrite -> workspace.access(owner, canWrite) },
            ownsInteractiveTurn = { device.calculator && device.currentTask(it) != null },
            onVisibleTurnRegistered = device::bind)
    }

    private suspend fun awaitModel(runtime: ConversationRuntime, profile: ModelProfile) {
        withTimeout(10_000) { runtime.state.first { it.model?.profile == profile } }
    }

    private suspend fun awaitTurn(runtime: ConversationRuntime, id: String, count: Int): ConversationTurn =
        withTimeout(15_000) {
            val approved = mutableSetOf<String>()
            requireNotNull(runtime.state.first { state ->
                val conversation = state.conversation(id) ?: return@first false
                if (conversation.turns.size != count) return@first false
                val turn = conversation.turns.last()
                val ask = turn.state as? AgentTurnState.AwaitingApproval
                if (ask != null && approved.add(ask.challenge.id)) {
                    assertEquals(turn.registeredTurn, ask.challenge.request.scope.turn)
                    assertTrue(runtime.resolveLocalApproval(id, ask.challenge.id, approved = true))
                }
                !conversation.busy
            }.conversation(id)).turns.last()
        }

    private class SimulatedDevice(
        private val protectedAction: CuaActionClass? = null, val calculator: Boolean = false,
    ) : CuaSkillHost {
        override val strings = fullTestStrings()
        @Volatile var phase = CuaPhase.Observing
        var firstModel: ModelProfile? = null
        var currentModel: ModelProfile? = null
        val dispatched = mutableListOf<CuaStepRequest>()
        val audits = mutableListOf<CuaAuditEntity>()
        val digits = StringBuilder()
        var scriptCalls = 0
            private set
        private var owner: SessionScope.Persistent? = null

        fun bind(page: VisibleConversationPage, turn: SessionScope.Persistent, model: ModelProfile?) {
            require(owner == null || page.conversationId == owner?.turn?.conversationId)
            if (firstModel == null) firstModel = model
            currentModel = model
            owner = turn
        }

        override fun currentTask(scope: SessionScope): CuaSessionView? =
            if (owner == scope && phase == CuaPhase.Observing) CuaSessionView(phase, Session, Package, epoch = 1)
            else null

        override fun canDisclose(scope: SessionScope, sessionId: String) =
            owner == scope && sessionId == Session && phase != CuaPhase.Stopped

        override suspend fun runScript(script: CuaScript, request: CuaStepRequest): CuaScriptReceipt {
            scriptCalls++
            return CuaScriptRunner().run(script, request, ::perform)
        }

        override suspend fun perform(request: CuaStepRequest): CuaToolReceipt {
            require(request.owner == owner && request.callerActive() && phase == CuaPhase.Observing)
            if (protectedAction == CuaActionClass.Handoff || (protectedAction != null && request.operation is CuaOperation.Tap)) {
                phase = CuaPhase.HandedOff
                return CuaToolReceipt(CuaStepResult(null, request.step, protectedAction, "受保护界面",
                    CuaRisk.High, DecisionKind.Ask, CuaEffectState.HandedToUser, 0, CuaBlockReason.NeedsManual), null)
            }
            // The target refreshes between the visual reply and the coordinate call.
            if (request.operation is CuaOperation.Tap) {
                if (calculator) digits.append(requireNotNull((request.operation as CuaOperation.Tap).selector?.text))
                else require(request.snapshotId == "snapshot-1" && request.snapshotId != "refresh-2")
            }
            dispatched += request
            val number = dispatched.size
            val bounds = NodeBounds(0, 0, 1080, 2160)
            val shot = UiTreeSnapshot("snapshot-$number", Session, 1, Package, 3, number * 3L,
                listOf(UiNodeSnapshot.Redacted), truncated = number == 1, displayBounds = bounds)
            val action = when (request.operation) {
                CuaOperation.LaunchTarget, CuaOperation.Observe -> CuaActionClass.Observe
                is CuaOperation.Tap -> CuaActionClass.Select
                is CuaOperation.InputText -> CuaActionClass.Edit
                is CuaOperation.Swipe -> CuaActionClass.Scroll
                else -> error("Unexpected operation")
            }
            val effect = if (action == CuaActionClass.Observe) CuaEffectState.Verified else CuaEffectState.Dispatched
            return CuaToolReceipt(CuaStepResult(shot.snapshotId, request.step, action, "公开界面", CuaRisk.Low,
                DecisionKind.Allow, effect, 10), CuaAuditRecord(shot.snapshotId, Package, 1, 0, 1, shot),
                jpeg(number).takeIf { request.captureImage })
        }

        override fun targetLabel(packageName: String) = "高德地图"

        override suspend fun saveAudit(scope: SessionScope.Persistent, audit: CuaAuditEntity): Boolean {
            require(scope == owner && audit.turnId == scope.turn.turnId)
            audits += audit
            return true
        }
    }

    private class SimulatedWorkspace : WorkspaceToolOutput {
        val writes = mutableListOf<String>()

        fun access(owner: SessionScope.Persistent, canWrite: () -> Boolean) = object : ToolWorkspaceAccess<SessionScope.Persistent> {
            override val scope = owner
            override suspend fun read(file: WorkspaceFileRef) = error("Unexpected read")
            override suspend fun stage(opId: String, target: WorkspaceFileRef, content: java.io.InputStream) = error("Unexpected draft")
            override suspend fun writeText(workspaceId: String, path: String, bytes: ByteArray, callId: String): ManagedWorkspaceWriteReceipt {
                require(canWrite() && workspaceId == Managed.workspaceId && path == "index.html")
                writes += bytes.decodeToString()
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                return ManagedWorkspaceWriteReceipt(callId, callId, hash, null)
            }
        }

        override suspend fun describe(scope: SessionScope, ref: WorkspaceFileRef) = null
        override suspend fun searchFiles(scope: SessionScope, workspaceId: String, limit: Int) = emptyList<Nothing>()
        override suspend fun recordArtifact(context: ToolExecutionContext<*>, workspaceId: String, displayName: String,
            mime: String, bytes: ByteArray, sources: List<WorkspaceContentSource>) = error("Unexpected artifact")
        override suspend fun compareDraft(scope: SessionScope, draft: ToolDraftRef) = null
    }

    private class ModelFixture(script: (Int, JsonObject) -> MockResponse) : AutoCloseable {
        val requests = CopyOnWriteArrayList<JsonObject>()
        val screenCounts = CopyOnWriteArrayList<Int>()
        val violations = CopyOnWriteArrayList<String>()
        private val certificate = HeldCertificate.Builder().commonName("Noema test proxy")
            .addSubjectAlternativeName("api.deepseek.com").addSubjectAlternativeName("api.openai.com").build()
        private val server = MockWebServer().apply {
            useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), true)
            dispatcher = object : Dispatcher() {
                // MockWebServer consults peek before handing CONNECT to dispatch.
                override fun peek() = tunnelResponse()

                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "CONNECT") {
                        return tunnelResponse()
                    }
                    return try {
                        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        val index = requests.size
                        requests += body
                        screenCounts += validateWire(body)
                        script(index, body)
                    } catch (bad: Exception) {
                        violations += "请求 ${requests.size}: ${bad.message}"
                        MockResponse().setResponseCode(400).setBody("""{"error":{"type":"invalid_request_error"}}""")
                    }
                }

                private fun tunnelResponse() = MockResponse().setResponseCode(200).setSocketPolicy(SocketPolicy.UPGRADE_TO_SSL_AT_END)
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
        private val client = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build().let { tls ->
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.port))
            OkHttpClient.Builder().proxySelector(object : ProxySelector() {
                override fun select(uri: URI) = listOf(proxy)
                override fun connectFailed(uri: URI, sa: SocketAddress, ioe: java.io.IOException) = Unit
            })
                .sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
        }

        fun choices(selected: ModelProfile) = listOf(DeepSeek, OpenAi).map { profile ->
            val reasoning = if (profile == DeepSeek) ReasoningSupport.DeepSeek(DeepSeekReasoning.Effort)
                else ReasoningSupport.Unsupported
            ConfiguredConversationModel(profile.modelId, profile == selected, ConversationModelConnection(
                ModelCapabilities(profile, 131_072, 4_096, true, reasoning, true),
                ModelCredentialProvider { "fixture-credential" }, networkClient = client,
            ))
        }

        override fun close() {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
            server.close()
        }
    }

    private companion object {
        const val InitialPrompt = "在高德地图查看附近展馆，把路线整理到自管工作区。"
        const val Session = "active-device-session"
        const val Package = "fixture.maps"
        val Managed = WorkspaceEntity("managed", "Managed", "自管工作区", null, null, null,
            0, "Granted", "Managed", null, 0)
        val DeepSeek = ModelProfile("ds", "1", "deepseek-flash", URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat)
        val OpenAi = ModelProfile("oa", "1", "gpt-5.4-mini", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)

        fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.content
        fun JsonObject.messages() = (get("messages") ?: getValue("input")).jsonArray.map { it.jsonObject }
        fun JsonObject.tools() = getValue("tools").jsonArray.map { (it.jsonObject["function"] ?: it).jsonObject }
        fun JsonObject.wireName(id: String) = requireNotNull(tools()
            .single { it.text("description").orEmpty().startsWith("$id ·") }.text("name"))

        fun validateWire(body: JsonObject): Int {
            val messages = body.messages()
            val lastUser = messages.indexOfLast { it.text("role") == "user" }
            val chat = body.text("model") == DeepSeek.modelId
            var screens = 0
            if (chat) require(body.getValue("thinking").jsonObject.text("type") == "enabled")
            for ((index, message) in messages.withIndex()) {
                if (message.text("role") == "tool") require((message["content"] as? JsonPrimitive)?.isString == true)
                if (message.text("type") == "function_call_output") require((message["output"] as? JsonPrimitive)?.isString == true)
                if (chat && message.text("role") == "assistant" && message["tool_calls"] != null) {
                    require((message["reasoning_content"] != null) == (index > lastUser))
                }
                if (!message.toString().contains("[最新屏幕画面]")) continue
                require(message.text("role") == "user" && message.toString().contains("data:image/jpeg;base64,"))
                require(messages[index - 1].let { it.text("role") == "tool" || it.text("type") == "function_call_output" })
                screens++
            }
            require(screens <= 1)
            return screens
        }

        fun chatCall(body: JsonObject, id: String, call: String, args: String = "{}"): MockResponse {
            val function = buildJsonObject { put("name", body.wireName(id)); put("arguments", args) }
            return sse("""{"choices":[{"index":0,"delta":{"reasoning_content":"fixture reasoning","tool_calls":[{"index":0,"type":"function","id":"$call","function":$function}]},"finish_reason":"tool_calls"}]}""", "[DONE]")
        }

        fun chatText(text: String, finish: String = "stop") = sse(
            """{"choices":[{"index":0,"delta":{"content":${JsonPrimitive(text)}},"finish_reason":"$finish"}]}""", "[DONE]",
        )

        fun responsesCall(body: JsonObject, id: String, call: String): MockResponse {
            val item = buildJsonObject {
                put("type", "function_call")
                put("id", "item-$call")
                put("call_id", call)
                put("name", body.wireName(id))
                put("arguments", "{}")
            }
            return sse(
                """{"type":"response.output_item.added","output_index":0,"item":$item}""",
                """{"type":"response.output_item.done","output_index":0,"item":$item}""",
                """{"type":"response.completed","response":{"status":"completed","output":[$item]}}""",
            )
        }

        fun responsesText(text: String) = sse("""{"type":"response.output_text.delta","delta":${JsonPrimitive(text)}}""",
            """{"type":"response.completed","response":{"status":"completed","output":[]}}""")

        fun sse(vararg frames: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
            .setBody(frames.joinToString("\n\n", postfix = "\n\n") { "data: $it" })

        // Two 16 × 16 gray JPEGs with different pixels, independent of Android's bitmap implementation.
        fun jpeg(frame: Int): ByteArray = Base64.getDecoder().decode(
            "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwgJC4nICIsIxwcKDcp" +
                "LDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAAQABABAREA/8QAFQABAQAAAAAAAAAAAAAAAAAAAAf/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/" +
                "9oACAEBAAA/" + (if (frame % 2 == 0) "AIwA" else "ALCA") + "/9k=",
        )
    }
}
