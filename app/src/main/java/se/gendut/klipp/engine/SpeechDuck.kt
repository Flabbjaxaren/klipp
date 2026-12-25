package se.gendut.klipp.engine

import kotlin.math.max

/**
 * Ducking from the words (pure, testable): with a transcript, the music is lowered where words are spoken – not
 * wherever the other tracks make a sound, so a cough, a door or room noise doesn't pull the music down, and short
 * pauses between words don't make it pump. Words closer than [MERGE] become one stretch; the music starts down
 * [PRE] before a stretch and comes back [POST] after it, over [FADE].
 */
object SpeechDuck {
    const val MERGE = 0.6
    const val PRE = 0.15
    const val POST = 0.25
    const val FADE = 0.35

    /** Spoken stretches (timeline seconds) from the words' (start, end). */
    fun regions(words: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        for ((a, b) in words.sortedBy { it.first }) {
            val s = a - PRE; val e = b + POST
            if (out.isNotEmpty() && s - out.last().second <= MERGE + FADE) out[out.lastIndex] = out.last().first to max(out.last().second, e)
            else out += s to e
        }
        return out
    }

    /**
     * Volume keyframes (timeline seconds, dB) for a clip from [start] to [end] at [base] dB, lowered by [reduce] dB
     * (negative) over [regions]; empty if no region touches the clip.
     */
    fun keys(regions: List<Pair<Double, Double>>, start: Double, end: Double, base: Double, reduce: Double): List<Pair<Double, Double>> {
        val low = base + reduce
        val out = ArrayList<Pair<Double, Double>>()
        for ((s, e) in regions) {
            if (e + FADE <= start || s - FADE >= end) continue
            val pts = listOf(s - FADE to base, s to low, e to low, e + FADE to base)
            for ((t, v) in pts) {
                // a fade cut by the clip's edge: the level where the edge cuts it
                val tc = t.coerceIn(start, end)
                val vc = if (tc == t) v else interp(pts, tc)
                if (out.isEmpty() || tc > out.last().first + 1e-3) out += tc to vc
            }
        }
        return out
    }

    private fun interp(p: List<Pair<Double, Double>>, t: Double): Double {
        if (t <= p.first().first) return p.first().second
        for (i in 0 until p.size - 1) {
            val (a, va) = p[i]; val (b, vb) = p[i + 1]
            if (t <= b) return if (b - a < 1e-9) vb else va + (vb - va) * (t - a) / (b - a)
        }
        return p.last().second
    }

    /**
     * A word of the sequence transcript as ducking sees it: its timeline seconds and where it is heard – the audio track
     * (engine index, 0 = A1), the clip, and whether that clip plays backwards. Every source keeps its words in the
     * engine's list (A15-F27), so a word is judged by where it is heard, never by what else plays at that time.
     */
    data class HeardWord(val start: Double, val end: Double, val track: Int, val clip: Long, val reversed: Boolean = false)

    /**
     * The words the music on audio track [music] is lowered under: words heard on another audio track that plays
     * ([plays]: as playback decides it – CompositionBuilder.trackPlays: not muted, not left out by another track's solo,
     * not silent), in a clip that is on ([enabled]), and heard forwards (speech played backwards has no words to make
     * room for). Never the music track's own words – a lyric video's captions give the music a transcript (the alpha.15
     * review's F27: they were counted wherever another track made a sound under them, and the dialogue's words under the
     * music were dropped by the engine).
     */
    fun duckWords(words: List<HeardWord>, music: Int, plays: (Int) -> Boolean, enabled: (Long) -> Boolean): List<Pair<Double, Double>> =
        words.filter { it.track != music && it.track >= 0 && !it.reversed && plays(it.track) && enabled(it.clip) && it.end > it.start }
            .map { it.start to it.end }

    /** [duckWords] in the sequence [q] as it plays: its tracks as [CompositionBuilder.trackPlays] plays them, its clips that are on. */
    fun duckWords(words: List<HeardWord>, q: SequenceSnap, music: Int): List<Pair<Double, Double>> {
        val anySolo = q.audio.any { it.solo }
        val plays = q.audio.map { CompositionBuilder.trackPlays(it, anySolo, 1f) }
        val on = q.audio.flatMap { it.clips }.associate { it.id to it.enabled }
        return duckWords(words, music, { plays.getOrElse(it) { false } }, { on[it] == true })
    }

    /** The level a clip is ducked from: its own, or with volume keys on it (an earlier ducking) the highest of them. */
    fun baseLevel(level: Double, keys: List<Double>): Double = keys.maxOrNull() ?: level

    /**
     * Voices that have no words to go by: a clip of a file the app knows is speech ([voice]: a text read aloud, a
     * recorded voice-over) whose file has no transcript ([transcribed]) counts as spoken from its start to its end.
     * Without this the music came back up under a narration made in the app, as only the transcribed clips' words lowered
     * it. [clips]: (media item, start, end) on the tracks beside the music.
     */
    fun voices(clips: List<Triple<Long, Double, Double>>, transcribed: Set<Long>, voice: (Long) -> Boolean): List<Pair<Double, Double>> =
        clips.filter { (item, a, b) -> b > a && item !in transcribed && voice(item) }.map { it.second to it.third }

    /**
     * What a ducking of the music on one track has to do with: the [music] clips to lower, those left alone as their volume
     * was drawn by hand ([kept]), the tracks [beside] the music that are heard, and the clips that are on but on tracks
     * that aren't ([silent] – the engine listens to those too when it looks for speech itself).
     */
    data class Around(val music: List<ClipSnap>, val kept: List<Long>, val beside: List<TrackSnap>, val silent: List<Long>) {
        /** Anything at all is heard beside the music. */
        val anyBeside get() = beside.any { t -> t.clips.any { it.enabled } }
    }

    /** [keep]: whether a clip's volume is left as it is (drawn by hand). */
    fun around(q: SequenceSnap, music: Int, keep: (ClipSnap) -> Boolean): Around {
        val (kept, lowered) = q.audio.getOrNull(music)?.clips.orEmpty().filter { it.enabled }.partition(keep)
        // a muted track, or one left out by another's solo, speaks no words the music should make room for
        val anySolo = q.audio.any { it.solo }
        val (heard, unheard) = q.audio.filterIndexed { i, _ -> i != music }.partition { CompositionBuilder.trackPlays(it, anySolo, 1f) }
        return Around(lowered, kept.map { it.id }, heard, unheard.flatMap { t -> t.clips.filter { it.enabled }.map { it.id } })
    }

    /** The volume curve a music clip gets: its level before the ducking ([base], dB) and its keyframes (ticks, dB); none = [base] all through. */
    data class Curve(val base: Double, val keys: List<Pair<Long, Double>>)

    /**
     * Clip [c] lowered by [reduce] dB under [regions]. [before]: its level before the ducking it already has (null = its
     * volume isn't ducking's). null: left as it is.
     */
    fun curve(c: ClipSnap, before: Double?, regions: List<Pair<Double, Double>>, reduce: Double, fps: Double): Curve? {
        // with ducking on it already, the level before it, else its highest key (the level between the words): from the
        // level it had come down to, every new run would lower the music by the amount again
        val base = before ?: baseLevel(c.levelDb, c.kf[KfKeys.LEVEL]?.mapNotNull { it.v.firstOrNull() }.orEmpty())
        val keys = keys(regions, c.start, c.start + c.duration, base, reduce)
        // nothing is said over it any more: the ducking from an earlier run goes
        if (keys.isEmpty()) return if (before != null) Curve(base, emptyList()) else null
        val out = ArrayList<Pair<Long, Double>>()
        for ((t, v) in keys) {
            val ticks = FrameTime.ticks(t, fps)
            if (out.lastOrNull()?.first != ticks) out += ticks to v.coerceIn(-60.0, 15.0)
        }
        return Curve(base, out)
    }
}
