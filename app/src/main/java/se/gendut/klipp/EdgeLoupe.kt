package se.gendut.klipp

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The edge being trimmed, for the loupe: [clip] as it was when the drag began, which of its edges, and where in the clip
 * the edge is now ([at], s from the start it had). [beside]: the clip that lies against the edge (on the other side of
 * the line), up to or from [besideAt] in it; without one the other side shows what the edge cuts away or can bring back.
 * [top], [bottom]: the clip's row (px in the timeline), [x]: the finger.
 */
internal data class EdgeView(
    val clip: Clip, val startEdge: Boolean, val at: Float, val beside: Clip?, val besideAt: Float,
    val top: Float, val bottom: Float, val x: Float, val title: String, val text: String,
)

/** A piece of a clip in the loupe: from [from], [len] s long (s in the clip, from the start it had). */
internal data class LoupePiece(val clip: Clip, val from: Float, val len: Float, val dim: Boolean)

/** The two sides of the loupe's line, each at most [half] s: what is left of the edge and what is right of it. */
internal fun EdgeView.sides(half: Float): Pair<LoupePiece?, LoupePiece?> {
    fun piece(c: Clip, from: Float, to: Float, dim: Boolean) = (to - from).takeIf { it > 1e-4f }?.let { LoupePiece(c, from, it, dim) }
    val media = clip.kind == ClipKind.VIDEO || clip.kind == ClipKind.AUDIO || clip.kind == ClipKind.MUSIC
    return if (startEdge) {
        val back = if (media) -clip.roomBefore() else minOf(0f, at)
        (beside?.let { piece(it, maxOf(0f, besideAt - half), besideAt, true) } ?: piece(clip, maxOf(back, at - half), at, true)) to
            piece(clip, at, minOf(clip.length, at + half), false)
    } else {
        val end = if (media) clip.length + clip.roomAfter() else maxOf(clip.length, at)
        piece(clip, maxOf(0f, at - half), at, false) to
            (beside?.let { piece(it, besideAt, minOf(it.length, besideAt + half), true) } ?: piece(clip, at, minOf(end, at + half), true))
    }
}

/**
 * How far the finger moves a dragged edge. Zoomed out a finger's width is seconds: moved slowly it then moves the edge as
 * far as the loupe shows it (a frame can be hit), moved fast as far as the timeline does. Zoomed in the edge always
 * follows the finger.
 */
internal class FineTrim(private val ppsDp: Float) {
    private var speed = -1f
    /** The finger moved [dx] dp in [ms]: how far that moves the edge (dp on the timeline). */
    fun move(dx: Float, ms: Long): Float {
        // (the first way is the whole one from where the finger went down, however long that took)
        val v = abs(dx) / ms.coerceIn(4L, if (speed < 0f) 10_000L else 100L) * 1000f
        // (evened out: a finger's speed jumps from one report to the next)
        speed = if (speed < 0f) v else speed + (v - speed) * 0.35f
        return dx * gain(speed, ppsDp)
    }

    companion object {
        private const val SLOW = 45f
        private const val FAST = 320f

        /** The slowest the edge goes at this zoom (1 = with the finger). */
        fun slowest(ppsDp: Float): Float {
            val fine = (ppsDp / LOUPE_DP_S).coerceIn(0.02f, 1f)
            // (from 8 dp a second up it evens out, and from 16 – the zoom a project opens in – nothing is changed)
            return fine + (1f - fine) * ((ppsDp - 8f) / 8f).coerceIn(0f, 1f)
        }

        /**
         * The points a dragged edge may catch on: zoomed out not where it started ([from], where the clip beside it
         * ends or begins) – the reach there is as wide as a slow trim is long, and the edge never came loose.
         */
        fun points(all: List<Float>, from: Float, ppsDp: Float): List<Float> =
            if (slowest(ppsDp) >= 1f) all else all.filter { abs(it - from) > 0.02f }

        fun gain(speedDp: Float, ppsDp: Float): Float {
            val t = ((speedDp - SLOW) / (FAST - SLOW)).coerceIn(0f, 1f)
            return slowest(ppsDp).let { it + (1f - it) * t * t * (3f - 2f * t) }
        }
    }
}

/** The loupe's scale: dp a second – more when the timeline itself is zoomed in further. */
internal const val LOUPE_DP_S = 40f
internal val LOUPE_H = 112.dp

/** Where the loupe lies: above the row, over what is above the timeline when needed; without room there, below it. */
internal fun loupeY(top: Float, bottom: Float, height: Float, gap: Float, highest: Float): Float =
    (top - gap - height).let { if (it >= highest) it else bottom + gap }

/**
 * The loupe while an edge is dragged: the edge large, over the finger that covers it – a line in the middle, the clip on
 * its side of it and what lies beyond, with how much the drag changes and the clip's new length. It lies on its own over
 * the timeline (nothing under it moves) and takes no touches.
 */
@Composable
internal fun EdgeLoupe(view: () -> EdgeView?, ppsDp: () -> Float, uriOf: (Clip) -> android.net.Uri?, modifier: Modifier = Modifier) {
    // (read here only: a drag redraws the loupe, not the timeline around it)
    val shown = view()
    val last = remember { arrayOfNulls<EdgeView>(1) }
    if (shown != null) last[0] = shown
    // (gone with the finger, quickly – not from one picture to the next)
    val alpha by animateFloatAsState(if (shown != null) 1f else 0f, tween(if (shown != null) 90 else 140), label = "edgeLoupe")
    val v = shown ?: last[0]?.takeIf { alpha > 0.01f } ?: return
    val density = LocalDensity.current
    val scale = maxOf(LOUPE_DP_S, ppsDp() * 1.5f)
    Box(modifier.fillMaxSize().zIndex(20f)) {
        Column(
            Modifier.layout { m, c ->
                val side = 8.dp.roundToPx()
                val w = (c.maxWidth - side * 2).coerceAtMost(420.dp.roundToPx()).coerceAtLeast(0)
                val h = LOUPE_H.roundToPx()
                val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(w, h))
                layout(c.maxWidth, c.maxHeight) {
                    val x = (v.x - w / 2f).coerceIn(side.toFloat(), (c.maxWidth - w - side).toFloat().coerceAtLeast(side.toFloat()))
                    // (never higher than over the transport: the picture shows the frame at the edge)
                    val above = coordinates?.positionInRoot()?.y ?: 0f
                    val y = loupeY(v.top, v.bottom, h.toFloat(), 8.dp.toPx(), -minOf(above, 104.dp.toPx()))
                    p.place(x.roundToInt(), y.coerceAtMost((c.maxHeight - h).toFloat().coerceAtLeast(0f)).roundToInt())
                }
            }
                .graphicsLayer { this.alpha = alpha }
                .shadow(12.dp, RoundedCornerShape(22.dp)).background(K.SurfaceHighest, RoundedCornerShape(22.dp))
                .padding(horizontal = 12.dp, vertical = 9.dp).testTag("edgeLoupe"),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(v.title, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(v.text, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, modifier = Modifier.testTag("edgeLoupe:text"))
            }
            BoxWithConstraints(Modifier.padding(top = 7.dp).fillMaxWidth().weight(1f).clip(RoundedCornerShape(12.dp)).background(K.Lane)) {
                val half = maxWidth / 2
                val (l, r) = v.sides(half.value / scale)
                val px = with(density) { scale.dp.toPx() }
                l?.let { p -> LoupeSide(p, scale, px, uriOf(p.clip), Modifier.align(Alignment.CenterStart).padding(start = half - (p.len * scale).dp.coerceAtMost(half))) }
                r?.let { p -> LoupeSide(p, scale, px, uriOf(p.clip), Modifier.align(Alignment.CenterStart).padding(start = half)) }
                Box(Modifier.align(Alignment.Center).width(4.dp).fillMaxHeight().background(K.Primary))
            }
        }
    }
}

@Composable
private fun LoupeSide(p: LoupePiece, scale: Float, px: Float, uri: android.net.Uri?, modifier: Modifier) {
    val c = p.clip
    // (the tiles are made for the stretch in view, not for the whole clip: a long clip's are too wide here)
    val drawn = remember(c, scale) { c.copy(length = minOf(c.length, 6f)) }
    val span = { liveSourceSpan(c.srcIn, c.length, c.speed, c.reverse, c.hold, p.len, p.from) }
    Box(modifier.width((p.len * scale).dp).fillMaxHeight().graphicsLayer { alpha = if (p.dim) 0.42f else 1f; clip = true }.background(c.kind.bg)) {
        when {
            c.kind == ClipKind.AUDIO || c.kind == ClipKind.MUSIC -> Waveform(c, uri, span, { 0f }, { px }, Modifier.fillMaxSize())
            c.kind == ClipKind.VIDEO && uri != null -> Filmstrip(drawn, uri, span, { px }, Modifier.fillMaxSize())
            else -> Text(c.name, color = c.kind.fg, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false,
                overflow = TextOverflow.Clip, modifier = Modifier.align(Alignment.CenterStart).padding(horizontal = 10.dp))
        }
    }
}
