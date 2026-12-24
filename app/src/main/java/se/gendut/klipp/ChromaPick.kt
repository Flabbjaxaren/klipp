package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * The green screen's eyedropper: the key color read from the clip's own picture. The key is the first thing done to a
 * clip (before its grade, stabilization and mask – see CompositionBuilder), so the color is read from the source frame,
 * never from the monitor: there the screen is already keyed out, graded and under other layers and titles.
 */
internal object ChromaPick {
    /** The averaged square reaches this many pixels to each side: 5×5, as the color page's dropper (noise, compression). */
    private const val REACH = 2

    /**
     * The source time of [clip]'s picture at timeline time [t]: within the clip, at most its last frame (its end is the
     * next clip's first; a reversed clip starts on its out point, which is the frame after its material).
     */
    fun sourceTime(clip: ColorClip, t: Float): Double {
        val at = clip.srcAt(t.coerceIn(clip.start, lastFrame(clip.start, clip.end)))
        if (clip.hold != null || !clip.reverse) return at
        val out = clip.srcIn + (clip.end - clip.start) * kotlin.math.abs(clip.speed)
        return at.coerceAtMost((out - FRAME).coerceAtLeast(clip.srcIn))
    }

    /** [clip]'s source frame at timeline time [t], readable pixel by pixel; null when there is none or it can't be read. */
    suspend fun frame(ctx: Context, clip: ColorClip, t: Float): ImageBitmap? {
        val uri = clip.uri ?: return null
        val img = (if (se.gendut.klipp.engine.Stills.isStillFile(uri)) Frames.loadPicture(ctx, uri)
            else Frames.gradeFrame(ctx, uri, sourceTime(clip, t))) ?: return null
        val b = img.asAndroidBitmap()
        // (a picture kept by the graphics chip can't be read: a copy that can)
        if (b.config != Bitmap.Config.HARDWARE) return img
        return withContext(Dispatchers.Default) { b.copy(Bitmap.Config.ARGB_8888, false)?.asImageBitmap() }
    }

    /**
     * The color (0xRRGGBB) around [x], [y] (0..1 in the picture, y down): the mean of the 5×5 pixels there that lie in the
     * picture and aren't transparent; null where all of them are (a logo's empty part).
     */
    fun sample(b: Bitmap, x: Float, y: Float): Int? {
        val cx = (x * b.width).toInt().coerceIn(0, b.width - 1)
        val cy = (y * b.height).toInt().coerceIn(0, b.height - 1)
        var r = 0; var g = 0; var bl = 0; var n = 0
        for (py in maxOf(0, cy - REACH)..minOf(b.height - 1, cy + REACH)) for (px in maxOf(0, cx - REACH)..minOf(b.width - 1, cx + REACH)) {
            val p = b.getPixel(px, py)
            if ((p ushr 24) < 128) continue
            r += (p shr 16) and 255; g += (p shr 8) and 255; bl += p and 255; n++
        }
        if (n == 0) return null
        fun mean(sum: Int) = (sum.toFloat() / n).roundToInt()
        return (mean(r) shl 16) or (mean(g) shl 8) or mean(bl)
    }
}

/** Where the eyedropper gets its picture (tests put their own in). */
internal val LocalChromaFrame = staticCompositionLocalOf<suspend (Context, ColorClip, Float) -> ImageBitmap?> {
    { ctx, clip, t -> ChromaPick.frame(ctx, clip, t) }
}

/** What the eyedropper was opened on: the clip as it was, the time, and which project's grades it belongs to. */
private class ChromaAsk(val clip: ColorClip, val at: Float, val session: Int)

/**
 * The button that opens the eyedropper for clip [clip] at the playhead. [onPick] gets the chosen color (0xRRGGBB) once,
 * when it is confirmed – the caller sets it the way its other colors are set (one undo step).
 */
@Composable
internal fun ChromaEyedropper(gs: GradeState, clip: Long, state: EditorState, onPick: (Int) -> Unit) {
    val haptics = rememberHaptics()
    var ask by remember(gs, clip) { mutableStateOf<ChromaAsk?>(null) }
    SpringChip(stringResource(R.string.yellow_chroma_pick), false, {
        gs.clipInfo?.invoke(clip)?.let { c ->
            haptics.tick()
            // (paused first: the time is then the frame the monitor stands on)
            state.playing = false
            ask = ChromaAsk(c, state.monitorTime().toFloat(), gs.session)
        }
    }, Modifier.testTag("key:pick"))
    ask?.let { a ->
        ChromaPickDialog(a, current = { gs.stillSame(a.session, a.clip) }, onDismiss = { ask = null }) { c ->
            ask = null
            haptics.confirm()
            onPick(c)
        }
    }
}

/**
 * The clip's own frame to tap or drag on, the color under the finger beside its code, and Use color. Nothing is changed
 * until that is pressed; closed before then (also while the picture is still being fetched) nothing is. [current]: the
 * clip still shows the file the picture came from – a color of another file is never set.
 */
@Composable
private fun ChromaPickDialog(ask: ChromaAsk, current: () -> Boolean, onDismiss: () -> Unit, onUse: (Int) -> Unit) {
    val ctx = LocalContext.current
    val load = LocalChromaFrame.current
    var img by remember(ask) { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember(ask) { mutableStateOf(true) }
    var tries by remember(ask) { mutableIntStateOf(0) }
    var point by remember(ask) { mutableStateOf<Offset?>(null) }
    var color by remember(ask) { mutableStateOf<Int?>(null) }
    var gone by remember(ask) { mutableStateOf(false) }
    LaunchedEffect(ask, tries) {
        loading = true
        img = try {
            load(ctx, ask.clip, ask.at)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        loading = false
    }
    val stale = gone || !current()
    val failed = !loading && img == null
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.yellow_chroma_pick_title)) },
        text = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val shown = img?.takeUnless { stale }
                if (shown != null) {
                    val label = stringResource(R.string.yellow_chroma_pick_picture)
                    val middle = stringResource(R.string.yellow_chroma_pick_middle)
                    fun choose(x: Float, y: Float) {
                        val p = Offset(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
                        point = p
                        color = ChromaPick.sample(shown.asAndroidBitmap(), p.x, p.y)
                    }
                    // (the box has the picture's own shape: a place in it is the same place in the picture)
                    Box(
                        Modifier.weight(1f, fill = false).heightIn(max = 360.dp).aspectRatio(shown.width.toFloat() / shown.height)
                            .testTag("key:pick:picture")
                            .semantics {
                                contentDescription = label
                                // (a screen reader has no place to point at: the middle)
                                onClick(middle) { choose(0.5f, 0.5f); true }
                            }
                            .pointerInput(shown) {
                                awaitEachGesture {
                                    val down = awaitFirstDown()
                                    down.consume()
                                    choose(down.position.x / size.width, down.position.y / size.height)
                                    drag(down.id) { ch -> choose(ch.position.x / size.width, ch.position.y / size.height); ch.consume() }
                                }
                            },
                    ) {
                        Image(shown, null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
                        Canvas(Modifier.matchParentSize()) {
                            val p = point ?: return@Canvas
                            val c = Offset(p.x * size.width, p.y * size.height)
                            drawCircle(Color.Black.copy(alpha = 0.6f), 13.dp.toPx(), c, style = Stroke(2.dp.toPx()))
                            drawCircle(Color.White, 11.dp.toPx(), c, style = Stroke(2.5.dp.toPx()))
                        }
                    }
                }
                val c = color
                if (shown != null && c != null) Row(
                    Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }.testTag("key:pick:color"),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).background(Color(c or (0xFF shl 24))).border(1.dp, K.OutlineVar, RoundedCornerShape(8.dp)))
                    Text("#" + Hsv.hex(c), color = K.OnSurface, fontSize = 15.sp, fontFamily = Type.Mono)
                } else Text(
                    stringResource(when {
                        stale -> R.string.yellow_chroma_pick_stale
                        loading -> R.string.yellow_chroma_pick_loading
                        failed -> R.string.yellow_chroma_pick_failed
                        point != null -> R.string.yellow_chroma_pick_empty
                        else -> R.string.yellow_chroma_pick_hint
                    }),
                    color = K.OnSurfaceVar, fontSize = 13.sp,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("key:pick:message"),
                )
            }
        },
        confirmButton = {
            if (failed && !stale) FlatTextButton({ loading = true; tries++ }, Modifier.testTag("key:pick:retry")) { Text(stringResource(R.string.yellow_chroma_pick_retry)) }
            else FlatTextButton(
                // (asked again as it is pressed: the file may have been replaced since the dialog was drawn)
                { color?.let { if (current()) onUse(it) else gone = true } },
                Modifier.testTag("key:pick:use"), enabled = !stale && color != null,
            ) { Text(stringResource(R.string.yellow_chroma_pick_use)) }
        },
        dismissButton = { FlatTextButton(onDismiss, Modifier.testTag("key:pick:cancel")) { Text(stringResource(R.string.titleui_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}
