package dev.noema.device

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class ClipboardArgumentsTest {
    @Test
    fun clipboardReadAcceptsOnlyTheDeclaredEmptyObject() {
        assertEquals(JsonPrimitive(false), clipboardReadSchema["additionalProperties"])
        assertEquals(JsonObject(emptyMap()), clipboardReadSchema["properties"])
        assertEquals(JsonArray(emptyList()), clipboardReadSchema["required"])
        assertSame(ClipboardReadArgs, Json.decodeFromString(ClipboardReadArgs.serializer(), "{}"))
        assertThrows(SerializationException::class.java) {
            Json.decodeFromString(ClipboardReadArgs.serializer(), """{"text":"unexpected"}""")
        }
    }
}
