package com.gal.ui.screens.viewer

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import coil3.compose.rememberAsyncImagePainter
import com.gal.ui.theme.Motion
import kotlin.math.abs
import kotlin.math.min

private enum class ViewerGestureMode {
    UNDECIDED,
    PAGER,
    VERTICAL,
    PAN,
    DISMISS,
    TRANSFORM,
}

/**
 * Shared image interaction surface for both the in-app and external-intent viewers.
 *
 * Horizontal gestures are deliberately left unconsumed until the direction is clear,
 * allowing HorizontalPager to own horizontal swipes. Vertical dismissal and transform
 * gestures are consumed by this child before they reach the pager.
 */
@Composable
fun ZoomableImage(
    model: Any?,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit,
    onDismissProgress: (Float) -> Unit = {},
) {
    val painter = rememberAsyncImagePainter(model = model)
    var scale by remember(model) { mutableFloatStateOf(1f) }
    var offset by remember(model) { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var dragOffset by remember(model) { mutableFloatStateOf(0f) }
    val dismissOffset = remember(model) { Animatable(0f) }
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentOnDismissProgress by rememberUpdatedState(onDismissProgress)

    Box(
        modifier = modifier
            .clipToBounds()
            .onSizeChanged { viewportSize = it }
            .pointerInput(model) {
                while (true) {
                    // Animatable operations must stay outside AwaitPointerEventScope.
                    dismissOffset.stop()
                    dragOffset = 0f

                    var mode = if (scale > 1.01f) ViewerGestureMode.PAN
                    else ViewerGestureMode.UNDECIDED
                    var sawMultiTouch = false

                    awaitPointerEventScope {
                        val down = awaitFirstDown(requireUnconsumed = false)

                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Main)
                            val pressedCount = event.changes.count { it.pressed }
                            val primary = event.changes.firstOrNull { it.id == down.id }

                            when {
                                pressedCount >= 2 -> {
                                    if (!sawMultiTouch && dragOffset > 0f) {
                                        dragOffset = 0f
                                        currentOnDismissProgress(0f)
                                    }
                                    sawMultiTouch = true
                                    mode = ViewerGestureMode.TRANSFORM

                                    val oldScale = scale
                                    val newScale = (oldScale * event.calculateZoom()).coerceIn(1f, 6f)
                                    val center = Offset(
                                        viewportSize.width / 2f,
                                        viewportSize.height / 2f,
                                    )
                                    val previousCentroid =
                                        event.calculateCentroid(useCurrent = false) - center
                                    val currentCentroid =
                                        event.calculateCentroid(useCurrent = true) - center
                                    val zoomRatio =
                                        if (oldScale > 0f) newScale / oldScale else 1f

                                    val candidateOffset =
                                        currentCentroid - (previousCentroid - offset) * zoomRatio

                                    scale = newScale
                                    offset = if (newScale <= 1f) Offset.Zero else clampViewerOffset(
                                        candidateOffset,
                                        newScale,
                                        viewportSize,
                                        painter.intrinsicSize,
                                    )
                                    event.changes.forEach { it.consume() }
                                }

                                sawMultiTouch -> {
                                    // Do not reinterpret the remaining finger as a dismissal
                                    // or a pager swipe after a pinch has started.
                                    event.changes.forEach { it.consume() }
                                }

                                mode == ViewerGestureMode.DISMISS -> {
                                    if (primary != null) {
                                        val drag =
                                            (primary.position.y - down.position.y).coerceAtLeast(0f)
                                        val height =
                                            viewportSize.height.toFloat().coerceAtLeast(1f)
                                        dragOffset = drag
                                        currentOnDismissProgress(
                                            (drag / height).coerceIn(0f, 1f)
                                        )
                                        primary.consume()
                                    }
                                }

                                mode == ViewerGestureMode.VERTICAL -> {
                                    primary?.consume()
                                }

                                mode == ViewerGestureMode.PAGER -> {
                                    // Intentionally do not consume: HorizontalPager owns this gesture.
                                }

                                mode == ViewerGestureMode.PAN || scale > 1.01f -> {
                                    mode = ViewerGestureMode.PAN
                                    if (primary != null) {
                                        val delta = primary.position - primary.previousPosition
                                        if (delta != Offset.Zero) {
                                            offset = clampViewerOffset(
                                                offset + delta,
                                                scale,
                                                viewportSize,
                                                painter.intrinsicSize,
                                            )
                                            primary.consume()
                                        }
                                    }
                                }

                                else -> {
                                    if (primary != null) {
                                        val delta = primary.position - down.position
                                        val absX = abs(delta.x)
                                        val absY = abs(delta.y)
                                        val slop = viewConfiguration.touchSlop

                                        if (absX > slop || absY > slop) {
                                            when {
                                                absX > absY -> {
                                                    // Match the pager's axis-lock decision so it
                                                    // cannot begin a horizontal drag while this
                                                    // child is still undecided.
                                                    mode = ViewerGestureMode.PAGER
                                                }

                                                else -> {
                                                    if (delta.y > 0f) {
                                                        mode = ViewerGestureMode.DISMISS
                                                        val height = viewportSize.height
                                                            .toFloat().coerceAtLeast(1f)
                                                        val drag = delta.y.coerceAtLeast(0f)
                                                        dragOffset = drag
                                                        currentOnDismissProgress(
                                                            (drag / height).coerceIn(0f, 1f)
                                                        )
                                                    } else {
                                                        // Lock an upward vertical gesture too, so a
                                                        // diagonal pull cannot accidentally page.
                                                        mode = ViewerGestureMode.VERTICAL
                                                    }
                                                    primary.consume()
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (pressedCount == 0) break
                        }
                    }

                    // The pointer-event scope has ended; animations are safe here.
                    if (mode == ViewerGestureMode.DISMISS) {
                        val height = viewportSize.height.toFloat().coerceAtLeast(1f)
                        val dismissThreshold = height * 0.22f
                        val releasedOffset = dragOffset
                        dismissOffset.snapTo(releasedOffset)
                        dragOffset = 0f

                        if (releasedOffset >= dismissThreshold) {
                            dismissOffset.animateTo(
                                targetValue = height * 1.15f,
                                animationSpec = Motion.defaultSpatial(),
                            ) {
                                currentOnDismissProgress((value / height).coerceIn(0f, 1f))
                            }
                            currentOnDismiss()
                        } else {
                            dismissOffset.animateTo(
                                targetValue = 0f,
                                animationSpec = Motion.defaultSpatial(),
                            ) {
                                currentOnDismissProgress((value / height).coerceIn(0f, 1f))
                            }
                            currentOnDismissProgress(0f)
                        }
                    }
                }
            },
    ) {
        Image(
            painter = painter,
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val height = viewportSize.height.toFloat().coerceAtLeast(1f)
                    val currentDismissOffset = dismissOffset.value + dragOffset
                    val progress = (currentDismissOffset / height).coerceIn(0f, 1f)
                    val dragScale = 1f - progress * 0.06f
                    scaleX = scale * dragScale
                    scaleY = scale * dragScale
                    translationX = offset.x
                    translationY = offset.y + currentDismissOffset
                    alpha = 1f - progress * 0.12f
                },
        )
    }
}

private fun clampViewerOffset(
    candidate: Offset,
    scale: Float,
    viewport: IntSize,
    intrinsic: Size,
): Offset {
    val width = viewport.width.toFloat()
    val height = viewport.height.toFloat()
    if (width <= 0f || height <= 0f || scale <= 1f) return Offset.Zero

    val hasIntrinsicSize = intrinsic.width.isFinite() &&
        intrinsic.height.isFinite() &&
        intrinsic.width > 0f &&
        intrinsic.height > 0f

    val sourceWidth = if (hasIntrinsicSize) intrinsic.width else width
    val sourceHeight = if (hasIntrinsicSize) intrinsic.height else height
    val fitScale = min(width / sourceWidth, height / sourceHeight)
    val fittedWidth = sourceWidth * fitScale
    val fittedHeight = sourceHeight * fitScale

    val maxX = ((fittedWidth * scale - width) / 2f).coerceAtLeast(0f)
    val maxY = ((fittedHeight * scale - height) / 2f).coerceAtLeast(0f)

    return Offset(
        x = candidate.x.coerceIn(-maxX, maxX),
        y = candidate.y.coerceIn(-maxY, maxY),
    )
}
