package dev.noema.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.skills.CardReadResult
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.PreviewKind
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.PayloadKind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import dev.noema.storage.fileCard
import dev.noema.workspace.WorkspaceDiff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

internal fun Context.verifiedFileUri(file: File): Uri =
    FileProvider.getUriForFile(this, "$packageName.files", file)

internal fun NoemaApplication.artifactImages(): ArtifactImageLoader = { gallery, asset, thumb ->
    artifactAttempt { artifacts.galleryImage(gallery, asset, thumb)?.bytes }.getOrNull()
}

@Composable
internal fun LibraryRoute(app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit) {
    val files by remember(app) { app.artifacts.libraryFiles() }.collectAsStateWithLifecycle(emptyList())
    val cards by remember(app) { app.persistentSessions.cardsOfKinds(PayloadKind.ImageGallery, PayloadKind.VectorChart).flowOn(Dispatchers.Default) }.collectAsStateWithLifecycle(emptyList())
    val images = remember(app) { app.artifactImages() }
    val items = remember(files, cards) {
        files.map { (record, title) -> LibraryCardItem(record.artifactId, record.name, title, record.fileCard()) } +
            cards.mapNotNull { (title, record) ->
                when (val payload = record.card.payload) {
                    is SkillUiPayload.ImageGallery -> LibraryCardItem(payload.galleryId, payload.items.first().alt, title, payload)
                    is SkillUiPayload.VectorChart -> LibraryCardItem(payload.artifactId, payload.title, title, payload)
                    else -> null
                }
            }
    }
    ArtifactLibraryScreen(items, onBack, onOpen, images) { query ->
        app.database.searchDao().artifacts(query, Int.MAX_VALUE, 0).mapTo(hashSetOf()) { it.artifactId }
    }
}

@Composable
internal fun ArtifactRoute(
    destination: DeepLinkTarget.ArtifactPreview, app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit,
) {
    val labelContext = LocalContext.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val images = remember(app) { app.artifactImages() }
    var loaded by remember(destination) { mutableStateOf(false) }
    var model by remember(destination) { mutableStateOf<ArtifactPreviewModel?>(null) }
    var feedback by remember(destination) { mutableStateOf<String?>(null) }
    LaunchedEffect(destination) {
        model = artifactAttempt { loadArtifact(app, destination.artifactId) }.getOrNull()
        loaded = true
    }
    if (!loaded) { RouteLoading(onBack); return }
    ArtifactPreviewScreen(
        model, onBack, onOpen, onExternalOpen = {
            scope.launch {
                feedback = artifactAttempt {
                    val (file, mime) = app.artifacts.exportVerified(destination.artifactId)
                        ?: return@artifactAttempt labelContext.getString(R.string.label_file_read_back_verification_failed)
                    val uri = context.verifiedFileUri(file)
                    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .apply { clipData = ClipData.newRawUri("Noema", uri) }
                    try {
                        context.startActivity(intent)
                        null
                    } catch (_: ActivityNotFoundException) {
                        labelContext.getString(R.string.label_no_installed_app_can_open_this_format)
                    }
                }.getOrElse { labelContext.getString(R.string.label_file_could_not_be_opened) }
            }
        }, onImage = images, feedback = feedback, fileActions = {
            model?.file?.let { file -> PrivateFileActions(app, file, onBack) { feedback = it } }
        },
    )
}

@Composable
internal fun LightboxRoute(destination: DeepLinkTarget.Lightbox, app: NoemaApplication, onBack: () -> Unit) {
    val images = remember(app) { app.artifactImages() }
    var loaded by remember(destination) { mutableStateOf(false) }
    var model by remember(destination) { mutableStateOf<LightboxModel?>(null) }
    LaunchedEffect(destination) {
        model = artifactAttempt {
            val gallery = app.storedCards().mapNotNull { it.card.payload as? SkillUiPayload.ImageGallery }
                .firstOrNull { it.galleryId == destination.galleryId && it.items.any { image -> image.assetId == destination.assetId } }
            gallery?.let { LightboxModel(it.galleryId, it.items, destination.assetId) }
        }.getOrNull()
        loaded = true
    }
    if (!loaded) { RouteLoading(onBack); return }
    ArtifactLightboxScreen(model, onBack, images)
}

private suspend fun loadArtifact(app: NoemaApplication, id: String): ArtifactPreviewModel? {
    if (id.startsWith("memory-receipt-")) {
        val card = (app.persistentSessions.latestCard(id) as? CardReadResult.Available)?.card ?: return null
        val file = card.payload as? SkillUiPayload.DeliverableFile ?: return null
        if (!card.skillId.startsWith("memory.") || file.artifactId != id) return null
        val text = memoryReceiptText(card.skillId, card.callId)
        val bytes = text.encodeToByteArray()
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        if (file.sha256 != hash || file.byteCount != bytes.size.toLong()) return null
        return ArtifactPreviewModel(file.displayName, ArtifactPreviewContent.Text(text), file, DeepLinkTarget.TurnAudit(card.turnId, card.callId))
    }
    val artifact = app.artifacts.open(id)
    if (artifact != null) {
        val file = artifact.entry.fileCard()
        val html = isHtmlPreview(file.displayName, file.mime)
        val preview = if (file.mime == SearchResultsMime) {
            decodeSearchResults(artifact.bytes)?.let(ArtifactPreviewContent::SearchResults) ?: ArtifactPreviewContent.Binary
        } else officePreview(file.mime, artifact.bytes) ?: when {
            file.previewKind == PreviewKind.Image ->
                artifact.entry.galleryId?.let { ArtifactPreviewContent.Image(it, id) } ?: ArtifactPreviewContent.Binary
            else -> withContext(Dispatchers.Default) {
                val truncated = artifact.bytes.size > SourceFilePreviewMaxBytes
                val previewBytes = if (truncated) artifact.bytes.copyOf(SourceFilePreviewMaxBytes) else artifact.bytes
                val decoded = WorkspaceDiff.readText(previewBytes)
                val text = decoded ?: if (file.previewKind == PreviewKind.Text) previewBytes.decodeToString() else null
                text?.let { ArtifactPreviewContent.Text(it, html && !truncated && decoded != null, truncated) }
                    ?: ArtifactPreviewContent.Binary
            }
        }
        return ArtifactPreviewModel(file.displayName, preview, file,
            DeepLinkTarget.TurnAudit(artifact.entry.turnId, artifact.entry.callId), artifact.entry.opId, canOpenExternally = true)
    }
    val chart = app.storedCards().firstOrNull { (it.card.payload as? SkillUiPayload.VectorChart)?.artifactId == id }?.card ?: return null
    val payload = chart.payload as SkillUiPayload.VectorChart
    return ArtifactPreviewModel(payload.title, ArtifactPreviewContent.Chart(payload),
        audit = DeepLinkTarget.TurnAudit(chart.turnId, chart.callId))
}

private suspend fun NoemaApplication.storedCards(): List<CardReadResult.Available> =
    persistentSessions.cardsOfKinds(PayloadKind.ImageGallery, PayloadKind.VectorChart).first().map { it.second }

private suspend fun <T> artifactAttempt(operation: suspend () -> T): Result<T> = try {
    Result.success(operation())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}
