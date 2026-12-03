package dev.noema.app

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import dev.noema.skills.*
import dev.noema.storage.WorkspaceArtifactParents
import dev.noema.storage.fileCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.roundToInt

@Serializable private data class PdfGenerateArgs(val name: String, val pages: List<String>)
@Serializable private data class PdfRenderArgs(val workspaceId: String, val resourceId: String, val startPage: Int = 1, val count: Int = 1)

internal fun AppSkillRuntime.installPdf(app: NoemaApplication) {
    val labels = app.inAppLocale()
    val generate = packSkill("pdf", "pdf.generate", labels.getString(R.string.skill_pdf_generate), labels.getString(R.string.pdf_generate_purpose), setOf("文档", "PDF"),
        SkillEffect.PrivateDraft, setOf(PayloadKind.DeliverableFile),
        Json.parseToJsonElement("""{"type":"object","additionalProperties":false,"required":["name","pages"],"properties":{
            "name":{"type":"string","minLength":1,"maxLength":80},"pages":{"type":"array","minItems":1,"maxItems":32,"items":{"type":"string","maxLength":4000}}}}""").jsonObject,
        "提供文件名和每页正文；过长的段落拆到下一页。", AppToolPolicy("PdfGenerate", { args, _, _ -> args.string("name") })) { key ->
        object : SkillTool<PdfGenerateArgs> {
            override val key = key
            override val arguments = PdfGenerateArgs.serializer()
            override suspend fun execute(arguments: PdfGenerateArgs, context: ToolExecutionContext<*>) = pdfResult(app.inAppLocale().resources) {
                val fileBytes = generatePdf(arguments.pages)
                withPdfRenderer(app.cacheDir, fileBytes) { require(it.pageCount == arguments.pages.size) }
                val name = pdfFileName(arguments.name)
                val file = app.artifacts.write(context, name, "application/pdf", PreviewKind.Binary, fileBytes)
                pdfSuccess(context, file, ModelResult(getString(R.string.pdf_generated, arguments.pages.size, file.artifactId), emptyList()), file.artifactId)
            }
        }
    }
    val policy = AppToolPolicy("PdfRender", { args, roots, _ -> args.string("workspaceId")?.takeIf(roots::contains)?.let { root ->
        args.string("resourceId")?.let { "$root · $it" }
    } }, workspaceInput = { args, _ -> args.string("workspaceId") }, resultPermitsOtherDestinations = false)
    val render = packSkill("pdf", "pdf.render_pages", labels.getString(R.string.skill_pdf_render_pages), labels.getString(R.string.pdf_render_purpose), setOf("PDF", "页面", "图像"),
        SkillEffect.Read, setOf(PayloadKind.ImageGallery),
        Json.parseToJsonElement("""{"type":"object","additionalProperties":false,"required":["workspaceId","resourceId"],"properties":{
            "workspaceId":{"type":"string","maxLength":120},"resourceId":{"type":"string","maxLength":1024},
            "startPage":{"type":"integer","minimum":1},"count":{"type":"integer","minimum":1,"maximum":4}}}""").jsonObject,
        "startPage 从 1 开始，每次渲染最多 4 页。模型审阅首张图像，指定下一页可逐页审阅。", policy) { key ->
        object : SkillTool<PdfRenderArgs> {
            override val key = key
            override val arguments = PdfRenderArgs.serializer()
            override suspend fun execute(arguments: PdfRenderArgs, context: ToolExecutionContext<*>) = pdfResult(app.inAppLocale().resources) {
                val owner = context.scope as SessionScope.Persistent
                val target = WorkspaceFileRef(arguments.workspaceId, arguments.resourceId)
                val digest = MessageDigest.getInstance("SHA-256")
                val gallery = UUID.randomUUID().toString()
                val pages = requireNotNull(context.workspace).read(target).use { input ->
                    withPdfRenderer(app.cacheDir, java.security.DigestInputStream(input, digest)) { renderer ->
                        require(arguments.startPage in 1..renderer.pageCount && arguments.count in 1..4)
                        List(minOf(arguments.count, renderer.pageCount - arguments.startPage + 1)) { index ->
                            renderer.openPage(arguments.startPage + index - 1).use { page -> renderPdfPage(page, index == 0) }
                        }
                    }
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                val source = WorkspaceContentSource(target, sha)
                val parents = WorkspaceArtifactParents(target.workspaceId, listOf(source), context.inputSourceRefs.sorted())
                val files = app.artifacts.writeGallery(owner, context.callId, gallery, pages.mapIndexed { index, page ->
                    getString(R.string.pdf_page_image_name, arguments.startPage + index) to page.png
                }, parents)
                val images = files.zip(pages).map { (file, page) -> GalleryImage(file.artifactId, file.artifactId, page.width, page.height, file.name) }
                val card = SkillUiPayload.ImageGallery(gallery, images, images.size)
                pdfSuccess(context, card, ModelResult(getString(R.string.pdf_pages_rendered, arguments.startPage, images.size),
                    listOf("pdf-render:$gallery"), listOf(source), jpegImage = pages.first().jpeg), gallery)
            }
        }
    }
    install("pdf", listOf(generate, render))
}

private suspend fun pdfResult(resources: android.content.res.Resources, block: suspend android.content.res.Resources.() -> SkillResult): SkillResult = withContext(Dispatchers.IO) {
    try { resources.block() } catch (failure: CancellationException) { throw failure } catch (_: Exception) {
        SkillResult.Failure(SkillFailureCode.VerificationFailed, resources.getString(R.string.pdf_verify_failed), ToolEffectState.NotDispatched)
    }
}

private fun pdfSuccess(ctx: ToolExecutionContext<*>, payload: SkillUiPayload, facts: ModelResult, id: String) =
    SkillResult.Success(facts, listOf(CardEnvelope(1, 0, payload.kind, id, 0, ctx.scope.turn.turnId, ctx.scope.turn.runId,
        ctx.callId, ctx.key.skillId, payload)), id)

internal suspend fun generatePdf(pages: List<String>): ByteArray {
    val document = PdfDocument()
    try {
        require(pages.size in 1..32)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 12f }
        pages.forEachIndexed { index, text ->
            currentCoroutineContext().ensureActive()
            require(text.length <= 4000)
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, 515)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
            require(layout.height <= 762)
            val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
            try {
                page.canvas.translate(40f, 40f)
                layout.draw(page.canvas)
            } finally { document.finishPage(page) }
        }
        return ByteArrayOutputStream().also { document.writeTo(it) }.toByteArray()
    } finally { document.close() }
}

internal inline fun <T> withPdfRenderer(cache: File, bytes: ByteArray, action: (PdfRenderer) -> T): T =
    bytes.inputStream().use { withPdfRenderer(cache, it, action) }

private inline fun <T> withPdfRenderer(cache: File, input: java.io.InputStream, action: (PdfRenderer) -> T): T {
    val file = File.createTempFile("pdf-page-", ".pdf", cache)
    try {
        file.outputStream().use { out ->
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                require(read > 0 && read <= 16 * 1024 * 1024 - total)
                out.write(buffer, 0, read)
                total += read
            }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            require(file.delete())
            PdfRenderer(descriptor).use(action)
        }
    } finally { if (file.exists()) file.delete() }
}

internal fun pdfFileName(supplied: String): String {
    val name = supplied.map { char ->
        if (char == '/' || char == '\\' || char.isISOControl() || Character.getType(char) == Character.FORMAT.toInt()) '_' else char
    }.joinToString("").trim().trim('.').take(80).trimEnd { it.isHighSurrogate() }.ifBlank { "document" }
    return if (name.endsWith(".pdf", true)) name else "$name.pdf"
}

private data class RenderedPage(val png: ByteArray, val jpeg: ByteArray?, val width: Int, val height: Int)

private fun renderPdfPage(page: PdfRenderer.Page, visual: Boolean): RenderedPage {
    require(page.width > 0 && page.height > 0)
    val scale = 960.0 / maxOf(page.width, page.height)
    val bitmap = createBitmap(maxOf(1, (page.width * scale).roundToInt()), maxOf(1, (page.height * scale).roundToInt()), Bitmap.Config.ARGB_8888)
    try {
        Canvas(bitmap).drawColor(Color.WHITE)
        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        fun encode(format: Bitmap.CompressFormat, quality: Int) = ByteArrayOutputStream().also {
            check(bitmap.compress(format, quality, it))
        }.toByteArray()
        val jpeg = if (visual) sequenceOf(80, 55, 35, 15).map { encode(Bitmap.CompressFormat.JPEG, it) }
            .firstOrNull { it.size <= 180_000 } else null
        return RenderedPage(encode(Bitmap.CompressFormat.PNG, 100), jpeg, bitmap.width, bitmap.height)
    } finally { bitmap.recycle() }
}
