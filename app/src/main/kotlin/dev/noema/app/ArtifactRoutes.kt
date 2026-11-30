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
import dev.noema.storage.StoredConversation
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
    val liveFiles by remember(app) { app.artifacts.recentFiles() }.collectAsStateWithLifecycle(emptyList())
    var history by remember { mutableStateOf<List<StoredConversation>>(emptyList()) }
    LaunchedEffect(liveFiles) {
        history = artifactAttempt { app.persistentSessions.history() }.getOrDefault(emptyList())
    }
    val images = remember(app) { app.artifactImages() }
    val items = remember(history, liveFiles) {
        val titles = history.flatMap { chat -> chat.turns.map { it.scope.turn.turnId to chat.title } }.toMap()
        val projected = history.flatMap { chat ->
            chat.turns.flatMap { turn ->
                turn.cards.filterIsInstance<CardReadResult.Available>().mapNotNull { record ->
                    val card = record.card
                    when (val payload = card.payload) {
                        is SkillUiPayload.ImageGallery -> LibraryCardItem(payload.galleryId, payload.items.first().alt, chat.title, payload)
                        is SkillUiPayload.VectorChart -> LibraryCardItem(payload.artifactId, payload.title, chat.title, payload)
                        is SkillUiPayload.CodeDiffSummary -> LibraryCardItem(card.cardId, "工作区改动", chat.title, payload)
                        else -> null
                    }
                }
            }
        }
        liveFiles.map { record -> LibraryCardItem(record.artifactId, record.name, titles[record.turnId], record.fileCard()) } + projected
    }
    ArtifactLibraryScreen(items, onBack, onOpen, images)
}

@Composable
internal fun ArtifactRoute(
    destination: DeepLinkTarget.ArtifactPreview, app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val images = remember(app) { app.artifactImages() }
    var model by remember(destination) { mutableStateOf<ArtifactPreviewModel?>(null) }
    var feedback by remember(destination) { mutableStateOf<String?>(null) }
    LaunchedEffect(destination) {
        model = artifactAttempt { loadArtifact(app, destination.artifactId) }.getOrNull()
    }
    ArtifactPreviewScreen(
        model, onBack, onOpen, onExternalOpen = {
            scope.launch {
                feedback = artifactAttempt {
                    val (file, mime) = app.artifacts.exportVerified(destination.artifactId)
                        ?: return@artifactAttempt "文件回读校验失败"
                    val uri = context.verifiedFileUri(file)
                    val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        .apply { clipData = ClipData.newRawUri("Noema", uri) }
                    try {
                        context.startActivity(intent)
                        null
                    } catch (_: ActivityNotFoundException) {
                        "本机没有能打开此格式的应用"
                    }
                }.getOrElse { "文件暂时无法打开" }
            }
        }, onImage = images, feedback = feedback,
    )
}

@Composable
internal fun LightboxRoute(destination: DeepLinkTarget.Lightbox, app: NoemaApplication, onBack: () -> Unit) {
    val images = remember(app) { app.artifactImages() }
    var model by remember(destination) { mutableStateOf<LightboxModel?>(null) }
    LaunchedEffect(destination) {
        model = artifactAttempt {
            val gallery = app.storedCards().mapNotNull { it.card.payload as? SkillUiPayload.ImageGallery }
                .firstOrNull { it.galleryId == destination.galleryId && it.items.any { image -> image.assetId == destination.assetId } }
            gallery?.let { LightboxModel(it.galleryId, it.items, destination.assetId) }
        }.getOrNull()
    }
    ArtifactLightboxScreen(model, onBack, images)
}

private suspend fun loadArtifact(app: NoemaApplication, id: String): ArtifactPreviewModel? {
    val artifact = app.artifacts.open(id)
    if (artifact != null) {
        val file = artifact.entry.fileCard()
        val html = isHtmlPreview(file.displayName, file.mime)
        val preview = officePreview(file.mime, artifact.bytes) ?: when {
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
    persistentSessions.history().flatMap { c -> c.turns.flatMap { t -> t.cards.filterIsInstance<CardReadResult.Available>() } }

private suspend fun <T> artifactAttempt(operation: suspend () -> T): Result<T> = try {
    Result.success(operation())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(failure)
}
