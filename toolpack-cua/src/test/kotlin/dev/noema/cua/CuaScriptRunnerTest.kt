package dev.noema.cua

import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CuaScriptRunnerTest {
    @Test fun twelveKeysUseOnlyOneTerminalImage() = runBlocking {
        val steps = (1..12).map { TapOnElementCommand(CuaScriptTarget.Element(ElementSelector(text = (it % 10).toString()))) }
        val performed = mutableListOf<CuaStepRequest>()
        val result = runner().run(CuaScript(steps), request()) { current ->
            performed += current
            receipt(current)
        }
        assertEquals(12, result.steps.size)
        assertEquals(12, performed.count { it.operation is CuaOperation.Tap })
        assertEquals(1, performed.count { it.captureImage })
        assertTrue(performed.last().captureImage && performed.last().operation == CuaOperation.Observe)
        assertTrue(result.completed)
        assertEquals(listOf<Byte>(42), result.terminal?.screenshotJpeg?.toList())
    }

    @Test fun aVerifiedSelectorIsSavedForEachStepEvenWhenRefsHaveTheSameNumber() {
        val node = CuaScriptTarget.Node("n1")
        val script = CuaScript(listOf(TapOnElementCommand(node), TapOnElementCommand(node)))
        val replay = requireNotNull(script.withReplayTargets { index, _ -> ElementSelector(text = listOf("Open", "Details")[index]) })
        assertEquals(listOf("Open", "Details"), replay.steps.map { (it.target as CuaScriptTarget.Element).selector.text })
        assertNull(script.withReplayTargets { index, _ -> ElementSelector(text = "Open").takeIf { index == 0 } })
    }

    @Test fun macroParametersAreLimitedToTheInputValueAndCannotTargetAnotherNode() {
        val target = CuaScriptTarget.Element(ElementSelector(id = "fixture:id/search"))
        val script = CuaScript(listOf(InputTextCommand(target, "original"), TapOnElementCommand(target)))
        assertNull(script.parameterizeInputs(mapOf(1 to "button")))
        val template = requireNotNull(script.parameterizeInputs(mapOf(0 to "query")))
        assertEquals(setOf("query"), template.parameterNames)
        assertNull(template.bindInputs(mapOf("query" to "password = example123")))
        assertNull(template.bindInputs(mapOf("query" to "{{other}}")))
        assertNull(template.bindInputs(emptyMap()))
        val field = requireNotNull(template.bindInputs(mapOf("query" to "flowers"))).steps[0] as InputTextCommand
        assertEquals("flowers", field.text)
        assertEquals(target, field.target)
    }

    @Test fun retryOnlyWhenTheSelectorWasAbsentAndNothingWasDispatched() = runBlocking {
        val target = CuaScriptTarget.Element(ElementSelector(text = "Open"))
        val script = CuaScript(listOf(TapOnElementCommand(target)), mapOf(0 to 2))
        for (effect in listOf(CuaEffectState.NotDispatched, CuaEffectState.EffectUnknown, CuaEffectState.HandedToUser)) {
            var attempts = 0
            runner().run(script, request()) { step ->
                val initial = receipt(step)
                if (step.operation !is CuaOperation.Tap || ++attempts > 1) initial
                else initial.copy(result = initial.result.copy(effectState = effect, reason = CuaBlockReason.SelectorNotFound))
            }
            assertEquals(if (effect == CuaEffectState.NotDispatched) 2 else 1, attempts)
        }
    }

    @Test fun waitForPollsFreshFieldsAndNeverSearchesRedactedBranches() = runBlocking {
        val selector = ElementSelector(textContains = "结果", contentDesc = "运算结果", id = "result", role = "Text", index = 0)
        val steps = listOf(AssertConditionCommand(CuaScriptTarget.Element(selector), timeoutMs = 480))
        var polls = 0
        val result = runner().run(CuaScript(steps), request()) { current ->
            val nodes = if (++polls == 1) listOf(UiNodeSnapshot.Redacted) else listOf(
                UiNodeSnapshot.Visible(PublicNodeFields("n1", "Text", "显示", text = "计算结果",
                    contentDesc = "运算结果", resourceId = "example.calc:id/result"), emptyList()),
            )
            receipt(current, nodes).copy(conditionMatched = CuaViewFinder(nodes).findFirst(selector) != null)
        }
        assertEquals(3, polls)
        assertTrue(result.completed)
    }

    @Test fun emergencyStopAndPasswordHandoffNeverDispatchRemainder() = runBlocking {
        val steps = List(3) { TapOnElementCommand(CuaScriptTarget.Point(CuaPoint(500, 600))) }
        for (handoff in listOf(true, false)) {
            var active = true
            var calls = 0
            val result = runner().run(CuaScript(steps), request { active }) { current ->
                calls++
                if (!handoff) active = false
                receipt(current, effect = if (handoff) CuaEffectState.HandedToUser else CuaEffectState.Dispatched)
            }
            assertEquals(1, calls)
            assertEquals(if (handoff) CuaScriptStop.HandedToUser else CuaScriptStop.Stopped, result.stop)
            assertNull(result.terminal?.screenshotJpeg)
        }
    }

    @Test fun elapsedWaitEndsSafelyWhenTheClockCrossesBetweenChecks() = runBlocking {
        var time = 0L
        var nearDeadlineSamples = 0
        val runner = CuaScriptRunner(now = {
            if (time == 119L && ++nearDeadlineSamples >= 3) time = 121L
            time
        }, pause = { time += it - 1 })
        val result = runner.run(CuaScript(listOf(WaitCommand(120))), request()) { current -> receipt(current) }
        assertTrue(result.completed)
        assertEquals(121L, result.elapsedMs)
    }

    @Test fun signerSetBindingRejectsAReinstalledPackageWithDifferentSigners() {
        val first = byteArrayOf(1, 2, 3)
        val second = byteArrayOf(4, 5, 6)
        val replacement = byteArrayOf(7, 8, 9)
        val bound = cuaSignerSetSha256(listOf(first, second))
        assertEquals(64, bound.length)
        assertEquals(bound, cuaSignerSetSha256(listOf(second, first)))
        assertNotEquals(bound, cuaSignerSetSha256(listOf(first, replacement)))
        assertNotEquals(bound, cuaSignerSetSha256(listOf(first)))
    }

    private fun runner(): CuaScriptRunner {
        var time = 0L
        return CuaScriptRunner(now = { time }, pause = { time += it })
    }

    private fun request(active: () -> Boolean = { true }) = CuaStepRequest(
        null, CuaStepKey("session", "run", "call", "step", "a".repeat(64)), CuaOperation.Observe,
        SessionScope.Persistent(TurnRef("conversation", "turn", "run")), 1L, callerActive = active,
    )

    private fun receipt(
        request: CuaStepRequest,
        nodes: List<UiNodeSnapshot> = emptyList(),
        effect: CuaEffectState = if (request.operation == CuaOperation.Observe) CuaEffectState.Verified else CuaEffectState.Dispatched,
    ): CuaToolReceipt {
        val tree = UiTreeSnapshot("snapshot", "session", 1, "example.calc", 2, 0, nodes, truncated = false)
        return CuaToolReceipt(CuaStepResult(tree.snapshotId, request.step, CuaActionClass.Observe, "界面",
            CuaRisk.Low, DecisionKind.Allow, effect, 0L), CuaAuditRecord(tree.snapshotId, tree.packageName,
            tree.epoch, 0L, 0, tree), byteArrayOf(42).takeIf { request.captureImage })
    }
}
