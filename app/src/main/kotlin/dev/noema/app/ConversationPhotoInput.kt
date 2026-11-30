package dev.noema.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import dev.noema.storage.MaxTurnImages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal class DraftPhotos {
    data class PendingCapture(val output: CameraPhoto, val resultReceived: Boolean = false)

    var images by mutableStateOf(emptyList<ConversationImage>())
    var loading by mutableStateOf(false)
    var message by mutableStateOf<String?>(null)
    var capture by mutableStateOf<PendingCapture?>(null)
    var takePicture: () -> Unit = {}
    var pickImages: () -> Unit = {}

    fun remove(image: ConversationImage) { images = images - image }

    fun replace(original: ConversationImage, cropped: ConversationImage) {
        images = images.map { if (it === original) cropped else it }
        message = null
    }
}

@Composable
internal fun rememberDraftPhotos(temporary: Boolean, canAttach: Boolean, modelSupportsImages: Boolean): DraftPhotos {
    val context = LocalContext.current.applicationContext
    val activity = LocalActivity.current as? ComponentActivity
    val photos = if (temporary) remember { DraftPhotos() } else rememberSaveable(
        saver = listSaver<DraftPhotos, Any>(
            save = { photos -> photos.capture?.let { listOf(it.output.uri, it.resultReceived) }.orEmpty() },
            restore = { saved -> DraftPhotos().apply {
                val output = (saved.getOrNull(0) as? Uri)?.let { CameraPhoto.restore(context, it) }
                if (output != null) {
                    capture = DraftPhotos.PendingCapture(output, resultReceived = saved.getOrNull(1) == true)
                    loading = capture?.resultReceived == true
                } else {
                    message = "拍摄的图片已失效，请重新拍照"
                }
            } },
        ),
    ) { DraftPhotos() }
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
    fun releaseCapture(capture: CameraPhoto) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) { capture.release() }
    }

    suspend fun importCameraResult(read: suspend () -> ConversationImage) {
        photos.loading = true
        try {
            val imported = try {
                read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            // Do not consume a result after this activity has saved its state for recreation.
            activity?.lifecycle?.currentStateFlow?.first { it.isAtLeast(Lifecycle.State.STARTED) }
            if (imported != null) {
                photos.images += imported
            } else {
                photos.message = "无法读取或压缩本次拍摄的图片，每张处理后须小于 4 MiB"
            }
        } finally {
            photos.loading = false
        }
    }
    photos.pickImages = {
        if (allowed()) {
            try { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch (_: Exception) { photos.message = "无法打开系统相册选图" }
        }
    }
    if (temporary) {
        val camera = rememberLauncherForActivityResult(remember { ActivityResultContracts.TakePicturePreview() }) { bitmap ->
            if (bitmap == null) photos.loading = false
            else scope.launch(start = CoroutineStart.UNDISPATCHED) { importCameraResult { importConversationImage(bitmap) } }
        }
        photos.takePicture = {
            if (allowed()) {
                photos.loading = true
                try { camera.launch(null) }
                catch (_: Exception) {
                    photos.loading = false
                    photos.message = "无法打开系统相机"
                }
            }
        }
    } else {
        val camera = rememberLauncherForActivityResult(remember { PrivateTakePicture() }) { saved ->
            val capture = photos.capture ?: return@rememberLauncherForActivityResult
            if (capture.resultReceived) return@rememberLauncherForActivityResult
            if (saved) {
                photos.loading = true
                photos.capture = capture.copy(resultReceived = true)
            } else {
                photos.capture = null
                releaseCapture(capture.output)
            }
        }
        val capture = photos.capture
        LaunchedEffect(capture) {
            if (capture?.resultReceived == true) {
                importCameraResult(capture.output::awaitImage)
                photos.capture = null
                capture.output.release()
            }
        }
        photos.takePicture = {
            if (allowed()) {
                try {
                    val capture = CameraPhoto.create(context)
                    photos.capture = DraftPhotos.PendingCapture(capture)
                    camera.launch(capture.uri)
                } catch (_: Exception) {
                    photos.capture?.output?.let(::releaseCapture)
                    photos.capture = null
                    photos.message = "无法打开系统相机"
                }
            }
        }
    }
    DisposableEffect(photos) {
        onDispose {
            photos.images = emptyList()
            // The saved URI owns the file when Android destroys an unfinished activity.
            val recreating = activity != null && !activity.isFinishing && (
                activity.isChangingConfigurations || activity.isDestroyed || activity.lifecycle.currentState == Lifecycle.State.DESTROYED
            )
            if (!recreating) {
                photos.capture?.output?.let(::releaseCapture)
                photos.capture = null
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
