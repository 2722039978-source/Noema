package dev.noema.app

import dev.noema.agent.ModelAttachment
import dev.noema.agent.ModelDisclosure
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelMessage
import dev.noema.skills.ModelResult
import dev.noema.skills.SessionScope

/** The encoder and estimator share one turn-local view of the attachment bytes. */
internal class TurnAttachmentBuffer(
    private val owner: SessionScope,
    input: Map<ModelAttachment, ByteArray>,
    private val pdfPages: (ByteArray) -> Int? = { null },
) {
    private val tokenCounts = mutableMapOf<ModelAttachment, Long>()
    private val images = input.toMutableMap()
    private var latestScreen: ModelAttachment? = null

    fun registerInputs(disclosure: ModelDisclosureScope) {
        val refs = synchronized(this) { images.keys.flatMap { it.sourceRefs }.toSet() }
        for (ref in refs) disclosure.register(ref, ModelDisclosure.AlreadyAuthorized, permitsOtherDestinations = false)
    }

    @Synchronized
    fun read(scope: SessionScope, attachment: ModelAttachment): ByteArray? =
        images[attachment]?.takeIf { scope == owner }

    @Synchronized
    fun tokens(scope: SessionScope, attachment: ModelAttachment): Long? {
        if (scope != owner || attachment !in images) return null
        if (attachment.mime == "text/plain") return (images.getValue(attachment).size + 1L) / 2 + 20
        if (attachment.mime == "application/pdf") return tokenCounts[attachment] ?: pdfPages(images.getValue(attachment))
            ?.takeIf { it > 0 }?.let { pages -> pages * 1_500L }?.also { tokenCounts[attachment] = it }
            ?: (-1L).also { tokenCounts[attachment] = it }
        val bytes = images.getValue(attachment)
        if (attachment.mime in dev.noema.agent.GeminiAudioMimeTypes)
            return tokenCounts[attachment] ?: audioAttachmentTokens(bytes)?.also { tokenCounts[attachment] = it }
        return tokenCounts[attachment] ?: run {
            val (width, height) = imageHeaderSize(bytes, attachment.mime) ?: return null
            val count = estimatedImageTokens(width, height) ?: return null
            tokenCounts[attachment] = count
            count
        }
    }

    @Synchronized
    fun replaceScreen(callId: String, result: ModelResult, isScreen: Boolean = true): ModelMessage.User? {
        latestScreen?.let { images.remove(it); tokenCounts.remove(it) }
        latestScreen = null
        val jpeg = result.jpegImage?.takeIf { it.size in 4..MAX_SCREEN_BYTES } ?: return null
        if (owner !is SessionScope.Persistent || jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte()) return null
        val sources = result.sourceRefs.toSet().takeIf { it.isNotEmpty() } ?: return null
        // The model egress check binds pixels and text to the same tool result sources.
        val attachment = ModelAttachment(SCREEN_PREFIX + callId, "image/jpeg", sources, highDetail = false)
        images[attachment] = jpeg.copyOf()
        latestScreen = attachment
        return ModelMessage.User(if (isScreen) "[最新屏幕画面]" else "[工具返回的页面图像]", sources, listOf(attachment))
    }

    @Synchronized
    fun withCurrentScreens(messages: List<ModelMessage>): List<ModelMessage> = messages.map { message ->
        if (message is ModelMessage.User && message.attachments.any {
                it.artifactId.startsWith(SCREEN_PREFIX) && it != latestScreen
            }) {
            // Keep the completed provider subturn boundary and the tool's text observation.
            message.copy(text = "[较早屏幕画面已释放]", attachments = emptyList())
        } else message
    }

    @Synchronized
    fun clear() {
        latestScreen = null
        images.clear()
        tokenCounts.clear()
    }

    private companion object {
        const val SCREEN_PREFIX = "live-screen:"
        const val MAX_SCREEN_BYTES = 180_000
    }
}

/** Conservative 512-pixel tile estimate for context budgeting. Provider usage is recorded separately. */
internal fun estimatedImageTokens(width: Int, height: Int): Long? {
    if (width <= 0 || height <= 0) return null
    val tiles = ((width + 511L) / 512) * ((height + 511L) / 512)
    return 85L + 170L * tiles
}

/** Read only the container header, without allocating pixels or crossing into Android's bitmap decoder. */
internal fun imageHeaderSize(bytes: ByteArray, mime: String): Pair<Int, Int>? {
    fun u(i: Int) = bytes[i].toInt() and 255
    fun be16(i: Int) = (u(i) shl 8) or u(i + 1)
    fun be32(i: Int) = (be16(i) shl 16) or be16(i + 2)
    fun le16(i: Int) = u(i) or (u(i + 1) shl 8)
    fun le24(i: Int) = le16(i) or (u(i + 2) shl 16)
    fun tag(i: Int, value: String) = value.indices.all { u(i + it) == value[it].code }
    val size = when (mime) {
        "image/png" -> {
            if (bytes.size < 24 || be32(0) != 0x89504e47.toInt() || be32(4) != 0x0d0a1a0a ||
                be32(8) != 13 || !tag(12, "IHDR")) return null
            be32(16) to be32(20)
        }
        "image/webp" -> {
            if (bytes.size < 30 || !tag(0, "RIFF") || !tag(8, "WEBP")) return null
            when {
                tag(12, "VP8X") -> le24(24) + 1 to le24(27) + 1
                tag(12, "VP8 ") && le24(23) == 0x2a019d -> (le16(26) and 0x3fff) to (le16(28) and 0x3fff)
                tag(12, "VP8L") && u(20) == 0x2f -> (le16(21) and 0x3fff) + 1 to ((le24(22) ushr 6) and 0x3fff) + 1
                else -> return null
            }
        }
        "image/jpeg" -> {
            if (bytes.size < 4 || be16(0) != 0xffd8) return null
            var i = 2
            var dimensions: Pair<Int, Int>? = null
            while (i < bytes.size && u(i) == 255) {
                while (i < bytes.size && u(i) == 255) i++
                if (i + 2 >= bytes.size) return null
                val marker = u(i++)
                if (marker == 0xda || marker == 0xd9) break
                val length = be16(i)
                if (length < 2 || length > bytes.size - i) return null
                if (marker in 0xc0..0xcf && marker !in setOf(0xc4, 0xc8, 0xcc)) {
                    if (length < 8) return null
                    dimensions = be16(i + 5) to be16(i + 3)
                    break
                }
                i += length
            }
            dimensions ?: return null
        }
        else -> return null
    }
    return size.takeIf { it.first > 0 && it.second > 0 }
}
