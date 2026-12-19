package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import kotlin.math.abs

/**
 * Which frame of its file a freeze picture ([FrameHolds]) holds. It is decided once, from the file's frame times (its
 * sample table, no decoding: [HoldTarget]), by the rule that decides it in playback and the export. Then that frame and
 * no other is read ([VideoStill.grabFrame] checks its time). Every way of reading the picture (the video chain, a second
 * try after a timeout, Android's frame grabber) reads the same frame.
 *
 * In the picture's key ([tag]): a picture chosen another way is another picture.
 */
sealed interface HoldPick {
    val tag: String

    /**
     * A freeze-frame clip: the frame playback shows on the freeze frame's first slot as the clip moves through it. This is
     * the timeline as it was before the freeze frame went in, where the moving piece before it and the one after it were
     * one clip (the engine cuts the clip at the playhead and puts the freeze frame between the pieces).
     *
     * What playback's rule ([FrameRateEffect.Streams], [SourceSampler]) needs:
     * - the timeline's frame rate [fps];
     * - the clip's speed [speed];
     * - the freeze frame's first slot [slot] on the project's grid (absolute: counted from the timeline's 0, whatever part
     *   of it a composition renders) and where the freeze frame starts against it, [phaseUs]: its start less that slot's
     *   time (µs). The rule runs at that slot itself (review of 523: run at a normalized slot, the slots' rounding to whole
     *   µs fell otherwise – another frame in 832 of 5760 cases of 60p on 30p and on 29.97 as the number); moved by a
     *   frame, a freeze frame has another pick and its picture is made again;
     * - where the moving clip began, [backUs] before the freeze frame (timeline µs; 0 = no piece before it: the clip began
     *   there, its first frame pinned to its first slot);
     * - where it ended, [aheadUs] after the freeze frame (timeline µs). Long.MAX_VALUE when no piece follows it, or one
     *   longer than [HoldPicks.AHEAD_CAP_US] – an item's end changes no frame further than that from it (FrameGrid.nearEnd:
     *   at most 1.5 × 200 ms).
     * - the moving clip's in point as the timeline has it, [inUs] (µs, before [FrameSnap] moves it: the piece before the
     *   freeze frame's own; with no piece before it the freeze frame's source time). The rule maps the frames by the in point
     *   FrameSnap gives the clip for exactly that one, as playback and the export ask (review of 522: worked out from the
     *   freeze frame's time it could lie a few µs off, and an answer read for another clip's in point was taken).
     */
    data class Shown(val fps: Double, val speed: Double, val phaseUs: Long, val backUs: Long, val aheadUs: Long, val inUs: Long, val slot: Long,
                     /**
                      * Test builds' prototype (TimeMap, off by default): the frame's time in its piece as Media3 gives it – the
                      * speed as the float Media3 plays it at (none below 0.1 % off 1×), Math.round – so the freeze frame is
                      * chosen at the same canonical time as playback and the export with the prototype on. Off: as before.
                      */
                     val media3Speed: Boolean = false) : HoldPick {
        override val tag: String get() = "S" + String.format(java.util.Locale.ROOT, "%.6f/%.9f/", fps, speed) + phaseUs + "/" + backUs + "/" +
            (if (aheadUs == Long.MAX_VALUE) "-" else aheadUs.toString()) + "/i" + inUs + "/k" + slot + (if (media3Speed) "/f" else "")
    }

    /**
     * The first frame from the time on (1 ms early, as a clip is read), or the last one before it when none follows within
     * [HoldTarget.FROM_SPAN_US]. Used for a transition's handle before a file's start (its first frame) and a reversed clip's
     * freeze frame, which plays a reversed file (the rule for it is not modelled: this is how its freeze frame was always taken).
     */
    object From : HoldPick {
        override val tag: String get() = ""
        override fun toString() = "From"
    }

    /** The file's last frame: the last one that starts before the time + 1 ms (a transition's handle past a file's end, Layers). */
    object Last : HoldPick {
        override val tag: String get() = "L"
        override fun toString() = "Last"
    }
}

/** The freeze-frame clips' picks ([HoldPick.Shown]) from the timeline – one function for the plan and the freeze frames' list. */
object HoldPicks {
    /** Pieces meet when their edges are this close (s; the engine puts them on the same tick). */
    private const val EDGE = 1e-6
    /** See [HoldPick.Shown.aheadUs]. */
    const val AHEAD_CAP_US = 1_000_000L

    private fun us(s: Double) = Math.round(s * 1e6)

    /**
     * The pick for freeze-frame clip [c] on a track with [track]'s clips at the timeline's frame rate [fps]. Only the
     * clips' places, files, speeds and switches count, and the moving clip's in point as the timeline has it
     * ([ClipSnap.rawSourceIn]) – never the one [FrameSnap] moved, differently for the preview (proxies) and the export
     * (originals): the same timeline gives the same pick everywhere. A switched-off
     * piece doesn't count: the timeline that plays leaves it out ([playable]), and the freeze frames' list, which reads
     * the timeline as it is, must decide alike.
     */
    fun forClip(fps: Double, track: List<ClipSnap>, c: ClipSnap, media3Speed: Boolean = false): HoldPick {
        if (c.hold == null || c.reverse || c.reversedFile || !(c.speed > 0.0) || !(fps > 0.0) || !fps.isFinite()) return HoldPick.From
        fun moving(o: ClipSnap) = o.id != c.id && o.enabled && o.hold == null && o.text == null && !o.reverse && !o.reversedFile &&
            o.item == c.item && abs(o.speed - c.speed) < 1e-9
        val before = track.filter { moving(it) && abs(it.end - c.start) < EDGE }.maxByOrNull { it.start }
        val after = track.filter { moving(it) && abs(it.start - c.end) < EDGE }.minByOrNull { it.start }
        val t = us(c.start)
        val grid = FrameGrid(fps)
        // (the timeline's own time: plans, the list and every composition take their picks from the whole timeline – a
        // part render's origin never enters, see LayerPlanner.slice)
        val slot = grid.slotAtOrAfter(t - FrameGrid.LEAD_US)
        val phase = t - grid.timeOf(slot)
        val back = before?.let { t - us(it.start) } ?: 0L
        val ahead = after?.let { us(it.duration) }?.takeIf { it <= AHEAD_CAP_US } ?: Long.MAX_VALUE
        val inUs = before?.let { us(it.rawSourceIn) } ?: us(c.hold)
        return HoldPick.Shown(fps, c.speed, phase, back, ahead, inUs, slot, media3Speed)
    }

    /** Every freeze-frame clip's pick in [s] (clip id → pick), every track. */
    /** The prototype (TimeMap, test builds, off by default) for this timeline: only where it applies – one video layer. */
    fun media3Speed(s: Snapshot): Boolean = TimeMap.enabled && TimeMap.supports(s)

    fun of(s: Snapshot): Map<Long, HoldPick> {
        val m3 = media3Speed(s)
        return s.sequence?.video.orEmpty()
            .flatMap { t -> t.clips.filter { it.hold != null }.map { it.id to forClip(s.fps, t.clips, it, m3) } }.toMap()
    }
}

/**
 * The frame a [HoldPick] names, from the file's frame times. Pure ([find], tested against the whole playback rule run
 * over every frame) apart from [media3]: the times as the render reads them (Media3's extractors).
 */
object HoldTarget {
    /** [HoldPick.From]: how far after the time its first frame is looked for. */
    const val FROM_SPAN_US = 300_000L

    /**
     * A read of a file's frame times: every frame from [fromUs] (a keyframe's time) up to the time asked, sorted. With
     * [fileStart] no frame of the file comes before [fromUs].
     */
    class Read(val times: LongArray, val fromUs: Long, val fileStart: Boolean)

    /** Reads the frame times from about [fromUs] (the keyframe at or before it) to [toUs]. */
    fun interface Samples { fun read(fromUs: Long, toUs: Long): Read }

    /** The frame ([us]) and how many reads it took. */
    class Found(val us: Long, val reads: Int)

    /**
     * The frame [pick] names at source time [secUs]. [Shown] also needs the moving clip's in point as the timeline maps
     * it ([snappedInUs]: on its first frame, FrameSnap) and the frame time playback starts a segment with ([nominalUs],
     * 0 = not known). The read goes back until the choice can't depend on frames before it, at most to the clip's (or
     * the file's) start. Throws when the file has no such frame.
     */
    fun find(pick: HoldPick, secUs: Long, snappedInUs: Long, nominalUs: Long, samples: Samples): Found = when (pick) {
        is HoldPick.Shown -> ShownRule(pick, snappedInUs, nominalUs).find(samples)
        HoldPick.Last -> last(secUs + 1000, samples)
        HoldPick.From -> {
            val from = (secUs - 1000).coerceAtLeast(0L)
            val r = samples.read(from, from + FROM_SPAN_US)
            r.times.firstOrNull { it >= from && it < from + FROM_SPAN_US }?.let { Found(it, 1) }
                ?: last(secUs + 1000, samples).let { Found(it.us, it.reads + 1) }
        }
    }

    /** The last frame that starts before [beforeUs]: read back from a second before it until one is found. */
    private fun last(beforeUs: Long, samples: Samples): Found {
        var from = (beforeUs - 1_000_000L).coerceAtLeast(0L)
        var reads = 0
        while (true) {
            val r = samples.read(from, beforeUs)
            reads++
            r.times.lastOrNull { it < beforeUs && it >= r.fromUs }?.let { return Found(it, reads) }
            if (r.fileStart || r.fromUs <= 0L) error("no frame before ${beforeUs / 1e6} s")
            from = (r.fromUs - 2 * (beforeUs - r.fromUs)).coerceAtLeast(0L)
        }
    }

    /**
     * [HoldPick.Shown]'s rule at the freeze frame's own first slot ([HoldPick.Shown.slot]) on the project's grid: its start [t] lies
     * [HoldPick.Shown.phaseUs] after it, the moving clip began [HoldPick.Shown.backUs] before it ([segStart]). A frame at
     * source time s is at τ = segStart + (s − clipStart) / speed on the timeline, clipStart = the in point less playback's
     * read-ahead (Playback.clipped: 1 ms, less at the file's start), as Media3 places a clipped item at the clip's speed.
     * Every frame goes through playback's own rule ([FrameRateEffect.Streams]: the slots, the segment's first frame pinned
     * to its first slot, the item's last frames kept), and the frame shown at the slot is the last one presented at or
     * before it.
     */
    internal class ShownRule(private val p: HoldPick.Shown, snappedInUs: Long, private val nominalUs: Long,
                             /** The slot it is evaluated at: the freeze frame's own (tests: [K0], to show what 522–524's normalization changed). */
                             slot: Long = p.slot) {
        private val v = p.speed
        private val grid = FrameGrid(p.fps)
        private val step = grid.stepUs
        val t0 = grid.timeOf(slot)
        private val t = t0 + p.phaseUs
        private val segStart = t - p.backUs
        private val segEnd = if (p.aheadUs == Long.MAX_VALUE) Long.MAX_VALUE else t + p.aheadUs
        private val lead = minOf(1000L, snappedInUs.coerceAtLeast(0L))
        /** The first source time the clip reads (µs). */
        val clipStart = snappedInUs.coerceAtLeast(0L) - lead
        private val firstTime = if (nominalUs > 0) nominalUs else Math.round(step)
        /** A frame after this (timeline) belongs to a later slot than [t0]. */
        private val lastTau = t0 + FrameGrid.LEAD_US + grid.tolUs + 1
        /**
         * A frame presented up to this long after [t0] is the slot's frame on screen: playback presents an item's last
         * frames at their own times when they lie after their slot – every frame does, by the read-ahead
         * (FrameGrid.lastFrameAt; PausedPick.Request.ownUs); the export shows them on the slot. Measured on the OnePlus
         * (521): a clip's last slot showed its own frame, the freeze frame (up to its own time only) the one before.
         */
        private val ownUs = Math.round(step / 2) + FrameGrid.LEAD_US

        /** The speed Media3 plays the piece at (the prototype, see [HoldPick.Shown.media3Speed]): none below 0.1 % off 1×, else the float. */
        private val mediaSpeed: Double = if (abs(v - 1.0) <= 0.001) 1.0 else v.toFloat().toDouble()

        fun tau(s: Long): Long = segStart + if (!p.media3Speed) Math.round((s - clipStart) / v)
            else if (mediaSpeed == 1.0) s - clipStart else Math.round((s - clipStart).toDouble() / mediaSpeed)
        private fun sourceAt(tau: Long): Long = clipStart + Math.round((tau - segStart) * v)
        /** The source time up to which frames must be read. */
        val lastSource: Long get() = sourceAt(lastTau) + 1

        sealed interface Choice {
            class Frame(val us: Long) : Choice
            object Earlier : Choice
        }

        /**
         * The frame shown at the slot from [times] (sorted), read completely from [fromUs] on – [complete]: from the
         * clip's start (or the file's). [Choice.Earlier]: frames before [fromUs] could change the choice.
         */
        fun choose(times: LongArray, fromUs: Long, complete: Boolean, trace: ((sourceUs: Long, tauUs: Long, outUs: Long?) -> Unit)? = null): Choice? {
            val rule = FrameRateEffect.Streams(p.fps, if (segEnd == Long.MAX_VALUE) LongArray(0) else longArrayOf(segEnd - segStart),
                segStart, longArrayOf(nominalUs.coerceAtLeast(0L), 0L), itemEnds = true)
            val considered = times.filter { it >= clipStart && it >= fromUs }
            val first = considered.firstOrNull()
            var best: Long? = null
            for (s in considered) {
                val tau = tau(s)
                // (past the slot, or past the clip's end: Media3's clipped item reads no frame from there)
                if (tau > lastTau || tau >= segEnd) break
                val out = rule.next(tau - segStart)
                trace?.invoke(s, tau, out)
                if (out == null) continue
                if (out + segStart <= t0 + ownUs) best = s
            }
            if (!complete) {
                // read from inside the clip: the first frame read is no segment start and no item end; the frame shown has
                // a frame before it read (its slot and the state before it are then those of the whole clip)
                if (first == null || best == null || best == first) return Choice.Earlier
                val tf = tau(first)
                if (tf < segStart + firstTime + Math.round(step)) return Choice.Earlier
                if (segEnd != Long.MAX_VALUE && tf + NEAR_END_US >= segEnd) return Choice.Earlier
            }
            // none at or before the slot (a clip whose first frame lies more than a frame after its start): its first frame
            return (best ?: first)?.let { Choice.Frame(it) }
        }

        /** One frame through the rule, for comparing with what playback's rule got ([TauTrace]): times relative to the segment's start. */
        class Row(val sourceUs: Long, val tauRelUs: Long, val outRelUs: Long?)

        /** Every frame of the clip up to the slot through the rule, read from the clip's start; the slot ([t0]) and the segment's start. */
        fun explain(samples: Samples): Triple<List<Row>, Long, Choice?> {
            val r = samples.read(clipStart, lastSource)
            val rows = ArrayList<Row>()
            val c = choose(r.times, r.fromUs, complete = true) { s, tau, out -> rows += Row(s, tau - segStart, out) }
            return Triple(rows, t0 - segStart, c)
        }

        fun find(samples: Samples): Found {
            var from = maxOf(clipStart, sourceAt(t0 - 2 * Math.round(step)))
            var reads = 0
            while (true) {
                val r = samples.read(from, lastSource)
                reads++
                val complete = r.fromUs <= clipStart || r.fileStart
                when (val c = choose(r.times, r.fromUs, complete)) {
                    is Choice.Frame -> return Found(c.us, reads)
                    null -> error("no frame in the clip")
                    Choice.Earlier -> {
                        if (complete) error("no frame in the clip")
                        from = maxOf(clipStart, r.fromUs - 2 * maxOf(lastSource - r.fromUs, 1000L))
                    }
                }
            }
        }

        companion object {
            /**
             * The normalized slot 522–524 ran the rule at, assuming any slot gives the same choice – it doesn't: the slots'
             * times are rounded to whole µs on the absolute grid, so relative to the freeze frame they lie 1 µs otherwise at
             * another slot. Only for the test that shows the difference.
             */
            const val K0 = 1_000_000L
            /** An item's end changes frames no further than this before it (FrameGrid.nearEnd: 1.5 × 200 ms + the read-ahead). */
            const val NEAR_END_US = 302_000L
        }
    }

    /** The frame times as the render reads them: Media3's extractors (as ExoPlayerAssetLoader's, SEF data read). */
    fun media3(context: Context, uri: Uri): Samples = Samples { fromUs, toUs ->
        val m = androidx.media3.inspector.MediaExtractorCompat(
            androidx.media3.extractor.DefaultExtractorsFactory().setMp4ExtractorFlags(androidx.media3.extractor.mp4.Mp4Extractor.FLAG_READ_SEF_DATA),
            androidx.media3.datasource.DefaultDataSource.Factory(context))
        try {
            m.setDataSource(uri, 0)
            val track = (0 until m.trackCount).firstOrNull { m.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: error("no video track")
            m.selectTrack(track)
            // the file's first frame (its first keyframe: nothing before it)
            m.seekTo(0L, androidx.media3.inspector.MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
            val fileFirst = m.sampleTime
            m.seekTo(fromUs, androidx.media3.inspector.MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
            val start = m.sampleTime.takeIf { it >= 0 } ?: error("no frame from ${fromUs / 1e6} s")
            val out = ArrayList<Long>()
            var past = 0
            while (true) {
                val time = m.sampleTime
                if (time < 0) break
                // (a keyframe's leading pictures before it belong to the read before: not counted)
                if (time >= start) out += time
                // with B-frames a later sample can carry an earlier time: read on a little past the end
                if (time > toUs && ++past > REORDER) break
                if (!m.advance()) break
            }
            Read(out.sorted().distinct().toLongArray(), start, start <= fileFirst)
        } finally {
            m.release()
        }
    }

    private const val REORDER = 16
}
