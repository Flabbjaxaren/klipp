package se.gendut.klipp.engine.mix

import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.AudioChannels
import se.gendut.klipp.engine.AudioPiece
import se.gendut.klipp.engine.AudioPlanner
import se.gendut.klipp.engine.AudioRenders
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.secToTicks

/*
 * F68 step 5: the timeline as the continuous core's immutable render order (a MixPlan) – made from the same plan the old
 * path's pieces come from (AudioPlanner: the clips' ramps, the dissolves' handles and their caps by the sound the files
 * have), so what sounds where is the old path's; only the cutting into pieces is gone. A clip's base pieces and its
 * dissolve handles become ONE voice from its first audible frame to its last.
 *
 * Every boundary is a frame of one mapping from timeline ticks (SampleClock), never a length rounded on its own (F93).
 * What a voice plays is resolved here, once, by the old path's resolver (CompositionBuilder.playedPick, with the export's
 * strict checks of F90/F91) and frozen into the order: a source opened later – a seek's new session, which opens it at
 * the seek's frame – plays that file, whatever the caches say by then.
 */

/**
 * A clip whose prepared sound must exist and doesn't (its reversed file): the order can't be made, and the export stops
 * with the clip named – never planned as the forward sound.
 */
internal class PreparedSoundMissing(message: String) : IllegalStateException(message)

/** A continuous render order, or why this project can't have one (it is then played the old way – said, never silent). */
internal sealed class ContinuousOrder {
    class Ready(val plan: MixPlan) : ContinuousOrder()
    class Unsupported(val reason: String) : ContinuousOrder()
}

internal object ContinuousPlanner {
    private const val EPS = 1e-6

    /**
     * The order for snapshot [s] (playable, its in points on their frames – as the composition plans it) at [rate],
     * stereo. [md]: the files' lengths (the planner's caps). [resolve]: what a piece plays ([CompositionBuilder.playedPick]
     * with the export's strictness: it may throw – the export stops, as before). [source]: a voice's sound from its
     * frozen pick. [chain]: the effects as a chain (null: none on).
     */
    fun plan(
        s: Snapshot,
        rate: Int,
        master: Float,
        md: (Long) -> Double?,
        resolve: (AudioPiece) -> AudioChannels.Pick?,
        source: (pick: AudioChannels.Pick, srcStartUs: Long, speed: Double, frames: Long, format: TrackFormat) -> PcmSource,
        chain: (effects: List<AfxSnap>, format: TrackFormat) -> Dsp?,
        version: Long = 0,
        /**
         * The normalization's raise past the mix's peaks (dB, ≥ 0): on top of [master] after each track, with a
         * true-peak limiter at [LIMIT_CEILING_DB] on the whole mix ([MixPlan.master]). 0: neither.
         */
        boostDb: Float = 0f,
    ): ContinuousOrder {
        val q = s.sequence ?: return ContinuousOrder.Unsupported("no timeline")
        val format = TrackFormat(rate, 2)
        val total = SampleClock.frameAt(secToTicks(q.duration).coerceAtLeast(0), rate)
        val anySolo = q.audio.any { it.solo }
        val tracks = ArrayList<TrackPlan>()
        for ((ti, t) in q.audio.withIndex()) {
            if (!CompositionBuilder.trackPlays(t, anySolo, master)) continue
            // A track insert rendered ahead (noise reduction, speech enhancement – F97, way 1): it is rendered into each
            // of the track's clips (AudioRenders.split: the clip's effects, then the track's up to its last rendered one),
            // and the track's chain on the SUM is only the track's effects after it. A clip whose file isn't ready (being
            // rendered, failed) plays that same part live in its own chain – as the old path plays it until then. So the
            // effects up to the rendered one run per clip (an echo before the noise reduction rings within its clip), the
            // ones after it once on the track's sum.
            val lastRendered = t.afx.indexOfLast { it.on && it.id in AudioRenders.RENDERED }
            val trackRest = if (lastRendered >= 0) t.afx.subList(lastRendered + 1, t.afx.size) else t.afx
            val trackPre = if (lastRendered >= 0) t.afx.subList(0, lastRendered + 1).filter { it.on }
                .map { it.copy(index = AudioRenders.TRACK_INDEX + it.index) } else emptyList()
            val ap = AudioPlanner.plan(t, md)
            val byClip = (ap.base + ap.over).groupBy { it.clip }
            val voices = ArrayList<ClipVoiceFactory>()
            for ((clipId, pieces) in byClip) {
                val c = t.clips.firstOrNull { it.id == clipId } ?: return ContinuousOrder.Unsupported("track ${t.id}: a piece of no clip ($clipId)")
                val first = pieces.minBy { it.start }
                // a clip's pieces all play the clip: one file, one speed, one source time line, one set of effects
                for (p in pieces) {
                    if (p.item != first.item || p.stream != first.stream || p.channels != first.channels || p.layoutItem != first.layoutItem || p.speed != first.speed || p.afx != first.afx)
                        return ContinuousOrder.Unsupported("clip $clipId: its pieces don't play one sound")
                    if (kotlin.math.abs(p.srcIn - (c.sourceIn + (p.start - c.start) * c.speed)) > 1e-6 && !(p.srcIn == 0.0 && c.sourceIn + (p.start - c.start) * c.speed < 0))
                        return ContinuousOrder.Unsupported("clip $clipId: a piece off its clip's source time")
                }
                // backwards is the clip's direction (reverse), not its speed: playable() has replaced a reversed clip whose
                // file is ready (reverse off, the reversed file forwards); one still reversed has none – the export waited
                // for it, so it stops here instead of planning the forward sound
                if (c.reverse) throw PreparedSoundMissing("clip $clipId: its reversed sound isn't ready")
                if (!first.speed.isFinite() || first.speed <= 0) throw IllegalStateException("clip $clipId: speed ${first.speed}")
                // the track's part in the clip: in its file (its pieces say the track's rest – the part after the rendered
                // effect, as the track's chain here) or, not rendered yet, live after the clip's own effects
                val baked = first.trackAfx != null
                if (baked && first.trackAfx != trackRest)
                    return ContinuousOrder.Unsupported("clip $clipId: its file holds another part of track ${t.id}'s effects")
                val pick = resolve(first) ?: continue // (nothing to play, as the old path: the piece was left out)
                val startFrame = SampleClock.frameAt(secToTicks(pieces.minOf { it.start }).coerceAtLeast(0), rate)
                val endFrame = minOf(total, SampleClock.frameAt(secToTicks(pieces.maxOf { it.end }).coerceAtLeast(0), rate))
                if (endFrame <= startFrame) continue
                // the source time at a voice frame (0: its first; later: a session started inside it): the clip's own
                // line through that frame's time
                val srcStartUs = { from: Long -> Math.round((c.sourceIn + ((startFrame + from).toDouble() / rate - c.start) * c.speed) * 1e6).coerceAtLeast(0) }
                val sorted = pieces.sortedBy { it.start }
                val gain = { f: Long -> gainAt(sorted, f.toDouble() / rate) }
                val effects = first.afx.filter { it.on } + if (baked) emptyList() else trackPre
                val speed = first.speed
                val frames = endFrame - startFrame
                voices += PlannedVoice(
                    clipId, startFrame, endFrame,
                    source = { from -> source(pick, srcStartUs(from), speed, frames - from, format) },
                    gain = gain,
                    dsp = if (effects.isEmpty()) null else ({ chain(effects, format) ?: error("clip $clipId: its effects made no chain") }),
                )
            }
            if (voices.isEmpty()) continue
            val trackFx = trackRest.filter { it.on }
            tracks += TrackPlan(
                t.id, voices,
                dsp = if (trackFx.isEmpty()) null else ({ chain(trackFx, format) ?: error("track ${t.id}: its effects made no chain") }),
                postGain = postGain(t, master * CompositionBuilder.dbToGain(boostDb.coerceAtLeast(0f).toDouble()), rate),
                meter = ti, // (the track meters' index, as the old path's: the track's place among the audio tracks)
            )
        }
        val limiter = if (boostDb > 0f) ({ chain(listOf(LIMITER), format) ?: error("the mix's limiter made no chain") }) else null
        // a Mono project: the sum folded to the mean of its sides before the limiter – what the measurement and Normalize
        // read is what plays and is exported (the alpha.15 review's F06: they read the unfolded stereo, ~3 LU off for a
        // mono voice and "on target" for sides in opposite phase, which export as silence). The export's and playback's
        // own fold after the mix (ProjectMix.downmix) leaves a folded mix as it is.
        return ContinuousOrder.Ready(MixPlan(format, total, tracks, monoFold = q.mono, version = version, master = limiter))
    }

    /** Where the normalization's limiter holds the mix's true peaks (dBTP). */
    const val LIMIT_CEILING_DB = -1.0

    /** The normalization's limiter: the engine's look-ahead true-peak limiter at [LIMIT_CEILING_DB], no boost of its own. */
    internal val LIMITER = AfxSnap(0, "hard_limiter", true, mapOf("max" to LIMIT_CEILING_DB, "boost" to 0.0))

    /** A clip's gain at timeline time [t]: its level (keyframes) × the ramps of the piece there – as the old path's pieces. */
    internal fun gainAt(pieces: List<AudioPiece>, t: Double): Float {
        val p = pieces.firstOrNull { t >= it.start - EPS && t < it.end + EPS } ?: return 0f
        return CompositionBuilder.dbToGain(p.levelAt(t)) * p.gain(t)
    }

    /** The track's volume (automation) × master at a timeline frame – after the track's effects. */
    internal fun postGain(t: TrackSnap, master: Float, rate: Int): (Long) -> Float =
        if (t.hasAutomation) { f -> CompositionBuilder.dbToGain(t.volumeAt(f.toDouble() / rate)) * master }
        else { val g = CompositionBuilder.dbToGain(t.volumeDb) * master; { _ -> g } }

}
