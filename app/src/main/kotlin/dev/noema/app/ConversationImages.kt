package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.FileProvider
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import dev.noema.agent.ModelAttachment
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.skills.TurnRef
import dev.noema.storage.MaxTurnImageBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class ConversationImage(val mime: String, val bytes: ByteArray, val displayName: String? = null) {
    val isValid: Boolean get() = bytes.size in 1..MaxTurnImageBytes &&
        (mime in dev.noema.agent.GeminiAudioMimeTypes || mime in setOf("image/jpeg", "image/png", "image/webp", "application/pdf", "text/plain"))
}

internal typealias ConversationImageLoader = suspend (TurnRef, ModelAttachment, Int) -> ImageBitmap?

internal fun ConversationRuntime.imageLoader(): ConversationImageLoader = { owner, image, edge ->
    readImage(owner, image)?.let { previewConversationImage(it, edge) }
}

private const val SourceEdge = 2048
private const val ThumbnailEdge = 192

internal suspend fun importConversationImage(context: Context, uri: Uri): ConversationImage = withContext(Dispatchers.IO) {
    if (uri.scheme != "content") throw IOException("Invalid image source")
    val decoded = if (Build.VERSION.SDK_INT >= 28) decodeSelectedImage(ImageDecoder.createSource(context.contentResolver, uri))
        else decodeLegacyImage { context.contentResolver.openInputStream(uri) }
    encodeConversationImage(decoded ?: throw IOException("Image could not be decoded"))
}

internal suspend fun importConversationImage(bitmap: Bitmap): ConversationImage = try {
    withContext(Dispatchers.IO) { encodeConversationImage(bitmap) }
} finally {
    if (!bitmap.isRecycled) bitmap.recycle()
}

internal suspend fun cropConversationImage(image: ConversationImage, drawArea: Rect, overlay: Rect): ConversationImage =
    withContext(Dispatchers.Default) {
        val original = BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size)
            ?: throw IOException("Image could not be decoded")
        try {
            val crop = sourceCropBounds(drawArea, overlay, IntSize(original.width, original.height))
                ?: throw IOException("Image crop is empty")
            if (crop.width == original.width && crop.height == original.height) return@withContext image
            encodeConversationImage(Bitmap.createBitmap(original, crop.left, crop.top, crop.width, crop.height))
        } finally {
            original.recycle()
        }
    }

@RequiresApi(28)
private fun decodeSelectedImage(source: ImageDecoder.Source): Bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val width = info.size.width
        val height = info.size.height
        val longest = maxOf(width, height)
        require(width > 0 && height > 0)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (longest > SourceEdge) decoder.setTargetSize(
            ((width.toLong() * SourceEdge) / longest).toInt().coerceAtLeast(1),
            ((height.toLong() * SourceEdge) / longest).toInt().coerceAtLeast(1),
        )
    }

/** External shares may come from a streaming provider. Bound input bytes before the decoder sees them. */
internal suspend fun importSharedImage(context: Context, uri: Uri): ConversationImage = withContext(Dispatchers.IO) {
    val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val n = input.read(buffer)
            if (n < 0) break
            require(n > 0 && output.size() + n <= 4 * MaxTurnImageBytes)
            output.write(buffer, 0, n)
        }
        output.toByteArray()
    }
    val bitmap = if (Build.VERSION.SDK_INT >= 28) decodeSelectedImage(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes)))
        else decodeLegacyImage { bytes.inputStream() }
    encodeConversationImage(requireNotNull(bitmap))
}

private fun decodeLegacyImage(open: () -> java.io.InputStream?): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val bitmap = open()?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply {
            inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, SourceEdge)
        })
    } ?: return null
    val orientation = try {
        open()?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    } catch (_: IOException) { null }
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.setRotate(-90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
    }
    return if (matrix.isIdentity) bitmap else try {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    } finally {
        bitmap.recycle()
    }
}

/** Re-encoding removes metadata and never carries the user's original URI into the model request. */
private fun encodeConversationImage(decoded: Bitmap): ConversationImage {
    var bitmap = decoded
    val transparent = bitmap.hasAlpha()
    val format = if (transparent) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
    val mime = if (transparent) "image/png" else "image/jpeg"
    try {
        repeat(5) { step ->
            val output = ByteArrayOutputStream()
            if (!bitmap.compress(format, 88 - step * 8, output)) throw IOException("Image re-encoding failed")
            if (output.size() in 1..MaxTurnImageBytes) return ConversationImage(mime, output.toByteArray())
            val reduced = bitmap.scale((bitmap.width * .72f).toInt().coerceAtLeast(1),
                (bitmap.height * .72f).toInt().coerceAtLeast(1))
            if (reduced !== bitmap) {
                bitmap.recycle()
                bitmap = reduced
            }
        }
        throw IOException("Image exceeds transfer limit")
    } finally {
        bitmap.recycle()
    }
}

internal suspend fun previewConversationImage(bytes: ByteArray, edge: Int): ImageBitmap? = withContext(Dispatchers.Default) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
        inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, edge)
    })?.asImageBitmap()
}

private fun imageSampleSize(width: Int, height: Int, edge: Int): Int {
    require(edge > 0)
    val longest = maxOf(width, height)
    var sample = 1
    while (longest / sample > edge) sample *= 2
    return sample
}

internal class CameraPhoto private constructor(private val context: Context, private val file: File, val uri: Uri) {
    suspend fun awaitImage(): ConversationImage {
        val decode = pendingDecodes.computeIfAbsent(uri) {
            importScope.async(start = CoroutineStart.LAZY) { importConversationImage(context, uri) }
        }
        return try {
            decode.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("Camera output was released", cancelled)
        }
    }

    suspend fun release() = withContext(NonCancellable + Dispatchers.IO) {
        val decode = pendingDecodes.put(uri, releasing)
        if (decode === releasing) return@withContext
        try {
            decode?.cancelAndJoin()
            runCatching { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
            eraseCameraFile(file)
        } finally {
            pendingDecodes.remove(uri, releasing)
        }
    }

    companion object {
        private const val Folder = "conversation-camera"
        private const val PendingLifetimeMillis = 60 * 60 * 1000L
        private val outputName = Regex("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}-[0-9]{1,19}\\.jpg")
        // Within one process a recreated activity awaits the same decoder for its saved URI.
        private val importScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val pendingDecodes = ConcurrentHashMap<Uri, Deferred<ConversationImage>>()
        private val releasing = CompletableDeferred<ConversationImage>().apply { cancel() }

        fun create(context: Context): CameraPhoto {
            val directory = checkNotNull(cameraFolder(context))
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            val file = File.createTempFile("${UUID.randomUUID()}-", ".jpg", directory)
            return try {
                CameraPhoto(context.applicationContext, file, cameraUri(context, file))
            } catch (error: Exception) {
                eraseCameraFile(file)
                throw error
            }
        }

        fun restore(context: Context, uri: Uri): CameraPhoto? {
            if (uri.scheme != "content" || uri.authority != "${context.packageName}.files") return null
            if (pendingDecodes[uri] === releasing) return null
            val name = uri.lastPathSegment ?: return null
            val directory = cameraFolder(context) ?: return null
            val file = cameraFile(directory, name) ?: return null
            if (!isRecent(file)) return null
            val expected = runCatching { cameraUri(context, file) }.getOrNull()
            return if (uri == expected) CameraPhoto(context.applicationContext, file, uri) else null
        }

        suspend fun clearStale(context: Context) {
            val directory = cameraFolder(context) ?: return
            directory.list()?.forEach { name ->
                val file = cameraFile(directory, name) ?: return@forEach
                if (isRecent(file)) return@forEach
                val uri = runCatching { cameraUri(context, file) }.getOrNull()
                if (uri == null) eraseCameraFile(file) else CameraPhoto(context, file, uri).release()
            }
        }

        // The camera may start a replacement process before it delivers the activity result.
        private fun isRecent(file: File): Boolean {
            val modified = file.lastModified()
            return modified > 0 && System.currentTimeMillis() - modified in 0..PendingLifetimeMillis
        }

        private fun cameraFolder(context: Context): File? = runCatching {
            File(context.cacheDir.canonicalFile, Folder).takeIf { it.canonicalFile == it }
        }.getOrNull()

        private fun cameraFile(directory: File, name: String): File? {
            if (!outputName.matches(name)) return null
            return runCatching { File(directory, name).takeIf { it.canonicalFile == it && it.isFile } }.getOrNull()
        }

        private fun cameraUri(context: Context, file: File): Uri =
            FileProvider.getUriForFile(context, "${context.packageName}.files", file)

        private fun eraseCameraFile(file: File) {
            try {
                if (file.isFile) RandomAccessFile(file, "rw").use { output ->
                    var remaining = output.length()
                    val zeros = ByteArray(64 * 1024)
                    while (remaining > 0) {
                        val count = minOf(remaining, zeros.size.toLong()).toInt()
                        output.write(zeros, 0, count)
                        remaining -= count
                    }
                    output.fd.sync()
                    output.setLength(0)
                }
            } catch (_: IOException) {
                // Always unlink the temporary entry, even when overwriting fails.
            } finally {
                file.delete()
            }
        }
    }
}

@Composable
internal fun ConversationAttachmentStrip(
    attachments: List<ModelAttachment>, owner: TurnRef, loader: ConversationImageLoader, modifier: Modifier = Modifier,
) {
    val labelContext = LocalContext.current
    var selected by remember(owner) { mutableStateOf<ModelAttachment?>(null) }
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        attachments.forEachIndexed { index, attachment ->
            val read: suspend (Int) -> ImageBitmap? = remember(owner, attachment, loader) { { edge -> loader(owner, attachment, edge) } }
            val shape = RoundedCornerShape(12.dp)
            if (!attachment.mime.startsWith("image/")) {
                Text(when (attachment.mime) {
                    "application/pdf" -> labelContext.getString(R.string.label_pdf_attachment)
                    in dev.noema.agent.GeminiAudioMimeTypes -> labelContext.getString(R.string.label_audio_attachment)
                    else -> labelContext.getString(R.string.label_text_attachment)
                }, style = NoemaTypography.BodySmall)
                return@forEachIndexed
            }
            ImageTile(labelContext.getString(R.string.detail_preview_image, index + 1), read, Modifier.size(68.dp).clip(shape)
                .border(NoemaSpacing.Hairline, NoemaColors.Hairline, shape)
                .clickable { selected = attachment })
        }
    }
    val attachment = selected
    if (attachment != null) {
        val read: suspend (Int) -> ImageBitmap? = remember(owner, attachment, loader) { { edge -> loader(owner, attachment, edge) } }
        ConversationImageLightbox(read) { selected = null }
    }
}

@Composable
internal fun ImageTile(label: String, read: suspend (Int) -> ImageBitmap?, modifier: Modifier = Modifier) {
    val preview by produceState<ImageBitmap?>(null, read) { value = loadPreview(read, ThumbnailEdge) }
    Box(modifier.background(NoemaColors.CanvasMuted), contentAlignment = Alignment.Center) {
        val bitmap = preview
        if (bitmap != null) Image(bitmap, label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else IconGlyph(NoemaIcon.Image, color = NoemaColors.InkMuted, contentDescription = label)
    }
}

@Composable
private fun ConversationImageLightbox(read: suspend (Int) -> ImageBitmap?, onDismiss: () -> Unit) {
    val labelContext = LocalContext.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = SecureFlagPolicy.Inherit)) {
        val preview by produceState<Result<ImageBitmap?>?>(null, read) {
            value = Result.success(loadPreview(read, SourceEdge))
        }
        var zoom by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        val transform = rememberTransformableState { change, move, _ ->
            zoom = (zoom * change).coerceIn(1f, 4f)
            pan = if (zoom == 1f) Offset.Zero else pan + move
        }
        Column(Modifier.fillMaxSize().background(NoemaColors.Ink).padding(NoemaSpacing.Content)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = labelContext.getString(R.string.label_close_image_preview) }) {
                    IconGlyph(NoemaIcon.Close, color = NoemaColors.Canvas)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp)).transformable(transform),
                contentAlignment = Alignment.Center) {
                val bitmap = preview?.getOrNull()
                if (bitmap == null) Text(if (preview == null) labelContext.getString(R.string.label_reading_image) else labelContext.getString(R.string.label_unable_to_read_this_turn_s_images),
                    color = NoemaColors.Canvas, style = NoemaTypography.BodySmall)
                else Image(bitmap, labelContext.getString(R.string.label_images_for_this_turn), Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom
                    scaleY = zoom
                    translationX = pan.x
                    translationY = pan.y
                }, contentScale = ContentScale.Fit)
            }
        }
    }
}

private suspend fun loadPreview(read: suspend (Int) -> ImageBitmap?, edge: Int): ImageBitmap? = try {
    read(edge)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
