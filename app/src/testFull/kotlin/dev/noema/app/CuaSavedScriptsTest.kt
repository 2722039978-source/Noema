package dev.noema.app

import dev.noema.cua.CuaOperation
import dev.noema.cua.CuaReplayableScript
import dev.noema.cua.CuaScriptRunner
import dev.noema.cua.CuaStepKey
import dev.noema.cua.CuaStepRequest
import dev.noema.cua.CuaStepResult
import dev.noema.cua.CuaToolReceipt
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CuaSavedScriptsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun persistedValidatedStepsReopenAndReplayFromOnlyLocalPorts() = runBlocking {
        val folder = temp.newFolder("cua-scripts")
        val args = json("""{"steps":[{"action":"tap","selector":{"text":"1"}},{"action":"tap","x":100,"y":200}]}""")
        val script = requireNotNull(CuaScriptJson.decode(args))
        val saved = requireNotNull(CuaScriptStore(folder).save(CuaReplayableScript("fixture.calculator", signer, script)))
        val reopened = CuaScriptStore(folder)
        assertEquals(listOf(saved.id), reopened.list().map { it.id })
        val replay = requireNotNull(reopened.load(saved.id))
        assertEquals("fixture.calculator", replay.draft.targetPackage)
        assertEquals(signer, replay.draft.signerSetSha256)
        assertEquals(args, CuaScriptJson.encode(replay.draft.script))
        assertTrue(folder.listFiles().orEmpty().all { it.extension == "json" })
        val owner = SessionScope.Persistent(TurnRef("local", "turn", "run"))
        val request = CuaStepRequest(null, CuaStepKey("session", "run", "call", "step", "a".repeat(64)),
            CuaOperation.Observe, owner, 1, modelBinding = "user-started-local-cua-replay") { true }
        val dispatch = mutableListOf<CuaOperation>()
        val receipt = CuaScriptRunner().run(replay.draft.script, request) { step ->
            dispatch += step.operation
            CuaToolReceipt(CuaStepResult(null, step.step, CuaActionClass.Select, "公开目标", CuaRisk.Low,
                DecisionKind.Allow, if (step.captureImage) CuaEffectState.Verified else CuaEffectState.Dispatched, 0), null)
        }
        assertTrue(receipt.completed)
        assertEquals(2, dispatch.count { it is CuaOperation.Tap })
        assertEquals(CuaOperation.Observe, dispatch.last())
    }

    @Test fun rejectsMixedTargetsOutOfRangeAndUnboundSavedNodeIds() {
        val store = CuaScriptStore(temp.newFolder("private"))
        for (step in listOf(
            """{"action":"tap","selector":{"text":"1"},"nodeId":"n2"}""",
            """{"action":"tap","x":1001,"y":200}""",
            """{"action":"tap","x":200}""",
            """{"action":"home","nodeId":"n2"}""",
            """{"action":"wait_for","selector":{}}""",
            """{"action":"swipe","direction":"up","startX":30,"startY":40,"endX":30,"endY":90}""",
        )) assertNull(CuaScriptJson.decode(json("""{"steps":[$step]}""")))
        val tooLong = List(31) { """{"action":"back"}""" }.joinToString(",")
        assertNull(CuaScriptJson.decode(json("""{"steps":[$tooLong]}""")))
        val node = requireNotNull(CuaScriptJson.decode(json("""{"steps":[{"action":"tap","nodeId":"n2"}]}""")))
        assertNull(store.save(CuaReplayableScript("fixture.calculator", signer, node)))
        assertNull(store.load("../fixture"))
    }

    @Test fun namesRoundTripAndVersionOneScriptsKeepTheirPackageLabel() {
        val folder = temp.newFolder("named")
        val store = CuaScriptStore(folder)
        val script = requireNotNull(CuaScriptJson.decode(json("""{"steps":[{"action":"back"}]}""")))
        val draft = CuaReplayableScript("fixture.calculator", signer, script)
        assertNull(store.save(draft, "  ", ""))
        assertNull(store.save(draft, "A".repeat(81), ""))
        val saved = requireNotNull(store.save(draft, "Quarter total", "Local calculation"))
        assertEquals("Quarter total", store.load(saved.id)?.name)
        assertEquals("Local calculation", store.load(saved.id)?.description)
        val file = folder.resolve("${saved.id}.json")
        val legacy = json(file.readText()) - "name" - "description" + ("version" to JsonPrimitive(1))
        file.writeText(JsonObject(legacy).toString())
        assertEquals("fixture.calculator", store.load(saved.id)?.name)
    }

    @Test fun refusesSavedJsonWithMissingOrMalformedSignerBinding() {
        val folder = temp.newFolder("untrusted")
        val store = CuaScriptStore(folder)
        val command = requireNotNull(CuaScriptJson.decode(json("""{"steps":[{"action":"back"}]}""")))
        val draft = CuaReplayableScript("fixture.calculator", signer, command)
        val saved = requireNotNull(store.save(draft))
        val file = folder.resolve("${saved.id}.json")
        val body = json(file.readText()) - "signerSetSha256"
        file.writeText(JsonObject(body).toString())
        assertNull(store.load(saved.id))
        file.writeText(JsonObject(body + ("signerSetSha256" to JsonPrimitive("a".repeat(63)))).toString())
        assertNull(store.load(saved.id))
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private companion object {
        val signer = "a".repeat(64)
    }
}
