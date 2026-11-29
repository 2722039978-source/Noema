package dev.noema.agent

import dev.noema.skills.wire.WireSseException
import dev.noema.skills.wire.WireSseFailure
import dev.noema.skills.wire.WireSseFrame
import dev.noema.skills.wire.WireSseReader
import java.io.InputStream

internal typealias SseFrame = WireSseFrame

internal class ProviderStreamException(val failure: StreamFailure) : RuntimeException(failure.name)

internal fun malformed(): Nothing = throw ProviderStreamException(StreamFailure.Malformed)

internal class SseFrameReader(input: InputStream) {
    private val reader = WireSseReader(input)

    fun next(): SseFrame? = try {
        reader.next()
    } catch (error: WireSseException) {
        if (error.failure == WireSseFailure.Truncated) throw ProviderStreamException(StreamFailure.Truncated)
        malformed()
    }
}
