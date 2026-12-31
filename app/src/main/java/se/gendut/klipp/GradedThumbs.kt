package se.gendut.klipp

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.applyTo

/**
 * The timeline's look for the small pictures of the clips. A function, read where a picture is made: a look being
 * dragged redraws those pictures and nothing around them.
 */
val LocalTimelineLook = staticCompositionLocalOf<() -> Look> { { Look.NONE } }

/**
 * The clips' small pictures as the monitor shows the clips: with the clip's grade and the timeline's look. They were
 * the source's own pictures – a log clip stayed gray in the strip whatever was done to it, and a row of clips graded
 * differently looked all the same (the vivo, 2026-12-13).
 *
 * Made on the CPU, as the scopes and the LUT cards are ([ClipGrade.applyTo]), on a thread of its own at the lowest
 * priority: a drag asks for a new picture of every part of the selected clip's filmstrip for each value, and the
 * monitor's own picture goes first. The latest picture of each place is kept, so the strip comes back at once.
 */
object GradedThumbs {
    private class Entry(val nodes: List<GradeNode>, val look: Look, val filmRef: Int, val img: ImageBitmap)
    private val cache = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > 200
    }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "thumb-grade").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
        .asCoroutineDispatcher()

    /** Does anything color the picture? (A clip's stabilization or layer alone doesn't: the source's picture is the one.) */
    fun colors(g: ClipGrade?, look: Look): Boolean = !look.isNeutral || g?.chain?.any { !it.isNeutral } == true

    /** [src] – the clip's picture at source time [sec] – with the grade and the look. */
    fun render(src: Bitmap, g: ClipGrade?, look: Look, sec: Double, filmRef: Int): Bitmap {
        // (a picture kept by the graphics chip can't be read: a copy that can)
        val b = if (src.config == Bitmap.Config.ARGB_8888) src else src.copy(Bitmap.Config.ARGB_8888, false)
        return look.applyTo(if (g != null && g.chain.any { !it.isNeutral }) g.at(sec).applyTo(b, filmRef = filmRef) else b)
    }

    /** The place's picture as kept, if it was made with this grade and look. */
    fun cached(place: String, g: ClipGrade?, look: Look, filmRef: Int): ImageBitmap? =
        synchronized(cache) { cache[place] }?.takeIf { it.nodes == (g?.nodes ?: emptyList<GradeNode>()) && it.look == look && it.filmRef == filmRef }?.img

    /**
     * [raw] ([place]: the file and the time it was read at) graded – [raw] itself where nothing colors it, and where the
     * grade can't be computed.
     */
    suspend fun of(place: String, sec: Double, raw: ImageBitmap, g: ClipGrade?, look: Look, filmRef: Int): ImageBitmap {
        if (!colors(g, look)) return raw
        cached(place, g, look, filmRef)?.let { return it }
        return withContext(worker) {
            cached(place, g, look, filmRef) ?: runCatching { render(raw.asAndroidBitmap(), g, look, sec, filmRef).asImageBitmap() }.getOrNull()
                ?.also { synchronized(cache) { cache[place] = Entry(g?.nodes ?: emptyList(), look, filmRef, it) } }
                ?: raw
        }
    }
}

/**
 * A clip's small picture at source time [at], graded as the clip is ([gs]: the grade shown for [clip] – a drag's
 * live values too – and the timeline's look, [LocalTimelineLook]); the source's own picture without [gs]. The picture
 * before stays until the next one is made: a grade changing never shows the ungraded picture in between.
 */
@Composable
internal fun rememberClipThumb(uri: Uri?, at: Double, clip: Long, gs: GradeState?, exact: Boolean = false): ImageBitmap? {
    val ctx = LocalContext.current
    val look = LocalTimelineLook.current
    val shown = remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(uri, at, clip, gs, exact) {
        val raw = uri?.let { Thumbs.load(ctx, it, at, exact = exact) }
        if (uri == null || raw == null || gs == null) { shown.value = raw; return@LaunchedEffect }
        val place = if (exact) "$uri@${(at * 1_000_000).toLong()}us" else "$uri@${Math.round(at * 1000.0)}"
        snapshotFlow {
            val g = gs.shown(clip)
            // (a film's sizes are the clip's own; asked for only where there is a film – and again when it becomes known)
            val filmRef = if (g?.chain?.any { it.film != null } == true) { se.gendut.klipp.engine.SourceSizes.revision; se.gendut.klipp.engine.CompositionBuilder.filmRefOf(uri) } else 0
            Triple(g, look(), filmRef)
        }.conflate().collect { (g, l, filmRef) -> shown.value = GradedThumbs.of(place, at, raw, g, l, filmRef) }
    }
    return shown.value
}
