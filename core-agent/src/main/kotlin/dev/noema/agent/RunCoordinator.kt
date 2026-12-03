package dev.noema.agent

import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.ModelResult
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.ToolEffectState
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

internal const val MAX_RUN_TOOL_CALLS = 40

interface RunPermissionBoundary : PermissionEngine {
    fun approveFromTrustedUi(approvalId: String, scope: SessionScope, epoch: Long): Boolean
    fun denyFromTrustedUi(approvalId: String, scope: SessionScope, epoch: Long): Boolean
    fun consumeTool(request: PermissionRequest, grant: ExecutionGrantRef): Boolean
    fun invalidateRun(scope: SessionScope)
}

/** A journal failure is live-only. Its state has no confirmed durable watermark of its own. */
data class RunStatus(
    val state: AgentTurnState, val lastSeq: Long, val journalFailure: String? = null,
    val verifiedCount: Int = 0, val totalCount: Int? = null,
)

data class TurnPrompt<S : SessionScope>(
    val scope: S,
    val epoch: Long,
    val attempt: Int,
    val effort: ReasoningEffort,
    val messages: List<ModelMessage>,
    val continuation: ContinuationRef?,
)

sealed interface ModelPreparation {
    data class Ready(val request: LlmRequest) : ModelPreparation
    data class Ask(val challenge: ApprovalChallenge) : ModelPreparation
    data class Pause(val reason: PauseReason) : ModelPreparation
}

sealed interface ToolPreparation {
    data class Invalid(val failure: SkillResult.Failure) : ToolPreparation {
        init { require(failure.effectState == ToolEffectState.NotDispatched) }
    }

    /** The resolver must validate the pinned schema and capture typed arguments before creating this plan. */
    class Valid(
        val request: PermissionRequest,
        val required: Boolean = false,
        /** A stable action identity for repetition detection. The exact request still governs authorization. */
        val repeatIntent: String? = null,
        val timeoutMs: Long? = null,
        /** Non-null only for locally classified independent reads. */
        val readResource: String? = null,
        val untrustedResult: Boolean? = null,
        val execute: suspend (ExecutionGrantRef) -> SkillResult,
    ) : ToolPreparation

    /** Built-in discovery control. It has no effect permission or deliverable card. */
    data class Selection(val safeModelReply: String, val sourceRefs: Set<String>) : ToolPreparation
}

sealed interface TurnDelivery {
    data class Verified(val outcome: DeliveryOutcome, val receiptRefs: List<String>) : TurnDelivery
    data class Paused(val reason: PauseReason, val checkpointRef: String? = null) : TurnDelivery
    data class Failed(val safeMessage: String) : TurnDelivery
}

interface TurnDriver<S : SessionScope> {
    /** Budget, immutable request encoding and source grants are evaluated before a request is ready. */
    suspend fun prepare(prompt: TurnPrompt<S>, approvalId: String?): ModelPreparation
    suspend fun resolve(call: ProviderCall, tool: ProviderTool, scope: S, epoch: Long): ToolPreparation
    /** A model-only follow-up attached after all replies to one assistant tool call group. */
    fun toolFollowUp(callId: String, result: SkillResult.Success): ModelMessage.User? = null
    fun deliveryOperationIds(scope: S): List<String> = emptyList()
    suspend fun deliver(scope: S, operationIds: List<String>, epoch: Long): TurnDelivery {
        check(operationIds.isEmpty())
        return TurnDelivery.Verified(DeliveryOutcome.Completed, emptyList())
    }
    fun close(scope: S) = Unit
}

/** Single writer for one registered turn. Journal commits precede UI publication. */
class RunCoordinator<S : SessionScope>(
    val scope: S,
    private val parent: CoroutineScope,
    private val journal: RunJournal<S>,
    private val provider: LlmProviderClient,
    private val permissions: RunPermissionBoundary,
    private val driver: TurnDriver<S>,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val firstByteTimeoutMs: Long = 120_000L,
    private val idleReadTimeoutMs: Long = 90_000L,
    private val resume: RunResumePoint<S>? = null,
) {
    init { require(resume == null || resume.scope == scope) }
    private val gate = Any()
    private val toolResourceLocks = Array(257) { Mutex() }
    private val liveText = MutableStateFlow("")
    val streamingAnswer = liveText.asStateFlow()
    private val answer = StringBuilder()
    private var worker: Job? = null
    private var started = false
    private var closed = false
    private var interruption: Interruption? = null
    private var pendingApproval: PendingApproval? = null
    private val inFlightCalls = linkedSetOf<String>()
    private var inFlightDelivery = false
    private var acceptingSteering = true
    private val steering = ArrayDeque<String>()

    /** Trusted UI may append user text. Approval challenges have a separate capability and entry point. */
    fun steer(text: String): Boolean = synchronized(gate) {
        if (!isActive || !acceptingSteering || text.isBlank() || text.length > 16_384 || steering.size >= 8) return false
        steering.addLast(text)
        true
    }

    private suspend fun drainSteering(sources: Set<String>, closeIfEmpty: Boolean = false): List<ModelMessage.User> = synchronized(gate) {
        if (steering.isEmpty() && closeIfEmpty) acceptingSteering = false
        buildList {
            while (steering.isNotEmpty()) add(ModelMessage.User(steering.removeFirst(), sources))
        }
    }.also { messages ->
        if (messages.isNotEmpty()) publish(messages.map { AgentEvent.UserSteering(it.text, answer.length) })
    }
    private val dispatchedCalls = mutableSetOf<String>()
    private val receipts = resume?.verified.orEmpty().mapTo(linkedSetOf()) { it.receiptRef }
    private var verifiedCount = 0
    private var knownToolCount = 0

    @Volatile
    var isActive: Boolean = false
        private set

    @Volatile
    var epoch: Long = resume?.epoch ?: 0
        private set

    private val mutableStatus = MutableStateFlow(RunStatus(resume?.paused ?: AgentTurnState.Input, resume?.lastSeq ?: 0L))
    val status: StateFlow<RunStatus> = mutableStatus.asStateFlow()

    fun events(afterSeq: Long = 0) = journal.observe(scope, afterSeq)

    @OptIn(DelicateCoroutinesApi::class)
    fun start(input: ModelMessage.User, effort: ReasoningEffort = ReasoningEffort()): Job? {
        synchronized(gate) {
            if (started || closed) return null
            started = true
            isActive = true
        }
        val snapshot = input.copy(sourceRefs = input.sourceRefs.toSet(), attachments = input.attachments.map {
            it.copy(sourceRefs = it.sourceRefs.toSet())
        })
        val job = parent.launch(start = CoroutineStart.ATOMIC) { runTurn(snapshot, effort) }
        val stoppedBeforeLaunch = synchronized(gate) {
            worker = job
            interruption != null
        }
        if (stoppedBeforeLaunch) job.cancel()
        return job
    }

    fun stop(reason: CancelReason): Boolean = interrupt(Interruption.Stop(reason))

    /** Release background authority immediately. The worker records the checkpoint before it exits. */
    fun pauseForBackground(): Boolean = interrupt(Interruption.Background)

    private fun interrupt(request: Interruption): Boolean {
        val job = synchronized(gate) {
            if (!started || closed || interruption != null) return false
            interruption = request
            isActive = false
            epoch++
            pendingApproval = null
            permissions.invalidateRun(scope)
            worker
        }
        job?.cancel()
        return true
    }

    /** Call only from the host's local confirmation surface. Chat and tool text are not approval inputs. */
    fun resolveLocalApproval(id: String, approved: Boolean): Boolean = synchronized(gate) {
        val pending = pendingApproval ?: return false
        if (interruption != null || pending.challenge.id != id || pending.answer.isCompleted ||
            pending.challenge.expiresAtUtcMs <= wallClock()) return false
        val accepted = if (approved) permissions.approveFromTrustedUi(id, scope, epoch)
            else permissions.denyFromTrustedUi(id, scope, epoch)
        accepted && pending.answer.complete(approved)
    }

    private suspend fun runTurn(input: ModelMessage.User, effort: ReasoningEffort) {
        try {
            if (resume != null && atRunBoundary(RunDiagnostic.LedgerRead) { journal.checkpoint(scope)?.state } != resume.paused) return
            change(AgentTurnState.Input)
            checkRunning()
            if (input.text.isBlank() && input.attachments.isEmpty()) {
                change(AgentTurnState.Failed(RunFailure.InvalidInput, "[INPUT-EMPTY]"))
                return
            }
            advance(input, effort)
        } catch (_: SupersededWriter) {
            // An existing owner already advanced this journal. Do not dispatch or overwrite it.
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                try { finishCancellation() } catch (failure: RunBoundaryFailure) { exposeJournalFailure(failure.diagnostic) }
            }
            throw cancelled
        } catch (failure: Exception) {
            reportFailure((failure as? RunBoundaryFailure)?.diagnostic ?: RunDiagnostic.State)
        } finally {
            synchronized(gate) {
                closed = true
                isActive = false
                pendingApproval = null
                permissions.invalidateRun(scope)
            }
            driver.close(scope)
        }
    }

    private suspend fun reportFailure(diagnostic: RunDiagnostic) {
        if (diagnostic == RunDiagnostic.LedgerRead || diagnostic == RunDiagnostic.LedgerWrite) {
            exposeJournalFailure(diagnostic)
            return
        }
        try {
            val inFlight = synchronized(gate) { inFlightCalls.toList() }
            if (inFlight.isNotEmpty() || inFlightDelivery) {
                val paused = AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null)
                val events = buildList {
                    inFlight.forEach { add(AgentEvent.ToolFailed(it, unknownEffect(diagnostic.message))) }
                    add(AgentEvent.StateChanged(paused))
                }
                publish(events, paused)
            } else change(diagnostic.failed())
        } catch (_: SupersededWriter) {
            // The active owner is responsible for publishing the checkpoint.
        } catch (failure: RunBoundaryFailure) {
            exposeJournalFailure(failure.diagnostic)
        }
    }

    private fun exposeJournalFailure(diagnostic: RunDiagnostic) {
        // An append may have completed before throwing. A second write could use a stale watermark.
        val state = if (synchronized(gate) { inFlightCalls.isNotEmpty() } || inFlightDelivery) {
            AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null)
        } else diagnostic.failed()
        mutableStatus.value = status.value.copy(state = state, journalFailure = diagnostic.message)
    }

    private suspend fun advance(input: ModelMessage.User, effort: ReasoningEffort) {
        val messages = mutableListOf<ModelMessage>(input)
        var continuation: ContinuationRef? = null
        var requests = 0
        var callCount = 0
        var retries = 0
        var profile: ModelProfile? = null
        val seen = mutableSetOf<String>()
        var repetition: Repetition? = null

        while (requests < MAX_REQUESTS) {
            checkRunning()
            messages += drainSteering(input.sourceRefs)
            val prompt = TurnPrompt(scope, epoch, (resume?.attempt ?: 0) + ++requests, effort, messages.toList(), continuation)
            change(AgentTurnState.Reasoning(prompt.attempt, effort))
            val staged = prepare(prompt) ?: return
            val request = atRunBoundary(RunDiagnostic.RequestEncoding) { staged.frozen() }
            if (request.profile.protocol != provider.protocol || request.scope != scope || request.requested != effort ||
                (profile != null && request.profile != profile)) {
                change(AgentTurnState.Failed(RunFailure.Protocol, "[REQUEST-TURN]"))
                return
            }
            profile = request.profile
            if (!resume?.verified.isNullOrEmpty() && request.tools.isNotEmpty()) {
                change(AgentTurnState.Failed(RunFailure.Protocol, "[RECEIPT-ONLY]"))
                return
            }
            val response = atRunBoundary(RunDiagnostic.StreamDecode) { read(request) }
            when (val terminal = response.terminal) {
                is LlmStreamEvent.Failed -> {
                    val transient = terminal.reason == StreamFailure.Network || terminal.reason == StreamFailure.RateLimited
                    if (transient && !response.visibleOutput && retries < MAX_RETRIES && requests < MAX_REQUESTS &&
                        (terminal.retryAfterMs ?: 0) <= MAX_RETRY_WAIT_MS) {
                        retries++
                        val base = 250L shl (retries - 1)
                        val backoff = base + kotlin.random.Random.nextLong(base)
                        delay(maxOf(backoff, terminal.retryAfterMs ?: 0L))
                        continue
                    }
                    if (terminal.reason == StreamFailure.Authentication && terminal.http == null) {
                        change(AgentTurnState.Paused(PauseReason.MissingCredential, ResumeStage.Reasoning, null))
                    } else {
                        val failure = when (terminal.reason) {
                            in PROTOCOL_FAILURES -> RunFailure.Protocol
                            StreamFailure.SourceValidation -> RunFailure.Verification
                            else -> RunFailure.Provider
                        }
                        val message = when (terminal.reason) {
                            StreamFailure.Malformed -> "[STREAM-DECODE] ${terminal.userMessage()}"
                            StreamFailure.Truncated -> "[STREAM-INCOMPLETE] ${terminal.userMessage()}"
                            else -> terminal.userMessage()
                        }
                        change(AgentTurnState.Failed(failure, message))
                    }
                    return
                }
                is LlmStreamEvent.Completed -> {
                    terminal.usage?.let { publish(listOf(AgentEvent.Usage(prompt.attempt, it))) }
                    retries = 0
                    val calls = terminal.sealedCalls.toList()
                    val nextContinuation = terminal.continuationRef
                    if (nextContinuation != null && (nextContinuation.scope != scope || nextContinuation.profile != request.profile ||
                            nextContinuation.protocolSessionId != request.protocolSessionId)) {
                        change(AgentTurnState.Failed(RunFailure.Protocol, "[CONTINUATION-SCOPE]"))
                        return
                    }
                    if (terminal.pausedByProvider) {
                        if (request.profile.protocol != LlmProtocol.AnthropicMessages || nextContinuation == null || calls.isNotEmpty()) {
                            change(AgentTurnState.Paused(PauseReason.ModelContinuationUnavailable, ResumeStage.Reasoning, null))
                            return
                        }
                        messages += ModelMessage.Assistant(null, emptyList(), request.requiredSourceRefs, nextContinuation.ref)
                        continuation = nextContinuation
                        continue
                    }
                    val tools = request.tools.associateBy(ProviderTool::wireName)
                    if (calls.any { it.callId.isBlank() || it.callId.length > MAX_CALL_ID ||
                            it.wireName !in tools || !seen.add(it.callId) }) {
                        change(AgentTurnState.Failed(RunFailure.Protocol, "[TOOL-IDENTITY]"))
                        return
                    }
                    val correction = drainSteering(input.sourceRefs, closeIfEmpty = calls.isEmpty())
                    if (correction.isNotEmpty()) {
                        if (response.text.isNotEmpty() || calls.isNotEmpty())
                            messages += ModelMessage.Assistant(response.text.takeIf(String::isNotEmpty), calls, request.requiredSourceRefs)
                        if (calls.isNotEmpty()) {
                            val cancelled = SkillResult.Failure(SkillFailureCode.Cancelled, "[STEERING-SUPERSEDED]",
                                ToolEffectState.NotDispatched, modelSafe = true)
                            publish(calls.map { AgentEvent.ToolFailed(it.callId, cancelled, tools.getValue(it.wireName).key.skillId) })
                            messages += calls.map { ModelMessage.ToolReply(it.callId, cancelled.userMessage, emptySet()) }
                            continuation = nextContinuation ?: continuation
                        }
                        messages += correction
                        continue
                    }
                    if (calls.isEmpty()) {
                        deliver()
                        return
                    }
                    if (nextContinuation == null && (request.effective as? EffectiveReasoning.DeepSeekThinking)?.enabled == true) {
                        change(AgentTurnState.Paused(PauseReason.ModelContinuationUnavailable, ResumeStage.Reasoning, null))
                        return
                    }
                    if (callCount + calls.size > MAX_RUN_TOOL_CALLS) {
                        change(AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Tooling, null))
                        return
                    }
                    callCount += calls.size
                    val plans = calls.map { call ->
                        val tool = tools.getValue(call.wireName)
                        val digest = try { canonicalCallArguments(call.arguments).sha256 }
                            catch (_: IllegalArgumentException) { null }
                        val preparation = if (digest == null) {
                            ToolPreparation.Invalid(SkillResult.Failure(SkillFailureCode.InvalidArguments, "[TOOL-ARGUMENTS]",
                                ToolEffectState.NotDispatched, modelSafe = true))
                        } else atRunBoundary(RunDiagnostic.ToolPrepare) { driver.resolve(call, tool, scope, epoch) }
                        PreparedCall(call, tool, digest, preparation)
                    }
                    knownToolCount += plans.count { it.preparation !is ToolPreparation.Selection }
                    messages += ModelMessage.Assistant(response.text.takeIf(String::isNotEmpty), calls, request.requiredSourceRefs)
                    val followUps = mutableListOf<ModelMessage.User>()
                    val readResults = mutableMapOf<String, SkillResult>()
                    for ((index, plan) in plans.withIndex()) {
                        if (plan.call.callId !in readResults) {
                            val resources = mutableSetOf<String>()
                            val group = plans.drop(index).take(3).takeWhile {
                                val p = it.preparation as? ToolPreparation.Valid
                                p?.readResource != null && !p.required && resources.add(p.readResource)
                            }
                            if (group.size >= 2) {
                                val batch = atRunBoundary(RunDiagnostic.ToolAuthorization) { runIndependentReads(group) }
                                if (batch != null) {
                                    if (batch.isEmpty()) return
                                    readResults.putAll(batch)
                                }
                            }
                        }
                        val selection = plan.preparation as? ToolPreparation.Selection
                        if (selection != null) {
                            if (plan.call.wireName != "select_skills" || plan.tool.key.skillId != "noema.select_skills") {
                                change(AgentTurnState.Failed(RunFailure.Protocol, "[DISCOVERY-ID]"))
                                return
                            }
                            messages += ModelMessage.ToolReply(plan.call.callId, selection.safeModelReply, selection.sourceRefs)
                            repetition = null
                            continue
                        }
                        val result = readResults.remove(plan.call.callId) ?: atRunBoundary(RunDiagnostic.ToolAuthorization) { execute(plan) } ?: return
                        when (result) {
                            is SkillResult.Success -> {
                                val model = result.modelResult
                                messages += ModelMessage.ToolReply(plan.call.callId, model.facts, model.sourceRefs.toSet())
                                atRunBoundary(RunDiagnostic.ToolResult) {
                                    driver.toolFollowUp(plan.call.callId, result)?.let(followUps::add)
                                }
                                repetition = observedAction(plan, model)?.let { action ->
                                    val previousCount = repetition?.takeIf { it.action == action }?.count ?: 0
                                    Repetition(action, previousCount + 1)
                                }
                                if (repetition?.count == 2) {
                                    val reply = messages.last() as ModelMessage.ToolReply
                                    messages[messages.lastIndex] = reply.copy(result = reply.result +
                                        "\n本机提示：连续两次相同调用得到了相同结果。请重新核对目标、参数和已取得的回执。")
                                }
                                if (repetition?.count == 3) {
                                    change(AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Tooling, null))
                                    return
                                }
                            }
                            is SkillResult.Failure -> {
                                messages += ModelMessage.ToolReply(plan.call.callId, result.safeModelMessage(), emptySet())
                                repetition = null
                            }
                        }
                    }
                    messages += followUps
                    continuation = nextContinuation ?: continuation
                }
                else -> error("Only terminal stream events reach the coordinator")
            }
        }
        change(AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Reasoning, null))
    }

    private fun observedAction(plan: PreparedCall, result: ModelResult): ObservedAction? {
        val preparation = plan.preparation as? ToolPreparation.Valid ?: return null
        val request = preparation.request
        val stableIntent = preparation.repeatIntent
        val observation = result.observationFingerprint?.takeIf(String::isNotBlank)
            ?: result.facts.takeIf { stableIntent == null && it.isNotBlank() }?.let { sha256Hex(it.encodeToByteArray()) }
            ?: return null
        val intent = CallIntent(plan.tool.key, stableIntent ?: request.argsDigest,
            request.targetFingerprint.takeIf { stableIntent == null })
        return ObservedAction(intent, observation)
    }

    private suspend fun prepare(prompt: TurnPrompt<S>): LlmRequest? {
        val prepared = atRunBoundary(RunDiagnostic.RequestEncoding) { driver.prepare(prompt, null) }
        return when (prepared) {
            is ModelPreparation.Ready -> prepared.request
            is ModelPreparation.Pause -> pauseForPreparation(prepared.reason)
            is ModelPreparation.Ask -> {
                val request = prepared.challenge.request
                val subject = request.subject as? PermissionSubject.Egress
                if (request.scope != scope || request.epoch != epoch || request.gate != PermissionGate.ModelEgress || subject == null) {
                    change(AgentTurnState.Failed(RunFailure.Protocol, "[MODEL-GRANT]"))
                    return null
                }
                when (awaitApproval(prepared.challenge)) {
                    ApprovalAnswer.Expired -> pauseForPreparation(PauseReason.ApprovalExpired)
                    ApprovalAnswer.Rejected -> pauseForPreparation(PauseReason.MissingGrant)
                    ApprovalAnswer.Approved -> {
                        change(AgentTurnState.Reasoning(prompt.attempt, prompt.effort))
                        val ready = when (val authorized = atRunBoundary(RunDiagnostic.RequestEncoding) {
                            driver.prepare(prompt, prepared.challenge.id)
                        }) {
                            is ModelPreparation.Ready -> authorized.request
                            is ModelPreparation.Pause -> return pauseForPreparation(authorized.reason)
                            is ModelPreparation.Ask -> return pauseForPreparation(PauseReason.MissingGrant)
                        }
                        val egress = ready.egress
                        if (modelEgressPermission(scope, ready.profile, egress.requestId, egress.sourceRefs,
                                egress.bodyDigest, epoch) != request) {
                            return pauseForPreparation(PauseReason.MissingGrant)
                        }
                        ready
                    }
                }
            }
        }
    }

    private suspend fun pauseForPreparation(reason: PauseReason): LlmRequest? {
        change(AgentTurnState.Paused(reason, ResumeStage.Reasoning, null))
        return null
    }

    private sealed interface StreamReceive {
        data class Frame(val value: kotlinx.coroutines.channels.ChannelResult<LlmStreamEvent>) : StreamReceive
        data object Flushed : StreamReceive
    }

    private suspend fun read(request: LlmRequest): ModelRead {
        checkRunning()
        val text = StringBuilder()
        var sawSummary = false
        var terminal: LlmStreamEvent? = null
        val pending = StringBuilder()
        suspend fun flushText() {
            if (pending.isEmpty()) return
            val delta = pending.toString()
            pending.clear()
            publish(listOf(AgentEvent.AssistantText(delta)))
        }
        val multiplier = if (request.requested.tier == EffortTier.Ultra) 3 else 1
        val completion = try {
            coroutineScope {
                val events = provider.stream(request).produceIn(this)
                var flushTimer: kotlinx.coroutines.Deferred<Unit>? = null
                var displayTimer: kotlinx.coroutines.Deferred<Unit>? = null
                var timeout = firstByteTimeoutMs * multiplier
                try {
                    while (true) {
                        val received = withTimeoutOrNull(timeout) {
                            select<kotlinx.coroutines.channels.ChannelResult<LlmStreamEvent>?> {
                                displayTimer?.onAwait {
                                    liveText.value = answer.toString()
                                    displayTimer = null
                                    null
                                }
                                flushTimer?.onAwait {
                                    flushText()
                                    flushTimer = null
                                    null
                                }
                                events.onReceiveCatching { it }
                            }?.let { StreamReceive.Frame(it) } ?: StreamReceive.Flushed
                        } ?: return@coroutineScope LlmStreamEvent.Failed(StreamFailure.Network)
                        if (received is StreamReceive.Flushed) continue
                        val frame = (received as StreamReceive.Frame).value
                        frame.exceptionOrNull()?.let { throw it }
                        val event = frame.getOrNull() ?: break
                        timeout = idleReadTimeoutMs * multiplier
                        if (terminal != null) throw InvalidStream(StreamFailure.Malformed)
                        when (event) {
                            is LlmStreamEvent.TextDelta -> {
                                if (event.text.length > MAX_ANSWER_CHARS - text.length) throw InvalidStream(StreamFailure.Truncated)
                                val first = text.isEmpty()
                                text.append(event.text)
                                answer.append(event.text)
                                if (first && event.text.isNotEmpty()) liveText.value = answer.toString()
                                else if (displayTimer == null && event.text.isNotEmpty()) displayTimer = async { delay(40) }
                                pending.append(event.text)
                                if (flushTimer == null && pending.isNotEmpty()) flushTimer = async { delay(500) }
                            }
                            else -> {
                                flushTimer?.cancel()
                                flushTimer = null
                                flushText()
                                when (event) {
                                    is LlmStreamEvent.PublicSummary -> {
                                        sawSummary = true
                                        publish(listOf(AgentEvent.PublicSummary(event.text)))
                                    }
                                    is LlmStreamEvent.Completed, is LlmStreamEvent.Failed -> terminal = event
                                    else -> Unit
                                }
                            }
                        }
                    }
                    terminal ?: LlmStreamEvent.Failed(StreamFailure.Truncated)
                } finally {
                    flushTimer?.cancel()
                    displayTimer?.cancel()
                    events.cancel()
                    liveText.value = answer.toString()
                    flushText()
                }
            }
        } catch (invalid: InvalidStream) {
            LlmStreamEvent.Failed(invalid.reason)
        } catch (_: IOException) {
            throw RunBoundaryFailure(RunDiagnostic.StreamNetwork)
        }
        return ModelRead(text.toString(), sawSummary || text.isNotEmpty(), completion)
    }

    /** Only the owner coroutine commits journal entries. Child jobs return receipts in plan order. */
    private suspend fun runIndependentReads(group: List<PreparedCall>): Map<String, SkillResult>? {
        val completed = java.util.concurrent.ConcurrentHashMap<String, Pair<SkillResult, Long>>()
        try {
            return runIndependentReads(group, completed)
        } catch (cancelled: CancellationException) {
            // All children have joined. Recover ready receipts before recording interrupted dispatches.
            withContext(NonCancellable) {
                for (plan in group) completed.remove(plan.call.callId)?.let { (result, elapsed) ->
                    recordResult(plan.call.callId, plan.tool.key.skillId, result, elapsed, (plan.preparation as ToolPreparation.Valid).untrustedResult, deferPause = true)
                }
            }
            throw cancelled
        }
    }

    private suspend fun runIndependentReads(
        group: List<PreparedCall>, completed: MutableMap<String, Pair<SkillResult, Long>>,
    ): Map<String, SkillResult>? = coroutineScope {
        val allowed = group.map { plan ->
            val p = plan.preparation as ToolPreparation.Valid
            val subject = p.request.subject as? PermissionSubject.Tool
            if (p.request.scope != scope || p.request.epoch != epoch || p.request.gate != PermissionGate.Tool ||
                subject?.callId != plan.call.callId || subject.key != plan.tool.key || p.request.argsDigest != plan.argsDigest)
                return@coroutineScope null
            (permissions.evaluate(p.request) as? PermissionDecision.Allow)?.grant ?: return@coroutineScope null
        }
        val jobs = group.mapIndexed { i, plan ->
            val p = plan.preparation as ToolPreparation.Valid
            val callId = plan.call.callId
            change(AgentTurnState.Tooling(callId, plan.tool.key))
            change(AgentTurnState.Executing(ExecutionStep.Tool(callId)))
            async {
                val start = monotonicMs()
                val result = invokePrepared(plan, p, allowed[i])
                completed[callId] = result to (monotonicMs() - start).coerceAtLeast(0L)
            }
        }
        val results = linkedMapOf<String, SkillResult>()
        var pause: SkillResult.Failure? = null
        for ((i, job) in jobs.withIndex()) {
            val plan = group[i]
            job.await()
            val (result, elapsed) = completed.getValue(plan.call.callId)
            withContext(NonCancellable) {
                recordResult(plan.call.callId, plan.tool.key.skillId, result, elapsed, (plan.preparation as ToolPreparation.Valid).untrustedResult, deferPause = true)
                completed.remove(plan.call.callId)
            }
            results[plan.call.callId] = result
            if (result is SkillResult.Failure && result.effectState in setOf(ToolEffectState.Dispatched, ToolEffectState.EffectUnknown))
                pause = result
        }
        if (pause != null) {
            change(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, pause.receiptRef))
            emptyMap()
        } else results
    }

    private suspend fun execute(prepared: PreparedCall): SkillResult? {
        val (call, tool, digest, preparation) = prepared
        val skillId = tool.key.skillId
        if (preparation is ToolPreparation.Invalid) {
            publish(listOf(AgentEvent.ToolFailed(call.callId, preparation.failure, skillId)))
            return preparation.failure
        }
        preparation as ToolPreparation.Valid
        val request = preparation.request
        val subject = request.subject as? PermissionSubject.Tool
        if (request.scope != scope || request.epoch != epoch || request.gate != PermissionGate.Tool ||
            subject == null || subject.callId != call.callId || subject.key != tool.key || request.argsDigest != digest) {
            return toolDenied(call.callId, skillId, preparation.required)
        }

        change(AgentTurnState.Tooling(call.callId, tool.key))
        var approvalId: String? = null
        when (val initial = permissions.evaluate(request)) {
            is PermissionDecision.Deny -> return toolDenied(call.callId, skillId, preparation.required)
            is PermissionDecision.Allow -> Unit
            is PermissionDecision.Ask -> {
                if (initial.challenge.request != request) return toolDenied(call.callId, skillId, preparation.required)
                when (awaitApproval(initial.challenge)) {
                    ApprovalAnswer.Expired -> {
                        change(AgentTurnState.Paused(PauseReason.ApprovalExpired, ResumeStage.Tooling, null))
                        return null
                    }
                    ApprovalAnswer.Rejected -> return toolDenied(call.callId, skillId, preparation.required)
                    ApprovalAnswer.Approved -> approvalId = initial.challenge.id
                }
                change(AgentTurnState.Tooling(call.callId, tool.key))
                if (permissions.evaluate(request, approvalId) !is PermissionDecision.Allow) {
                    return toolDenied(call.callId, skillId, preparation.required)
                }
            }
        }
        change(AgentTurnState.Executing(ExecutionStep.Tool(call.callId)))
        val boundary = permissions.evaluate(request, approvalId) as? PermissionDecision.Allow
            ?: return toolDenied(call.callId, skillId, preparation.required)
        checkRunning()
        val startedAt = monotonicMs()
        val grant = boundary.grant
        val safeResult = invokePrepared(prepared, preparation, grant)
        val paused = atRunBoundary(RunDiagnostic.ToolResult) {
            val elapsed = (monotonicMs() - startedAt).coerceAtLeast(0)
            withContext(NonCancellable) { recordResult(call.callId, skillId, safeResult, elapsed, preparation.untrustedResult) }
        }
        if (paused) return null
        checkRunning()
        if (safeResult is SkillResult.Failure && preparation.required) {
            change(AgentTurnState.Failed(RunFailure.Tool, "[TOOL-REQUIRED]"))
            return null
        }
        return safeResult
    }

    private suspend fun invokePrepared(plan: PreparedCall, preparation: ToolPreparation.Valid, grant: ExecutionGrantRef): SkillResult {
        val result = try {
            checkRunning()
            val timeout = preparation.timeoutMs
            val target = preparation.readResource ?: preparation.request.targetFingerprint
            toolResourceLocks[Math.floorMod(target.hashCode(), toolResourceLocks.size)].withLock {
                checkRunning()
                if (!beginDispatch(plan.call.callId, preparation.request, grant)) {
                    return@withLock SkillResult.Failure(SkillFailureCode.Denied, "[TOOL-GRANT]",
                        ToolEffectState.NotDispatched, modelSafe = true)
                }
                if (timeout == null) preparation.execute(grant) else {
                    withTimeoutOrNull(timeout) { preparation.execute(grant) } ?: unknownEffect("[TOOL-TIMEOUT]")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            unknownEffect("[TOOL-EXEC]")
        }
        return if (result is SkillResult.Success && result.cards.any { card ->
                card.turnId != scope.turn.turnId || card.runId != scope.turn.runId ||
                    card.callId != plan.call.callId || card.skillId != plan.tool.key.skillId
            }) unknownEffect() else result
    }

    private fun beginDispatch(callId: String, request: PermissionRequest, grant: ExecutionGrantRef): Boolean = synchronized(gate) {
        if (closed || interruption != null || request.epoch != epoch || grant.callId != callId || grant.epoch != epoch ||
            callId in dispatchedCalls || !permissions.consumeTool(request, grant)) return false
        dispatchedCalls.add(callId)
        inFlightCalls.add(callId)
        true
    }

    private suspend fun toolDenied(callId: String, skillId: String, required: Boolean): SkillResult.Failure? {
        val failure = SkillResult.Failure(SkillFailureCode.Denied, "[TOOL-PERMISSION]", ToolEffectState.NotDispatched,
            modelSafe = true)
        publish(listOf(AgentEvent.ToolFailed(callId, failure, skillId)))
        if (!required) return failure
        change(AgentTurnState.Failed(RunFailure.Tool, "[TOOL-REQUIRED-DENIED]"))
        return null
    }

    private suspend fun recordResult(callId: String, skillId: String, result: SkillResult, elapsedMs: Long, untrustedResult: Boolean?, deferPause: Boolean = false): Boolean {
        val paused = (result as? SkillResult.Failure)?.takeIf {
            it.effectState == ToolEffectState.EffectUnknown || it.effectState == ToolEffectState.Dispatched
        }?.let { AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, it.receiptRef) }
        val events = buildList {
            val summary = (result as? SkillResult.Success)?.modelResult?.historySummary?.let(::boundedOutcomeText)
            add(AgentEvent.ToolTiming(callId, elapsedMs, summary, untrustedResult))
            when (result) {
                is SkillResult.Success -> {
                    verifiedCount++
                    receipts.add(result.receiptRef)
                    add(AgentEvent.EffectRecorded(callId, result.receiptRef))
                    result.cards.forEach { add(AgentEvent.CardUpsert(it)) }
                }
                is SkillResult.Failure -> {
                    result.receiptRef?.let {
                        receipts.add(it)
                        add(AgentEvent.EffectRecorded(callId, it))
                    }
                    add(AgentEvent.ToolFailed(callId, result, skillId))
                }
            }
            if (paused != null && !deferPause) add(AgentEvent.StateChanged(paused))
        }
        publish(events, paused?.takeUnless { deferPause } ?: status.value.state)
        synchronized(gate) { inFlightCalls.remove(callId) }
        return paused != null
    }

    private suspend fun deliver() {
        checkRunning()
        val operations = atRunBoundary(RunDiagnostic.Delivery) { driver.deliveryOperationIds(scope).toList() }
        change(AgentTurnState.Executing(ExecutionStep.Delivery(operations)))
        checkRunning()
        synchronized(gate) {
            if (interruption != null || closed) throw CancellationException()
            inFlightDelivery = operations.isNotEmpty()
        }
        val delivery = try {
            driver.deliver(scope, operations, epoch)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (inFlightDelivery) TurnDelivery.Paused(PauseReason.EffectUnknown)
            else TurnDelivery.Failed(RunDiagnostic.Delivery.message)
        }
        withContext(NonCancellable) {
            when (delivery) {
                is TurnDelivery.Verified -> {
                    receipts.addAll(delivery.receiptRefs)
                    change(AgentTurnState.Delivered(delivery.outcome, receipts.toList()))
                }
                is TurnDelivery.Paused -> change(AgentTurnState.Paused(delivery.reason, ResumeStage.Executing, delivery.checkpointRef))
                is TurnDelivery.Failed -> change(AgentTurnState.Failed(RunFailure.Verification, delivery.safeMessage))
            }
            inFlightDelivery = false
        }
    }

    private suspend fun awaitApproval(challenge: ApprovalChallenge): ApprovalAnswer {
        val pending = PendingApproval(challenge, CompletableDeferred())
        synchronized(gate) {
            if (interruption != null || challenge.request.epoch != epoch) throw CancellationException()
            pendingApproval = pending
        }
        try {
            change(AgentTurnState.AwaitingApproval(challenge))
            val remaining = (challenge.expiresAtUtcMs - wallClock()).coerceIn(0, MAX_APPROVAL_MS)
            val answer = withTimeoutOrNull(remaining) { pending.answer.await() }
            if (answer == null) {
                permissions.denyFromTrustedUi(challenge.id, scope, epoch)
                return ApprovalAnswer.Expired
            }
            publish(listOf(AgentEvent.ApprovalResolved(challenge.id, answer)))
            return if (answer) ApprovalAnswer.Approved else ApprovalAnswer.Rejected
        } finally {
            synchronized(gate) { pendingApproval = null }
        }
    }

    private suspend fun change(state: AgentTurnState) = publish(listOf(AgentEvent.StateChanged(state)), state)

    private suspend fun publish(events: List<AgentEvent>, state: AgentTurnState = status.value.state) =
        withContext(NonCancellable) {
            atRunBoundary(RunDiagnostic.LedgerWrite) {
                // Cancellation must preserve the watermark of an already committed transaction.
                val current = status.value
                val checkpoint = RunCheckpoint(scope, state, (state as? AgentTurnState.Paused)?.checkpointRef)
                val finalEvents = if (state is AgentTurnState.Paused || state is AgentTurnState.Cancelled ||
                    state is AgentTurnState.Failed || state is AgentTurnState.Delivered) synchronized(gate) {
                    acceptingSteering = false
                    val remaining = steering.map { AgentEvent.UserSteering(it, answer.length) }
                    steering.clear()
                    remaining + events
                } else events
                val update = JournalUpdate(scope, current.lastSeq, finalEvents.map { ScopedEvent(scope, it) }, checkpoint)
                val result = try { journal.append(update) } catch (_: CancellationException) {
                    // Only the journal can cancel inside this block. Its write outcome is unknown.
                    throw RunBoundaryFailure(RunDiagnostic.LedgerWrite)
                }
                when (result) {
                    is AppendResult.Stored -> {
                        check(result.lastSeq == current.lastSeq + finalEvents.size)
                        mutableStatus.value = RunStatus(state, result.lastSeq, verifiedCount = verifiedCount,
                            totalCount = knownToolCount.takeIf { it > 0 })
                    }
                    is AppendResult.Stale -> throw SupersededWriter()
                }
            }
        }

    private suspend fun finishCancellation() {
        try {
            val state = status.value.state
            if (state is AgentTurnState.Delivered || state is AgentTurnState.Cancelled || state is AgentTurnState.Failed ||
                state is AgentTurnState.Paused) return
            if (inFlightDelivery) {
                change(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null))
                return
            }
            val request = synchronized(gate) { interruption }
            val interrupted = synchronized(gate) { inFlightCalls.map { AgentEvent.ToolFailed(it, unknownEffect()) } }
            when {
                request is Interruption.Stop -> {
                    val cancelled = AgentTurnState.Cancelled(request.reason, receipts.toList())
                    publish(interrupted + AgentEvent.StateChanged(cancelled), cancelled)
                }
                interrupted.isNotEmpty() -> {
                    val paused = AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null)
                    publish(interrupted + AgentEvent.StateChanged(paused), paused)
                }
                else -> change(AgentTurnState.Paused(PauseReason.BackgroundRestricted, resumeStage(state), null))
            }
        } catch (_: SupersededWriter) {
            // This process no longer owns the journal watermark.
        }
    }

    private suspend fun checkRunning() {
        currentCoroutineContext().ensureActive()
        synchronized(gate) {
            if (interruption != null || closed) throw CancellationException()
        }
    }

    private fun resumeStage(state: AgentTurnState): ResumeStage = when (state) {
        AgentTurnState.Input -> ResumeStage.Input
        is AgentTurnState.Executing -> ResumeStage.Executing
        is AgentTurnState.Tooling -> ResumeStage.Tooling
        is AgentTurnState.AwaitingApproval -> if (state.challenge.request.gate == PermissionGate.Tool) ResumeStage.Tooling
            else ResumeStage.Reasoning
        else -> ResumeStage.Reasoning
    }

    private fun unknownEffect(message: String = "[TOOL-RECEIPT]") = SkillResult.Failure(
        SkillFailureCode.EffectUnknown, message, ToolEffectState.EffectUnknown,
    )

    private data class PendingApproval(val challenge: ApprovalChallenge, val answer: CompletableDeferred<Boolean>)
    private sealed interface Interruption {
        data class Stop(val reason: CancelReason) : Interruption
        data object Background : Interruption
    }
    private enum class ApprovalAnswer { Expired, Rejected, Approved }
    private data class PreparedCall(
        val call: ProviderCall, val tool: ProviderTool, val argsDigest: String?, val preparation: ToolPreparation,
    )
    private data class CallIntent(val key: SkillKey, val arguments: String, val targetFingerprint: String?)
    private data class ObservedAction(val intent: CallIntent, val observation: String)
    private data class Repetition(val action: ObservedAction, val count: Int)
    private data class ModelRead(val text: String, val visibleOutput: Boolean, val terminal: LlmStreamEvent)
    private class InvalidStream(val reason: StreamFailure) : RuntimeException()
    private companion object {
        const val MAX_REQUESTS = 30
        const val MAX_RETRIES = 2
        const val MAX_RETRY_WAIT_MS = 10_000L
        const val MAX_APPROVAL_MS = 120_000L
        const val MAX_CALL_ID = 256
        const val MAX_ANSWER_CHARS = 1_048_576
        val PROTOCOL_FAILURES = setOf(StreamFailure.Malformed, StreamFailure.Truncated, StreamFailure.Filtered, StreamFailure.RequestEncoding)
    }
}
