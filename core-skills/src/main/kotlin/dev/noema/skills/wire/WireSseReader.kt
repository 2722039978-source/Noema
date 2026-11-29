package dev.noema.skills.wire

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.CharacterCodingException

data class WireSseFrame(val event: String?, val id: String?, val data: String)

enum class WireSseFailure { Malformed, Truncated, TooLarge }

class WireSseException(val failure: WireSseFailure) : RuntimeException(failure.name)

class WireSseReader(input: InputStream, private val maximumFrameBytes: Int = 1024 * 1024) {
    init { require(maximumFrameBytes > 0) }
    private val input = input.buffered()
    private var firstLine = true
    private var afterCr = false
    private var lastId: String? = null

    fun next(): WireSseFrame? {
        val data = StringBuilder()
        val line = ByteArrayOutputStream()
        var event: String? = null
        var hasData = false
        var frameBytes = 0
        while (true) {
            val byte = input.read()
            if (byte == -1) {
                if (hasData || line.size() != 0) throw WireSseException(WireSseFailure.Truncated)
                return null
            }
            if (afterCr) {
                afterCr = false
                if (byte == LF) {
                    if (frameBytes != 0 && ++frameBytes > maximumFrameBytes) throw WireSseException(WireSseFailure.TooLarge)
                    continue
                }
            }
            if (++frameBytes > maximumFrameBytes) throw WireSseException(WireSseFailure.TooLarge)
            if (byte != LF && byte != CR) {
                line.write(byte)
                continue
            }
            afterCr = byte == CR
            val raw = try {
                line.toByteArray().decodeToString(throwOnInvalidSequence = true)
            } catch (_: CharacterCodingException) {
                throw WireSseException(WireSseFailure.Malformed)
            }
            line.reset()
            val text = if (firstLine) raw.removePrefix("\uFEFF") else raw
            firstLine = false
            if (text.isEmpty()) {
                if (hasData) return WireSseFrame(event, lastId, data.toString())
                frameBytes = 0
                event = null
                continue
            }
            val colon = text.indexOf(':')
            val field = if (colon < 0) text else text.substring(0, colon)
            val value = if (colon < 0) "" else text.substring(colon + 1).removePrefix(" ")
            when (field) {
                "event" -> event = value.ifEmpty { null }
                "id" -> if ('\u0000' !in value) lastId = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
            }
        }
    }

    private companion object {
        const val LF = 0x0A
        const val CR = 0x0D
    }
}
