package se.gendut.klipp.engine

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Audio fade over the timeline's [t0, t1]: fade in (sin) or out (cos) – "constant power", so a
 * crossfade (one out, the other in) keeps the same perceived loudness all the way.
 */
data class AudioRamp(val t0: Double, val t1: Double, val fadeIn: Boolean) {
    fun gain(t: Double): Float {
        if (t1 <= t0) return if (fadeIn) 1f else 0f
        val p = ((t - t0) / (t1 - t0)).coerceIn(0.0, 1.0)
        return (if (fadeIn) sin(p * PI / 2) else cos(p * PI / 2)).toFloat()
    }
}

/** A piece of audio on the timeline: source, time, clip volume and optional ramps (in and/or out). */
data class AudioPiece(
    val start: Double, val dur: Double, val item: Long, val srcIn: Double, val speed: Double, val levelDb: Double,
    val ramps: List<AudioRamp> = emptyList(),
    /** Clip volume keyframes (dB), empty = fixed [levelDb]. */
    val levelKf: List<Kf> = emptyList(),
    /** The clip (for audio effects and live sliders). */
    val clip: Long = 0,
    val afx: List<AfxSnap> = emptyList(),
    /** The file's audio stream and the stream's channels the clip plays (ClipSnap.audioStream / sourceChannels). */
    val stream: Int = 0,
    val channels: List<Int> = emptyList(),
    /** The item whose file's streams [stream] counts (the clip's own unless it plays a reversed or rendered file). */
    val layoutItem: Long = item,
    /** The track's effects this piece plays after its own; null = the track's ([ClipSnap.trackAfx]). */
    val trackAfx: List<AfxSnap>? = null,
    /** The clip's keyframes run backwards ([ClipSnap.keysReversed], also from its reversed file): [levelKf] evaluate backwards too. */
    val reversed: Boolean = false,
) {
    val end get() = start + dur
    fun gain(t: Double): Float = ramps.fold(1f) { g, r -> g * r.gain(t) }
    /** Does the volume need to follow time (fade or keyframes)? */
    val varying get() = ramps.isNotEmpty() || levelKf.isNotEmpty()
    fun levelAt(t: Double): Double = levelKf.valueAt(t, reversed = reversed) ?: levelDb
}

/** An audio track becomes a base sequence plus (for crossfades) a sequence of overlapping pieces. */
data class AudioTrackPlan(val base: List<AudioPiece>, val over: List<AudioPiece>)

object AudioPlanner {
    private const val EPS = 1e-6

    /** The clip's stream and channels on its piece (a crossfade's extra pieces too), and its direction for the level keys. */
    private fun AudioPiece.sound(c: ClipSnap) = copy(stream = c.audioStream, channels = c.sourceChannels, layoutItem = c.layoutItem ?: c.item, trackAfx = c.trackAfx, reversed = c.keysReversed)

    fun plan(t: TrackSnap, mediaDur: (Long) -> Double?): AudioTrackPlan {
        val clips = t.clips.sortedBy { it.start }
        val byId = clips.associateBy { it.id }
        val base = ArrayList<AudioPiece>()
        val over = ArrayList<AudioPiece>()
        // each side's fade within the sound it has: the outgoing clip's file can end at (or just after) the cut – it then
        // fades all the way out by the cut (it stood at 68 % and stopped dead there: a hard cut in a crossfade), the
        // incoming one likewise from where its file begins
        fun tail(c: ClipSnap): Double = mediaDur(c.item)?.let { md -> ((md - (c.sourceIn + c.duration * c.speed)) / c.speed.coerceAtLeast(1e-9)).coerceAtLeast(0.0) } ?: Double.MAX_VALUE
        fun head(c: ClipSnap): Double = c.sourceIn / c.speed.coerceAtLeast(1e-9)
        fun outRamp(x: TransitionSnap, from: ClipSnap): AudioRamp {
            val cut = x.to?.let { byId[it] }?.start ?: (from.start + from.duration)
            return AudioRamp(x.start, minOf(x.end, cut + tail(from)).coerceAtLeast(x.start), false)
        }
        fun inRamp(x: TransitionSnap, to: ClipSnap): AudioRamp = AudioRamp(maxOf(x.start, to.start - head(to)).coerceAtMost(x.end), x.end, true)
        for (c in clips) {
            // all transitions touching the clip: fade in at the start, out at the end
            val ins = t.transitions.filter { it.to == c.id }.map { inRamp(it, c) }
            val outs = t.transitions.filter { it.from == c.id }.map { outRamp(it, c) }
            val ramps = ins + outs
            val lk = c.kf[KfKeys.LEVEL].orEmpty()
            // a ramp of no length has nothing to play (and a fade-out of none would read as silence all the way)
            val real = ramps.filter { it.t1 - it.t0 > EPS }
            // one piece for the whole clip with all its ramps: every piece is an item of its own with its own effect
            // chains (Playback's audioSequence), so a piece per fade edge started the clip's and the track's effects
            // over inside the clip – an echo's repeats stopped dead where a fade-out began. The ramps give the same
            // volume folded together as split, as long as each one sits on its clip's edge: a fade-in from the clip's
            // start (or before it), a fade-out to its end (or after it) – 1 outside their own span, as the pieces had.
            // The engine keeps fades on the edges; one that doesn't reach its edge (a project made elsewhere) is split
            // as before, so the clip plays at full volume after a fade-out that ends inside it instead of silent.
            if (real.all { if (it.fadeIn) it.t0 <= c.start + EPS else it.t1 >= c.end - EPS }) {
                base += AudioPiece(c.start, c.duration, c.item, c.sourceIn, c.speed, c.levelDb, real, lk, c.id, c.afx).sound(c)
                continue
            }
            // split at the ramp edges so each piece only has the ramps that apply there
            val cuts = sortedSetOf(c.start, c.end)
            for (r in ramps) { cuts += r.t0.coerceIn(c.start, c.end); cuts += r.t1.coerceIn(c.start, c.end) }
            val edges = cuts.toList()
            for (k in 0 until edges.size - 1) {
                val a = edges[k]; val b = edges[k + 1]
                if (b - a <= EPS) continue
                val mid = (a + b) / 2
                base += AudioPiece(a, b - a, c.item, c.sourceIn + (a - c.start) * c.speed, c.speed, c.levelDb, ramps.filter { mid >= it.t0 && mid <= it.t1 }, lk, c.id, c.afx).sound(c)
            }
        }
        // crossfades: the incoming clip's start before the cut and the outgoing clip's end after it
        for (x in t.transitions) {
            val from = x.from?.let { byId[it] } ?: continue
            val to = x.to?.let { byId[it] } ?: continue
            val cut = to.start
            // only as much as exists before the clip's in point; the piece is shortened at the start so it ends exactly at the cut
            val pre = (cut - x.start).coerceAtMost(to.sourceIn / to.speed.coerceAtLeast(1e-9))
            if (pre > EPS) {
                over += AudioPiece(cut - pre, pre, to.item, (to.sourceIn - pre * to.speed).coerceAtLeast(0.0), to.speed, to.levelDb, listOf(inRamp(x, to)), to.kf[KfKeys.LEVEL].orEmpty(), to.id, to.afx).sound(to)
            }
            if (x.end - cut > EPS) {
                val s0 = from.sourceIn + from.duration * from.speed
                var len = x.end - cut
                mediaDur(from.item)?.let { md -> len = len.coerceAtMost((md - s0) / from.speed) }
                if (len > EPS) over += AudioPiece(cut, len, from.item, s0, from.speed, from.levelDb, listOf(outRamp(x, from)), from.kf[KfKeys.LEVEL].orEmpty(), from.id, from.afx).sound(from)
            }
        }
        return AudioTrackPlan(base, over.sortedBy { it.start })
    }
}

/**
 * A clip's volume while it is being dragged (its slider, or its volume line in the timeline): heard on that clip alone.
 * It was the whole mix's volume – every track went down with it, and raising it couldn't be heard (a player's volume
 * stops at 1) – while the change, once let go, was the clip's alone. Heard as an effect slider's change is: after the
 * sound already read ahead.
 *
 * Only the interactive preview reads it – through [provider], handed to its composition (CompositionBuilder's
 * `liveLevel`). An export or any other render is built without one and never reads this. The drag belongs to a
 * project: clip ids are a project's own, so another project's clip with the same id is never changed by it.
 */
object LiveLevel {
    private class Live(val project: String?, val clip: Long, val gain: Float)
    @Volatile private var live: Live? = null

    /** Clip [clip] of project [project] [db] louder (or quieter) than its own level for now; a null clip or dB: none. */
    fun set(project: String?, clip: Long?, db: Float?) {
        live = if (clip == null || db == null) null else Live(project, clip, Math.pow(10.0, db / 20.0).toFloat())
    }

    /** No clip is dragged (a gesture ended or was called off, the preview closed, another project opened). */
    fun clear() { live = null }

    /** The gain for clip [clip] of project [project]: 1 unless that very clip of that very project is dragged. */
    fun gainFor(project: String?, clip: Long): Float = live?.takeIf { it.clip == clip && it.project == project }?.gain ?: 1f

    /** What the preview's sounds read: the drag on [project]'s clips, [project] asked at every read (the open one). */
    fun provider(project: () -> String?): (Long) -> Float = { clip -> gainFor(project(), clip) }
}

/**
 * Time-varying volume: the clip's level and fade ramps ([clip]) and/or the track's volume with
 * automation × master ([track]). Time is counted in output samples from the start of the piece; after a
 * seek the stream's position offset is used if it lies within the piece. With [meter] ≥ 0 the level
 * is measured after the volume (the mixer's meters). [live]: the interactive preview's dragged level per clip
 * ([LiveLevel.provider]); null – an export, a render – reads none.
 */
@OptIn(UnstableApi::class)
class GainRampProcessor(
    private val piece: AudioPiece,
    private val trackGain: Float,
    private val clip: Boolean = true,
    private val track: TrackSnap? = null,
    private val master: Float = 1f,
    private val meter: Int = -1,
    private val live: ((Long) -> Float)? = null,
) : BaseAudioProcessor() {
    private var framesOut = 0L
    private var offsetUs = 0L

    /** The clip the piece is of, and whether its level is applied here (tests). */
    internal val clipId: Long get() = piece.clip
    internal val appliesClipLevel: Boolean get() = clip

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    /** The volume at a time (seconds from the start of the piece). */
    fun gainAt(local: Double): Float {
        val t = piece.start + local
        val c = if (clip) CompositionBuilder.dbToGain(piece.levelAt(t)) * piece.gain(t) * (live?.invoke(piece.clip) ?: 1f) else 1f
        val tr = if (track != null) CompositionBuilder.dbToGain(track.volumeAt(t)) * master else trackGain
        return c * tr
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val fmt = inputAudioFormat
        val ch = fmt.channelCount
        val bytesPerSample = if (fmt.encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val frames = inputBuffer.remaining() / (ch * bytesPerSample)
        val out = replaceOutputBuffer(inputBuffer.remaining()).order(ByteOrder.nativeOrder())
        val inBuf = inputBuffer.order(ByteOrder.nativeOrder())
        val rate = fmt.sampleRate.toDouble()
        // meter: the peak per 10 ms block, stamped with its timeline time (see Meters)
        var peak = 0f
        val block = (fmt.sampleRate / 100).coerceAtLeast(1)
        val startUs = Math.round((piece.start + offsetUs / 1e6 + framesOut / rate) * 1e6)
        // the volume is computed every 64 samples and interpolated linearly in between (exact for ramps, no stair-stepping)
        var g0 = 0f
        var g1 = 0f
        for (f in 0 until frames) {
            if (f % 64 == 0) {
                g0 = gainAt(offsetUs / 1e6 + (framesOut + f) / rate)
                g1 = gainAt(offsetUs / 1e6 + (framesOut + minOf(f + 64, frames)) / rate)
            }
            val blockLen = minOf(64, frames - (f - f % 64))
            val g = g0 + (g1 - g0) * ((f % 64).toFloat() / blockLen)
            for (c in 0 until ch) {
                if (bytesPerSample == 2) {
                    val v = (inBuf.short * g).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    out.putShort(v.toShort())
                    if (meter >= 0) { val a = abs(v) / 32768f; if (a > peak) peak = a }
                } else {
                    val v = inBuf.float * g
                    out.putFloat(v)
                    if (meter >= 0) { val a = abs(v); if (a > peak) peak = a }
                }
            }
            if (meter >= 0 && ((f + 1) % block == 0 || f == frames - 1)) {
                Meters.report(meter, startUs + (f - f % block) * 1_000_000L / fmt.sampleRate, peak)
                peak = 0f
            }
        }
        // (diagnostics: what each faded piece plays, every 50 ms – the cut trace's "afade" lines)
        if (CutTrace.on && piece.ramps.isNotEmpty() && clip) {
            val step = (rate / 20).toLong()
            var k = framesOut - framesOut % step + if (framesOut % step == 0L) 0 else step
            while (k < framesOut + frames) {
                val local = offsetUs / 1e6 + k / rate
                CutTrace.log("afade", "piece=${"%.2f".format(java.util.Locale.ROOT, piece.start)}-${"%.2f".format(java.util.Locale.ROOT, piece.end)} clip=${piece.clip} t=${"%.3f".format(java.util.Locale.ROOT, piece.start + local)} g=${"%.3f".format(java.util.Locale.ROOT, gainAt(local))} in=${if (piece.ramps.any { it.fadeIn }) 1 else 0} off=${offsetUs / 1000}")
                k += step
            }
        }
        framesOut += frames
        out.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        framesOut = 0
        val off = streamMetadata.positionOffsetUs
        offsetUs = if (off > 0 && off < (piece.dur * 1e6).toLong()) off else 0L
    }

    override fun onReset() {
        framesOut = 0
        offsetUs = 0
    }
}

/**
 * Ends a piece's sound at its length ([durUs], timeline time: after its speed): Media3 ends a clipped item at the first
 * block that starts past its end, but keeps that block whole, and nothing after cuts it – the next piece then starts
 * that much later (F93). A WAV (a stand-in, a reversed or rendered file, an imported recording) is read in blocks of
 * 100 ms: it ran up to 100 ms past its clip, and every piece after it on the track was late by as much (measured on the
 * phone: 60 ms after a clip ending 40 ms into a block); other codecs by up to a frame (AAC: 21 ms). After a seek the
 * stream's position offset within the piece is counted in.
 */
@OptIn(UnstableApi::class)
class LengthCap(private val durUs: Long) : BaseAudioProcessor() {
    private var framesOut = 0L
    private var offsetUs = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val fmt = inputAudioFormat
        val frameBytes = fmt.channelCount * (if (fmt.encoding == C.ENCODING_PCM_FLOAT) 4 else 2)
        val frames = inputBuffer.remaining() / frameBytes
        // the frames the piece still has: up to its length from where this stream started in it
        val total = Math.floorDiv((durUs - offsetUs) * fmt.sampleRate + 999_999L, 1_000_000L)
        val keep = (total - framesOut).coerceIn(0L, frames.toLong()).toInt()
        val out = replaceOutputBuffer(keep * frameBytes)
        val lim = inputBuffer.limit()
        // (nothing to keep: an empty output – Media3's one empty buffer may also be the input, so nothing is copied)
        if (keep > 0) {
            inputBuffer.limit(inputBuffer.position() + keep * frameBytes)
            out.put(inputBuffer)
            inputBuffer.limit(lim)
        }
        inputBuffer.position(lim)
        framesOut += frames
        out.flip()
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        framesOut = 0
        val off = streamMetadata.positionOffsetUs
        offsetUs = if (off > 0 && off < durUs) off else 0L
    }

    override fun onReset() {
        framesOut = 0
        offsetUs = 0
    }
}

/**
 * The level meters: peak per track (A1–A10) and the program's left/right, kept as short blocks stamped with their
 * timeline time and read at the time that is being HEARD right now ([MeterSink]'s output position). The audio is
 * processed well ahead of the loudspeaker (the sink's buffer), so a meter fed straight from the processing runs
 * ahead of the sound.
 */
object Meters {
    const val TRACKS = se.gendut.klipp.MAX_AUDIO_TRACKS
    /** Rings: the tracks, then the program's left and right. */
    private const val LEFT = TRACKS
    private const val RIGHT = TRACKS + 1
    private const val SIZE = 512
    private val times = Array(TRACKS + 2) { LongArray(SIZE) }
    private val peaks = Array(TRACKS + 2) { FloatArray(SIZE) }
    private val heads = IntArray(TRACKS + 2)
    /** How far back from the heard time a block still counts (a little over the 10 ms blocks; a 60 Hz frame). */
    private const val WINDOW_US = 40_000L

    // the output position: last value the sink reported, when, and whether it is playing
    @Volatile private var posUs = Long.MIN_VALUE
    @Volatile private var posAt = 0L
    @Volatile private var playing = false

    private fun put(ring: Int, timeUs: Long, peak: Float) = synchronized(this) {
        val h = heads[ring]
        times[ring][h] = timeUs
        peaks[ring][h] = peak
        heads[ring] = (h + 1) % SIZE
    }

    /** A block of a track's audio after its volume, starting at [timeUs] on the timeline. */
    fun report(track: Int, timeUs: Long, peak: Float) {
        if (track in 0 until TRACKS) put(track, timeUs, peak)
    }

    /** A block of the program mix (stereo; mono gives both). */
    fun reportMaster(timeUs: Long, left: Float, right: Float) {
        put(LEFT, timeUs, left)
        put(RIGHT, timeUs, right)
        trace?.let { t -> synchronized(t) { if (t.size < TRACE_MAX) t += timeUs to maxOf(left, right) } }
        note(TRACE_BLOCK, timeUs)
    }

    /**
     * Test builds (meter_trace): while set, what reaches the sink in arrival order – [System.nanoTime], kind, value: a
     * block's timeline time, the output position the sink reports, play, pause, flush. Tells blocks the sink was given
     * ahead and then dropped (a flush) from what was heard (the position while it plays).
     */
    @Volatile var traceLog: ArrayList<LongArray>? = null
    const val TRACE_BLOCK = 0
    const val TRACE_POSITION = 1
    const val TRACE_PLAY = 2
    const val TRACE_PAUSE = 3
    const val TRACE_FLUSH = 4

    fun note(kind: Int, value: Long) {
        traceLog?.let { t -> synchronized(t) { if (t.size < TRACE_MAX) t += longArrayOf(System.nanoTime(), kind.toLong(), value) } }
    }

    /** Test builds (the bridge's meter_trace): the program's blocks as they reach the sink – time and peak – while set. */
    @Volatile var trace: ArrayList<Pair<Long, Float>>? = null
    private const val TRACE_MAX = 200_000

    /** The sink's output position (called on the playback thread). */
    fun position(us: Long) {
        posUs = us
        posAt = System.nanoTime()
        note(TRACE_POSITION, us)
    }

    fun playing(on: Boolean) {
        if (on) posAt = System.nanoTime()
        playing = on
    }

    /** The time heard right now (µs), or null when nothing plays. */
    fun heardUs(now: Long = System.nanoTime()): Long? {
        val p = posUs
        if (!playing || p == Long.MIN_VALUE) return null
        // the sink is asked for its position every few ms while it plays; between the calls the time runs on
        val since = now - posAt
        if (since > 300_000_000L) return null
        return p + since / 1000
    }

    private fun level(ring: Int, at: Long): Float = synchronized(this) {
        var m = 0f
        val t = times[ring]
        val pk = peaks[ring]
        for (k in 0 until SIZE) {
            val d = at - t[k]
            if (d in 0..WINDOW_US && pk[k] > m) m = pk[k]
        }
        m
    }

    /** A track's peak (linear) at the heard time ([atUs]); 0 when paused. */
    fun read(track: Int, atUs: Long? = heardUs()): Float = if (atUs == null || track !in 0 until TRACKS) 0f else level(track, atUs)

    /** The program's (left, right) peak (linear, above 1 = clipping) at the heard time ([atUs]); zeros when paused. */
    fun master(atUs: Long? = heardUs()): Pair<Float, Float> = if (atUs == null) 0f to 0f else level(LEFT, atUs) to level(RIGHT, atUs)

    /** After a seek or a new composition: the blocks of the old position do not apply. */
    fun clear() = synchronized(this) {
        for (t in times) t.fill(Long.MIN_VALUE / 2)
        peaks.forEach { it.fill(0f) }
    }

    init { clear() }
}

/**
 * The program's final audio sink: measures the mix that is actually played (after the mixer and the composition's
 * effects, with the player's volume) for [Meters], with the time each block will be heard.
 */
@OptIn(UnstableApi::class)
class MeterSink(sink: androidx.media3.exoplayer.audio.AudioSink) : androidx.media3.exoplayer.audio.ForwardingAudioSink(sink) {
    private var encoding = C.ENCODING_INVALID
    private var channels = 0
    private var rate = 0
    @Volatile private var volume = 1f

    override fun configure(audioSinkConfig: androidx.media3.exoplayer.audio.AudioSink.AudioSinkConfig) {
        val f = audioSinkConfig.format
        encoding = f.pcmEncoding
        channels = f.channelCount
        rate = f.sampleRate
        super.configure(audioSinkConfig)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val from = buffer.position()
        val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        // only what the sink took (a buffer it could not take all of comes again, with the rest)
        val to = buffer.position()
        if (to > from) runCatching { measure(buffer, from, to, presentationTimeUs) }
        return handled
    }

    private fun measure(buf: ByteBuffer, from: Int, to: Int, timeUs: Long) {
        val bytes = when (encoding) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val ch = channels
        if (ch <= 0 || rate <= 0) return
        val frameBytes = bytes * ch
        val frames = (to - from) / frameBytes
        val block = (rate / 100).coerceAtLeast(1) // 10 ms
        val b = buf.duplicate().order(ByteOrder.nativeOrder())
        val g = volume
        var f = 0
        while (f < frames) {
            val n = minOf(block, frames - f)
            var l = 0f
            var r = 0f
            for (k in f until f + n) {
                val at = from + k * frameBytes
                for (c in 0 until ch) {
                    val v = if (bytes == 2) abs(b.getShort(at + c * 2) / 32768f) else abs(b.getFloat(at + c * 4))
                    // stereo and more: even channels left, odd right (5.1: L C … – close enough for a meter); mono both
                    if (ch == 1 || c % 2 == 0) { if (v > l) l = v }
                    if (ch == 1 || c % 2 == 1) { if (v > r) r = v }
                }
            }
            Meters.reportMaster(timeUs + f * 1_000_000L / rate, l * g, r * g)
            f += n
        }
    }

    /** The clock the picture follows: the audio position with its corrections taken up gradually (see [ClockSmoother]). */
    private val clock = ClockSmoother().also { c -> c.onStep = { CutTrace.log("sink", "step ${it} µs") } }
    @Volatile private var playAtNs = 0L
    private var startNoted = true

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        val raw = super.getCurrentPositionUs(sourceEnded)
        if (raw == androidx.media3.exoplayer.audio.AudioSink.CURRENT_POSITION_NOT_SET) { clock.reset(); return raw }
        val now = System.nanoTime()
        val p = clock.next(raw, now, playbackParameters.speed)
        // diagnostics: how long after play the audio position starts to run (the picture waits for it)
        if (!startNoted && CutTrace.on) {
            if (firstRaw == Long.MIN_VALUE) firstRaw = raw
            else if (raw > firstRaw) { startNoted = true; CutTrace.log("sink", "position runs ${(now - playAtNs) / 1_000_000} ms after play") }
        }
        Meters.position(p)
        return p
    }
    private var firstRaw = Long.MIN_VALUE

    override fun setVolume(volume: Float) {
        this.volume = volume
        super.setVolume(volume)
    }

    override fun play() {
        clock.reset()
        playAtNs = System.nanoTime(); firstRaw = Long.MIN_VALUE; startNoted = false
        super.play()
        Meters.playing(true)
        Meters.note(Meters.TRACE_PLAY, 0)
    }

    override fun pause() {
        Meters.note(Meters.TRACE_PAUSE, 0)
        Meters.playing(false)
        clock.reset()
        super.pause()
    }

    override fun flush() {
        Meters.note(Meters.TRACE_FLUSH, 0)
        Meters.playing(false)
        Meters.clear()
        clock.reset()
        super.flush()
    }

    override fun reset() {
        Meters.playing(false)
        Meters.clear()
        clock.reset()
        super.reset()
    }
}

/** The bridge to the audio effect chains (replaceable in tests). */
interface FxNative {
    fun create(json: String): Long
    fun free(fx: Long)
    fun set(fx: Long, index: Int, param: String, value: Double): Boolean
    fun latency(fx: Long, rate: Int): Int
    fun reset(fx: Long)
    fun process(fx: Long, data: FloatArray, len: Int, channels: Int, rate: Int)
    /** In a direct ByteBuffer without copies (false = not possible, use [process]). */
    fun processDirect(fx: Long, buf: ByteBuffer, offset: Int, frames: Int, channels: Int, float: Boolean, rate: Int): Boolean = false
}

/** The engine's DSP (filmcraft-audio-dsp) via JNI. If the library is missing everything is a no-op. */
object EngineFx : FxNative {
    override fun create(json: String): Long = runCatching { Engine.nativeFxNew(json) }.getOrDefault(0L)
    override fun free(fx: Long) { runCatching { Engine.nativeFxFree(fx) } }
    override fun set(fx: Long, index: Int, param: String, value: Double): Boolean = runCatching { Engine.nativeFxSet(fx, index, param, value) }.getOrDefault(false)
    override fun latency(fx: Long, rate: Int): Int = runCatching { Engine.nativeFxLatency(fx, rate) }.getOrDefault(0)
    override fun reset(fx: Long) { runCatching { Engine.nativeFxReset(fx) } }
    override fun process(fx: Long, data: FloatArray, len: Int, channels: Int, rate: Int) { runCatching { Engine.nativeFxProcess(fx, data, len, channels, rate) } }
    override fun processDirect(fx: Long, buf: ByteBuffer, offset: Int, frames: Int, channels: Int, float: Boolean, rate: Int): Boolean =
        buf.isDirect && runCatching { Engine.nativeFxProcessDirect(fx, buf, offset, frames, channels, float, rate) }.getOrDefault(false)
}

/**
 * The chains used by the current composition, per clip: so a slider can change the effect while dragging
 * (without rebuilding playback), and so they are released when the composition is replaced.
 */
class FxRegistry(private val native: FxNative = EngineFx) {
    private val byClip = HashMap<Long, MutableList<Long>>()

    @Synchronized fun create(clip: Long, afx: List<AfxSnap>): Long {
        if (afx.none { it.on }) return 0L
        val id = native.create(AfxSnap.chainJson(afx))
        if (id != 0L) byClip.getOrPut(clip) { ArrayList() } += id
        return id
    }

    companion object {
        /** A track's effects (inserts) are registered under this key – apart from the clips' ids. */
        fun trackKey(track: Long) = -1L - track
    }

    /** A slider is dragged: all chains for the clip get the value immediately. */
    @Synchronized fun live(clip: Long, index: Int, param: String, value: Double) {
        byClip[clip]?.forEach { native.set(it, index, param, value) }
    }

    /** After a change in the engine (undo, another device …): the chains get the engine's values. */
    @Synchronized fun sync(clips: List<ClipSnap>, tracks: List<TrackSnap> = emptyList()) {
        for (c in clips) {
            val ids = byClip[c.id] ?: continue
            for (e in c.afx) for ((k, v) in e.params) ids.forEach { native.set(it, e.index, k, v) }
        }
        for (t in tracks) {
            val ids = byClip[trackKey(t.id)] ?: continue
            for (e in t.afx) for ((k, v) in e.params) ids.forEach { native.set(it, e.index, k, v) }
        }
    }

    /** All chains so far – released when no longer in use. */
    @Synchronized fun takeAll(): List<Long> { val all = byClip.values.flatten(); byClip.clear(); return all }

    /** Like [takeAll] but per clip, so they can be put back with [swapBack]. */
    @Synchronized fun takeAllByClip(): Map<Long, List<Long>> { val all = byClip.mapValues { it.value.toList() }; byClip.clear(); return all }

    /** Puts back [old] (a rebuild failed); returns the chains created since then. */
    @Synchronized fun swapBack(old: Map<Long, List<Long>>): List<Long> {
        val fresh = byClip.values.flatten()
        byClip.clear()
        old.forEach { (k, v) -> byClip[k] = v.toMutableList() }
        return fresh
    }

    fun free(ids: List<Long>) = ids.forEach { native.free(it) }
}

/**
 * The clip's audio effects (the engine's DSP) as an audio processor. The chain's latency (e.g. the noise
 * reduction's analysis window) is compensated: the first samples after a seek are skipped and the tail is
 * flushed at the end, so the audio stays in sync with the picture.
 */
@OptIn(UnstableApi::class)
class FxProcessor(private val fx: Long, private val native: FxNative = EngineFx) : BaseAudioProcessor() {
    private var latency = 0
    private var skip = 0
    /**
     * The tail went out for this stream. The pipeline asks for the end of stream again until the processor has ended,
     * and every call put out a new tail (replacing the one not yet taken): the processor never ended, the item after it
     * never started – playback stood still at the end of every piece (a fade splits a clip into pieces).
     */
    private var tailDone = false
    private var buf = FloatArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (fx == 0L) return AudioProcessor.AudioFormat.NOT_SET
        if ((inputAudioFormat.encoding != C.ENCODING_PCM_16BIT && inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT) || inputAudioFormat.channelCount !in 1..2) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        latency = native.latency(fx, inputAudioFormat.sampleRate).coerceIn(0, inputAudioFormat.sampleRate)
        skip = latency
        tailDone = false
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        // the pipeline polls with AudioProcessor.EMPTY_BUFFER, which is also our initial output buffer:
        // out.put(inputBuffer) below would then put a buffer into itself (IllegalArgumentException → player error)
        if (!inputBuffer.hasRemaining()) return
        val fmt = inputAudioFormat
        val ch = fmt.channelCount
        val f32 = fmt.encoding == C.ENCODING_PCM_FLOAT
        val bps = if (f32) 4 else 2
        val frames = inputBuffer.remaining() / (ch * bps)
        val drop = minOf(skip, frames)
        // fast path: copy straight into the output buffer and let the DSP work there (no Java arrays)
        val out = replaceOutputBuffer(frames * ch * bps).order(ByteOrder.nativeOrder())
        val start = inputBuffer.position()
        out.put(inputBuffer)
        out.flip()
        if (native.processDirect(fx, out, 0, frames, ch, f32, fmt.sampleRate)) {
            skip -= drop
            out.position(drop * ch * bps)
            return
        }
        // fallback: via a float array
        inputBuffer.position(start)
        val n = frames * ch
        if (buf.size < n) buf = FloatArray(n)
        val inBuf = inputBuffer.order(ByteOrder.nativeOrder())
        for (i in 0 until n) buf[i] = if (f32) inBuf.float else inBuf.short / 32768f
        native.process(fx, buf, n, ch, fmt.sampleRate)
        skip -= drop
        write((frames - drop) * ch, drop * ch, f32)
    }

    private fun write(count: Int, from: Int, f32: Boolean) {
        val out = replaceOutputBuffer(count * (if (f32) 4 else 2)).order(ByteOrder.nativeOrder())
        for (i in from until from + count) {
            val v = buf[i]
            if (f32) out.putFloat(v) else out.putShort((v * 32768f).toInt().coerceIn(-32768, 32767).toShort())
        }
        out.flip()
    }

    override fun onQueueEndOfStream() {
        if (tailDone) return
        tailDone = true
        // the tail: as many samples as were skipped at the start (so the length matches)
        val tail = latency - skip
        if (tail <= 0) return
        val fmt = inputAudioFormat
        val ch = fmt.channelCount
        val n = tail * ch
        if (buf.size < n) buf = FloatArray(n)
        java.util.Arrays.fill(buf, 0, n, 0f)
        native.process(fx, buf, n, ch, fmt.sampleRate)
        write(n, 0, fmt.encoding == C.ENCODING_PCM_FLOAT)
    }

    override fun onFlush(streamMetadata: AudioProcessor.StreamMetadata) {
        native.reset(fx)
        skip = latency
        tailDone = false
    }
}

/**
 * The program's audio track, asked for Android's low-latency output path ([lowLatency]): the picture waits for the audio
 * position to start after play (the sound is the clock), and that takes the output path's latency. Left to itself a
 * media track with Media3's half-second buffer goes to the power-saving deep-buffer output; asked for low latency it
 * plays on the primary one even when the fast path itself is refused (the mix's rate isn't the output's). On the vivo
 * the position starts 61–76 ms after play instead of 97–125 ms (two rounds of four starts each). When the request is
 * granted (the mix's rate is the output's, as with KlippAudio's 48 kHz mix) a normal track is made instead: a fast
 * low-latency track loses what it holds when it is paused, and the clock leapt half a second at a cut.
 */
@OptIn(UnstableApi::class)
object ProgramTracks : androidx.media3.exoplayer.audio.DefaultAudioSink.AudioTrackProvider {
    @Volatile var lowLatency = true

    override fun getAudioTrack(
        config: androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig, attributes: androidx.media3.common.AudioAttributes,
        audioSessionId: Int, context: android.content.Context?,
    ): android.media.AudioTrack {
        val default = androidx.media3.exoplayer.audio.DefaultAudioSink.AudioTrackProvider.DEFAULT
        if (config.offload || config.tunneling) return default.getAudioTrack(config, attributes, audioSessionId, context)
        if (!lowLatency) return earlyStart(default.getAudioTrack(config, attributes, audioSessionId, context))
        return earlyStart(runCatching {
            android.media.AudioTrack.Builder()
                .setAudioAttributes(attributes.audioAttributesV21.audioAttributes)
                .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(config.sampleRate).setChannelMask(config.channelConfig).setEncoding(config.encoding).build())
                .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(config.bufferSize)
                .setSessionId(audioSessionId)
                .setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build().also { CutTrace.log("sink", "low-latency track: mode ${it.performanceMode}, buffer ${it.bufferSizeInFrames} frames, ${config.sampleRate} Hz") }
        }.getOrNull()?.let { t ->
            // granted (the track's rate is the output's): a fast track drops what it holds when it is paused – the player
            // pauses it for a moment at an item edge now and then, and the clock then leapt the buffer ahead (vivo: 480 ms,
            // nine frames dropped at a cut after every rebuild). Only the refused request (the primary output) is kept
            if (t.performanceMode != android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) t
            else { t.release(); CutTrace.log("sink", "low latency granted – a normal track instead"); null }
        } ?: default.getAudioTrack(config, attributes, audioSessionId, context))
    }

    /** How much the track holds before it starts playing (ms): see [earlyStart]. */
    const val START_MS = 100

    /**
     * The track starts playing once it holds [START_MS] – not only when its whole buffer (half a second) is full, the
     * stream default. Playback reads about that far ahead of the position, and an effect with latency (noise reduction:
     * 2048 samples held back at every start) left the track just short of full: it never started, the picture waited
     * for the clock, and the stall watch rebuilt the player after 1.5 s – at every play after a seek, and at every piece a
     * fade split the clip into. (Android 12 and later; before that the track starts as before.)
     */
    private fun earlyStart(t: android.media.AudioTrack): android.media.AudioTrack {
        if (android.os.Build.VERSION.SDK_INT >= 31) runCatching {
            val frames = (t.sampleRate.toLong() * START_MS / 1000).toInt().coerceIn(1, t.bufferSizeInFrames.coerceAtLeast(1))
            t.setStartThresholdInFrames(frames)
            CutTrace.log("sink", "start threshold ${t.startThresholdInFrames} of ${t.bufferSizeInFrames} frames")
        }
        return t
    }
}
