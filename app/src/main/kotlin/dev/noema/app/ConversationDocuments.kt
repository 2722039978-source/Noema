package dev.noema.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.storage.MaxTurnImageBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale

internal fun supportsUserAttachment(mime: String, model: ModelCapabilities?): Boolean = when (mime) {
    "text/plain" -> model != null
    in dev.noema.agent.GeminiAudioMimeTypes -> model?.profile?.protocol == LlmProtocol.GeminiGenerateContent
    "application/pdf" -> model?.supportsImages == true && model.profile.protocol in
        setOf(LlmProtocol.OpenAiResponses, LlmProtocol.AnthropicMessages, LlmProtocol.GeminiGenerateContent)
    else -> mime.startsWith("image/") && model?.supportsImages == true
}

internal suspend fun importConversationDocument(context: Context, uri: Uri): ConversationImage = withContext(Dispatchers.IO) {
    require(uri.scheme == "content")
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }?.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }?.take(128)?.trim()?.takeIf(String::isNotEmpty) ?: context.getString(R.string.file_fallback)
    val bytes = requireNotNull(resolver.openInputStream(uri)).use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n == -1) break
            require(n > 0 && out.size() + n <= MaxTurnImageBytes)
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val mime = when (extension) {
        "pdf" -> "application/pdf"
        "wav" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "m4a" -> "audio/m4a"
        "aac" -> "audio/aac"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        else -> resolver.getType(uri).orEmpty()
    }
    if (mime in dev.noema.agent.GeminiAudioMimeTypes) {
        requireNotNull(audioAttachmentTokens(bytes)) { context.getString(R.string.audio_duration_failed) }
        return@withContext ConversationImage(mime, bytes, name)
    }
    if (mime == "application/pdf") {
        require(bytes.size >= 5 && bytes.copyOfRange(0, 5).decodeToString() == "%PDF-")
        return@withContext ConversationImage(mime, bytes, name)
    }
    val text = if (mime.startsWith("application/vnd.openxmlformats-officedocument.")) {
        requireNotNull(extractOfficeAttachment(mime, bytes))
    } else bytes.decodeToString(throwOnInvalidSequence = true)
    require(text.isNotBlank() && text.none { it.isISOControl() && it !in "\r\n\t" })
    val projected = (name + "\n" + text).encodeToByteArray()
    require(projected.size <= MaxTurnImageBytes)
    ConversationImage("text/plain", projected, name)
}
