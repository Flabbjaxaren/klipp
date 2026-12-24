package se.gendut.klipp

import kotlinx.coroutines.async
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.LiveGrades
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.StackCover

internal object PictureSwitch {
    /** [apart]: the clip is a layer of its own in Normal too ([se.gendut.klipp.engine.BlendRoutes]) – a blend mode then moves nothing. */
    fun routeChanged(a: LayerFx?, b: LayerFx?, apart: Boolean = false): Boolean =
        (a?.hasAlpha == true) != (b?.hasAlpha == true) || !apart &&
            ((a?.blend ?: BlendMode.NORMAL) == BlendMode.NORMAL) != ((b?.blend ?: BlendMode.NORMAL) == BlendMode.NORMAL)

    /**
     * The blend mode a layer is drawn with: the newest one at once where the clip already is a layer of its own in the
     * playing plan ([apart]) – nothing but the drawing changes, and it waited for the grades' pause and the whole refresh
     * (0.7–0.9 s on the S21 Ultra, F0928). Otherwise, and where its mask or key comes or goes too, the plan's own.
     */
    fun drawnBlend(planned: LayerFx?, live: LayerFx?, apart: Boolean): BlendMode? =
        (if (apart && !routeChanged(planned, live, apart = true)) live else planned)?.blend

    /**
     * Did [clip], whose blend modes are on the screen, just go between Normal and another mode without being a layer of its
     * own ([apart])? The press then shows nothing until the players have changed, so that must not wait.
     */
    fun firstBlend(clip: Long?, old: Map<Long, ClipGrade>, new: Map<Long, ClipGrade>, apart: Set<Long>): Boolean {
        if (clip == null || clip in apart) return false
        fun normal(g: ClipGrade?) = (g?.layer?.blend ?: BlendMode.NORMAL) == BlendMode.NORMAL
        return normal(old[clip]) != normal(new[clip])
    }

    /** The old picture is asked for at most this long, and one copy of it may take [COPY_MS]. */
    const val CAPTURE_MS = 1200L
    const val COPY_MS = 600L

    /**
     * The old picture by [take], asked again (at most [tries] times) when it gives none, until [limitMs] in all or the
     * playhead has [moved]. A copy under way is not thrown away for being slow: restarted every 150 ms beside a busy GPU
     * none was ever ready, and the change began after 1.2 s with no picture to stand in for it (F0928).
     */
    suspend fun <T : Any> capture(moved: () -> Boolean, limitMs: Long = CAPTURE_MS, tries: Int = 3, take: suspend () -> T?): T? =
        kotlinx.coroutines.withTimeoutOrNull(limitMs) {
            kotlinx.coroutines.coroutineScope {
                val job = async {
                    var got: T? = null
                    var n = 0
                    while (got == null && n++ < tries) got = take()
                    got
                }
                while (!moved()) {
                    if (kotlinx.coroutines.withTimeoutOrNull(16) { job.join(); true } == true) return@coroutineScope job.await()
                }
                job.cancel()
                null
            }
        }

    /** Is a picture of [w] × [h] opaque all over, as far as a grid of points (its edges too) tells? */
    fun opaque(w: Int, h: Int, alphaAt: (Int, Int) -> Int): Boolean {
        if (w <= 0 || h <= 0) return false
        val n = 32
        return (0..n).all { j -> (0..n).all { i -> alphaAt(i * (w - 1) / n, j * (h - 1) / n) == 255 } }
    }

    /**
     * Does the playhead stand at [at]: no drag, or a seek there that only waits for the player's frame ([landing])? Its
     * place is chosen then – a change of players begun there need not wait for that frame, nor be called off by it.
     */
    fun rests(scrubbing: Boolean, landing: Double?, dragTarget: Double?, finger: Boolean, at: Double): Boolean =
        dragTarget == null && if (landing != null) landing == at && !finger else !scrubbing

    // Compare both plans at the same instant. Walking across a cut is not an edit.
    fun needed(old: LayerPlan?, next: LayerPlan?, at: Double, surfaceChanges: Boolean,
               changed: (Long) -> Boolean = { false }): Boolean {
        if (old == null || next == null) return false
        // Another blend elsewhere can keep the same texture through this change.
        if (surfaceChanges || old.layers.any { it.at(at)?.clip?.id?.let(changed) == true }) return true
        fun moved(a: LayerPlan, b: LayerPlan): Boolean {
            val id = a.layers.lastOrNull()?.at(at)?.clip?.id ?: return false
            return (0 until b.layers.lastIndex).any { b.layers[it].at(at)?.clip?.id == id } ||
                b.overlays.any { it.clip?.id == id && it.shows(at, 5e-4) }
        }
        // Between a pre-rendered stack and live layers: the layers go (or come) at once, the main player's picture a moment
        // later – the clip below stood bare meanwhile.
        fun rendered(p: LayerPlan) = p.layers.lastOrNull()?.at(at)?.src?.item?.let(se.gendut.klipp.engine.RenderCache::isChunk) == true
        val was = rendered(old)
        if (was != rendered(next) && (if (was) next else old).layers.dropLast(1).any { it.at(at) != null }) return true
        return moved(old, next) || moved(next, old)
    }

    /**
     * Is the whole picture the same at [from] and [to]: one photo ([still]) over the full frame, opaque and unmoving, on
     * top at both, under the same titles? The old picture then stands through a seek between them (F0928: a seek inside
     * the photo let it go before the photo's new layer had drawn, and the clip below stood bare).
     */
    fun samePhoto(plan: LayerPlan?, from: Double, to: Double, still: (Long) -> Boolean,
                  pictureOf: (Long) -> StackCover.Picture?, gradeOf: (Long) -> ClipGrade?): Boolean {
        if (plan == null) return false
        fun top(t: Double) = plan.layers.firstNotNullOfOrNull { it.at(t) }
        val a = top(from) ?: return false
        val b = top(to) ?: return false
        val id = a.clip?.id ?: return false
        if (b.clip?.id != id || a.src.item != b.src.item || !still(a.src.item)) return false
        fun covers(s: Seg) = StackCover.covers(s, plan.width, plan.height, pictureOf(s.src.item), gradeOf(id))
        if (!covers(a) || (b !== a && !covers(b))) return false
        fun titles(t: Double) = plan.overlays.filter { it.shows(t, OverlayItem.MARGIN) }.map { it to it.alpha(t) }
        return titles(from) == titles(to)
    }

    /**
     * Is the photo that fills the frame at [at] in [plan] on the monitor yet? Just imported it isn't: the surface still
     * holds the clip below, and a copy taken then stood over the photo until its players were done (F0928, 3.7 s on the
     * S21 Ultra). [still]: whether the preview's own picture over the monitor is the photo (null: it draws none); then
     * the player that has the photo must have drawn – its layer ([layersDrawn]), or the main player ([mainDrawn]).
     */
    fun photoShown(plan: LayerPlan, at: Double, still: Boolean?, mainDrawn: Boolean, layersDrawn: () -> Boolean): Boolean =
        still ?: if (plan.layers.dropLast(1).any { it.at(at) != null }) layersDrawn() else mainDrawn

    /**
     * What a layer player's effects are built from. A blend mode is only how the finished layer is drawn on the one below:
     * a clip that stays in its layer through Normal ↔ Difference keeps its running effect chain.
     */
    fun effectStructure(g: ClipGrade?): List<Int> =
        se.gendut.klipp.engine.BlendRoutes.withoutBlend(g)?.let(LiveGrades::structureOf).orEmpty()

    /** The monitor's surface came (or was replaced) after the player was prepared: its standing frame is on no screen. */
    fun lateSurface(prepared: Any?, now: Any?, valid: Boolean): Boolean = now != null && valid && now !== prepared

    /** The old picture stands at most this long after the newest change was applied. */
    const val LIMIT_MS = 3000L
    /** All layers ready this long: at 120 Hz three display frames are gone before a submitted buffer is seen. */
    private const val SETTLE_MS = 50L

    enum class End { READY, TIMEOUT, MOVED }

    /**
     * Applies the waiting change and waits for its picture. A change that comes meanwhile is applied behind the same old
     * picture and gets the whole time [limitMs] of its own – counted from the first change, a second one was uncovered
     * before its layers had drawn. [shown]: true = the new picture is there, false = go round again.
     */
    suspend fun settle(pending: () -> Boolean, moved: () -> Boolean, limitMs: Long = LIMIT_MS,
                       apply: suspend () -> Unit, shown: suspend () -> Boolean): End {
        while (true) {
            if (moved()) return End.MOVED
            if (pending()) apply()
            val ok = kotlinx.coroutines.withTimeoutOrNull(limitMs) { shown() }
            if (moved()) return End.MOVED
            if (pending()) continue
            if (ok == null) return End.TIMEOUT
            if (ok) return End.READY
        }
    }

    // Allow a submitted buffer to reach the display. Start over if any layer falls behind.
    class Gate {
        private var frames = 0
        private var since = 0L
        fun done(nowMs: Long, main: Boolean, layers: Boolean): Boolean {
            if (!main || !layers) { frames = 0; return false }
            if (frames++ == 0) since = nowMs
            return frames >= 3 && nowMs - since >= SETTLE_MS
        }
    }
}
