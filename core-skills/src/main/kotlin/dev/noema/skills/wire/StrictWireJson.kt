package dev.noema.skills.wire

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import java.nio.charset.CharacterCodingException

fun parseWireJsonObject(text: String): JsonObject = StrictWireJson(text).readObject()

class WireJsonException : IllegalArgumentException("Malformed JSON object")

private fun invalidJson(): Nothing = throw WireJsonException()

/** A bounded JSON reader that rejects repeated decoded keys before making a map. */
private class StrictWireJson(private val text: String) {
    private var position = 0

    fun readObject(): JsonObject {
        val value = readValue(depth = 0)
        skipWhitespace()
        if (position != text.length) invalidJson()
        return value as? JsonObject ?: invalidJson()
    }

    private fun readValue(depth: Int): JsonElement {
        if (depth > MAX_DEPTH) invalidJson()
        skipWhitespace()
        return when (text.getOrNull(position)) {
            '{' -> readMap(depth)
            '[' -> readList(depth)
            '"' -> JsonPrimitive(readString())
            't' -> literal("true", JsonPrimitive(true))
            'f' -> literal("false", JsonPrimitive(false))
            'n' -> literal("null", JsonNull)
            '-', in '0'..'9' -> readNumber()
            else -> invalidJson()
        }
    }

    private fun readMap(depth: Int): JsonObject {
        expect('{')
        val values = linkedMapOf<String, JsonElement>()
        if (!take('}')) {
            do {
                skipWhitespace()
                val key = readString()
                if (values.containsKey(key)) invalidJson()
                expect(':')
                values[key] = readValue(depth + 1)
            } while (take(','))
            expect('}')
        }
        return JsonObject(values)
    }

    private fun readList(depth: Int): JsonArray {
        expect('[')
        val values = mutableListOf<JsonElement>()
        if (!take(']')) {
            do {
                values.add(readValue(depth + 1))
            } while (take(','))
            expect(']')
        }
        return JsonArray(values)
    }

    private fun readString(): String {
        expect('"')
        val value = StringBuilder()
        while (position < text.length) {
            when (val char = text[position++]) {
                '"' -> return value.toString().also(::checkUtf16)
                '\\' -> value.append(readEscape())
                in '\u0000'..'\u001F' -> invalidJson()
                else -> value.append(char)
            }
        }
        invalidJson()
    }

    private fun readEscape(): Char {
        val escape = text.getOrNull(position++) ?: invalidJson()
        return when (escape) {
            '"', '\\', '/' -> escape
            'b' -> '\b'
            'f' -> '\u000C'
            'n' -> '\n'
            'r' -> '\r'
            't' -> '\t'
            'u' -> readUnicodeEscape()
            else -> invalidJson()
        }
    }

    private fun readUnicodeEscape(): Char {
        if (position + 4 > text.length) invalidJson()
        var value = 0
        repeat(4) {
            val digit = when (val hex = text[position++]) {
                in '0'..'9' -> hex - '0'
                in 'a'..'f' -> hex - 'a' + 10
                in 'A'..'F' -> hex - 'A' + 10
                else -> invalidJson()
            }
            value = value * 16 + digit
        }
        return value.toChar()
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun readNumber(): JsonPrimitive {
        val start = position
        while (position < text.length && text[position] in NUMBER_CHARS) position++
        val raw = text.substring(start, position)
        if (!NUMBER.matches(raw) || raw.toDoubleOrNull()?.isFinite() != true) invalidJson()
        return JsonUnquotedLiteral(raw)
    }

    private fun literal(word: String, value: JsonElement): JsonElement {
        if (!text.startsWith(word, position)) invalidJson()
        position += word.length
        return value
    }

    private fun take(char: Char): Boolean {
        skipWhitespace()
        if (text.getOrNull(position) != char) return false
        position++
        return true
    }

    private fun expect(char: Char) {
        if (!take(char)) invalidJson()
    }

    private fun skipWhitespace() {
        while (position < text.length && text[position] in JSON_SPACE) position++
    }

    private companion object {
        const val MAX_DEPTH = 64
        const val JSON_SPACE = " \t\r\n"
        const val NUMBER_CHARS = "-+0123456789.eE"
        val NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

        fun checkUtf16(value: String) {
            if (value.none(Char::isSurrogate)) return
            try {
                value.encodeToByteArray(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                invalidJson()
            }
        }
    }
}
