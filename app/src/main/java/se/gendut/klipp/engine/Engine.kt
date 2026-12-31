package se.gendut.klipp.engine

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** Ticks per second in FilmCraft (`filmcraft_time::TICKS_PER_SECOND`). */
const val TICKS_PER_SECOND = 254_016_000_000L

fun secToTicks(s: Double): Long = Math.round(s * TICKS_PER_SECOND)

/** Times in whole frames (for everything that moves edges in the timeline). */
object FrameTime {
    /** The frame rate as a fraction (n/d): the common NTSC rates exactly. */
    fun rate(fps: Double): Pair<Long, Long> {
        val f = fps.takeIf { it.isFinite() && it >= 1.0 } ?: 25.0
        val known = listOf(24000L to 1001L, 30000L to 1001L, 60000L to 1001L, 48000L to 1001L, 120000L to 1001L)
        known.firstOrNull { (n, d) -> kotlin.math.abs(f - n.toDouble() / d) < 1e-3 }?.let { return it }
        return if (kotlin.math.abs(f - Math.round(f)) < 1e-3) Math.round(f) to 1L else Math.round(f * 1000) to 1000L
    }

    /**
     * A source mark (In/Out in a clip's file) at [sec], in ticks: on the file's own frames ([mediaFps]; a sound file,
     * with none, on the project's). They went on the project's frames – a 60 fps clip in a 25 fps project lost its
     * marks by up to half a project frame (1/60 s became 0, 2/60 and 3/60 both 0.04 s).
     */
    fun markTicks(sec: Double, mediaFps: Double?, projectFps: Double): Long = ticks(sec, mediaFps?.takeIf { it.isFinite() && it >= 1.0 } ?: projectFps)

    /**
     * A source's In and Out as the source monitor shows them ([inSec], and [outSec] the start of the last frame) → the
     * ticks the engine stores. The monitor steps, shows and marks on [sourceFps], the rate measured from the file's
     * frames when it has been probed (MediaProbe.markRate); the engine reads the file at its own [engineFps] and counts Out
     * as including one of ITS frames. Both marks go on the monitor's frames, and Out is stored that one engine frame
     * before the end of the monitor's frame, so the clip the engine places ends where the frame marked ends. The marks
     * went on the engine's frames: a phone's 100 fps file the engine reads as 120 (or 85.7) stored another frame than
     * the one the monitor showed, and its Out a frame of the wrong length. When the two rates agree (a probe not yet
     * made, an ordinary file) this is [markTicks] on both; without a picture ([sourceFps] null), the project's frames.
     * [shownMarkOut] gives the stored Out back as the monitor's.
     */
    fun sourceMarkTicks(inSec: Double?, outSec: Double?, sourceFps: Double?, engineFps: Double?, projectFps: Double): Pair<Long?, Long?> {
        val s = sourceFps?.takeIf { it.isFinite() && it >= 1.0 }
        val e = engineFps?.takeIf { it.isFinite() && it >= 1.0 }
        val inT = inSec?.let { markTicks(it, s, projectFps) }
        val outT = outSec?.let { o ->
            if (s == null || e == null || rate(s) == rate(e)) markTicks(o, s, projectFps)
            else {
                val (n, d) = rate(s)
                (frameStart(Math.round(o * n / d) + 1, n, d) - frameTicks(e)).coerceAtLeast(0L)
            }
        }
        return inT to outT
    }

    /**
     * A stored Out (the engine's: one engine frame short of the clip's end, see [sourceMarkTicks]) as the source monitor
     * shows it: the start of the monitor's frame that ends there. As stored when the rates agree. Shown as stored, the
     * Out read a frame off – and went back through [sourceMarkTicks] on the next mark, moving again each time.
     */
    fun shownMarkOut(stored: Double, sourceFps: Double?, engineFps: Double?): Double {
        val s = sourceFps?.takeIf { it.isFinite() && it >= 1.0 } ?: return stored
        val e = engineFps?.takeIf { it.isFinite() && it >= 1.0 } ?: return stored
        if (rate(s) == rate(e)) return stored
        val (n, d) = rate(s)
        val end = stored + frameTicks(e).toDouble() / TICKS_PER_SECOND
        return (Math.round(end * n / d) - 1).coerceAtLeast(0L) * d.toDouble() / n
    }

    /** One frame at [fps] in ticks, as the engine counts it (`FrameRate::frame_duration`, rounded down). */
    fun frameTicks(fps: Double): Long {
        val (n, d) = rate(fps)
        return TICKS_PER_SECOND * d / n
    }

    /**
     * The source marks that give a timeline clip back in the source monitor ("Open in Source"): In its source in, Out
     * the start of its last frame, one of the file's frames ([mediaFps]: the monitor's, see [sourceMarkTicks], which
     * stores them) long. It was counted a project frame long, so a 60 fps clip in a 25 fps project came back a project
     * frame short.
     */
    fun copyMarks(sourceIn: Double, duration: Double, speed: Double, mediaFps: Double?, projectFps: Double): Pair<Double, Double> {
        val frame = 1.0 / (mediaFps?.takeIf { it.isFinite() && it >= 1.0 } ?: projectFps.coerceAtLeast(1.0))
        return sourceIn to (sourceIn + duration * kotlin.math.abs(speed) - frame).coerceAtLeast(sourceIn)
    }

    /** Nearest whole frame to [sec] at [fps], in ticks (exactly the engine's frame boundary). */
    fun ticks(sec: Double, fps: Double): Long {
        val (n, d) = rate(fps)
        return frameStart(Math.round(sec * n / d), n, d)
    }

    /** Frame [f]'s start at the rate n/d, in ticks. */
    private fun frameStart(f: Long, n: Long, d: Long): Long {
        val per = TICKS_PER_SECOND * d
        return if (per % n == 0L) f * (per / n) else Math.round(f.toDouble() * per / n)
    }
}

/**
 * A new caption's start and length for captions.add: the start as the tick of the nearest frame (the engine floors
 * seconds – a Float playhead at 5.2 s is 5.1999998 and went in a frame early), the length in whole frames (a hair over,
 * so the floor keeps the frame count).
 */
fun captionAddTiming(at: Float, seconds: Double, fps: Double): Pair<Long, Double> {
    val f = fps.takeIf { it.isFinite() && it >= 1.0 } ?: 25.0
    return FrameTime.ticks(at.toDouble(), f) to Math.round(seconds * f).coerceAtLeast(1) / f + 1e-6
}

class EngineException(message: String) : Exception(message)

/**
 * Thin Kotlin side of the Rust bridge. The engine isn't thread-safe, so all calls go through a dedicated thread.
 */
class Engine {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "filmcraft").apply { isDaemon = true } }
    private val dispatcher = executor.asCoroutineDispatcher()
    @Volatile private var handle: Long = 0
    @Volatile private var closed = false

    init {
        // the library is loaded in the companion; if that failed the constructor must throw (the app then shows prototype mode)
        loadError?.let { throw it }
        handle = nativeNew()
        if (handle == 0L) throw EngineException("engine could not be started")
    }

    /** The handle, or an error if the engine is closed (called only on the engine thread). */
    private fun live(): Long {
        val h = handle
        if (closed || h == 0L) throw EngineException("engine is closed")
        return h
    }

    suspend fun exec(id: String, params: JSONObject = JSONObject()): JSONObject = withContext(dispatcher) {
        val out = JSONObject(nativeExecute(live(), id, params.toString()))
        if (!out.optBoolean("ok")) throw EngineException(out.optString("error", "unknown error in $id"))
        out.optJSONObject("result") ?: JSONObject().put("value", out.opt("result"))
    }

    /** Like [exec] but returns an error instead of throwing (cancellation is rethrown). */
    suspend fun tryExec(id: String, params: JSONObject = JSONObject()): Result<JSONObject> =
        try {
            Result.success(exec(id, params))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

    /** The whole project state. An engine error is thrown (otherwise it became an empty timeline that looked valid). */
    suspend fun snapshot(): Snapshot = withContext(dispatcher) {
        val o = JSONObject(nativeSnapshot(live()))
        if (o.has("error") && !o.has("sequence") && !o.has("media")) throw EngineException(o.optString("error", "engine state could not be read"))
        Snapshot.parse(o)
    }

    /** The engine's state as it gives it (JSON text) – for the agent bridge, which shows it unparsed. */
    suspend fun snapshotJson(): String = withContext(dispatcher) { nativeSnapshot(live()) }

    /** Frees the engine on its own thread (after calls already running), then the thread. */
    fun close() {
        if (closed) return
        closed = true
        val free = executor.submit {
            val h = handle
            handle = 0
            if (h != 0L) nativeFree(h)
        }
        executor.shutdown()
        // wait briefly; a long call in progress frees the engine itself when it finishes
        runCatching { free.get(2, TimeUnit.SECONDS) }
    }

    companion object {
        /** Set if the library couldn't be loaded. Loaded here so nativeFx* works without an engine. */
        private val loadError: Throwable? = runCatching { System.loadLibrary("klipp_bridge") }.exceptionOrNull()

        // audio effect chains (no session needed – see rust/src/audio.rs); requires the library to be loaded
        @JvmStatic external fun nativeFxNew(json: String): Long
        @JvmStatic external fun nativeFxFree(fx: Long)
        /** A continuous chain (F68, engine/mix): an effect that learns warms up on a fixed hold, not on the first block. */
        @JvmStatic external fun nativeFxNewContinuous(json: String): Long
        /** A parameter's value in a chain (rack index); NaN if there is none. */
        @JvmStatic external fun nativeFxGet(fx: Long, index: Int, param: String): Double
        /** How many of a chain's effects couldn't be built at [rate] (configures it); -1 for an unknown chain. */
        @JvmStatic external fun nativeFxMissing(fx: Long, rate: Int): Int
        /** Whether the native library is loaded (the F68 adapter refuses to run without it instead of passing audio through). */
        @JvmStatic fun nativeLoaded(): Boolean = loadError == null
        /** (tests: native effect chains open) */
        @JvmStatic external fun nativeFxCount(): Int
        @JvmStatic external fun nativeFxSet(fx: Long, index: Int, param: String, value: Double): Boolean
        @JvmStatic external fun nativeFxLatency(fx: Long, rate: Int): Int
        @JvmStatic external fun nativeFxReset(fx: Long)
        @JvmStatic external fun nativeFxProcess(fx: Long, data: FloatArray, len: Int, channels: Int, rate: Int)
        @JvmStatic external fun nativeFxProcessDirect(fx: Long, buf: java.nio.ByteBuffer, offset: Int, frames: Int, channels: Int, float: Boolean, rate: Int): Boolean
        @JvmStatic external fun nativeMeasureWav(path: String): String
        /** Rendered sound effects (rust/src/offline.rs, version 4+): raw 32-bit float PCM → 32-bit float WAV. null = done, else the error. */
        @JvmStatic external fun nativeAfxRender(json: String, raw: String, rate: Int, channels: Int, out: String, job: Long): String?
        @JvmStatic external fun nativeAfxProgress(job: Long): Float
        @JvmStatic external fun nativeAfxVersion(): Int
        /** Curve for a graphical effect editor: "response" (dB at Hz) or "transfer" (dB out for dB in). */
        @JvmStatic external fun nativeFxCurve(json: String, kind: String, xs: DoubleArray): DoubleArray?
        // window tracking (rust/src/track.rs): one tracker per direction, the luma plane straight from the decoder
        @JvmStatic external fun nativeTrackNew(w: Int, h: Int): Long
        @JvmStatic external fun nativeTrackFree(h: Long)
        @JvmStatic external fun nativeTrackDensity(h: Long, d: Float)
        @JvmStatic external fun nativeTrackFrame(h: Long, buf: java.nio.ByteBuffer, offset: Int, rowStride: Int, pixelStride: Int, srcW: Int, srcH: Int, reset: Boolean, cx: Float, cy: Float, rx: Float, ry: Float, shape: Int): FloatArray?
        @JvmStatic external fun nativeMotionFrame(h: Long, buf: java.nio.ByteBuffer, offset: Int, rowStride: Int, pixelStride: Int, srcW: Int, srcH: Int): FloatArray?
        // dense optical flow for motion blur (rust/src/flow.rs)
        @JvmStatic external fun nativeFlowNew(w: Int, h: Int): Long
        @JvmStatic external fun nativeFlowFree(h: Long)
        @JvmStatic external fun nativeFlowFrame(h: Long, buf: java.nio.ByteBuffer, offset: Int, rowStride: Int, pixelStride: Int, srcW: Int, srcH: Int): FloatArray?
        @JvmStatic external fun nativeFlowFinish(h: Long): FloatArray?
        @JvmStatic external fun nativeFaceNew(w: Int, h: Int, rotation: Int): Long
        @JvmStatic external fun nativeFaceFree(h: Long)
        @JvmStatic external fun nativeFaceFrame(h: Long, buf: java.nio.ByteBuffer, offset: Int, rowStride: Int, pixelStride: Int, srcW: Int, srcH: Int, reset: Boolean, cx: Float, cy: Float, rx: Float, ry: Float): FloatArray?
    }

    private external fun nativeNew(): Long
    private external fun nativeFree(h: Long)
    private external fun nativeExecute(h: Long, id: String, params: String): String
    private external fun nativeSnapshot(h: Long): String
}

data class MediaInfo(
    val id: Long,
    val name: String,
    val path: String?,
    val duration: Double,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val width: Int,
    val height: Int,
    val fps: Double,
    val markIn: Double?,
    val markOut: Double?,
    /** The bin in the media panel; null = top level. */
    val bin: Long? = null,
    val offline: Boolean = false,
    /** Words in the item's transcript (0 = none). */
    val words: Int = 0,
    /** What the file is: "movie", "audio" (sound only), "still" (a picture), "sequence" (numbered pictures), "synthetic". */
    val kind: String = if (hasVideo) "movie" else "audio",
    /** The video's codec, the container, the file's size (bytes) and the video's bitrate (bits/s), when known. */
    val codec: String? = null,
    val container: String? = null,
    val fileSize: Long? = null,
    val bitrate: Long? = null,
    /** The first sound stream: codec, sample rate (Hz) and channels (0 = none). */
    val audioCodec: String? = null,
    val sampleRate: Int = 0,
    val channels: Int = 0,
) {
    /** A picture (not a video): it lasts as long as it is made on the timeline. */
    val still: Boolean get() = kind == "still"
    /** The media panel's kind: video, picture or sound. */
    val panelKind: MediaKindFilter get() = when {
        still -> MediaKindFilter.IMAGES
        hasVideo -> MediaKindFilter.VIDEO
        else -> MediaKindFilter.AUDIO
    }
}

/** The media panel's filter. */
enum class MediaKindFilter { ALL, VIDEO, IMAGES, AUDIO }

/** A bin in the media panel. */
data class BinSnap(val id: Long, val name: String, val parent: Long?)

data class ClipSnap(
    val id: Long,
    val item: Long,
    val name: String,
    val start: Double,
    val duration: Double,
    val sourceIn: Double,
    val speed: Double,
    val link: Long?,
    /** Effect controls: position in sequence pixels (null = center), scale %, rotation °, opacity %, clip volume dB. */
    val x: Double? = null,
    val y: Double? = null,
    val scale: Double = 100.0,
    val rotation: Double = 0.0,
    val opacity: Double = 100.0,
    val levelDb: Double = 0.0,
    /** Set for titles (graphics clips with a text layer). */
    val text: TextSnap? = null,
    /** Keyframes per property (see KfKeys). */
    val kf: Map<String, List<Kf>> = emptyMap(),
    /** Audio effects (the engine's rack, only those with DSP). */
    val afx: List<AfxSnap> = emptyList(),
    /** Disabled (as in other editing programs, Shift+E): stays in the timeline but isn't seen/heard and isn't exported. */
    val enabled: Boolean = true,
    /** Plays in reverse (the source's end first). */
    val reverse: Boolean = false,
    /** Freeze frame: the source time (s) shown for the whole clip; null = moving picture. */
    val hold: Double? = null,
    /** Compound clip: clips with the same group are selected, moved and graded together. */
    val group: Long? = null,
    /** The engine's color label name (see ClipLabel). */
    val label: String? = null,
    /** Audio clips: the file's audio stream the clip plays (0 = the first) – see AudioChannels. */
    val audioStream: Int = 0,
    /** Audio clips: the stream's channels the clip plays (0-based; one = mono, two = left/right; empty = the first two). */
    val sourceChannels: List<Int> = emptyList(),
    /**
     * Set when the clip plays from a file made from its item's ([Reversals], [AudioRenders]): the item whose file's
     * streams [audioStream] counts (the made file holds the clip's stream of that file – a ProRes intermediate's file
     * all of its one track).
     */
    val layoutItem: Long? = null,
    /**
     * The track's effects this clip plays after its own, when not the track's (null): a clip whose file holds the
     * track's rendered effects too plays only the track's effects after them ([AudioRenders.rewrite]).
     */
    val trackAfx: List<AfxSnap>? = null,
    /**
     * Set when a reversed clip plays its reversed file forwards ([Reversals.rewrite]): [reverse] is then false (the
     * file runs forwards), but the keyframes still run backwards in media time ([keysReversed]).
     */
    val reversedFile: Boolean = false,
    /**
     * Set when [FrameSnap] moved the in point onto the file's first frame: the in point the timeline has (s). Null: the
     * in point is the timeline's ([sourceIn]). See [rawSourceIn].
     */
    val snappedFrom: Double? = null,
) {
    /** The in point as the timeline has it – before [FrameSnap] moved it: the same for the preview and the export. */
    val rawSourceIn: Double get() = snappedFrom ?: sourceIn

    /**
     * The keyframes' time direction: backwards on a reversed clip, also once it plays its reversed file forwards
     * ([reversedFile]) – the engine keeps the keys in the original media's time, so holds and eases stay put.
     */
    val keysReversed: Boolean get() = reverse || reversedFile

    /**
     * The source time (s in the file) shown at timeline time [t] – freeze frame, reverse and speed included
     * (the engine's source_time_at, without frame rounding).
     */
    fun sourceAt(t: Double): Double {
        hold?.let { return it }
        val rel = (t.coerceIn(start, start + duration) - start) * kotlin.math.abs(speed)
        return if (reverse) sourceIn + duration * kotlin.math.abs(speed) - rel else sourceIn + rel
    }

    /**
     * The timeline time at which a keyframe lands on source time [src] (s in the file): the inverse of the engine's
     * moving source time, which turns a key's timeline time into the media time it is kept at. A reversed clip counts
     * down from its source out point; a freeze frame is passed through, as effects animate through a frame hold
     * (the bridge reads keys back the same way).
     */
    fun keyTimeAt(src: Double): Double {
        val rel = (src - sourceIn) / kotlin.math.abs(speed).coerceAtLeast(1e-6)
        return (if (reverse) start + duration - rel else start + rel).coerceIn(start, start + duration)
    }

    val animatedMotion get() = kf.containsKey(KfKeys.POSITION) || kf.containsKey(KfKeys.SCALE) || kf.containsKey(KfKeys.ROTATION)
    val end get() = start + duration
    /** Moved, scaled or rotated? (The engine states the center explicitly, so compare against the center.) */
    fun hasMotion(w: Int, h: Int): Boolean = animatedMotion ||
        (x != null && kotlin.math.abs(x - w / 2.0) > 0.5) || (y != null && kotlin.math.abs(y - h / 2.0) > 0.5) ||
            kotlin.math.abs(scale - 100.0) > 0.01 || kotlin.math.abs(rotation) > 0.01
    val hasOpacity get() = opacity < 99.99 || kf.containsKey(KfKeys.OPACITY)
    val isTitle get() = text != null
}

/** An audio effect on a clip or a track: slot in the rack ([index]), effect id, on/off and the parameters. */
data class AfxSnap(val index: Int, val id: String, val on: Boolean, val params: Map<String, Double>) {
    fun toJson(): JSONObject = JSONObject().put("i", index).put("id", id).put("on", on)
        .put("p", JSONObject().also { o -> params.forEach { (k, v) -> o.put(k, v) } })

    companion object {
        /** The chain's description for the bridge (only enabled effects matter). */
        fun chainJson(list: List<AfxSnap>): String = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }.toString()

        /** The snapshot's `afx` list (a clip's effects or a track's). */
        fun listOf(a: JSONArray?): List<AfxSnap> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val p = o.optJSONObject("p")
            AfxSnap(o.optInt("i"), o.optString("id"), o.optBoolean("on", true),
                p?.keys()?.asSequence()?.associateWith { k -> p.optDouble(k) }?.filterValues { !it.isNaN() }.orEmpty())
        }
    }
}

/** A text layer: text, size in px, anchor point on the first baseline, fill color RGBA 0..1. */
data class TextSnap(val text: String, val size: Double, val x: Double?, val y: Double?, val color: List<Float> = listOf(1f, 1f, 1f, 1f), val name: String = "") {
    /** Klipp's template and animation (stored in the text layer's name). */
    val look: TitleLook get() = TitleLook.parse(name)
}

data class TransitionSnap(val id: Long, val effect: String, val start: Double, val duration: Double, val from: Long?, val to: Long?, val reverse: Boolean = false) {
    val end get() = start + duration
}

data class CaptionSnap(
    val id: Long, val start: Double, val duration: Double, val text: String, val track: Long = 0,
    /** As it lies on the timeline, when what is shown has its edges moved to the project's frames ([FrameEdges]); else null. */
    val own: CaptionSnap? = null,
) {
    val end get() = start + duration
}

data class TrackSnap(
    val id: Long,
    val name: String,
    val locked: Boolean,
    val muted: Boolean,
    val clips: List<ClipSnap>,
    val solo: Boolean = false,
    val volumeDb: Double = 0.0,
    val transitions: List<TransitionSnap> = emptyList(),
    val syncLock: Boolean = true,
    /** The video track is shown (the eye, as in other editing programs). A hidden track isn't played or exported. */
    val enabled: Boolean = true,
    /** Volume automation (the track's keyframes): (sequence time s, dB), linear in dB in between. */
    val volKf: List<Pair<Double, Double>> = emptyList(),
    /** Automation mode (Off = keyframes aren't read). */
    val autoMode: String = "Read",
    /** The track's own audio effects (the mixer's inserts), after each clip's own. */
    val afx: List<AfxSnap> = emptyList(),
) {
    /** The track volume at a time: the automation if present (and read), otherwise the fader. */
    fun volumeAt(t: Double): Double {
        val k = volKf
        if (k.isEmpty() || autoMode == "Off") return volumeDb
        if (t <= k.first().first) return k.first().second
        if (t >= k.last().first) return k.last().second
        // the last point at or before t, by binary search over the points (sorted by time, NaN-free, as parsed)
        var i = 0; var hi = k.size - 1
        while (i < hi) {
            val mid = (i + hi + 1) ushr 1
            if (k[mid].first <= t) i = mid else hi = mid - 1
        }
        val a = k[i]; val b = k[i + 1]
        val f = (t - a.first) / (b.first - a.first).coerceAtLeast(1e-9)
        return a.second + (b.second - a.second) * f
    }
    val hasAutomation get() = volKf.isNotEmpty() && autoMode != "Off"
}

data class MarkerSnap(val id: Long, val time: Double, val name: String, val color: String)

data class SequenceSnap(
    val width: Int,
    val height: Int,
    val duration: Double,
    val video: List<TrackSnap>,
    val audio: List<TrackSnap>,
    val markers: List<MarkerSnap> = emptyList(),
    val videoTarget: Long? = null,
    val audioTarget: Long? = null,
    val captions: List<CaptionSnap> = emptyList(),
    val captionTracks: List<CaptionTrackSnap> = emptyList(),
    val sampleRate: Int = 48000,
    /** Captions on disabled tracks (not visible, shown gray in the timeline). */
    val hiddenCaptions: List<CaptionSnap> = emptyList(),
    /** The transcript's words in timeline seconds (only sent when a caption track marks the spoken word). */
    val words: List<SpeechLine> = emptyList(),
    /**
     * The project's channel layout as the engine keeps it (the new-project dialog's Stereo/Mono): "Stereo", "Mono", "5.1"
     * or "Adaptive". A bridge or snapshot without it is Stereo.
     */
    val mix: String = "Stereo",
    /**
     * The engine's targeted tracks (ids, video and audio): an extract cuts every unlocked track that is targeted or
     * sync-locked (what a text cut says before it is made, [se.gendut.klipp.transcriptCut]). null: not known.
     */
    val targeted: Set<Long>? = null,
    /** The auto captions' own word times, kept by the app ([CaptionWordTimes]) – apart from [words], the transcript's. */
    val captionWords: CaptionWordTimes = CaptionWordTimes.EMPTY,
) {
    /**
     * The words caption [c] is marked by: its own when it has them, otherwise the transcript's. With its edges moved to the
     * frames ([CaptionSnap.own]): those of the caption as it lies on the timeline, held inside the moved edges – they are
     * found by its length, and one said in the part of a frame cut off would be left out.
     */
    fun wordsFor(c: CaptionSnap): List<SpeechLine> {
        val own = c.own ?: return captionWords.at(c) ?: words
        return (captionWords.at(own) ?: words.filter { (it.start + it.end) / 2 in own.start..own.end })
            .map { it.copy(start = it.start.coerceIn(c.start, c.end), end = it.end.coerceIn(c.start, c.end)) }
    }

    /** A Mono project: the program plays both sides the same and the export makes one channel (see CompositionBuilder). */
    val mono get() = mix == "Mono"
}

/**
 * A caption track. [locked] / [syncLock]: a text cut (the engine's extract) shortens and removes the captions of an unlocked,
 * sync-locked caption track only – the others stay where they are ([cutByExtract]; a bridge without them: unlocked and
 * sync-locked, as every track the app makes).
 */
data class CaptionTrackSnap(
    val id: Long, val name: String, val enabled: Boolean, val count: Int, val captionIds: List<Long> = emptyList(), val style: CaptionStyle = CaptionStyle(),
    val locked: Boolean = false, val syncLock: Boolean = true,
) {
    val cutByExtract get() = !locked && syncLock
}

/** The caption track's style (the engine's, applies to all lines on the track). Colors ARGB. Size in px at 1080 lines. */
data class CaptionStyle(
    val font: String = "Inter",
    val size: Float = 54f,
    val color: Int = -0x1,
    val background: Boolean = true,
    val backgroundColor: Int = 0xBF000000.toInt(),
    val align: String = "center",
    val anchor: String = "bottom",
    val margin: Float = 0.08f,
    val lineSpacing: Float = 1.25f,
    val outline: Float = 0f,
    val outlineColor: Int = 0xFF000000.toInt(),
    /** The color of the word being spoken; null = no marking. Stored after [WORD_TAG] in the track's name, as the two below. */
    val wordColor: Int? = null,
    /** How many words are on screen at a time; 0 = the whole caption. */
    val wordCount: Int = 0,
    /** The size of the word being spoken relative to the others (1 = the same). */
    val wordZoom: Float = 1f,
    /**
     * Klipp: where the caption block's center sits, as a fraction of the frame's height from the top (the placement
     * "below the middle"); null = by [anchor] and [margin]. Stored in the track's name, as the word settings.
     */
    val centerY: Float? = null,
    /** Klipp: the track's own look, kept while a preset is used (see CaptionPresets) – so it can be chosen again. */
    val savedLook: String? = null,
    /** Klipp: the widest a line may be before it wraps, a fraction of the frame's width; null = 0.9 (fit to a safe area sets it). */
    val wrapWidth: Float? = null,
) {
    /** This style with Klipp's settings stored in the track called [trackName] (the word marking, the center, the saved look). */
    fun withWordsOf(trackName: String): CaptionStyle {
        val kv = trackName.substringAfter(WORD_TAG, "").split(';').drop(1).associate { it.substringBefore('=') to it.substringAfter('=') }
        return copy(wordColor = wordColorOf(trackName), wordCount = kv["n"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0, wordZoom = kv["zoom"]?.toFloatOrNull()?.coerceIn(1f, 2f) ?: 1f,
            centerY = kv["y"]?.toFloatOrNull()?.coerceIn(0.05f, 0.95f), savedLook = kv["c"]?.takeIf { it.isNotEmpty() },
            wrapWidth = kv["ww"]?.toFloatOrNull()?.coerceIn(0.2f, 0.9f))
    }

    companion object {
        /** Klipp's settings follow this in a caption track's name (the engine has no fields for them); the name shown is what comes before. */
        const val WORD_TAG = ";klipp:word="
        fun wordColorOf(trackName: String): Int? =
            trackName.substringAfter(WORD_TAG, "").substringBefore(';').takeIf { it.isNotEmpty() }?.let { parseColor(it, 0xFFFFD400.toInt()) }
        fun wordTag(color: String, count: Int, zoom: Float) = "$WORD_TAG$color;n=$count;zoom=$zoom"
        /**
         * The tag for a track's name: the word color ("" = no marking) first, then the word count and zoom, the center
         * and the saved look when set. Empty when nothing is set (the name stays as the user wrote it).
         */
        fun klippTag(color: String, count: Int, zoom: Float, centerY: Float? = null, savedLook: String? = null, wrapWidth: Float? = null): String {
            if (color.isEmpty() && count == 0 && zoom == 1f && centerY == null && savedLook == null && wrapWidth == null) return ""
            return wordTag(color, count, zoom) + (centerY?.let { ";y=$it" } ?: "") + (wrapWidth?.let { ";ww=$it" } ?: "") + (savedLook?.let { ";c=$it" } ?: "")
        }
        /** The name a track is shown by: without Klipp's tag. */
        fun shownName(trackName: String) = trackName.substringBefore(WORD_TAG)
        /** "#rrggbb" or "#rrggbbaa" → ARGB. */
        fun parseColor(s: String?, def: Int): Int {
            val h = s?.removePrefix("#") ?: return def
            val v = h.toLongOrNull(16) ?: return def
            return when (h.length) {
                6 -> (0xFF000000 or v).toInt()
                8 -> (((v and 0xFF) shl 24) or (v ushr 8)).toInt()
                else -> def
            }
        }
        fun hex(c: Int) = "#%02x%02x%02x%02x".format((c shr 16) and 255, (c shr 8) and 255, c and 255, (c ushr 24) and 255)
        fun fromJson(o: JSONObject?): CaptionStyle {
            if (o == null) return CaptionStyle()
            val d = CaptionStyle()
            return CaptionStyle(o.optString("font", d.font), o.optDouble("size", d.size.toDouble()).toFloat(), parseColor(o.optString("color"), d.color),
                o.optBoolean("background", d.background), parseColor(o.optString("backgroundColor"), d.backgroundColor), o.optString("align", d.align),
                o.optString("anchor", d.anchor), o.optDouble("margin", d.margin.toDouble()).toFloat(), o.optDouble("lineSpacing", d.lineSpacing.toDouble()).toFloat(),
                o.optDouble("outline", 0.0).toFloat(), parseColor(o.optString("outlineColor"), d.outlineColor))
        }
    }
}

/** A media item's frame rate; 0 = not known (or not the snapshot's own: a reversed file, a pre-rendered piece). */
fun Snapshot.fpsOf(item: Long): Double = media.firstOrNull { it.id == item }?.fps?.takeIf { it.isFinite() } ?: 0.0

/**
 * What is played and exported: disabled clips are removed (they become gaps), as are transitions to or from them.
 * Reversed clips play forward from their reversed files once those are ready ([Reversals.rewrite]); audio clips with
 * rendered effects play their rendered files once those are ready ([AudioRenders.rewrite]).
 * The video clips' and the captions' edges lie on the project's frames ([FrameEdges]).
 * Without disabled or reversed clips or edges between frames it's the same object.
 */
fun Snapshot.playable(): Snapshot {
    val p = playableClips()
    val q = p.sequence ?: return p
    val on = FrameEdges.of(q, p.fps)
    return if (on === q) p else p.copy(sequence = on)
}

private fun Snapshot.playableClips(): Snapshot {
    val q = sequence ?: return this
    val anyOff = !(q.video + q.audio).all { t -> t.clips.all { it.enabled } }
    val anyRev = Reversals.any && (q.video + q.audio).any { t -> t.clips.any { it.reverse && it.hold == null } }
    val anyAr = AudioRenders.any && q.audio.any { t -> t.clips.any { AudioRenders.hasRendered(it, t) } }
    if (!anyOff && !anyRev && !anyAr) return this
    fun TrackSnap.on(audio: Boolean): TrackSnap {
        val rev = anyRev && clips.any { it.reverse }
        val ar = audio && anyAr && clips.any { AudioRenders.hasRendered(it, this) }
        if (clips.all { it.enabled } && !rev && !ar) return this
        val off = clips.filter { !it.enabled }.mapTo(HashSet()) { it.id }
        return copy(
            clips = clips.filter { it.enabled }.let { cl -> if (rev) cl.map { Reversals.rewrite(it, audio) } else cl }
                .let { cl -> if (ar) cl.map { AudioRenders.rewrite(it, this) } else cl },
            transitions = transitions.filter { x -> (x.from == null || x.from !in off) && (x.to == null || x.to !in off) },
        )
    }
    return copy(sequence = q.copy(video = q.video.map { it.on(false) }, audio = q.audio.map { it.on(true) }))
}

/**
 * The video tracks the picture is made of: a hidden one (eye off) is left out of it (LayerPlanner), so it is left out of
 * what is decided about the picture too – HDR or SDR, PQ or HLG, 10 bits, stills. A hidden SDR clip turned an export that
 * keeps HDR into SDR, a hidden PQ clip greyed out Dolby Vision.
 */
fun SequenceSnap.seenVideo(): List<TrackSnap> = if (video.all { it.enabled }) video else video.filter { it.enabled }

/** [playable] with only the [seenVideo] tracks: what the picture's colour decisions go by. */
fun Snapshot.visibleVideo(): Snapshot {
    val p = playable()
    val q = p.sequence ?: return p
    return if (q.video.all { it.enabled }) p else p.copy(sequence = q.copy(video = q.seenVideo()))
}

data class Snapshot(
    val playhead: Double,
    val fps: Double,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val media: List<MediaInfo>,
    val sequence: SequenceSnap?,
    val linkedSelection: Boolean = true,
    val bins: List<BinSnap> = emptyList(),
    /** The engine's undo steps (ids, oldest first) and redo steps (ids, next last); new steps get larger ids. */
    val undoIds: List<Long> = emptyList(),
    val redoIds: List<Long> = emptyList(),
    /** Increases with every new edit in the engine (not undo/redo). */
    val editSerial: Long = 0,
) {
    companion object {
        val EMPTY = Snapshot(0.0, 25.0, false, false, emptyList(), null)

        private fun JSONObject.dbl(k: String): Double? = if (isNull(k) || !has(k)) null else optDouble(k).takeUnless { it.isNaN() }
        private inline fun <T> JSONArray?.list(f: (JSONObject) -> T): List<T> =
            if (this == null) emptyList() else (0 until length()).map { f(getJSONObject(it)) }

        fun parse(o: JSONObject): Snapshot {
            val media = o.optJSONArray("media").list {
                MediaInfo(
                    id = it.getLong("id"),
                    name = it.optString("name"),
                    path = if (it.isNull("path")) null else it.optString("path"),
                    duration = it.dbl("duration") ?: 0.0,
                    hasVideo = it.optBoolean("hasVideo"),
                    hasAudio = it.optBoolean("hasAudio"),
                    width = it.optInt("width"),
                    height = it.optInt("height"),
                    fps = it.dbl("fps") ?: 25.0,
                    markIn = it.dbl("markIn"),
                    markOut = it.dbl("markOut"),
                    bin = if (it.isNull("bin") || !it.has("bin")) null else it.optLong("bin"),
                    offline = it.optBoolean("offline"),
                    words = it.optInt("words"),
                    kind = it.optString("kind").ifEmpty { if (it.optBoolean("hasVideo")) "movie" else "audio" },
                    codec = it.optString("codec").takeIf { s -> s.isNotEmpty() && !it.isNull("codec") },
                    container = it.optString("container").takeIf { s -> s.isNotEmpty() && !it.isNull("container") },
                    fileSize = if (it.isNull("fileSize") || !it.has("fileSize")) null else it.optLong("fileSize"),
                    bitrate = if (it.isNull("bitrate") || !it.has("bitrate")) null else it.optLong("bitrate"),
                    audioCodec = it.optString("audioCodec").takeIf { s -> s.isNotEmpty() && !it.isNull("audioCodec") },
                    sampleRate = it.optInt("sampleRate"),
                    channels = it.optInt("channels"),
                )
            }
            val seq = o.optJSONObject("sequence")?.let { q ->
                fun tracks(k: String) = q.optJSONArray(k).list { t ->
                    TrackSnap(
                        t.getLong("id"), t.optString("name"), t.optBoolean("locked"), t.optBoolean("muted"),
                        t.optJSONArray("clips").list { c ->
                            ClipSnap(
                                c.getLong("id"), c.getLong("item"), c.optString("name"),
                                c.optDouble("start"), c.optDouble("duration"), c.optDouble("sourceIn"),
                                c.optDouble("speed", 1.0), if (c.isNull("link")) null else c.optLong("link"),
                                x = c.dbl("x"), y = c.dbl("y"),
                                scale = c.dbl("scale") ?: 100.0,
                                rotation = c.dbl("rotation") ?: 0.0,
                                opacity = c.dbl("opacity") ?: 100.0,
                                levelDb = c.dbl("levelDb") ?: 0.0,
                                enabled = c.optBoolean("enabled", true),
                                reverse = c.optBoolean("reverse", false),
                                hold = c.dbl("hold"),
                                group = if (c.isNull("group") || !c.has("group")) null else c.optLong("group"),
                                label = c.optString("label").ifBlank { null },
                                audioStream = c.optInt("audioStream", 0),
                                sourceChannels = c.optJSONArray("sourceChannels")?.let { a -> (0 until a.length()).map { a.optInt(it) } }.orEmpty(),
                                kf = c.optJSONObject("kf")?.let { o ->
                                    o.keys().asSequence().associateWith { k ->
                                        o.optJSONArray(k).list { j ->
                                            val v = j.optJSONArray("v")
                                            Kf(j.optLong("mt"), j.optDouble("t"), if (v == null) emptyList() else (0 until v.length()).map { v.optDouble(it) }, j.optString("interp", "Linear"),
                                                j.optDouble("inInf", DEFAULT_INFLUENCE), j.optDouble("outInf", DEFAULT_INFLUENCE))
                                        }.sortedBy { it.t }
                                    }
                                }.orEmpty(),
                                afx = AfxSnap.listOf(c.optJSONArray("afx")),
                                text = c.optJSONObject("text")?.let { t ->
                                    val col = t.optJSONArray("color")
                                    TextSnap(
                                        t.optString("text"), t.dbl("size") ?: 100.0, t.dbl("x"), t.dbl("y"),
                                        if (col != null && col.length() >= 4) (0 until 4).map { col.optDouble(it, 1.0).toFloat() } else listOf(1f, 1f, 1f, 1f),
                                        t.optString("name"),
                                    )
                                },
                            )
                        },
                        transitions = t.optJSONArray("transitions").list { x ->
                            TransitionSnap(
                                x.optLong("id"), x.optString("effect"), x.optDouble("start"), x.optDouble("duration"),
                                if (x.isNull("from") || !x.has("from")) null else x.optLong("from"),
                                if (x.isNull("to") || !x.has("to")) null else x.optLong("to"),
                                x.optBoolean("reverse", false),
                            )
                        },
                        solo = t.optBoolean("solo"),
                        volumeDb = t.optDouble("volumeDb", 0.0).let { if (it.isNaN()) 0.0 else it },
                        syncLock = t.optBoolean("syncLock", true),
                        enabled = t.optBoolean("enabled", true),
                        volKf = t.optJSONArray("volKf")?.let { a ->
                            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { p -> p.optDouble(0) to p.optDouble(1) } }
                                .filter { !it.first.isNaN() && !it.second.isNaN() }.sortedBy { it.first }
                        }.orEmpty(),
                        autoMode = t.optString("autoMode", "Read"),
                        afx = AfxSnap.listOf(t.optJSONArray("afx")),
                    )
                }
                SequenceSnap(
                    q.optInt("width"), q.optInt("height"), q.optDouble("duration"), tracks("video"), tracks("audio"),
                    markers = q.optJSONArray("markers").list { m -> MarkerSnap(m.optLong("id"), m.optDouble("time"), m.optString("name"), m.optString("color")) },
                    videoTarget = if (q.isNull("videoTarget") || !q.has("videoTarget")) null else q.optLong("videoTarget"),
                    audioTarget = if (q.isNull("audioTarget") || !q.has("audioTarget")) null else q.optLong("audioTarget"),
                    captions = q.optJSONArray("captions").list { c -> CaptionSnap(c.optLong("id"), c.optDouble("start"), c.optDouble("duration"), c.optString("text"), c.optLong("track")) },
                    sampleRate = q.optInt("sampleRate", 48000),
                    mix = q.optString("mix", "Stereo").ifEmpty { "Stereo" },
                    hiddenCaptions = q.optJSONArray("hiddenCaptions").list { c -> CaptionSnap(c.optLong("id"), c.optDouble("start"), c.optDouble("duration"), c.optString("text"), c.optLong("track")) },
                    captionTracks = q.optJSONArray("captionTracks").list { c ->
                        CaptionTrackSnap(c.optLong("id"), c.optString("name"), c.optBoolean("enabled", true), c.optInt("count"),
                            c.optJSONArray("captionIds")?.let { a -> List(a.length()) { a.optLong(it) } }.orEmpty(),
                            CaptionStyle.fromJson(c.optJSONObject("style")).withWordsOf(c.optString("name")),
                            locked = c.optBoolean("locked", false), syncLock = c.optBoolean("syncLock", true))
                    },
                    words = q.optJSONArray("words").list { w -> SpeechLine(w.optDouble("start"), w.optDouble("end"), w.optString("text")) },
                    targeted = q.optJSONArray("targeted")?.let { a -> (0 until a.length()).mapTo(HashSet()) { a.optLong(it) } },
                )
            }
            return Snapshot(
                playhead = o.optDouble("playhead"),
                fps = o.optDouble("fps", 25.0),
                canUndo = o.optBoolean("canUndo"),
                canRedo = o.optBoolean("canRedo"),
                media = media,
                sequence = seq,
                linkedSelection = o.optBoolean("linkedSelection", true),
                bins = o.optJSONArray("bins").list { b -> BinSnap(b.getLong("id"), b.optString("name"), if (b.isNull("parent") || !b.has("parent")) null else b.optLong("parent")) },
                undoIds = o.optJSONArray("undoIds")?.let { a -> List(a.length()) { a.optLong(it) } }.orEmpty(),
                redoIds = o.optJSONArray("redoIds")?.let { a -> List(a.length()) { a.optLong(it) } }.orEmpty(),
                editSerial = o.optLong("editSerial"),
            )
        }
    }
}

/** A typing session's saves (a caption's text, a title's): one undo step together. */
object TypingSteps {
    /**
     * Whether a save from [session] for [id] replaces the step its previous save made ([last]: session, id, that step) –
     * only while that step is still the latest one ([latest]): something done in between keeps both.
     */
    fun replaces(last: Triple<Any, Long, Long>?, session: Any?, id: Long, latest: Long?): Boolean =
        session != null && last != null && last.first === session && last.second == id && latest == last.third
}

/** One parameter write of a property change ([PropWrites]). */
data class PropWrite(val effect: String, val param: String, val value: Any)

/**
 * The writes a property change makes on clip [c] (as it is at the playhead) in a frame [w]×[h]: only the values that
 * change. A move in the viewer sent the unchanged scale and rotation as well – each a step of its own, and on an
 * animated one a keyframe at the playhead – so one gesture took three Undos.
 */
object PropWrites {
    fun of(c: ClipSnap, w: Int, h: Int, x: Float?, y: Float?, scale: Float?, rotation: Float?, opacity: Float?, levelDb: Float?): List<PropWrite> {
        val out = ArrayList<PropWrite>()
        fun differs(a: Double, b: Double, eps: Double) = kotlin.math.abs(a - b) > eps
        if (x != null || y != null) {
            val cx = c.x ?: (w / 2.0)
            val cy = c.y ?: (h / 2.0)
            val px = x?.toDouble() ?: cx
            val py = y?.toDouble() ?: cy
            if (differs(px, cx, 0.01) || differs(py, cy, 0.01)) out += PropWrite("motion", "position", org.json.JSONArray().put(px).put(py))
        }
        scale?.toDouble()?.takeIf { differs(it, c.scale, 1e-3) }?.let { out += PropWrite("motion", "scale", it) }
        rotation?.toDouble()?.takeIf { differs(it, c.rotation, 1e-3) }?.let { out += PropWrite("motion", "rotation", it) }
        opacity?.toDouble()?.coerceIn(0.0, 100.0)?.takeIf { differs(it, c.opacity, 1e-3) }?.let { out += PropWrite("opacity", "opacity", it) }
        levelDb?.toDouble()?.coerceIn(-60.0, 15.0)?.takeIf { differs(it, c.levelDb, 1e-3) }?.let { out += PropWrite("volume", "level", it) }
        return out
    }
}

/** Zoom in / Zoom out ([ProjectController.applyZoomPreset]): a scale curve from the clip's own scale to 115 % of it. */
object ZoomPreset {
    const val FACTOR = 1.15

    /**
     * The clip's own scale under a scale curve of [keys] (values in time order), or its fixed [static] one. A zoom's
     * curve (two keys a [FACTOR] apart, either way round) stands on its smaller value; any other curve on its first key.
     * It took the first key, and Zoom out's first key is the larger one: choosing Zoom out again grew the picture each
     * time (115 → 132 → 152 %).
     */
    fun base(keys: List<Double>, static: Double): Double {
        if (keys.size == 2) {
            val (lo, hi) = minOf(keys[0], keys[1]) to maxOf(keys[0], keys[1])
            if (lo > 0 && kotlin.math.abs(hi / lo - FACTOR) < 1e-6) return lo
        }
        return keys.firstOrNull() ?: static
    }

    /** The curve's two keys (start, end) for [base]. */
    fun keys(base: Double, zoomIn: Boolean): Pair<Double, Double> = if (zoomIn) base to base * FACTOR else base * FACTOR to base
}

/**
 * Pictures' sizes, keyed by file address and content generation. They were keyed by the project's media item id, and
 * a new project starts its ids at 1 again (an Undo can reuse one too) – a portrait clip took a landscape clip's size from
 * the project before and was filled to over 300 %; a relinked or newly developed file kept its old size.
 */
class PictureSizes(private val load: (android.net.Uri) -> Pair<Int, Int>?) {
    private class Entry(val gen: Int, val size: Pair<Int, Int>)
    private val sizes = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    private fun entry(u: android.net.Uri): Entry? {
        val k = u.toString()
        repeat(2) {
            val g = SourceIds.gen(u)
            sizes[k]?.let { if (it.gen == g) return it }
            val s = load(u)
            if (SourceIds.gen(u) == g) return s?.let { Entry(g, it).also { e -> sizes[k] = e } }
        }
        return null // The file keeps changing.
    }
    private fun current(u: android.net.Uri, e: Entry?) = e?.takeIf { it.gen == SourceIds.gen(u) }?.size
    private fun read(uris: Collection<android.net.Uri?>) =
        uris.filterNotNull().distinctBy { it.toString() }.map { it to entry(it) }

    fun of(uri: android.net.Uri?) = uri?.let { current(it, entry(it)) }

    /**
     * The sizes of [uris] by address, one read per file unless the source changes during the read. A refit looked each clip up on its own,
     * so a file that can't be read (offline, revoked, broken – never kept, see [of]) was read again for every clip
     * that uses it. Blocking: call off the main thread ([byItem]).
     */
    fun ofAll(uris: Collection<android.net.Uri?>): Map<String, Pair<Int, Int>?> =
        read(uris).associate { (u, e) -> u.toString() to current(u, e) }

    /**
     * The sizes of items' files ([addr]: item → its file's address), read on [io]. A Fill / Fit or format change
     * read them on the main thread – the edit runs in the UI's scope – and a file not yet read was opened there with a
     * metadata reader, then decoded for its bounds; now the main thread only waits for the table.
     */
    suspend fun byItem(addr: Map<Long, android.net.Uri?>, io: kotlinx.coroutines.CoroutineDispatcher): Map<Long, Pair<Int, Int>?> {
        return withContext(io) {
            val found = ofAll(addr.values)
            addr.mapValues { (_, u) -> u?.let { found[it.toString()] } }
        }
    }
}
