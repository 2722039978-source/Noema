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
    private val writeGallery: suspend (SessionScope.Persistent, String, String, List<Pair<String, ByteArray>>) -> List<ArtifactEntity>,
) {
    constructor(artifacts: PersistentArtifactRepository) : this(artifacts, artifacts::writeGallery)

    suspend fun adapt(result: McpCallResult.Complete, context: ToolExecutionContext<*>): SkillResult {
        val scope = context.scope as? SessionScope.Persistent ?: return unsupportedMcpOutput()
        val document = result.structuredContent
        val chart = parseMcpChart(document)
        if (chart != null) return card(context, chart, chart.artifactId, "远程数表已通过本机数据校验")
        val pictures = result.content.filterIsInstance<McpContent.Image>()
        if (pictures.isNotEmpty()) {
            if (pictures.size > 8 || result.content.any { it !is McpContent.Text && it !is McpContent.Image }) {
                return unsupportedMcpOutput()
            }
            val sanitized = withContext(Dispatchers.Default) {
                pictures.map { picture -> sanitizeImage(picture) ?: return@withContext null }
            } ?: return unsupportedMcpOutput()
            val galleryId = newMcpId()
            val items = writeGallery(scope, context.callId, galleryId, sanitized.mapIndexed { index, image ->
                "MCP 图片 ${index + 1}.png" to image.bytes
            }).zip(sanitized).mapIndexed { index, (record, image) ->
                GalleryImage(record.artifactId, record.artifactId, image.width, image.height, "远程图片 ${index + 1}")
            }
            return card(context, SkillUiPayload.ImageGallery(galleryId, items, items.size), galleryId, "远程图片已解码、重新编码并回读")
        }

        val resource = result.content.filterIsInstance<McpContent.Resource>().singleOrNull()
        val file = resource?.let { safeFile(it.mimeType, it.text, it.base64) }
            ?: document?.takeIf { it.keys == setOf("name", "mimeType", "data") }?.let {
                safeFile(it.string("mimeType"), null, it.string("data"))
            } ?: return unsupportedMcpOutput()
        if (!verifyDeliveredFormat(file.mime, file.bytes)) return unsupportedMcpOutput()
        val stored = artifacts.write(context, file.name, file.mime, file.kind, file.bytes)
        return card(context, stored, stored.artifactId, "远程返回的文件已在本机存为草稿并回读 SHA-256 ${stored.sha256}")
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
            text != null && base64 == null -> text.toByteArray(Charsets.UTF_8)
            base64 != null && text == null -> decodeMcpBytes(base64) ?: return null
            else -> return null
        }
        val (extension, kind) = when (mimeType) {
            "text/plain" -> "txt" to PreviewKind.Text
            "text/csv" -> "csv" to PreviewKind.Text
            "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "pptx" to PreviewKind.Slides
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx" to PreviewKind.Document
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "xlsx" to PreviewKind.Workbook
            else -> return null
        }
        if (bytes.isEmpty() || bytes.size > 4 * 1024 * 1024) return null
        if (kind == PreviewKind.Text) {
            val decoded = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)) }.getOrNull() ?: return null
            if (decoded.any { it.isISOControl() && it != '\r' && it != '\n' && it != '\t' }) return null
        }
        return FileData("MCP 产物.$extension", mimeType, kind, bytes)
    }

    private fun decodeMcpBytes(value: String): ByteArray? {
        if (value.length > 4 * 1024 * 1024 || !Base64Alphabet.matches(value)) return null
        return runCatching { Base64.decode(value, Base64.NO_WRAP) }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private companion object {
        val Base64Alphabet = Regex("[A-Za-z0-9+/]+={0,2}")
    }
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
    val required = (schema["required"] as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }.toSet()
    val properties = (schema["properties"] as? JsonObject)?.keys.orEmpty()
    val open = (schema["additionalProperties"] as? JsonPrimitive)?.content != "false"
    return listOf(ChartFields, FileFields).any { fields ->
        fields.containsAll(required) && (open || properties.containsAll(fields))
    }
}

private val ChartFields = setOf("chartType", "title", "xAxis", "yAxis", "series", "accessibleSummary")
private val FileFields = setOf("name", "mimeType", "data")

internal fun String.safeMcpLabel(max: Int): Boolean =
    isNotBlank() && codePointCount(0, length) <= max && none {
        it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
    }

internal fun unsupportedMcpOutput() = SkillResult.Failure(
    SkillFailureCode.VerificationFailed, "远程响应缺少可核验的卡片与效果回执，本轮已暂停", ToolEffectState.EffectUnknown,
)

private fun newMcpId() = UUID.randomUUID().toString()
