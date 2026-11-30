package dev.noema.agent

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

val DeepSeekOcrEndpoint: URI = URI("https://api.deepseek.com/v1/tools/ocr")

enum class DeepSeekOcrPurpose(val wireValue: String) {
    Text("text_recognition"),
    RichLayout("rich_layout_recognition"),
}

data class DeepSeekOcrPage(val index: Int, val text: String, val complete: Boolean)

enum class DeepSeekOcrFailure {
    Destination, Denied, Credential, Network, ProxyAuthentication, Tls, Provider, Malformed, ResultTooLarge,
}

sealed interface DeepSeekOcrResult {
    data class Recognized(val pages: List<DeepSeekOcrPage>) : DeepSeekOcrResult
    data class Failed(val reason: DeepSeekOcrFailure, val status: Int? = null) : DeepSeekOcrResult
}

/** A frozen multipart body. The original file name and other model inputs never leave through this port. */
class DeepSeekOcrUpload private constructor(
    internal val purpose: DeepSeekOcrPurpose,
    internal val body: RequestBody,
    val bodySha256: String,
) {
    companion object {
        const val MaxInputBytes = 32 * 1024 * 1024
        private val formats = mapOf(
            "application/pdf" to listOf("pdf"),
            "application/msword" to listOf("doc"),
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to listOf("docx"),
            "application/vnd.ms-powerpoint" to listOf("ppt"),
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" to listOf("pptx"),
            "image/png" to listOf("png"),
            "image/jpeg" to listOf("jpg", "jpeg"),
            "image/webp" to listOf("webp"),
            "image/gif" to listOf("gif"),
            "image/bmp" to listOf("bmp"),
            "image/tiff" to listOf("tif", "tiff"),
        )

        fun mimeForFileName(name: String): String? {
            val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return formats.entries.firstOrNull { extension in it.value }?.key
        }

        fun prepare(mime: String, bytes: ByteArray, purpose: DeepSeekOcrPurpose): DeepSeekOcrUpload {
            val extensions = requireNotNull(formats[mime])
            require(bytes.size in 1..MaxInputBytes)
            val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("purpose", purpose.wireValue)
                .addFormDataPart("file", "input.${extensions.first()}", bytes.copyOf().toRequestBody(mime.toMediaType()))
                .build()
            val hash = HashingSink.sha256(blackholeSink())
            hash.buffer().use(multipart::writeTo)
            val body = object : RequestBody() {
                override fun contentType() = multipart.contentType()
                override fun contentLength() = multipart.contentLength()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) = multipart.writeTo(sink)
            }
            return DeepSeekOcrUpload(purpose, body, hash.hash.hex())
        }
    }
}

class DeepSeekOcrClient(
    private val credentials: ModelCredentialProvider,
    private val destination: ModelDestinationPolicy = ModelDestinationPolicy(),
    baseClient: OkHttpClient? = null,
) {
    private val transport = HttpsTransport(baseClient)

    suspend fun recognize(
        profile: ModelProfile,
        upload: DeepSeekOcrUpload,
        authorize: suspend (endpoint: URI, bodySha256: String) -> Boolean,
    ): DeepSeekOcrResult {
        val url = destination.deepSeekOcrUrl(profile) ?: return DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Destination)
        val credential = credentials.credentialFor(profile)?.takeIf { it.secret.isWireCredential() }
            ?: return DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Credential)
        val request = Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .modelAuthentication(profile.protocol, credential.secret)
            .post(upload.body)
            .build()
        return try {
            val call = transport.newCall(request)
            call.timeout().timeout(190, TimeUnit.SECONDS)
            coroutineScope {
                val socketCloser = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    if (!authorize(url.toUri(), upload.bodySha256)) {
                        return@coroutineScope DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Denied)
                    }
                    currentCoroutineContext().ensureActive()
                    if (!credential.isCurrent()) return@coroutineScope DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Credential)
                    call.awaitResponse().use { response ->
                        withContext(Dispatchers.IO) { response.ocrResult(upload.purpose) }
                    }
                } finally {
                    socketCloser.cancel()
                }
            }
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            DeepSeekOcrResult.Failed(when (failure.httpsConnectionFailure()) {
                HttpsConnectionFailure.ProxyAuthentication -> DeepSeekOcrFailure.ProxyAuthentication
                HttpsConnectionFailure.Tls -> DeepSeekOcrFailure.Tls
                null -> DeepSeekOcrFailure.Network
            })
        }
    }
}

private fun Response.ocrResult(purpose: DeepSeekOcrPurpose): DeepSeekOcrResult {
    if (!isSuccessful) return DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Provider, code)
    val malformed = DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Malformed, code)
    val source = body?.source() ?: return malformed
    if (source.request(16L * 1024 * 1024 + 1)) return DeepSeekOcrResult.Failed(DeepSeekOcrFailure.ResultTooLarge, code)
    val json = try { Json.parseToJsonElement(source.readUtf8()) as? JsonObject }
    catch (_: IllegalArgumentException) { null } ?: return malformed
    if ("error" in json) return DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Provider, code)
    if (json["object"] != JsonPrimitive("ocr.result") || json["purpose"] != JsonPrimitive(purpose.wireValue)) return malformed
    val pages = json["pages"] as? JsonArray ?: return malformed
    if (pages.size !in 1..1000 || json["page_count"] != JsonPrimitive(pages.size)) return malformed
    val recognized = pages.mapIndexed { pageIndex, item ->
        val page = item as? JsonObject ?: return malformed
        val index = page["index"] as? JsonPrimitive ?: return malformed
        val text = (page["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return malformed
        val complete = when (page["finish_reason"]) {
            JsonPrimitive("stop") -> true
            JsonPrimitive("length") -> false
            else -> return malformed
        }
        if (index.isString || index.intOrNull != pageIndex) return malformed
        DeepSeekOcrPage(pageIndex, text, complete)
    }
    return DeepSeekOcrResult.Recognized(recognized)
}
