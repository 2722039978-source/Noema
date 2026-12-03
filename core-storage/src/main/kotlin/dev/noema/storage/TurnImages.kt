package dev.noema.storage

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import dev.noema.agent.ModelAttachment

const val MaxTurnImages = 4
const val MaxTurnImageBytes = 4 * 1024 * 1024

class TurnImageInput(val attachmentId: String, val mime: String, val bytes: ByteArray) {
    init {
        require(attachmentId.isNotBlank() && (mime in dev.noema.agent.GeminiAudioMimeTypes ||
            mime in setOf("image/jpeg", "image/png", "image/webp", "application/pdf", "text/plain")))
        require(bytes.size in 1..MaxTurnImageBytes)
    }

    val attachment: ModelAttachment get() = turnImageAttachment(attachmentId, mime)
}

internal fun turnImageAttachment(id: String, mime: String) = ModelAttachment(id, mime, setOf(if (mime.startsWith("image/")) "turn-image:$id" else "turn-file:$id"))

// Kept in the same transaction as the ordinary turn. Only metadata enters history queries.
@Entity(
    tableName = "turn_image",
    foreignKeys = [ForeignKey(entity = TurnEntity::class, parentColumns = ["turnId"], childColumns = ["turnId"],
        onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["turnId", "ordinal"], unique = true)],
    primaryKeys = ["attachmentId"],
)
data class TurnImageEntity(
    val attachmentId: String,
    val turnId: String,
    val ordinal: Int,
    val mime: String,
    val data: ByteArray,
)

data class TurnImageMetadata(val attachmentId: String, val mime: String, val byteCount: Int)

@Entity(
    tableName = "turn_image_blob",
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(BlobEntity::class, ["sha256"], ["sha256"])],
    indices = [Index(value = ["turnId", "ordinal"], unique = true), Index("sha256")],
    primaryKeys = ["attachmentId"],
)
data class TurnImageBlobEntity(
    val attachmentId: String, val turnId: String, val ordinal: Int, val mime: String, val sha256: String,
)
