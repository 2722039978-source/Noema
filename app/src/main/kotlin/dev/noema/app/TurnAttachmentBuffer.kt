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
) {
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
        return if (attachment == latestScreen) 2_000L else 5_600L
    }

    @Synchronized
    fun replaceScreen(callId: String, result: ModelResult): ModelMessage.User? {
        latestScreen?.let(images::remove)
        latestScreen = null
        val jpeg = result.jpegImage?.takeIf { it.size in 4..MAX_SCREEN_BYTES } ?: return null
        if (owner !is SessionScope.Persistent || jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte()) return null
        val sources = result.sourceRefs.toSet().takeIf { it.isNotEmpty() } ?: return null
        // The same live CUA sources authorize the text observation and its pixels.
        val attachment = ModelAttachment(SCREEN_PREFIX + callId, "image/jpeg", sources, highDetail = false)
        images[attachment] = jpeg.copyOf()
        latestScreen = attachment
        return ModelMessage.User("[最新屏幕画面]", sources, listOf(attachment))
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
    }

    private companion object {
        const val SCREEN_PREFIX = "live-screen:"
        const val MAX_SCREEN_BYTES = 180_000
    }
}
