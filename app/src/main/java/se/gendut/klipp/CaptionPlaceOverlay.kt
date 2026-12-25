package se.gendut.klipp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.OverlayRenderer
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.SafeZones
import se.gendut.klipp.engine.playable
import kotlin.math.abs

/** How a caption track's placement changes when its caption is moved in the picture (the style's Placement part). */
internal object CaptionDrag {
    /** The height slider's reach (a block placed by its center). */
    const val CENTER_MIN = 0.30f
    const val CENTER_MAX = 0.90f
    /**
     * [st] with its block moved [d] of the frame's height down: the height of a block placed by its center, the
     * distance from the edge of one at the top or the bottom (within what the sliders reach); a block in the middle
     * gets a center of its own – it is "below the middle" from then on, as when it is fitted to a safe area.
     */
    fun moved(st: CaptionStyle, d: Float): CaptionStyle = when {
        // (a center outside the slider's reach – a fit to a safe area can put it there – isn't pulled in by a touch)
        st.centerY != null -> st.copy(centerY = (st.centerY + d).coerceIn(minOf(CENTER_MIN, st.centerY), maxOf(CENTER_MAX, st.centerY)))
        st.anchor == "top" -> st.copy(margin = (st.margin.coerceIn(0f, 0.45f) + d).coerceIn(0f, 0.45f))
        st.anchor == "middle" -> st.copy(centerY = (0.5f + d).coerceIn(CENTER_MIN, CENTER_MAX))
        else -> st.copy(margin = (st.margin.coerceIn(0f, 0.45f) - d).coerceIn(0f, 0.45f))
    }

    /**
     * The widest a line may be with a side handle held at [x] (a fraction of the frame's width): from the middle for
     * centered lines, from the side they start at for the others ([pad]: what the block has outside its text, a
     * fraction of the width). Null = as wide as lines get (the slider's far end).
     */
    fun wrapAt(st: CaptionStyle, x: Float, pad: Float): Float? {
        val w = when (st.align) { "left" -> x - 0.05f - pad; "right" -> 0.95f - x - pad; else -> 2f * (abs(x - 0.5f) - pad) }
        return w.coerceIn(0.2f, 0.9f).takeIf { it < 0.895f }
    }

    /** The style values that take [from] to [to] (as the sliders set them); empty when nothing was moved. */
    fun values(from: CaptionStyle, to: CaptionStyle): Map<String, Any> = buildMap {
        if (to.centerY != null && to.centerY != from.centerY) put("centerY", to.centerY)
        if (to.margin != from.margin) put("margin", to.margin.toDouble())
        if (to.wrapWidth != from.wrapWidth) put("wrapWidth", to.wrapWidth ?: -1f)
    }

    /** What a finger put down on the picture takes hold of: the block (to move it) or one of its side handles. */
    enum class Grab { MOVE, LEFT, RIGHT }

    /**
     * What a finger at [at] takes hold of, [block] being the caption's block and [reach] how far from a handle's middle
     * a finger still has it (all in the overlay's px); null = nothing, the touch is the picture's. A handle is taken
     * at the block's end only – a quarter of its width in at the most: on a short block (a word, or any block in a small
     * picture) the handles' reach covered all of it, and a drag meant to move it set the line width instead. A low
     * block (one line of small text) is still a finger high.
     */
    fun grab(at: Offset, block: Rect, reach: Float, hasLeft: Boolean, hasRight: Boolean): Grab? {
        val mid = (block.top + block.bottom) / 2f
        val inner = minOf(reach, block.width / 4f)
        if (hasLeft && at.x <= block.left + inner && (at - Offset(block.left, mid)).getDistance() < reach) return Grab.LEFT
        if (hasRight && at.x >= block.right - inner && (at - Offset(block.right, mid)).getDistance() < reach) return Grab.RIGHT
        val side = reach * 0.36f
        return if (Rect(block.left - side, minOf(block.top, mid - reach), block.right + side, maxOf(block.bottom, mid + reach)).contains(at)) Grab.MOVE else null
    }

    /** Which side handles a block has: both for centered lines, the one at the free end for the others. */
    fun handles(st: CaptionStyle): Pair<Boolean, Boolean> = when (st.align) { "left" -> false to true; "right" -> true to false; else -> true to true }
}

/**
 * Over the program picture while the caption style's Placement part shows (inside the picture's own box: it zooms with
 * it): the picture's middle as a line, a platform's clear area outlined on a portrait picture (the one last fitted to,
 * else the first; none when one is shown over the picture already – nothing in the project is changed by it), and around the caption of [track] under
 * the playhead a frame that is dragged – up and down to move the captions, by its side handles to set how wide a line
 * may be. The frame shows the block as it will be; the picture's own caption follows when the finger lifts (one undo
 * step), as with the sliders. A drag that starts outside the frame is the picture's (scrub, zoom). Drawn by the app
 * over its own view only – never in the render or the export.
 */
@Composable
fun CaptionPlaceOverlay(controller: ProjectController, state: EditorState, track: Long) {
    val q = controller.snapshot.playable().sequence ?: return
    val w = q.width
    val h = q.height
    if (w <= 0 || h <= 0) return
    val tr = q.captionTracks.firstOrNull { it.id == track } ?: return
    val st = tr.style
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    // the caption of the track that shows now, as it is drawn (a few words at a time: those words); none while playing –
    // the picture changes under the finger then
    val last = remember(controller.snapshot) { lastFrameAt(controller.snapshot) }
    val shown by remember(q, track, last) { derivedStateOf {
        if (state.playing) null else {
            val t = state.playhead.toDouble()
            val tc = last?.let { minOf(t, it) } ?: t
            q.captions.firstOrNull { it.track == track && it.text.isNotBlank() && tc >= it.start - 5e-4 && tc < it.start + it.duration - 5e-4 }?.let { c ->
                val step = if (st.wordColor != null) se.gendut.klipp.engine.CaptionWords.stepAt(c.text, c.start, c.end, q.wordsFor(c), st.wordCount, tc) else null
                c.id to (step?.text ?: c.text)
            }
        }
    } }
    // (several tracks at once are stacked, as in the export)
    val shifts = remember(q) { se.gendut.klipp.engine.CaptionStack.shifts(q.captions, q.captionTracks, w, h) }
    // the style while it is dragged, and until the project has it (or a moment has passed: it was refused)
    var live by remember(track) { mutableStateOf<CaptionStyle?>(null) }
    val token = remember { intArrayOf(0) }
    LaunchedEffect(st) { live = null }
    val text = shown?.second
    val shift = shown?.let { shifts[it.first] } ?: 0f
    val drawn = live ?: st
    // the block in the frame's own pixels
    val block = remember(text, drawn, w, h, shift) { text?.let { OverlayRenderer.captionBounds(it, drawn, w, h, shift) } }
    val blockNow by rememberUpdatedState(block)
    val styleNow by rememberUpdatedState(st)
    // (a platform shown over the picture already has its outline there; else the one last fitted to, else the first)
    val zone = if (h > w && state.safeZone == null) SafeZones.byKey(state.captionFitZone) ?: SafeZones.Platform.entries.first() else null
    val zoneLabel = zone?.let { stringResource(R.string.captionstyle_safe_area, stringResource(it.label)) }
    val measurer = rememberTextMeasurer()
    val accent = K.Primary
    Box(
        Modifier.fillMaxSize().testTag("capPlaceOverlay").pointerInput(track, w, h) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val b = blockNow ?: return@awaitEachGesture
                val s = size.width / w.toFloat()
                val st0 = styleNow
                val (hasLeft, hasRight) = CaptionDrag.handles(st0)
                val grab = CaptionDrag.grab(down.position, Rect(b.left * s, b.top * s, b.right * s, b.bottom * s), 22.dp.toPx(), hasLeft, hasRight)
                    ?: return@awaitEachGesture
                val onLeft = grab == CaptionDrag.Grab.LEFT
                val onRight = grab == CaptionDrag.Grab.RIGHT
                val pad = OverlayRenderer.captionPad(st0, h) / w
                var from: Offset? = null
                var next = st0
                try {
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) break
                        if (from == null) {
                            // a second finger before it moved: the picture's zoom, not this
                            if (c.isConsumed || ev.changes.count { it.pressed } > 1) break
                            if ((c.position - down.position).getDistance() > viewConfiguration.touchSlop) { from = c.position; haptics.tick() }
                        }
                        val f = from
                        if (f != null) {
                            next = if (onLeft || onRight) st0.copy(wrapWidth = CaptionDrag.wrapAt(st0, c.position.x / size.width, pad))
                                else CaptionDrag.moved(st0, (c.position.y - f.y) / size.height)
                            live = next
                            ev.changes.forEach { it.consume() }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    live = null
                    throw e
                }
                if (from != null) {
                    val values = CaptionDrag.values(st0, next)
                    if (values.isEmpty()) live = null
                    else {
                        haptics.tick()
                        controller.setCaptionStyle(track, values)
                        // (kept until the project has the new style – see above; let go of if it never comes)
                        val mine = ++token[0]
                        scope.launch { delay(1500); if (token[0] == mine) live = null }
                    }
                }
            }
        }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val s = size.width / w
            // the picture's middle
            drawLine(accent.copy(alpha = 0.7f), Offset(size.width / 2f, 0f), Offset(size.width / 2f, size.height), 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())))
            if (zone != null && zoneLabel != null) {
                val r = SafeZones.of(zone).clear
                drawRoundRect(Color.White.copy(alpha = 0.6f), Offset(r.left * size.width, r.top * size.height), Size(r.width() * size.width, r.height() * size.height),
                    CornerRadius(6.dp.toPx()), style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
                drawText(measurer, zoneLabel, Offset(r.left * size.width + 6.dp.toPx(), r.top * size.height + 4.dp.toPx()),
                    TextStyle(color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, fontFamily = Type.Plain,
                        shadow = androidx.compose.ui.graphics.Shadow(Color.Black.copy(alpha = 0.9f), blurRadius = 4f)))
            }
            val b = block ?: return@Canvas
            val out = 3.dp.toPx()
            val tl = Offset(b.left * s - out, b.top * s - out)
            val sz = Size(b.width() * s + 2 * out, b.height() * s + 2 * out)
            if (live != null) drawRoundRect(accent.copy(alpha = 0.12f), tl, sz, CornerRadius(6.dp.toPx()))
            drawRoundRect(accent, tl, sz, CornerRadius(6.dp.toPx()), style = Stroke(1.5.dp.toPx()))
            val (hasLeft, hasRight) = CaptionDrag.handles(drawn)
            val mid = tl.y + sz.height / 2f
            for (x in listOfNotNull(tl.x.takeIf { hasLeft }, (tl.x + sz.width).takeIf { hasRight })) {
                drawCircle(Color.Black.copy(alpha = 0.5f), 6.5.dp.toPx(), Offset(x, mid))
                drawCircle(accent, 5.dp.toPx(), Offset(x, mid))
            }
        }
    }
}
