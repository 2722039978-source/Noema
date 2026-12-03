/*
 * Adapted from Compose-Cropper, Copyright (c) 2022 Smart Tool Factory (MIT).
 * ImageCropper.kt / ImageCropperImpl and the rectangular overlay drawing.
 */
package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ConversationCropDialog(
    image: ConversationImage, onCancel: () -> Unit, onApply: (ConversationImage) -> Unit,
) {
    val labelContext = LocalContext.current
    val preview by produceState<CropPreview?>(null, image) {
        val bitmap = try { previewConversationImage(image.bytes, 2048) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        value = CropPreview(bitmap)
    }
    var viewport by remember(image) { mutableStateOf(IntSize.Zero) }
    val bitmap = preview?.bitmap
    val area = if (bitmap != null) fitCropImage(IntSize(bitmap.width, bitmap.height), viewport) else Rect.Zero
    var selection by remember(image, area) { mutableStateOf(initialSelection(area)) }
    var applying by remember(image) { mutableStateOf(false) }
    var error by remember(image) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Dialog(onDismissRequest = { if (!applying) onCancel() },
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit)) {
        Surface(
            modifier = Modifier.widthIn(max = 660.dp).fillMaxWidth(.94f).fillMaxHeight(.88f),
            shape = NoemaShapes.Floating,
            color = NoemaColors.Surface,
        ) {
            Column(Modifier.padding(NoemaSpacing.Content), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                Text(stringResource(R.string.ui_crop_image), color = NoemaColors.Ink, style = NoemaTypography.Title)
                Box(Modifier.fillMaxWidth().weight(1f).background(NoemaColors.Ink).onSizeChanged { viewport = it },
                    contentAlignment = Alignment.Center) {
                    when {
                        bitmap != null && !area.isEmpty -> Canvas(
                            Modifier.fillMaxSize().semantics {
                                sourceCropBounds(area, selection, IntSize(bitmap.width, bitmap.height))?.let { bounds ->
                                    stateDescription = labelContext.getString(R.string.crop_dimensions, bounds.width, bounds.height, bounds.left, bounds.top)
                                }
                                if (!applying) {
                                    fun adjust(label: Int, region: CropRegion, dx: Float, dy: Float) =
                                        CustomAccessibilityAction(labelContext.getString(label)) {
                                            val next = CropDrag(selection, region).move(Offset(area.width * dx, area.height * dy), area, 2f)
                                            (selection != next).also { selection = next }
                                        }
                                    customActions = listOf(
                                        adjust(R.string.crop_left, CropRegion.Inside, -.05f, 0f),
                                        adjust(R.string.crop_right, CropRegion.Inside, .05f, 0f),
                                        adjust(R.string.crop_up, CropRegion.Inside, 0f, -.05f),
                                        adjust(R.string.crop_down, CropRegion.Inside, 0f, .05f),
                                        adjust(R.string.crop_wider, CropRegion.BottomRight, .05f, 0f),
                                        adjust(R.string.crop_narrower, CropRegion.BottomRight, -.05f, 0f),
                                        adjust(R.string.crop_taller, CropRegion.BottomRight, 0f, .05f),
                                        adjust(R.string.crop_shorter, CropRegion.BottomRight, 0f, -.05f),
                                    )
                                }
                                contentDescription = labelContext.getString(R.string.label_drag_the_corners_to_resize_the_crop)
                            }.pointerInput(area, applying) {
                                if (!applying) {
                                    var drag: CropDrag? = null
                                    var delta = Offset.Zero
                                    val handleSize = 24.dp.toPx()
                                    detectDragGestures(
                                        onDragStart = { point ->
                                            delta = Offset.Zero
                                            drag = beginCropDrag(selection, point,
                                                handleSize.coerceAtMost(minOf(selection.width, selection.height) / 3))
                                        },
                                        onDrag = { change, amount ->
                                            drag?.let {
                                                delta += amount
                                                selection = it.move(delta, area, handleSize * 2)
                                                change.consume()
                                            }
                                        },
                                    )
                                }
                            },
                        ) {
                            drawImage(bitmap, dstOffset = IntOffset(area.left.toInt(), area.top.toInt()),
                                dstSize = IntSize(area.width.toInt(), area.height.toInt()))
                            cropOverlay(area, selection)
                        }
                        preview == null || bitmap != null -> CircularProgressIndicator(color = NoemaColors.Canvas)
                        else -> Text(stringResource(R.string.ui_unable_to_open_this_image), color = NoemaColors.Canvas, style = NoemaTypography.Body)
                    }
                }
                error?.let { Text(it, color = NoemaColors.Danger, style = NoemaTypography.BodySmall) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel, enabled = !applying) { Text(stringResource(R.string.ui_cancel)) }
                    TextButton(onClick = { selection = initialSelection(area) }, enabled = !area.isEmpty && !applying) {
                        Text(stringResource(R.string.ui_reset))
                    }
                    TextButton(enabled = !selection.isEmpty && !applying, onClick = {
                        val chosen = selection
                        applying = true
                        error = null
                        scope.launch {
                            try {
                                onApply(cropConversationImage(image, area, chosen))
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                error = labelContext.getString(R.string.label_unable_to_save_the_crop_try_again)
                            } finally {
                                applying = false
                            }
                        }
                    }) { Text(if (applying) labelContext.getString(R.string.label_cropping) else labelContext.getString(R.string.label_apply_crop)) }
                }
            }
        }
    }
}

private data class CropPreview(val bitmap: ImageBitmap?)

private fun initialSelection(area: Rect): Rect = Rect(
    area.left + area.width * .08f, area.top + area.height * .08f,
    area.right - area.width * .08f, area.bottom - area.height * .08f,
)

private fun DrawScope.cropOverlay(image: Rect, selected: Rect) {
    val dim = Color.Black.copy(alpha = .66f)
    drawRect(dim, image.topLeft, Size(image.width, selected.top - image.top))
    drawRect(dim, Offset(image.left, selected.bottom), Size(image.width, image.bottom - selected.bottom))
    drawRect(dim, Offset(image.left, selected.top), Size(selected.left - image.left, selected.height))
    drawRect(dim, Offset(selected.right, selected.top), Size(image.right - selected.right, selected.height))
    val stroke = 1.dp.toPx()
    drawRect(Color.White, selected.topLeft, selected.size, style = Stroke(stroke))
    val grid = Color.White.copy(alpha = .45f)
    for (index in 1..2) {
        val x = selected.left + selected.width * index / 3
        val y = selected.top + selected.height * index / 3
        drawLine(grid, Offset(x, selected.top), Offset(x, selected.bottom), stroke)
        drawLine(grid, Offset(selected.left, y), Offset(selected.right, y), stroke)
    }
    for (corner in listOf(selected.topLeft, selected.topRight, selected.bottomRight, selected.bottomLeft)) {
        drawCircle(Color.White, radius = 5.dp.toPx(), center = corner)
    }
}
