package dev.noema.app

import android.media.MediaDataSource
import android.media.MediaMetadataRetriever

/** Give Android's metadata reader access only to this in-memory attachment. */
internal fun audioAttachmentTokens(bytes: ByteArray): Long? {
    val media = MediaMetadataRetriever()
    val input = object : MediaDataSource() {
        override fun close() = Unit
        override fun getSize() = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position !in 0 until bytes.size.toLong()) return -1
            val count = minOf(size, bytes.size - position.toInt())
            bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + count)
            return count
        }
    }
    return try {
        media.setDataSource(input)
        val duration = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        duration?.takeIf { it in 1..34_200_000L }?.let { (it * 32 + 999) / 1000 }
    } catch (_: RuntimeException) { null }
    finally { media.release(); input.close() }
}

