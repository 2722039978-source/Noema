package dev.noema.app

import androidx.compose.ui.res.stringResource

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.core.view.WindowCompat
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.skills.GalleryImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** thumbRef is supplied for card previews; null requests the scoped original asset. */
internal typealias ArtifactImageLoader = suspend (galleryId: String, assetId: String, thumbRef: String?) -> ByteArray?

internal data class LightboxModel(
    val galleryId: String,
    val items: List<GalleryImage>,
    val currentAssetId: String,
)

@Composable
internal fun ArtifactThumbnail(
    galleryId: String,
    image: GalleryImage,
    modifier: Modifier,
    onImage: ArtifactImageLoader,
) {
    ArtifactImage(galleryId, image.assetId, image.thumbRef, image.alt, modifier, onImage, ContentScale.Crop)
}

@Composable
internal fun ArtifactImage(
    galleryId: String,
    assetId: String,
    thumbRef: String?,
    alt: String,
    modifier: Modifier,
    onImage: ArtifactImageLoader,
    contentScale: ContentScale = ContentScale.Fit,
    dark: Boolean = false,
) {
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    val state by produceState<ImageLoadState>(ImageLoadState.Loading, galleryId, assetId, thumbRef, onImage) {
        value = ImageLoadState.Loading
        value = loadImage(galleryId, assetId, thumbRef, onImage)
    }
    val background = if (dark) NoemaColors.Ink else NoemaColors.Surface
    Box(modifier.background(background), contentAlignment = Alignment.Center) {
        when (val asset = state) {
            ImageLoadState.Loading -> Text(
                stringResource(R.string.ui_loading_image), style = NoemaTypography.Micro,
                color = if (dark) NoemaColors.Canvas else NoemaColors.InkMuted,
            )
            ImageLoadState.Unavailable -> Text(
                stringResource(R.string.ui_image_unavailable), style = NoemaTypography.Micro,
                color = if (dark) NoemaColors.Canvas else NoemaColors.InkMuted,
            )
            is ImageLoadState.Ready -> Image(
                asset.bitmap, alt.ifBlank { labelContext.getString(R.string.detail_image) }, Modifier.fillMaxSize(), contentScale = contentScale,
            )
        }
    }
}

@Composable
internal fun ArtifactLightboxScreen(model: LightboxModel?, onBack: () -> Unit, onImage: ArtifactImageLoader) {
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    val activity = LocalContext.current.activity()
    DisposableEffect(activity) {
        val window = activity?.window
        val bars = window?.let { WindowCompat.getInsetsController(it, it.decorView) }
        val lightStatus = bars?.isAppearanceLightStatusBars
        val lightNavigation = bars?.isAppearanceLightNavigationBars
        if (bars != null) {
            bars.isAppearanceLightStatusBars = false
            bars.isAppearanceLightNavigationBars = false
        }
        onDispose {
            if (bars != null && lightStatus != null && lightNavigation != null) {
                bars.isAppearanceLightStatusBars = lightStatus
                bars.isAppearanceLightNavigationBars = lightNavigation
            }
        }
    }
    val initialPage = model?.let { gallery -> gallery.items.indexOfFirst { it.assetId == gallery.currentAssetId } } ?: -1
    if (model == null || initialPage < 0) {
        Column(Modifier.fillMaxSize().background(NoemaColors.Ink).windowInsetsPadding(WindowInsets.safeDrawing)) {
            CloseImageButton(onBack)
            Text(stringResource(R.string.ui_this_image_was_deleted_or_is_unavailable), Modifier.padding(NoemaSpacing.Content), color = NoemaColors.Canvas)
        }
        return
    }
    key(model.galleryId, model.currentAssetId) {
        val pager = rememberPagerState(initialPage = initialPage) { model.items.size }
        val page = pager.currentPage.coerceIn(model.items.indices)
        val zoomByPage = remember { mutableStateMapOf<Int, Float>() }
        val scroll = rememberCoroutineScope()
        Column(
            Modifier.fillMaxSize().background(NoemaColors.Ink).windowInsetsPadding(WindowInsets.safeDrawing),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = NoemaSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CloseImageButton(onBack)
                Text(
                    model.items[page].alt.ifBlank { labelContext.getString(R.string.detail_image_preview) },
                    Modifier.weight(1f).padding(horizontal = NoemaSpacing.Small),
                    style = NoemaTypography.BodySmall, color = NoemaColors.Canvas,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxWidth().weight(1f),
                userScrollEnabled = (zoomByPage[page] ?: 1f) <= 1f,
                key = { model.items[it].assetId },
            ) { index ->
                ZoomableImage(model.galleryId, model.items[index], zoomByPage[index] ?: 1f, onImage) { zoom ->
                    zoomByPage[index] = zoom
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = NoemaSpacing.Content),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(enabled = page > 0, onClick = { scroll.launch { pager.animateScrollToPage(page - 1) } }) {
                    Text(stringResource(R.string.ui_previous_image), color = if (page > 0) NoemaColors.Canvas else NoemaColors.Hairline)
                }
                Text("${page + 1} / ${model.items.size}", style = NoemaTypography.Micro, color = NoemaColors.Canvas)
                TextButton(
                    enabled = page < model.items.lastIndex,
                    onClick = { scroll.launch { pager.animateScrollToPage(page + 1) } },
                ) {
                    Text(stringResource(R.string.ui_next_image), color = if (page < model.items.lastIndex) NoemaColors.Canvas else NoemaColors.Hairline)
                }
            }
        }
    }
}

@Composable
private fun CloseImageButton(onBack: () -> Unit) {
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = labelContext.getString(R.string.detail_close_image) }) {
        NavIcon(NavShape.Back, color = NoemaColors.Canvas)
    }
}

@Composable
private fun ZoomableImage(
    galleryId: String,
    image: GalleryImage,
    initialScale: Float,
    onImage: ArtifactImageLoader,
    onZoom: (Float) -> Unit,
) {
    var scale by remember(image.assetId) { mutableFloatStateOf(initialScale) }
    var offset by remember(image.assetId) { mutableStateOf(Offset.Zero) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 5f)
        val boundX = viewport.width * (scale - 1) / 2
        val boundY = viewport.height * (scale - 1) / 2
        offset = Offset(
            (offset.x + pan.x).coerceIn(-boundX, boundX),
            (offset.y + pan.y).coerceIn(-boundY, boundY),
        )
        onZoom(scale)
    }
    Box(
        Modifier.fillMaxSize().clipToBounds().onSizeChanged { viewport = it }
            .transformable(transform, canPan = { scale > 1f }),
        contentAlignment = Alignment.Center,
    ) {
        ArtifactImage(
            galleryId, image.assetId, null, image.alt,
            Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
            onImage, dark = true,
        )
    }
}

private sealed interface ImageLoadState {
    data object Loading : ImageLoadState
    data object Unavailable : ImageLoadState
    data class Ready(val bitmap: ImageBitmap) : ImageLoadState
}

private suspend fun loadImage(
    galleryId: String, assetId: String, thumbRef: String?, onImage: ArtifactImageLoader,
): ImageLoadState = withContext(Dispatchers.IO) {
    val bytes = try {
        onImage(galleryId, assetId, thumbRef)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (bytes == null || bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) return@withContext ImageLoadState.Unavailable
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192) return@withContext ImageLoadState.Unavailable
    val longSide = maxOf(bounds.outWidth, bounds.outHeight)
    val longestDecoded = if (thumbRef == null) 2880 else 512
    var sample = 1
    while (longSide / sample > longestDecoded) sample *= 2
    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    bitmap?.asImageBitmap()?.let { ImageLoadState.Ready(it) } ?: ImageLoadState.Unavailable
}

internal fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.takeUnless { it === this }?.activity()
    else -> null
}
