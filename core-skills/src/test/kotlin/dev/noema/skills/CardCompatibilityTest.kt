package dev.noema.skills

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class CardCompatibilityTest {
    private val identity = CardIdentity("card", "turn", "run", "call")
    @Test fun incompatibleOrCorruptRowsKeepOnlyTheirTrustedLocalAuditRoute() {
        for (raw in listOf("""{"major":2,"kind":"New"}""", """{"major":1,"kind":"Future"}""",
            """{"major":1,"kind":"CalendarReceipt","turnId":"foreign","payload":{}}""")) {
            val result = CardReadResult.fromWire(Json.parseToJsonElement(raw).jsonObject, identity)
            assertEquals(DeepLinkTarget.TurnAudit("turn", "call"), (result as CardReadResult.Unavailable).audit)
        }
    }

    @Test fun validNewMinorCardSurvivesUnknownFieldsAndMustBelongToItsJournalRow() {
        val payload = SkillUiPayload.CalendarReceipt(CalendarOperation.Query, emptyList(), 0, null,
            CalendarOutcome.Observed, "receipt")
        val card = CardEnvelope(1, 3, payload.kind, "card", 0, "turn", "run", "call", "calendar.read", payload)
        val row = Json.encodeToJsonElement(CardEnvelope.serializer(), card).jsonObject
        val extended = JsonObject(row + ("futureField" to JsonPrimitive(true)))
        assertEquals(CardReadResult.Available(card), CardReadResult.fromWire(extended, identity))
        val foreignOwner = identity.copy(turnId = "other-turn")
        assertEquals(CardReadResult.Unavailable(CardReadError.InvalidCard, DeepLinkTarget.TurnAudit("other-turn", "call")),
            CardReadResult.fromWire(extended, foreignOwner))
    }
}
