package dev.noema.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.noema.storage.MaxTurnImages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class DraftPhotos {
    var images by mutableStateOf(emptyList<ConversationImage>())
    var loading by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var capture: CameraPhoto? = null
    var takePicture: () -> Unit = {}
    var pickImages: () -> Unit = {}

    fun remove(image: ConversationImage) { images = images - image }
}

@Composable
internal fun rememberDraftPhotos(canAttach: Boolean, modelSupportsImages: Boolean): DraftPhotos {
    val context = LocalContext.current.applicationContext
    val photos = remember { DraftPhotos() }
    val canUse by rememberUpdatedState(canAttach)
    val supported by rememberUpdatedState(modelSupportsImages)
    val scope = rememberCoroutineScope()

    fun allowed(): Boolean {
        if (!canUse || photos.loading || photos.capture != null) return false
        photos.message = when {
            !supported -> "当前模型未启用图片输入，请切换支持图片的模型"
            photos.images.size >= MaxTurnImages -> "每轮最多 $MaxTurnImages 张图片，请先移除一张"
            else -> null
        }
        return photos.message == null
    }

    val album = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MaxTurnImages)) { uris ->
        if (uris.isEmpty() || !allowed()) return@rememberLauncherForActivityResult
        val unique = uris.distinct()
        if (photos.images.size + unique.size > MaxTurnImages) {
            photos.message = "每轮最多 $MaxTurnImages 张图片，请减少选图数量"
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            photos.loading = true
            try {
                val imported = unique.map { importConversationImage(context, it) }
                photos.images += imported
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                photos.message = "无法读取或压缩所选图片，每张处理后须小于 4 MiB"
            } finally {
                photos.loading = false
            }
        }
    }
    val camera = rememberLauncherForActivityResult(remember { PrivateTakePicture() }) { saved ->
        val capture = photos.capture ?: return@rememberLauncherForActivityResult
        photos.capture = null
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            photos.loading = true
            var imported: ConversationImage? = null
            try {
                if (saved) imported = importConversationImage(context, capture.uri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                photos.message = "无法读取或压缩本次拍摄的图片，每张处理后须小于 4 MiB"
            } finally {
                withContext(NonCancellable + Dispatchers.IO) { capture.release() }
                photos.loading = false
            }
            if (imported != null) photos.images += imported
        }
    }
    photos.pickImages = {
        if (allowed()) {
            try { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch (_: Exception) { photos.message = "无法打开系统相册选图" }
        }
    }
    photos.takePicture = {
        if (allowed()) {
            try {
                val capture = CameraPhoto.create(context)
                photos.capture = capture
                camera.launch(capture.uri)
            } catch (_: Exception) {
                val capture = photos.capture
                photos.capture = null
                if (capture != null) {
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        withContext(NonCancellable + Dispatchers.IO) { capture.release() }
                    }
                }
                photos.message = "无法打开系统相机"
            }
        }
    }
    DisposableEffect(photos) {
        onDispose {
            val capture = photos.capture
            photos.capture = null
            photos.images = emptyList()
            if (capture != null) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable + Dispatchers.IO) { capture.release() }
                }
            }
        }
    }
    return photos
}

private class PrivateTakePicture : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
        clipData = ClipData.newRawUri("Noema camera output", input)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }
}
