package dev.noema.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CallArgumentsTest {
    @Test fun canonicalBytesBindArgumentsAcrossPropertyOrderAndNumberSpelling() {
        val first = canonicalCallArguments(Json.parseToJsonElement("""{"b":[3,2],"a":10000.0}""").jsonObject)
        val second = canonicalCallArguments(Json.parseToJsonElement("""{"a":1e4,"b":[3,2]}""").jsonObject)
        assertEquals("""{"a":10000,"b":[3,2]}""", first.text)
        assertEquals(first.sha256, second.sha256)
        assertNotEquals(first.sha256, canonicalCallArguments(Json.parseToJsonElement("""{"a":10001,"b":[3,2]}""").jsonObject).sha256)
    }

    @Test fun canonicalizationRejectsValuesThatWouldCollideAfterRounding() {
        val args = Json.parseToJsonElement("""{"count":9007199254740993}""").jsonObject
        assertThrows(IllegalArgumentException::class.java) { canonicalCallArguments(args) }
    }
}
