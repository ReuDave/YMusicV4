package io.ymusic.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.ymusic.player.SkipSegment
import kotlin.math.roundToInt

/** Amber marks on the seek track — contrast against the orange fill, like the legacy skip overlay. */
val DefaultSkipSegmentColor = Color(0xFFFFC107)

fun skipSegmentFractions(segments: List<SkipSegment>, durationMs: Long): List<Pair<Float, Float>> {
    if (durationMs <= 0L || segments.isEmpty()) return emptyList()
    return segments.map { seg ->
        val start = (seg.startMs.toFloat() / durationMs).coerceIn(0f, 1f)
        val endMs = seg.startMs + seg.lengthMs
        val end = if (endMs >= durationMs - 1_000L) {
            1f
        } else {
            (endMs.toFloat() / durationMs).coerceIn(0f, 1f)
        }
        start to end
    }
}

/** What a screen reader says for a [SlimSeekBar]: [label] names it, [value] says in words where it
 *  stands. Focused, the left/right arrow keys move it by [keyStep] of its length. */
class SliderA11y(val label: String?, val value: String, val keyStep: Float)

/**
 * The app's slim seek bar, built from scratch: the M3 `Slider`'s internal layout does not center
 * its thumb/track slots inside a height-constrained row — the thumb clips into a floating dot and
 * the bar sits off the row's centerline. Here the track and thumb are children of ONE CenterStart
 * box, so everything sits on the centerline by construction, at any [barHeight].
 *
 * Tap seeks. A drag scrubs — the shown position holds locally so the live tick doesn't fight the
 * thumb — and [onSeek] fires ONCE on release (a cancelled drag discards), so scrubbing never
 * floods the engine with intermediate seeks.
 */
@Composable
fun SlimSeekBar(
    fraction: Float,
    enabled: Boolean,
    onSeek: (Float) -> Unit,
    trackColor: Color,
    modifier: Modifier = Modifier,
    fillColor: Color = DesignColors.Accent,
    bufferedFraction: Float = 0f,
    bufferedColor: Color = fillColor.copy(alpha = 0.35f),
    thumbColor: Color = DesignColors.Accent,
    thumbSize: Dp = 13.dp,
    trackHeight: Dp = 3.dp,
    /** How thick the track gets while a drag or focus is on it, when there is no [playhead]. */
    activeTrackHeight: Dp = trackHeight * 2,
    /** Draw the round playhead at the position. Without one the track is the only marker of the
     *  position — the 2026 YouTube Music scrubber — and it thickens while scrubbing instead. */
    playhead: Boolean = true,
    /** What the bubble above the bar says at a live fraction while dragging — the exact time, and the
     *  skip segment's name when one sits under it. Null for no bubble. The bubble is DRAWN, never laid
     *  out, so a drag changes no sizes and runs no animation around the bar. */
    scrubLabel: ((Float) -> String)? = null,
    barHeight: Dp = 20.dp,
    thumbShadow: Dp = 1.dp,
    /** Live fraction while dragging. Null on release or cancel. */
    onScrub: ((Float?) -> Unit)? = null,
    skipFractions: List<Pair<Float, Float>> = emptyList(),
    skipColor: Color = DefaultSkipSegmentColor,
    a11y: SliderA11y? = null,
) {
    var widthPx by remember { mutableStateOf(0) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val shown = (dragging ?: fraction).coerceIn(0f, 1f)
    val buffered = bufferedFraction.coerceIn(0f, 1f)
    val seek = rememberUpdatedState(onSeek)
    val scrub = rememberUpdatedState(onScrub)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Pointer x is physical; the fill grows from the start edge.
    fun fractionAt(x: Float, width: Int) = ((if (rtl) width - x else x) / width).coerceIn(0f, 1f)
    val focus = remember { MutableInteractionSource() }
    val focused by focus.collectIsFocusedAsState()
    // Measured once per label, the drag bubble's text is a draw call: it needs no composable, so it adds
    // nothing to measure or place while the finger moves. The colours are read here, in composition,
    // because the palette is a composable local and the draw lambda is not composable.
    val measurer = rememberTextMeasurer()
    val bubbleBackground = DesignColors.Accent
    val bubbleForeground = DesignColors.OnAccent
    val bubbleStyle = remember(bubbleForeground) {
        TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold, color = bubbleForeground)
    }
    // A playhead-less bar has nothing else to show where it stands, so it carries the position in its
    // own thickness: a touch thicker at rest, thicker again under a drag or keyboard focus. One dp
    // value animates, so only this bar relayouts, not the screen around it.
    val thickness = if (playhead) {
        trackHeight
    } else {
        val animated by animateDpAsState(
            if (dragging != null || focused) activeTrackHeight else trackHeight,
            tween(120),
            label = "seekThickness",
        )
        animated
    }
    Box(
        modifier
            .height(barHeight)
            .drawWithContent {
                drawContent()
                val label = scrubLabel ?: return@drawWithContent
                val fraction = dragging ?: return@drawWithContent
                val text = label(fraction)
                if (text.isEmpty()) return@drawWithContent
                val bubble = measurer.measure(text, bubbleStyle, maxLines = 1, softWrap = false)
                val padH = BubblePaddingHorizontal.toPx()
                val padV = BubblePaddingVertical.toPx()
                val bubbleWidth = bubble.size.width + padH * 2
                val bubbleHeight = bubble.size.height + padV * 2
                // Centred on the finger, kept inside the bar, and lifted clear of it.
                val centre = (if (rtl) 1f - fraction else fraction) * size.width
                val left = (centre - bubbleWidth / 2).coerceIn(0f, (size.width - bubbleWidth).coerceAtLeast(0f))
                val top = -bubbleHeight - BubbleGap.toPx()
                drawRoundRect(
                    color = bubbleBackground,
                    topLeft = Offset(left, top),
                    size = Size(bubbleWidth, bubbleHeight),
                    cornerRadius = CornerRadius(bubbleHeight / 2),
                )
                drawText(bubble, topLeft = Offset(left + padH, top + padV))
            }
            .then(
                if (a11y == null) {
                    Modifier
                } else {
                    Modifier.adjustable(a11y.label, a11y.value, shown, a11y.keyStep, enabled, focus, rtl = rtl) { seek.value(it) }
                },
            )
            .onSizeChanged { widthPx = it.width }
            .pointerInput(enabled, rtl) {
                if (!enabled) return@pointerInput
                detectTapGestures { offset -> seek.value(fractionAt(offset.x, size.width)) }
            }
            .pointerInput(enabled, rtl) {
                if (!enabled) return@pointerInput
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val f = fractionAt(offset.x, size.width)
                        dragging = f
                        scrub.value?.invoke(f)
                        VideoOverlayNative.scrubbing = true
                        VideoOverlayNative.show()
                    },
                    onHorizontalDrag = { change, _ ->
                        val f = fractionAt(change.position.x, size.width)
                        dragging = f
                        scrub.value?.invoke(f)
                    },
                    onDragEnd = {
                        dragging?.let { seek.value(it) }
                        dragging = null
                        scrub.value?.invoke(null)
                        VideoOverlayNative.scrubbing = false
                    },
                    onDragCancel = {
                        dragging = null
                        scrub.value?.invoke(null)
                        VideoOverlayNative.scrubbing = false
                    },
                )
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(thickness)
                .then(
                    // With no playhead the ring around the whole bar is the focus cue.
                    if (!playhead && focused) {
                        Modifier.drawBehind {
                            drawRoundRect(
                                color = thumbColor.copy(alpha = 0.5f),
                                topLeft = Offset(-FocusRing.toPx() / 2, -FocusRing.toPx() / 2),
                                size = Size(size.width + FocusRing.toPx(), size.height + FocusRing.toPx()),
                                cornerRadius = CornerRadius((size.height + FocusRing.toPx()) / 2),
                                style = Stroke(width = 1.5.dp.toPx()),
                            )
                        }
                    } else {
                        Modifier
                    },
                )
                .clip(RoundedCornerShape(thickness / 2))
                .background(trackColor)
                .drawWithContent {
                    drawContent()
                    skipFractions.forEach { (begin, end) ->
                        val startPx = size.width * begin.coerceIn(0f, 1f)
                        val endPx = size.width * end.coerceIn(0f, 1f)
                        val left = if (rtl) size.width - endPx else startPx
                        val right = if (rtl) size.width - startPx else endPx
                        if (right > left) {
                            drawRect(
                                skipColor,
                                topLeft = Offset(left, 0f),
                                size = Size(right - left, size.height),
                            )
                        }
                    }
                },
        ) {
            if (buffered > 0f) {
                Box(Modifier.fillMaxWidth(buffered).fillMaxHeight().background(bufferedColor))
            }
            Box(Modifier.fillMaxWidth(shown).fillMaxHeight().background(fillColor))
        }
        if (playhead) {
            Box(
                Modifier
                    .offset { IntOffset((shown * (widthPx - thumbSize.toPx())).roundToInt().coerceAtLeast(0), 0) }
                    .size(thumbSize)
                    .then(
                        if (focused) {
                            Modifier.drawBehind { drawCircle(thumbColor.copy(alpha = 0.3f), size.minDimension / 2 + FocusRing.toPx()) }
                        } else {
                            Modifier
                        },
                    )
                    .shadow(thumbShadow, CircleShape)
                    .background(thumbColor, CircleShape),
            )
        }
    }
}

private val FocusRing = 5.dp

/** The drag bubble's room around its text, and how far it sits above the bar. */
private val BubblePaddingHorizontal = 8.dp
private val BubblePaddingVertical = 5.dp
private val BubbleGap = 6.dp
