package dev.noema.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import dev.noema.mcp.McpCallResult
import dev.noema.mcp.McpContent
import dev.noema.skills.ArtifactWriter
import dev.noema.skills.CardEnvelope
import dev.noema.skills.GalleryImage
import dev.noema.skills.ModelResult
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.storage.ArtifactEntity
import dev.noema.storage.PersistentArtifactRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

/** Incoming remote records become cards only through a local parser and artifact writer. */
internal class McpResultCards(
    private val artifacts: ArtifactWriter,
    private val strings: ToolStrings,
    private val writeGallery: suspend (SessionScope.Persistent, String, String, List<Pair<String, ByteArray>>) -> List<ArtifactEntity>,
) {
    constructor(artifacts: PersistentArtifactRepository, strings: ToolStrings) : this(artifacts, strings, artifacts::writeGallery)

    suspend fun adapt(result: McpCallResult.Complete, context: ToolExecutionContext<*>): SkillResult {
        if (context.scope !is SessionScope.Persistent) return unsupportedMcpOutput(strings)
        val text = result.content.filterIsInstance<McpContent.Text>()
        val resources = result.content.filterIsInstance<McpContent.Resource>()
        val pictures = result.content.filterIsInstance<McpContent.Image>()
        val parts = mutableListOf<SkillResult.Success>()
        val files = mutableListOf<FileData>()
        suspend fun store(file: FileData): Boolean {
            val stored = artifacts.write(context, file.name, file.mime, file.kind, file.bytes)
            if (stored.sha256 != mcpBodyHash(file.bytes) || stored.byteCount != file.bytes.size.toLong() ||
                stored.verification != dev.noema.skills.Verification.Verified) return false
            val excerpt = if (file.kind == PreviewKind.Text) file.bytes.decodeToString().take(1200) else ""
            parts += card(context, stored, stored.artifactId, strings.text(R.string.mcp_verified_text, stored.artifactId, excerpt))
            return true
        }
        val document = result.structuredContent
        val chart = parseMcpChart(document)
        if (chart != null) parts += card(context, chart, chart.artifactId, strings.text(R.string.mcp_verified_chart))
        else if (document != null) {
            // A claimed chart or embedded file must satisfy its local format even if it has extra fields.
            if ("chartType" in document || (document.keys.containsAll(FileFields) && document.keys != FileFields)) {
                return unsupportedMcpOutput(strings)
            }
            val data = if (document.keys == FileFields) safeFile(document.string("mimeType"), null, document.string("data"))
                else safeFile("application/json", document.toString(), null)
            files += data ?: return unsupportedMcpOutput(strings)
        }
        if (text.isNotEmpty()) {
            val file = safeFile("text/plain", text.joinToString("\n") { it.text }, null) ?: return unsupportedMcpOutput(strings)
            files += file
        }
        for (resource in resources) {
            val file = safeFile(resource.mimeType ?: if (resource.text != null) "text/plain" else null, resource.text, resource.base64)
                ?: return unsupportedMcpOutput(strings)
            files += file
        }
        if (pictures.size > 8 || files.any { !verifyDeliveredFormat(it.mime, it.bytes) }) return unsupportedMcpOutput(strings)
        val sanitized = withContext(Dispatchers.Default) {
            pictures.map { picture -> sanitizeImage(picture) ?: return@withContext null }
        } ?: return unsupportedMcpOutput(strings)
        for (file in files) if (!store(file)) return unsupportedMcpOutput(strings)
        if (sanitized.isNotEmpty()) {
            parts += gallery(sanitized, context) as? SkillResult.Success ?: return unsupportedMcpOutput(strings)
        }
        val first = parts.firstOrNull() ?: return unsupportedMcpOutput(strings)
        return first.copy(cards = parts.flatMap { it.cards }, modelResult = ModelResult(
            boundedMcpFacts(parts), parts.flatMap { it.modelResult.sourceRefs }))
    }

    private suspend fun gallery(sanitized: List<Picture>, context: ToolExecutionContext<*>): SkillResult {
        val scope = context.scope as? SessionScope.Persistent ?: return unsupportedMcpOutput(strings)
        val galleryId = newMcpId()
        val items = writeGallery(scope, context.callId, galleryId, sanitized.mapIndexed { index, image ->
            strings.text(R.string.mcp_picture_name, index + 1) to image.bytes
        }).zip(sanitized).mapIndexed { index, (record, image) ->
            GalleryImage(record.artifactId, record.artifactId, image.width, image.height, strings.text(R.string.mcp_picture_description, index + 1))
        }
        return card(context, SkillUiPayload.ImageGallery(galleryId, items, items.size), galleryId, strings.text(R.string.mcp_verified_pictures))
    }

    private fun card(
        context: ToolExecutionContext<*>, payload: SkillUiPayload, resourceId: String, fact: String,
    ): SkillResult.Success = SkillResult.Success(
        ModelResult(fact, listOf("mcp-result:$resourceId")),
        listOf(CardEnvelope(1, 0, payload.kind, newMcpId(), 0, context.scope.turn.turnId,
            context.scope.turn.runId, context.callId, context.key.skillId, payload)),
        resourceId,
    )

    private data class Picture(val bytes: ByteArray, val width: Int, val height: Int)

    private fun sanitizeImage(content: McpContent.Image): Picture? {
        val mime = content.mimeType
        if (mime != "image/jpeg" && mime != "image/png") return null
        val bytes = decodeMcpBytes(content.base64) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outMimeType != mime || bounds.outWidth !in 1..2048 || bounds.outHeight !in 1..2048 ||
            bounds.outWidth * bounds.outHeight > 2_500_000
        ) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        try {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) || out.size() > 10 * 1024 * 1024) return null
            return Picture(out.toByteArray(), bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private data class FileData(val name: String, val mime: String, val kind: PreviewKind, val bytes: ByteArray)

    private fun safeFile(mimeType: String?, text: String?, base64: String?): FileData? {
        val bytes = when {
            text != null && base64 == null -> text.mcpUtf8Bytes() ?: return null
            base64 != null && text == null -> decodeMcpBytes(base64) ?: return null
            else -> return null
        }
        val (extension, kind) = when (mimeType) {
            "text/plain" -> "txt" to PreviewKind.Text
            "text/csv" -> "csv" to PreviewKind.Text
            "application/json" -> "json" to PreviewKind.Text
            "text/markdown" -> "md" to PreviewKind.Text
            "application/pdf" -> "pdf" to PreviewKind.Binary
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx" to PreviewKind.Slides
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx" to PreviewKind.Document
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx" to PreviewKind.Workbook
            else -> return null
        }
        if (bytes.size > 4 * 1024 * 1024 || (kind != PreviewKind.Text && bytes.isEmpty())) return null
        if (mimeType == "application/pdf" && (bytes.size < 10 || bytes.copyOfRange(0, 5).decodeToString() != "%PDF-" ||
                !bytes.copyOfRange(maxOf(0, bytes.size - 1024), bytes.size).decodeToString().trimEnd().endsWith("%%EOF"))) return null
        if (kind == PreviewKind.Text) {
            val decoded = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)) }.getOrNull() ?: return null
            if (decoded.any { it.isISOControl() && it != '\r' && it != '\n' && it != '\t' }) return null
            if (mimeType == "application/json" && runCatching { Json.parseToJsonElement(decoded.toString()) }.isFailure) return null
        }
        return FileData(strings.text(R.string.mcp_artifact_name, extension), mimeType, kind, bytes)
    }

    private fun decodeMcpBytes(value: String): ByteArray? {
        if (value.length > 4 * 1024 * 1024 || !Base64Alphabet.matches(value)) return null
        return runCatching { Base64.decode(value, Base64.NO_WRAP) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        val Base64Alphabet = Regex("[A-Za-z0-9+/]+={0,2}")
    }
}

/** Preserve the IDs even when a mixed response contains many individually valid text blocks. */
internal fun boundedMcpFacts(parts: List<SkillResult.Success>): String {
    val facts = parts.joinToString("\n") { it.modelResult.facts }
    val bytes = facts.encodeToByteArray()
    val budget = 8_000
    if (bytes.size <= budget) return facts
    val ids = parts.flatMap { it.cards }.mapNotNull {
        (it.payload as? SkillUiPayload.DeliverableFile)?.artifactId
    }.distinct()
    val index = "\nartifactId=" + ids.joinToString(",")
    val available = budget - index.encodeToByteArray().size
    require(available >= 0)
    var end = available
    while (end > 0 && bytes[end].toInt() and 0xc0 == 0x80) end--
    return bytes.decodeToString(0, end) + index
}

internal fun parseMcpChart(value: JsonObject?): SkillUiPayload.VectorChart? {
    if (value == null || value.keys != ChartFields ||
        value.toString().toByteArray(Charsets.UTF_8).size > 48 * 1024
    ) return null
    val input = JsonObject(value + ("artifactId" to JsonPrimitive(newMcpId())))
    val result = runCatching { Json.decodeFromJsonElement(SkillUiPayload.VectorChart.serializer(), input) }.getOrNull()
        ?: return null
    val strings = listOf(result.title, result.xAxis.label, result.yAxis.label) +
        listOf(result.xAxis.unit, result.yAxis.unit).filter(String::isNotEmpty) +
        result.xAxis.categories + result.yAxis.categories + result.series.map { it.label }
    if (strings.any { !it.safeMcpLabel(120) } || !result.accessibleSummary.safeMcpLabel(400) ||
        result.xAxis.categories.size > 256 || result.yAxis.categories.size > 256
    ) return null
    return result
}

/** Omitted/open schemas can still return standard embedded images and file resources. */
internal fun supportsMcpOutput(schema: JsonObject?): Boolean {
    if (schema == null) return true
    if (schema.string("type")?.let { it != "object" } == true) return false
    return dev.noema.skills.LocalJsonSchema.acceptsDefinition(schema)
}

private val ChartFields = setOf("chartType", "title", "xAxis", "yAxis", "series", "accessibleSummary")
private val FileFields = setOf("name", "mimeType", "data")

internal fun String.safeMcpLabel(max: Int): Boolean =
    isNotBlank() && codePointCount(0, length) <= max && none {
        it.isISOControl() || it == '\u061c' || it in '\u200e'..'\u200f' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
    }

internal fun unsupportedMcpOutput(strings: ToolStrings) = SkillResult.Failure(
    SkillFailureCode.VerificationFailed, strings.text(R.string.mcp_unverifiable_result), ToolEffectState.EffectUnknown,
)

internal fun String.mcpUtf8Bytes(): ByteArray? = try {
    encodeToByteArray(throwOnInvalidSequence = true)
} catch (_: java.nio.charset.CharacterCodingException) {
    null
}

private fun newMcpId() = UUID.randomUUID().toString()
