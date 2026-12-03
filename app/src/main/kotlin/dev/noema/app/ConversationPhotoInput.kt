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
    var pickDocument: () -> Unit = {}

    fun remove(image: ConversationImage) { images = images - image }

    fun replace(original: ConversationImage, cropped: ConversationImage) {
        images = images.map { if (it === original) cropped else it }
        message = null
    }
}

@Composable
internal fun rememberDraftPhotos(temporary: Boolean, canAttach: Boolean, modelSupportsImages: Boolean, model: dev.noema.agent.ModelCapabilities? = null): DraftPhotos {
    val labelContext = LocalContext.current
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
                    message = labelContext.getString(R.string.label_the_photo_expired_take_another_photo)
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
            !supported -> labelContext.getString(R.string.label_image_input_is_disabled_choose_a_model)
            photos.images.size >= MaxTurnImages -> labelContext.getString(R.string.detail_remove_an_image_first_the_limit_is_per_turn, MaxTurnImages)
            else -> null
        }
        return photos.message == null
    }

    val album = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MaxTurnImages)) { uris ->
        if (uris.isEmpty() || !allowed()) return@rememberLauncherForActivityResult
        val unique = uris.distinct()
        if (photos.images.size + unique.size > MaxTurnImages) {
            photos.message = labelContext.getString(R.string.detail_choose_up_to_images_per_turn, MaxTurnImages)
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
                photos.message = labelContext.getString(R.string.label_could_not_read_or_compress_the_selected)
            } finally {
                photos.loading = false
            }
        }
    }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && canUse && !photos.loading && photos.images.size < MaxTurnImages) scope.launch {
            photos.loading = true
            try {
                val file = importConversationDocument(context, uri)
                if (!supportsUserAttachment(file.mime, model)) photos.message = labelContext.getString(R.string.label_this_model_does_not_support_this_attachment)
                else { photos.images += file; photos.message = null }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { photos.message = labelContext.getString(R.string.label_could_not_read_this_file_attach_a) }
            finally { photos.loading = false }
        }
    }
    photos.pickDocument = {
        if (photos.images.size >= MaxTurnImages) photos.message = labelContext.getString(R.string.detail_choose_up_to_attachments_per_turn, MaxTurnImages)
        else if (canUse && !photos.loading) {
            try { document.launch(arrayOf("*/*")) } catch (_: Exception) { photos.message = labelContext.getString(R.string.label_unable_to_open_the_system_file_picker) }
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
                photos.message = labelContext.getString(R.string.label_could_not_read_or_compress_the_captured)
            }
        } finally {
            photos.loading = false
        }
    }
    photos.pickImages = {
        if (allowed()) {
            try { album.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            catch (_: Exception) { photos.message = labelContext.getString(R.string.label_unable_to_open_the_system_photo_picker) }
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
                    photos.message = labelContext.getString(R.string.label_unable_to_open_the_system_camera)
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
                    photos.message = labelContext.getString(R.string.label_unable_to_open_the_system_camera)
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
