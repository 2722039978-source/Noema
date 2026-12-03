/*
 * Copyright (c) 2022 mobile.dev inc.
 * Licensed under the Apache License, Version 2.0.
 *
 * Adapted from Maestro Orchestra.kt's executeCommands and assertConditionCommand.
 * No mutating step is retried after dispatch.
 */
package dev.noema.cua

import dev.noema.skills.CuaEffectState
import kotlinx.coroutines.delay
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class CuaScriptStop {
    Stopped, Blocked, TargetNotVisible, TargetMissing, TimedOut, HandedToUser, EffectUnknown,
}

data class CuaScriptStepSummary(
    val index: Int, val action: String, val result: CuaStepResult?, val elapsedMs: Long,
)

data class CuaScriptReceipt(
    val totalSteps: Int, val steps: List<CuaScriptStepSummary>, val stop: CuaScriptStop?,
    val terminal: CuaToolReceipt?, val replayable: CuaReplayableScript? = null, val elapsedMs: Long = 0L,
) {
    val completed: Boolean get() = stop == null && steps.size == totalSteps
}

/** The runner supplies ordering and timing. The receiving step port owns every proof and dispatch. */
class CuaScriptRunner(
    private val now: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun run(
        script: CuaScript, base: CuaStepRequest, perform: suspend (CuaStepRequest) -> CuaToolReceipt,
    ): CuaScriptReceipt {
        val steps = mutableListOf<CuaScriptStepSummary>()
        val began = now()
        val deadline = began + MAX_SCRIPT_MS
        var latest: CuaToolReceipt? = null
        var stop: CuaScriptStop? = null
        var scriptIndex: Int? = null

        suspend fun send(command: CuaScriptCommand?, picture: Boolean = false): CuaToolReceipt {
            val step = base.step.copy(stepId = UUID.randomUUID().toString())
            val request = base.copy(step = step, scriptIndex = scriptIndex, operation = command?.operation() ?: CuaOperation.Observe,
                condition = (command as? AssertConditionCommand)?.target, captureImage = base.captureImage && picture)
            return perform(request)
        }

        for ((index, command) in script.steps.withIndex()) {
            scriptIndex = index
            val started = now()
            if (!base.callerActive()) {
                stop = CuaScriptStop.Stopped
                break
            }
            if (started >= deadline) {
                stop = CuaScriptStop.TimedOut
                break
            }
            val waited = when (command) {
                is AssertConditionCommand -> CuaViewFinder.waitFor(minOf(command.timeoutMs, deadline - started), now, pause) {
                    if (!base.callerActive()) return@waitFor WaitOutcome(null, CuaScriptStop.Stopped)
                    val current = send(command)
                    latest = current
                    val reason = current.stop()
                    if (reason != null || current.conditionMatched == true) WaitOutcome(current, reason) else null
                } ?: WaitOutcome(null, if (now() >= deadline) CuaScriptStop.TimedOut else CuaScriptStop.TargetMissing)
                is WaitCommand -> {
                    val end = minOf(started + command.durationMs, deadline)
                    CuaViewFinder.waitFor(end - started, now, pause) {
                        if (!base.callerActive()) return@waitFor WaitOutcome(null, CuaScriptStop.Stopped)
                        val current = send(command)
                        latest = current
                        val reason = current.stop()
                        when {
                            reason != null -> WaitOutcome(current, reason)
                            now() >= deadline -> WaitOutcome(current, CuaScriptStop.TimedOut)
                            now() >= end -> WaitOutcome(current, null)
                            else -> null
                        }
                    } ?: WaitOutcome(latest, if (now() >= deadline) CuaScriptStop.TimedOut else null)
                }
                else -> {
                    var current = send(command)
                    var remaining = script.retries[index] ?: 0
                    while (remaining > 0 && current.result.effectState == CuaEffectState.NotDispatched &&
                        current.result.reason == CuaBlockReason.SelectorNotFound && now() + 150 < deadline && base.callerActive()) {
                        pause(150)
                        if (!base.callerActive() || now() >= deadline) break
                        remaining--
                        current = send(command)
                    }
                    val leftIntentionally = index == script.steps.lastIndex && command is SystemActionCommand &&
                        current.result.effectState == CuaEffectState.Dispatched &&
                        current.result.reason == CuaBlockReason.TargetNotVisible
                    WaitOutcome(current, if (leftIntentionally) null else current.stop())
                }
            }
            latest = waited.receipt ?: latest
            steps.add(CuaScriptStepSummary(index + 1, command.action, waited.receipt?.result, now() - started))
            stop = waited.stop
            if (stop != null) break
        }

        if (stop == null && !base.callerActive()) stop = CuaScriptStop.Stopped
        if (stop == null && now() >= deadline) stop = CuaScriptStop.TimedOut
        if (base.callerActive() && stop !in terminalStops && latest?.result?.reason != CuaBlockReason.TargetNotVisible) {
            scriptIndex = null
            val terminal = send(null, picture = true)
            latest = terminal
            val terminalStop = terminal.stop()
            if (terminalStop == CuaScriptStop.HandedToUser || stop == null) stop = terminalStop
            if (stop != CuaScriptStop.HandedToUser && !base.callerActive()) {
                stop = CuaScriptStop.Stopped
                latest = terminal.copy(screenshotJpeg = null)
            }
        }
        return CuaScriptReceipt(script.steps.size, steps.toList(), stop, latest, elapsedMs = now() - began)
    }

    private data class WaitOutcome(val receipt: CuaToolReceipt?, val stop: CuaScriptStop?)

    private fun CuaToolReceipt.stop(): CuaScriptStop? = when {
        result.effectState == CuaEffectState.HandedToUser || result.reason == CuaBlockReason.NeedsManual ->
            CuaScriptStop.HandedToUser
        result.effectState == CuaEffectState.EffectUnknown -> CuaScriptStop.EffectUnknown
        result.reason == CuaBlockReason.TargetNotVisible -> CuaScriptStop.TargetNotVisible
        result.reason == CuaBlockReason.SelectorNotFound -> CuaScriptStop.TargetMissing
        result.effectState == CuaEffectState.NotDispatched || result.reason != null -> CuaScriptStop.Blocked
        else -> null
    }

    private companion object {
        const val MAX_SCRIPT_MS = 60_000L
        val terminalStops = setOf(CuaScriptStop.Stopped, CuaScriptStop.HandedToUser, CuaScriptStop.EffectUnknown,
            CuaScriptStop.TargetNotVisible)
    }
}
