package dev.noema.agent

import dev.noema.skills.wire.WireJsonException
import dev.noema.skills.wire.parseWireJsonObject
import kotlinx.serialization.json.JsonObject

internal fun providerJsonObject(text: String): JsonObject = try {
    parseWireJsonObject(text)
} catch (_: WireJsonException) {
    malformed()
}
