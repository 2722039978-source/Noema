package dev.noema.app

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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.UUID

internal class ConversationImage(val mime: String, val bytes: ByteArray) {
    val isValid: Boolean get() = bytes.size in 1..MaxTurnImageBytes &&
        mime in setOf("image/jpeg", "image/png", "image/webp")
}

internal typealias ConversationImageLoader = suspend (TurnRef, ModelAttachment, Int) -> ImageBitmap?

internal fun ConversationRuntime.imageLoader(): ConversationImageLoader = { owner, image, edge ->
    readImage(owner, image)?.let { previewConversationImage(it, edge) }
}

private const val SourceEdge = 2048
private const val ThumbnailEdge = 192

internal suspend fun importConversationImage(context: Context, uri: Uri): ConversationImage = withContext(Dispatchers.IO) {
    if (uri.scheme != "content") throw IOException("Invalid image source")
    val decoded = if (Build.VERSION.SDK_INT >= 28) decodeSelectedImage(context, uri) else decodeLegacyImage(context, uri)
    encodeConversationImage(decoded ?: throw IOException("Image could not be decoded"))
}

@RequiresApi(28)
private fun decodeSelectedImage(context: Context, uri: Uri): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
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

private fun decodeLegacyImage(context: Context, uri: Uri): Bitmap? {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val bitmap = resolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply {
            inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight, SourceEdge)
        })
    } ?: return null
    val orientation = try {
        resolver.openInputStream(uri)?.use {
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
    fun release() {
        runCatching { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        eraseCameraFile(file)
    }

    companion object {
        private const val Folder = "conversation-camera"
        private val processStamp = UUID.randomUUID().toString()

        fun create(context: Context): CameraPhoto {
            val directory = File(context.cacheDir, Folder)
            check(directory.isDirectory || directory.mkdirs())
            val file = File.createTempFile("$processStamp-", ".jpg", directory)
            return try {
                CameraPhoto(context.applicationContext, file,
                    FileProvider.getUriForFile(context, "${context.packageName}.files", file))
            } catch (error: Exception) {
                eraseCameraFile(file)
                throw error
            }
        }

        fun clearStale(context: Context) {
            File(context.cacheDir, Folder).listFiles()?.filter { it.isFile && !it.name.startsWith("$processStamp-") }
                ?.forEach { file ->
                    runCatching {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                        context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                    eraseCameraFile(file)
                }
        }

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
    var selected by remember(owner) { mutableStateOf<ModelAttachment?>(null) }
    Row(modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        attachments.forEachIndexed { index, attachment ->
            val read: suspend (Int) -> ImageBitmap? = remember(owner, attachment, loader) { { edge -> loader(owner, attachment, edge) } }
            val shape = RoundedCornerShape(12.dp)
            ImageTile("预览图片 ${index + 1}", read, Modifier.size(68.dp).clip(shape)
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
                IconButton(onClick = onDismiss, modifier = Modifier.semantics { contentDescription = "关闭图片预览" }) {
                    IconGlyph(NoemaIcon.Close, color = NoemaColors.Canvas)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp)).transformable(transform),
                contentAlignment = Alignment.Center) {
                val bitmap = preview?.getOrNull()
                if (bitmap == null) Text(if (preview == null) "正在读取图片…" else "本轮图片无法读取",
                    color = NoemaColors.Canvas, style = NoemaTypography.BodySmall)
                else Image(bitmap, "本轮图片", Modifier.fillMaxSize().graphicsLayer {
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
