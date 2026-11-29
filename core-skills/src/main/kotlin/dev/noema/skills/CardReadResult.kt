package dev.noema.skills

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** Supplied by the owning Journal row, never extracted from the untrusted payload. */
data class CardIdentity(val cardId: String, val turnId: String, val runId: String, val callId: String)
enum class CardReadError { UnsupportedMajor, UnknownKind, InvalidCard }

sealed interface CardReadResult {
    data class Available(val card: CardEnvelope) : CardReadResult
    data class Unavailable(val error: CardReadError, val audit: DeepLinkTarget.TurnAudit) : CardReadResult

    companion object {
        private val wire = Json { ignoreUnknownKeys = true }

        /** Per-card wire validation. One unreadable row must not interrupt the chat's other cards. */
        fun fromWire(row: JsonObject, owner: CardIdentity): CardReadResult {
            val audit = DeepLinkTarget.TurnAudit(owner.turnId, owner.callId)
            val major = (row["major"] as? JsonPrimitive)?.intOrNull
                ?: return Unavailable(CardReadError.InvalidCard, audit)
            if (major != 1) return Unavailable(CardReadError.UnsupportedMajor, audit)
            val kind = (row["kind"] as? JsonPrimitive)?.contentOrNull
            if (PayloadKind.entries.none { it.name == kind }) return Unavailable(CardReadError.UnknownKind, audit)
            val card = try {
                wire.decodeFromJsonElement(CardEnvelope.serializer(), row)
            } catch (_: IllegalArgumentException) {
                return Unavailable(CardReadError.InvalidCard, audit)
            }
            return if (CardIdentity(card.cardId, card.turnId, card.runId, card.callId) == owner) Available(card)
                else Unavailable(CardReadError.InvalidCard, audit)
        }
    }
}
