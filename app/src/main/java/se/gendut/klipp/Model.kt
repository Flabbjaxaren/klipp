package se.gendut.klipp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import kotlin.math.abs
import kotlin.random.Random
import se.gendut.klipp.engine.valueAt

/** The sequence frame rate (set from the engine; 25 until a project exists). */
var projectFps by androidx.compose.runtime.mutableDoubleStateOf(25.0)
/** Frames per second in the timecode (integer: 29.97 shows as 30, as in other editing programs without drop frame). */
val FPS: Int get() = kotlin.math.round(projectFps).toInt().coerceAtLeast(1)
/** Length of one frame (s). */
val FRAME: Float get() = (1.0 / projectFps).toFloat()
/** [t] rounded to the nearest whole frame. */
fun snapFrame(t: Float): Float = (Math.round(t * projectFps) / projectFps).toFloat()

/**
 * The playhead as an exact frame time (Double). The playhead is a Float: 1.52 s is held as 1.5199999…, a hair before a
 * clip that starts on that frame – a layer looked up with it began one frame late in the preview (not in the export).
 */
fun playheadSec(t: Float, fps: Double = projectFps): Double = Math.round(t * fps) / fps

// All paused monitor paths must agree with the frame used by the editing engine.
// During playback keep the continuous clock for audio and playback synchronization.
internal fun EditorState.monitorTime(): Double =
    if (playing) playhead.toDouble() else playheadFrame

private fun cutSlack(t: Float): Float = maxOf(2e-6f, Math.ulp(t))

/** UI rule for two clip boundaries; frames = true for video. */
private fun meetsAtCut(leftEnd: Float, rightStart: Float, fps: Double, frames: Boolean): Boolean {
    if (abs(rightStart - leftEnd) <= cutSlack(maxOf(abs(leftEnd), abs(rightStart)))) return true
    val l = leftEnd.toDouble()
    val r = rightStart.toDouble()
    return frames && r > l && (r - l) * fps < 0.5 && Math.round(l * fps) == Math.round(r * fps)
}

internal fun meetAtCut(l: Clip, r: Clip) =
    meetsAtCut(l.end, r.start, projectFps, l.kind == ClipKind.VIDEO && r.kind == ClipKind.VIDEO)

/**
 * A clip's colors in the timeline: quiet tonal blocks, told apart by hue – the accent is kept for what is selected.
 * [bg] is the block (behind a video clip's filmstrip), [fg] its name and waveform.
 */
enum class ClipKind(val bg: Color, val fg: Color, val track: TrackKind) {
    VIDEO(Color(0xFF333842), Color(0xFFEDEDF0), TrackKind.VIDEO),
    TITLE(Color(0xFF3A2F63), Color(0xFFE6DCFF), TrackKind.VIDEO),
    ADJUST(Color(0xFF3A3018), Color(0xFFE6C877), TrackKind.VIDEO),
    AUDIO(Color(0xFF2A2C31), Color(0xFFC9CBD3), TrackKind.AUDIO),
    MUSIC(Color(0xFF2E2552), Color(0xFFC9B6FF), TrackKind.AUDIO),
}

/**
 * A clip's color label: a frame around it in the timeline. Stored as the engine's label ([engine] = its name); the app
 * offers only labels the engine never gives new clips, so any other label means "no label".
 */
enum class ClipLabel(val engine: String, val color: Color, val title: Int) {
    RED("Magenta", Color(0xFFFF5A5F), R.string.label_red),
    ORANGE("Tan", Color(0xFFFF9F43), R.string.label_orange),
    YELLOW("Yellow", Color(0xFFFFD43B), R.string.label_yellow),
    GREEN("Green", Color(0xFF51CF66), R.string.label_green),
    TEAL("Teal", Color(0xFF20C9B4), R.string.label_teal),
    SKY("Cerulean", Color(0xFF4DABF7), R.string.label_sky),
    BLUE("Blue", Color(0xFF5C7CFA), R.string.label_blue),
    PURPLE("Purple", Color(0xFFB37CFF), R.string.label_purple);

    companion object {
        fun of(engine: String?): ClipLabel? = entries.firstOrNull { it.engine.equals(engine, ignoreCase = true) }
    }
}

/** Times in seconds. srcIn/srcLen describe the source media so trims have handles. */
data class Clip(
    val id: Long,
    val name: String,
    val kind: ClipKind,
    val track: Int,
    val start: Float,
    val length: Float,
    val srcIn: Float,
    val srcLen: Float,
    val scene: Int,
    /** The media item in the engine (0 in the prototype). */
    val item: Long = 0,
    /** Playback speed (1 = normal). */
    val speed: Float = 1f,
    /** Link group (video ↔ audio from the same source). */
    val link: Long? = null,
    /** Disabled clip: gray in the timeline, not seen/heard. */
    val enabled: Boolean = true,
    /** Freeze frame (the same frame for the whole clip). */
    val hold: Boolean = false,
    /** Plays in reverse. */
    val reverse: Boolean = false,
    /** A freeze frame's source time (s): the one frame it shows (null = not a freeze frame, or not known). */
    val holdAt: Float? = null,
    /** Compound clip: clips with the same group are selected, moved and graded together. */
    val group: Long? = null,
    /** Color label (a frame in the timeline); null = none. */
    val label: ClipLabel? = null,
    /** Audio clips: the file's audio stream and the stream's channels the clip plays (its waveform shows those). */
    val audioStream: Int = 0,
    val sourceChannels: List<Int> = emptyList(),
) {
    val end: Float get() = start + length
}

/** Mock scenes for the monitor: sky, ground, sun. */
val SCENES = listOf(
    Triple(Color(0xFF2F2A26), Color(0xFF4A3D33), Color(0xFF5A4A3E)),
    Triple(Color(0xFF1A2230), Color(0xFF26334A), Color(0xFF3B4C6B)),
    Triple(Color(0xFF233025), Color(0xFF2E4A33), Color(0xFF6B8C5A)),
    Triple(Color(0xFF34242C), Color(0xFF4F2F3A), Color(0xFFC77D6B)),
    Triple(Color(0xFF1C2B33), Color(0xFF214452), Color(0xFF7DD5C6)),
)

/**
 * The frame that has begun at [sec], at [rate] frames a second. The player gives its place in whole milliseconds, a hair
 * before a frame that begins between two (frame 2350 at 30 fps: 78.333 s is 2349.99) – the timecode then said the frame
 * before the one on screen. A frame counts as begun from a millisecond before it.
 */
internal fun frameBegun(sec: Double, rate: Double): Int = (sec.coerceAtLeast(0.0) * rate + minOf(0.001 * rate, 0.25)).toInt()

fun formatTc(sec: Float): String {
    // frame number at the exact rate, split up using the nominal rate (timecode without drop frame)
    val totalFrames = frameBegun(sec.toDouble(), projectFps.toDouble())
    val f = totalFrames % FPS
    val s = (totalFrames / FPS) % 60
    val m = (totalFrames / FPS / 60) % 60
    val h = totalFrames / FPS / 3600
    return "%02d:%02d:%02d:%02d".format(h, m, s, f)
}

internal fun sourceLengthTc(seconds: Double, fps: Double) =
    formatTcAt(seconds, fps, nearest = true).removePrefix("00:")

/**
 * Timecode at a clip's own frame rate [fps] (the source monitor: a 30 fps clip in a 25 fps project counts 30 frames a
 * second there, so a frame step always moves the frame number). [nearest]: a length – the nearest whole frame instead
 * of the frame begun (an out point one frame on, in seconds, falls a hair short of the frame).
 */
fun formatTcAt(sec: Double, fps: Double, nearest: Boolean = false): String {
    val rate = if (fps > 1.0) fps else projectFps
    val n = kotlin.math.round(rate).toInt().coerceAtLeast(1)
    val s0 = sec.coerceAtLeast(0.0)
    val totalFrames = if (nearest) Math.round(s0 * rate).toInt() else frameBegun(s0, rate)
    return "%02d:%02d:%02d:%02d".format(totalFrames / n / 3600, (totalFrames / n / 60) % 60, (totalFrames / n) % 60, totalFrames % n)
}

/**
 * A typed timecode → seconds (null = not a time). Digits only are read as in other editing programs, filled from the right
 * (hhmmssff: "1512" = 15 s 12 frames); with separators (: . , ;) the groups are read from the right (ss:ff, mm:ss:ff,
 * hh:mm:ss:ff). A leading + or - moves relative to [from].
 */
fun parseTimecode(text: String, from: Float): Float? {
    var t = text.trim()
    if (t.isEmpty()) return null
    val sign = when (t[0]) { '+' -> 1; '-' -> -1; else -> 0 }
    if (sign != 0) t = t.substring(1).trim()
    val groups: List<Int> = if (t.all { it.isDigit() }) {
        if (t.isEmpty() || t.length > 8) return null
        t.padStart(8, '0').chunked(2).map { it.toInt() }
    } else {
        val parts = t.split(':', '.', ',', ';')
        if (parts.size > 4 || parts.any { p -> p.isEmpty() || !p.all { it.isDigit() } || p.length > 4 }) return null
        List(4 - parts.size) { 0 } + parts.map { it.toInt() }
    }
    val (h, m, sec, f) = groups
    val frames = ((h * 60L + m) * 60L + sec) * FPS + f
    val v = (frames / projectFps).toFloat()
    return if (sign == 0) v else (from + sign * v).coerceAtLeast(0f)
}

/** Where edits are performed when an engine is attached (FilmCraft via JNI). */
interface EditBackend {
    fun move(clip: Clip, start: Float, track: Int, insert: Boolean)
    fun trim(old: Clip, updated: Clip, ripple: Boolean)
    fun split(id: Long, at: Float)
    /** Freeze frame: the frame at [at] is held for [seconds] s, inserted into the clip (the rest is pushed later). */
    fun freezeFrame(id: Long, at: Float, seconds: Float) {}
    /** Play the clips in reverse (or forward again). */
    fun setReverse(ids: List<Long>, reverse: Boolean) {}
    /** Compound clip: group the clips (or break up their group). */
    fun setGrouped(ids: List<Long>, grouped: Boolean) {}
    /** Line the clips up by their sound (e.g. the camera and a separate recorder); the lowest video stays put. One undo. */
    fun syncByAudio(ids: List<Long>) {}
    fun remove(id: Long, ripple: Boolean)
    fun undo()
    fun redo()
    /** Clear the engine's redo steps (a change outside the engine, e.g. color, after an undo). */
    fun clearRedo() {}
    /** Move several clips in one step (one undo). The list is complete – linked clips don't follow on their own. */
    fun moveMany(moves: List<Triple<Clip, Float, Int>>, insert: Boolean) { for ((c, s, t) in moves) move(c, s, t, insert) }
    /** Delete several clips in one step. */
    fun removeMany(ids: List<Long>, ripple: Boolean) { for (id in ids) remove(id, ripple) }
    /** Razor through several tracks at [at] (one undo); only the tracks that have a clip there. */
    fun razorTracks(at: Float, tracks: List<Int>) {}
    /** Slip: the clip's content shifts [dSrc] seconds in the source, position and length unchanged. */
    fun slip(clip: Clip, dSrc: Float) {}
    /** Roll: the edit point between [left] and [right] moves [dt] seconds (sum of the lengths unchanged). */
    fun roll(left: Clip, right: Clip, dt: Float) {}
    /** Track setting: "locked", "enabled", "muted", "solo" or "syncLock". */
    fun setTrackFlag(track: Int, flag: String, on: Boolean) {}
    /** A new track of [kind]: video above the others, audio below them. One undo step. */
    fun addTrack(kind: TrackKind) {}
    /** Delete the (empty) track at row [row]. One undo step. */
    fun deleteTrack(row: Int) {}
    /** Disable/enable the clips (each one toggled separately, linked audio follows), one undo. */
    /** Switch these clips on/off – exactly these (their linked partners are already among them), each flipped, one undo. */
    fun toggleEnabled(ids: List<Long>) {}
    /** Color label on the clips (null = none), one undo. */
    fun setLabel(ids: List<Long>, label: ClipLabel?) {}
    /** Move clips and captions together (the selection marquee), one undo step. */
    fun moveGroup(moves: List<Triple<Clip, Float, Int>>, insert: Boolean, captions: List<Long>, dt: Float) { moveMany(moves, insert) }
    /** Delete captions (one undo step). */
    fun deleteCaptions(ids: List<Long>) {}
    /** Delete clips and captions together (a selection of both), one undo step – all of it or nothing. */
    fun removeWithCaptions(ids: List<Long>, captions: List<Long>, ripple: Boolean) { deleteCaptions(captions); removeMany(ids, ripple) }
    /**
     * A magnetic edit (see Magnetic.kt) as one undo step: [plan] is made from the timeline as the engine has it and
     * carried out with the engine's edits.
     */
    fun magnetic(label: String, plan: (MagTimeline) -> MPlan?) {}
    /**
     * [magnetic] with the app's side state changed for it ([side]: before → after, already set): undone and redone with
     * the edit's step, and taken back when the edit makes none (refused, failed, nothing to do).
     */
    fun magnetic(label: String, side: Pair<MagSide, MagSide>, plan: (MagTimeline) -> MPlan?) = magnetic(label, plan)
}

/** Track states (as in other editing programs' track headers): lock, sync lock, visible (video) / mute and solo (audio). */
data class TrackState(
    val locked: Boolean = false,
    val enabled: Boolean = true,
    val muted: Boolean = false,
    val solo: Boolean = false,
    val syncLock: Boolean = true,
    /** The track's own audio effects (the mixer's inserts) – simple mode shows them as a badge. */
    val afx: List<se.gendut.klipp.engine.AfxSnap> = emptyList(),
)

/** A clip's own settings that simple mode has no control for (see [clipBadges]): keyed properties, sound effects, opacity. */
data class ClipExtras(
    val keyed: Set<String> = emptySet(),
    val afx: List<se.gendut.klipp.engine.AfxSnap> = emptyList(),
    val opacity: Float = 100f,
)

/** A clip's properties (Effect Controls) shown by the UI. Position in sequence pixels, null = center. */
data class ClipProps(
    val id: Long,
    val name: String,
    val isAudio: Boolean,
    val x: Float?,
    val y: Float?,
    val scale: Float = 100f,
    val rotation: Float = 0f,
    val opacity: Float = 100f,
    val levelDb: Float = 0f,
    val title: String? = null,
    val textSize: Float = 100f,
    /** 0xRRGGBB */
    val textColor: Int = 0xFFFFFF,
    /** The title's template and animation (`klipp:mall=…;in=…`). */
    val titleLook: String = "",
    val fadeIn: Float? = null,
    val fadeOut: Float? = null,
    val seqW: Int = 1920,
    val seqH: Int = 1080,
    /** Keyframes per property ("position", "scale", "rotation", "opacity", "level"). */
    val kf: Map<String, List<UiKf>> = emptyMap(),
    val clipStart: Float = 0f,
    val clipEnd: Float = 0f,
    /** Audio effects (the engine's rack). */
    val afx: List<se.gendut.klipp.engine.AfxSnap> = emptyList(),
    /** The clip plays its media backwards: the keyframe lanes and graphs turn the keyframes' holds and eases round. */
    val reverse: Boolean = false,
    /** An audio clip playing a whole stream of more than two channels: where they play, and what may be chosen (F15). */
    val layout: LayoutChoice? = null,
) {
    val isTitle get() = title != null
}

/**
 * A keyframe in the UI: timeline time, media time (the engine's id for the keyframe) and interpolation; for the value
 * graph also its value(s) [v] and the ease handles' influence ([inInf], [outInf], 0..1).
 */
/** An audio clip's level (dB) and its keyframes ("level"), for the volume line in the timeline. */
/**
 * The volume curve the automatic ducking drew on a clip: [base], the clip's level before it, and [keys], its level
 * keyframes as the engine keeps them (media time, dB). A clip counts as ducked only while its curve is still exactly
 * that – a curve drawn by hand is not ducking, and simple mode's switch that takes ducking away leaves it alone (it read
 * every volume curve as ducking and flattened it).
 */
data class DuckMark(val base: Double, val keys: List<Pair<Long, Double>>) {
    fun matches(cur: List<Pair<Long, Double>>): Boolean =
        cur.size == keys.size && cur.sortedBy { it.first }.zip(keys.sortedBy { it.first }).all { (a, b) -> a.first == b.first && abs(a.second - b.second) < 1e-6 }

    companion object {
        /** A clip's level keyframes as (media time, dB). */
        fun keysOf(kf: List<UiKf>?): List<Pair<Long, Double>> = kf.orEmpty().map { it.mt to (it.v.firstOrNull() ?: 0.0) }

        fun toJson(marks: Map<Long, DuckMark>): org.json.JSONObject = org.json.JSONObject().apply {
            for ((id, m) in marks) put(id.toString(), org.json.JSONObject().put("base", m.base)
                .put("keys", org.json.JSONArray().apply { m.keys.forEach { (t, v) -> put(org.json.JSONArray().put(t).put(v)) } }))
        }

        fun fromJson(o: org.json.JSONObject?): Map<Long, DuckMark> {
            o ?: return emptyMap()
            val out = HashMap<Long, DuckMark>()
            for (k in o.keys()) {
                val id = k.toLongOrNull() ?: continue
                val m = o.optJSONObject(k) ?: continue
                val a = m.optJSONArray("keys") ?: continue
                val keys = (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { p -> p.optLong(0) to p.optDouble(1) } }
                out[id] = DuckMark(m.optDouble("base", 0.0), keys)
            }
            return out
        }
    }
}

data class ClipLevel(
    val db: Float, val kf: List<UiKf> = emptyList(),
    /** The clip plays its media backwards: its keyframes' holds and eases turn round on the timeline (see segmentValue). */
    val reversed: Boolean = false,
) {
    private val keys = kf.sortedBy { it.t }.map { se.gendut.klipp.engine.Kf(it.mt, it.t.toDouble(), it.v, it.interp, it.inInf, it.outInf) }
    val animated get() = keys.isNotEmpty()
    /** The level at timeline time [t], evaluated as the engine does. */
    fun at(t: Float): Float = keys.valueAt(t.toDouble(), reversed = reversed)?.toFloat() ?: db

    companion object {
        /** The level range the line edits (as the clip's volume slider). */
        const val MIN_DB = -60f
        const val MAX_DB = 15f
        // the mixer's fader taper (the engine's): dB → position 0 (bottom) … 1 (top)
        private val TAPER = arrayOf(-96f to 0f, -60f to 0.05f, -40f to 0.14f, -30f to 0.24f, -20f to 0.38f, -12f to 0.52f, -6f to 0.64f, 0f to 0.76f, 6f to 0.88f, 15f to 1f)
        fun pos(db: Float): Float {
            if (db <= TAPER[0].first) return 0f
            for (i in 0 until TAPER.size - 1) {
                val (d0, p0) = TAPER[i]; val (d1, p1) = TAPER[i + 1]
                if (db <= d1) return p0 + (p1 - p0) * (db - d0) / (d1 - d0)
            }
            return 1f
        }
        fun dbAt(pos: Float): Float {
            val p = pos.coerceIn(0f, 1f)
            for (i in 0 until TAPER.size - 1) {
                val (d0, p0) = TAPER[i]; val (d1, p1) = TAPER[i + 1]
                if (p <= p1) return d0 + (d1 - d0) * (p - p0) / (p1 - p0)
            }
            return TAPER.last().first
        }
    }
}

data class UiKf(
    val t: Float, val mt: Long, val interp: String,
    val v: List<Double> = emptyList(),
    val inInf: Double = se.gendut.klipp.engine.DEFAULT_INFLUENCE,
    val outInf: Double = se.gendut.klipp.engine.DEFAULT_INFLUENCE,
)

/**
 * One keyframe's change in an edit of several (PropsBackend.editKeyframes): keyframe [mt] (its media time) gets the
 * value(s) [v] (null = kept) and goes to timeline time [t] (null = stays).
 */
data class KfEdit(val mt: Long, val v: List<Double>? = null, val t: Float? = null)

/**
 * A transition drawn by the timeline. anchor: −1 = fade in (locked to the clip's start), +1 = fade out (locked to the
 * end), 0 = cross dissolve (centered on the edit point, [cut]).
 */
data class UiTransition(
    val id: Long, val track: Int, val start: Float, val end: Float, val anchor: Int = 0, val cut: Float = (start + end) / 2f,
    /** The engine's effect (see TransitionType) and direction. */
    val effect: String = "cross_dissolve", val reverse: Boolean = false,
    /** The clips before and after (null = fade in/out); for pre-rendering. */
    val from: Long? = null, val to: Long? = null,
) {
    /** New start/end when an edge is dragged to time [t]. */
    fun resized(leftEdge: Boolean, t: Float, minLen: Float): Pair<Float, Float> = when (anchor) {
        -1 -> start to maxOf(t, start + minLen)
        1 -> minOf(t, end - minLen) to end
        else -> {
            val half = maxOf(kotlin.math.abs(t - cut), minLen / 2f)
            (cut - half) to (cut + half)
        }
    }
}

/** An edit point: clip [left] ends where [right] starts (time [t]) on track [track]. */
data class UiCut(val track: Int, val t: Float, val left: Long, val right: Long)

/**
 * A caption in the timeline. [hidden] = the track is turned off (not shown in the image, drawn gray). [start] and [end] are
 * its own times, which every edit goes by; [shown]: when the picture has it, for one with an edge between two frames.
 */
data class UiCaption(val id: Long, val start: Float, val end: Float, val text: String, val track: Long = 0, val hidden: Boolean = false, val shown: ShownEdges? = null)

/** The times (s) a caption is in the picture, preview and export ([se.gendut.klipp.engine.FrameEdges]). */
data class ShownEdges(val start: Double, val end: Double)

/** The engine side of properties, titles, transitions and captions. */
/** A stream's channel layout as the clip's properties show it: the media [item]'s [stream], its [current] layout, [choices]. */
data class LayoutChoice(val item: Long, val stream: Int, val current: se.gendut.klipp.engine.ChannelLayout, val choices: List<se.gendut.klipp.engine.ChannelLayout>)

interface PropsBackend {
    fun props(id: Long): ClipProps?
    /** Where the channels of [item]'s [stream] play (null = as the file says, else as assumed). Saved with the project. */
    fun setChannelLayout(item: Long, stream: Int, layout: se.gendut.klipp.engine.ChannelLayout?) {}
    /** Change motion/opacity/volume; null = unchanged. One undo step. */
    fun setProps(id: Long, x: Float? = null, y: Float? = null, scale: Float? = null, rotation: Float? = null, opacity: Float? = null, levelDb: Float? = null)
    fun resetMotion(id: Long)
    /** Cross dissolve at the clip's in or out edge; seconds = null removes it. */
    fun setTransition(id: Long, edgeIn: Boolean, seconds: Float?)
    /**
     * A fade at the clip's in or out edge, to or from nothing, [seconds] long – also where another clip touches that
     * edge (a crossfade into it is replaced). The fade handle dragged into its own clip.
     */
    fun setFade(id: Long, edgeIn: Boolean, seconds: Float) = setTransition(id, edgeIn, seconds)
    /** Change the length of an existing transition (keeps its alignment). */
    fun resizeTransition(transition: Long, seconds: Float)
    fun removeTransition(transition: Long)
    /** Change the transition's type (the engine's effect, see TransitionType) and direction; position and length are kept. */
    fun setTransitionType(transition: Long, effect: String, reverse: Boolean) {}
    /**
     * New transition of type [effect] (the engine's effect; audio: always a crossfade) and length [seconds], centered on
     * the edit point where clip [right] starts. [onAdded] receives the new transition's id.
     */
    fun addCutTransition(right: Long, effect: String, seconds: Float, onAdded: (Long) -> Unit = {}) {}
    /** Save the project soon (something saved with it changed outside the engine, e.g. what gets pre-rendered). */
    fun requestSave() {}
    /** A title at [at]; [onAdded] with its clip once it is on the timeline (not called when it can't be placed – the reason is shown). */
    /** A title at [at] for [seconds] (null: the default length from settings). */
    fun addTitle(text: String, at: Float, look: String = "", seconds: Double? = null, onAdded: (Long) -> Unit = {})
    /**
     * A title's text, size, colour or look. [session] = the panel that typed the text (one typing session): a later save
     * from the same session replaces the step its earlier one made, so typing is one undo step, as a caption's.
     */
    fun setTitle(id: Long, text: String? = null, size: Float? = null, color: Int? = null, look: String? = null, session: Any? = null)
    fun importCaptions()
    /** Caption track [track] saved as an .srt file, to a place the user picks. */
    fun exportCaptionsSrt(track: Long) {}
    /**
     * A caption's text. [session] = the editor that typed it (one editing session): a later save from the same session
     * replaces the step its earlier one made, so a session is one undo step (unless something else was done between).
     */
    /** Runs after earlier changes to captions have reached the editor. */
    fun afterCaptionEdits(done: () -> Unit) = done()
    fun setCaptionText(id: Long, text: String, session: Any? = null) {}
    /** The stopwatch: turn animation on (keyframe at the playhead) or off (all keyframes removed, the value at the playhead stays). */
    fun toggleAnimation(id: Long, key: String, at: Float) {}
    /** Several of a clip's animations toggled at [at], as one undo step. */
    fun toggleAnimations(id: Long, keys: List<String>, at: Float) { for (k in keys) toggleAnimation(id, k, at) }
    /** Add a keyframe at [at] with the current value, or remove the keyframe already there. */
    fun toggleKeyframe(id: Long, key: String, at: Float) {}
    /** A ready-made movement on clip [id] as Scale keyframes: [zoomIn] true = a slow push in over the whole clip, false = out. */
    fun applyZoomPreset(id: Long, zoomIn: Boolean) {}
    fun moveKeyframe(id: Long, key: String, mt: Long, to: Float) {}
    /** Removes the keyframe [mt] (its media time) of property [key]. */
    fun deleteKeyframe(id: Long, key: String, mt: Long) {}
    fun setInterpolation(id: Long, key: String, mt: Long, interp: String) {}
    /**
     * The keyframe's ease (see KfEase): linear, easy ease (both sides, 33 % influence), ease in, ease out or hold.
     * One undo step.
     */
    fun setEase(id: Long, key: String, mt: Long, ease: String) {}
    /**
     * The ease handles' influence (0..1); null = unchanged. [interp] (engine name, e.g. "EaseOut") is set first when the
     * dragged side didn't ease yet – one undo step.
     */
    fun setInfluence(id: Long, key: String, mt: Long, inInf: Double?, outInf: Double?, interp: String? = null) {}
    /** The keyframe's value (position: x, y). */
    fun setKeyframeValue(id: Long, key: String, mt: Long, v: List<Double>) {}
    /**
     * Several of property [key]'s keyframes changed at once – their values, their times or both – as one undo step
     * (keyframes moved together keep their spacing; one moved onto a keyframe that stays is replaced, as by one move).
     */
    fun editKeyframes(id: Long, key: String, edits: List<KfEdit>) {
        for (e in edits) { e.v?.let { setKeyframeValue(id, key, e.mt, it) }; e.t?.let { moveKeyframe(id, key, e.mt, it) } }
    }
    /** Several keyframes removed, as one undo step. */
    fun deleteKeyframes(id: Long, key: String, mts: List<Long>) { for (m in mts) deleteKeyframe(id, key, m) }
    /** Several keyframes' ease (see [setEase]), as one undo step. */
    fun setEases(id: Long, key: String, mts: List<Long>, ease: String) { for (m in mts) setEase(id, key, m, ease) }
    /** The volume line in the timeline: a level keyframe at [at] with the value the line has there. */
    fun addLevelKey(id: Long, at: Float) {}
    /** A level keyframe dragged on the line: to timeline time [to] and [db]. One undo step. */
    fun moveLevelKey(id: Long, mt: Long, to: Float, db: Double) {}
    /** The line dragged between keyframes: those keyframes get new values (none: the clip's level is [db]). One undo step. */
    fun setLevelLine(id: Long, keys: List<Pair<Long, Double>>, db: Double) {}
    fun deleteLevelKey(id: Long, mt: Long) {}
    fun deleteCaption(id: Long) {}
    /** Move a caption [dt] seconds (the engine keeps it clear of its neighbors). One undo step. */
    fun moveCaption(id: Long, dt: Float) {}
    /** Drag an edge [dt] seconds (in = start). */
    fun trimCaption(id: Long, inEdge: Boolean, dt: Float) {}
    /** New caption at [at]; [onAdded] receives its id. */
    /** A caption at [at]: with [text] (else the default words) on [track] (else the first visible caption track). */
    fun addCaption(at: Float, text: String? = null, track: Long? = null, seconds: Float? = null, onAdded: (Long) -> Unit = {}) {}
    /**
     * A line written in Write saved at [slot] on [track], or – null – on a new track named [newTrackName]: one undo step,
     * all or nothing. A [track] that is gone is a refusal, never another track. [done] is always called, once: with the
     * caption and its track when they show, or null, null when nothing was saved (the reason is shown).
     */
    fun saveWrittenCaption(slot: CaptionSlot, text: String, track: Long?, newTrackName: String, done: (Long?, Long?) -> Unit) {
        if (track != null) addCaption(slot.start, text, track, slot.length) { done(it, track) }
        else newCaptionTrack(newTrackName) { made -> addCaption(slot.start, text, made, slot.length) { done(it, made) } }
    }
    /** Cut after [gap] words, then report the right part or null on failure. */
    fun splitAtCaptionCaret(expected: UiCaption, gap: Int, done: (Long?) -> Unit) { done(null) }
    /** Caption [id] in two at [at], its words divided between the parts as [captionSplitTexts] says. One undo step. */
    fun splitCaption(id: Long, at: Float) {}
    /** The texts [splitCaption] gives the two parts of [c] cut at [at] (what the timeline shows while the finger is down). */
    fun captionSplitTexts(c: UiCaption, at: Float): Pair<String, String> =
        captionSplitText(c.text, c.start.toDouble(), c.end.toDouble(), at.toDouble())
    /** [a] and [b] get each other's text; times and sound stay. One undo step, all or nothing (see [replaceCaptionTexts]). */
    fun swapCaptionTexts(a: UiCaption, b: UiCaption, done: (Boolean) -> Unit = {}) { replaceCaptionTexts(captionSwapEdits(a, b), done) }
    /** Caption [id] joined with [next], the one after it on its track: both texts, from the first's start to the last's end. One undo step. */
    fun mergeCaptions(id: Long, next: Long) {}
    /**
     * Several captions' texts changed (search and replace), as one undo step and all or nothing: a caption whose text is
     * no longer the edit's "before" stops it. Times and styles stay. [done]: whether they were changed, once they show.
     */
    fun replaceCaptionTexts(edits: List<CaptionTextEdit>, done: (Boolean) -> Unit) { done(false) }
    /** The track's style (applies to all lines on the track), e.g. "font" to "Serif", "size" to 60. */
    fun setCaptionStyle(track: Long, values: Map<String, Any>) {}
    /** Derive a partial change from the track as it is when the edit runs. */
    fun editCaptionStyle(track: Long, change: (se.gendut.klipp.engine.CaptionStyle) -> Map<String, Any>) {
        setCaptionStyle(track, change(captionStyle(track) ?: se.gendut.klipp.engine.CaptionStyle()))
    }
    fun captionStyle(track: Long): se.gendut.klipp.engine.CaptionStyle? = null
    /** One caption track shown or hidden (in the picture and the export). */
    fun setCaptionTrackVisible(track: Long, visible: Boolean) {}
    fun renameCaptionTrack(track: Long, name: String) {}
    fun newCaptionTrack(name: String, onMade: (Long) -> Unit = {}) {}
    /** Delete caption tracks – one undo step. */
    fun deleteCaptionTracks(ids: List<Long>) {}
    fun deleteCaptionTrack(id: Long, expectedName: String, expectedCount: Int) {}
    fun duplicateCaption(id: Long) {}
    /** The sequence is portrait (taller than wide): the platforms' safe zones apply (they are shown and offered only then). */
    val portrait: Boolean get() = false
    /** Fit a caption track's placement to a platform's safe area; the message to show. */
    fun fitCaptionsToSafeArea(track: Long, platform: String): String = ""
    /** Audio effects on an audio clip (the engine's effect id, e.g. "denoise"). */
    fun addAudioFx(id: Long, effect: String) {}
    fun removeAudioFx(id: Long, index: Int) {}
    fun toggleAudioFx(id: Long, index: Int) {}
    fun setAudioFxParam(id: Long, index: Int, param: String, value: Double) {}
    /**
     * Several parameters at once (one undo step) – e.g. an EQ handle that changes frequency and level. [written]: called
     * once the engine has them, with the edit serial of the snapshot the write made (F68: a save's identity), or −1 when
     * the write made no newer snapshot (it failed, or changed nothing).
     */
    fun setAudioFxParams(id: Long, index: Int, values: Map<String, Double>, written: ((Long) -> Unit)? = null) { values.forEach { (k, v) -> setAudioFxParam(id, index, k, v) } }
    /** A clip's volume set (as [setProps]); [written] as [setAudioFxParams]'s. */
    fun setLevel(id: Long, levelDb: Float, written: ((Long) -> Unit)? = null) = setProps(id, levelDb = levelDb)
    fun setCaptionsVisible(visible: Boolean)
    val captionsVisible: Boolean
    val hasCaptionTrack: Boolean
    /** The caption tracks (a style applies to one track: the overview and the editor name it). */
    val captionTracks: List<CaptionTrackUi> get() = emptyList()
}

/**
 * The frame at a clip edge being trimmed: media item and source time (s). [pair] = the frame on the other side of the
 * edit point (the neighboring clip's), shown beside it – on the left when [pairLeft].
 */
/**
 * A frame for the trim monitor: media [item]'s frame at source time [sec] – or, [ending], the frame that ends there (a
 * reversed clip reads its source just below a time); [pair] the clip on the other side of the edit point.
 */
data class TrimView(val item: Long, val sec: Double, val pair: TrimView? = null, val pairLeft: Boolean = false, val ending: Boolean = false)

/**
 * The frame clip [c] shows at timeline time [t] (s), as the engine reads its source (a clip's source time at a timeline
 * time): forward from its source in, reversed back from its source out – the frame ending there –, at its speed; a
 * freeze frame its one frame. Trims keep the material where it lies, so the same mapping tells what a trimmed edge will
 * show. The trim monitor, the roll and the slip all ask it: their frames were worked out forward only, and the outgoing
 * frame 40 ms before the edge – a frame at 25 fps and normal speed only.
 */
/**
 * Where a cut at [at] lands in clip [c] – on the nearest whole frame, as the engine cuts – or null when it would leave
 * less than a frame on a side (the playhead on the clip's edge, or not over it). A frame, not 40 ms: that was a frame
 * at 25 fps only, refused a cut one frame from an edge even there, and at 50 or 60 fps one or two frames from it.
 */
fun cutPoint(c: Clip, at: Float): Float? {
    val f = snapFrame(at)
    return f.takeIf { it - c.start > FRAME / 2 && c.end - it > FRAME / 2 }
}

/**
 * How far (timeline s) the clip's start may be pulled out to the left – the material its source has beyond that edge,
 * as the engine's trim allows: a forward clip's start reads back into what is before its source in, a reversed clip's
 * into what is after its source out; a freeze frame needs no material there.
 */
fun Clip.roomBefore(): Float {
    if (hold) return Float.MAX_VALUE
    val sp = abs(speed).coerceAtLeast(1e-6f)
    return ((if (reverse) srcLen - (srcIn + length * sp) else srcIn) / sp).coerceAtLeast(0f)
}

/**
 * How far (timeline s) the clip's end may be pulled out to the right (see [roomBefore]; a reversed clip's end reads into
 * what is before its source in). A freeze frame needs no material there either – its held time plus its length at the
 * clip's speed may pass the file's end, and the engine sets it no file limit; reversed, the engine still moves its source
 * in back as the end goes out (and a roll takes no more than that), so it keeps that limit.
 */
fun Clip.roomAfter(): Float {
    if (hold && !reverse) return Float.MAX_VALUE
    val sp = abs(speed).coerceAtLeast(1e-6f)
    return ((if (reverse) srcIn else srcLen - (srcIn + length * sp)) / sp).coerceAtLeast(0f)
}

/** The longest the ripple cascade lets its last clip wait (ms). */
const val RIPPLE_CAP_MS = 320

/**
 * The ripple cascade's delay (ms) for the [i]th of [n] clips that move on a track: [step] ms apart – closer when there
 * are many, so that the last waits at most [RIPPLE_CAP_MS]. Without the cap the hundredth clip waited four seconds (the
 * two hundredth eight), shown – and hit by taps – at its old place meanwhile.
 */
fun rippleStagger(i: Int, n: Int, step: Int = 40): Int =
    if (n <= 1) 0 else Math.round(i * minOf(step.toFloat(), RIPPLE_CAP_MS.toFloat() / (n - 1)))

fun Clip.frameAt(t: Float): TrimView {
    if (hold) return TrimView(item, (holdAt ?: srcIn).toDouble())
    val sp = abs(speed).toDouble()
    val rel = (t - start).toDouble() * sp
    return if (!reverse) TrimView(item, srcIn + rel) else TrimView(item, srcIn + length.toDouble() * sp - rel, ending = true)
}

/**
 * The time to ask a nearest-frame lookup for so that it returns the frame that holds [sec] in a file of [fps] – that
 * frame's own time (its start: a file's frames, a preview copy's above all, may lie a little off their nominal times,
 * and the start stays nearest its frame either way – the middle was as near the next one); [ending]: the frame that
 * ends at [sec]. Unknown rate: [sec] (a hair before it when ending).
 */
fun sourceFrameTime(sec: Double, ending: Boolean, fps: Double?): Double {
    val f = fps?.takeIf { it in 1.0..1000.0 } ?: return if (ending) (sec - 0.001).coerceAtLeast(0.0) else sec
    val i = if (ending) kotlin.math.ceil(sec * f - 1e-3) - 1 else kotlin.math.floor(sec * f + 1e-3)
    return i.coerceAtLeast(0.0) / f
}

class EditorState(initial: List<Clip> = initialClips()) {
    var clips by mutableStateOf(initial)
        private set
    var backend: EditBackend? = null
    var subtitle by mutableStateOf(Str.t(R.string.model_subtitle_prototype))
    /** Target tracks for the source's video/audio (UI index: V1 = 2, A1 = 3). */
    var targetVideo by mutableIntStateOf(2)
    var targetAudio by mutableIntStateOf(3)
    var onTargetTrack: ((Int) -> Unit)? by mutableStateOf(null)
    var onAddMarker: ((Float) -> Unit)? by mutableStateOf(null)
    /** Remove the marker at this time, and all of them (set when the engine is attached). */
    var onRemoveMarker: ((Float) -> Unit)? by mutableStateOf(null)
    var onClearMarkers: (() -> Unit)? by mutableStateOf(null)
    var onSpeed: ((Long, Double) -> Unit)? by mutableStateOf(null)
    /** The clip to a given length (seconds) by its speed – see [fitLength]. */
    var onFitLength: ((Long, Double) -> Unit)? by mutableStateOf(null)
    /** What has been copied (null = nothing): Paste and Paste attributes are offered while there is something. */
    var clipboard by mutableStateOf<se.gendut.klipp.engine.ClipboardInfo?>(null)
    /** Copy clips, paste at a time (insert = push what follows later), paste attributes onto clips (set when the engine is attached). */
    var onCopyClips: ((Collection<Long>) -> Unit)? by mutableStateOf(null)
    var onPasteClips: ((Float, Boolean) -> Unit)? by mutableStateOf(null)
    var onPasteAttributes: ((Collection<Long>, se.gendut.klipp.engine.PasteWhat) -> Unit)? by mutableStateOf(null)
    /** Speed ramp on a clip (set when the engine is attached). */
    var onSpeedRamp: ((Long, se.gendut.klipp.engine.SpeedRamp) -> Unit)? by mutableStateOf(null)
    var onBeatMarkers: ((Long) -> Unit)? by mutableStateOf(null)
    /** Follow face · fill frame (auto reframe) on a video clip. */
    var onReframe: ((Long) -> Unit)? by mutableStateOf(null)
    /** Follow a person through the clip (FollowPerson.kt): opens its sheet. */
    var onFollowPerson: ((Long) -> Unit)? by mutableStateOf(null)
    /** Linked selection (as in other editing programs): video and audio follow each other. */
    var linkedSelection by mutableStateOf(true)
    var onLinkedSelection: ((Boolean) -> Unit)? by mutableStateOf(null)

    /**
     * The clips whose level the clip volume slider sets for the clip [id]: a sound clip itself; for a video clip its
     * linked sound clips – the video holds no level of its own, its sound is in them. Empty: nothing to set.
     */
    fun levelTargets(id: Long): List<Long> {
        val c = clips.firstOrNull { it.id == id } ?: return emptyList()
        fun sound(k: ClipKind) = k == ClipKind.AUDIO || k == ClipKind.MUSIC
        if (sound(c.kind)) return listOf(id)
        if (c.kind != ClipKind.VIDEO || c.link == null) return emptyList()
        return clips.filter { it.id != id && it.link == c.link && it.id !in removing && sound(it.kind) }.map { it.id }
    }

    /** Clips that follow [c] when it is moved/trimmed (same link group, linked selection on). */
    fun partnersOf(c: Clip): List<Clip> =
        if (!linkedSelection || c.link == null) emptyList() else clips.filter { it.id != c.id && it.link == c.link && it.id !in removing }
    /** Uri for a clip's media (filmstrip in the timeline). */
    var uriOfItem: ((Long) -> android.net.Uri?)? by mutableStateOf(null)
    /** Copy a clip to the source panel (set when the engine is attached). */
    var onCopyToSource: ((Long) -> Unit)? by mutableStateOf(null)
    /** Properties, titles etc. (set when the engine is attached). */
    var props: PropsBackend? by mutableStateOf(null)
    /** The properties panel is open for the selected clip. */
    var inspecting by mutableStateOf(false)
    /** Which of the clip's tool groups the properties panel shows: 0 = all, [GROUP_PICTURE]. */
    var inspectGroup by mutableStateOf(0)
    /**
     * Undo (true) or redo (false) as the floating bar does it (set by the app): the clip sheet's head has them where the
     * bar steps aside for the sheet.
     */
    var undoRedo: ((Boolean) -> Unit)? = null
    /**
     * How far (0..1) the clip sheet has taken the place of the edit page's row of tools: in portrait together with the
     * transport, which moves beside a tall picture (a portrait project, see App.kt) – the row goes as the picture grows,
     * so the sheet stays put; sideways the sheet over the timeline goes up to the top.
     */
    var sideTransport by mutableFloatStateOf(0f)
    /** The row shown when nothing is selected: add media, sound, a title, captions or a voice-over (set by the app). */
    var onAddAction: ((AddAction) -> Unit)? by mutableStateOf(null)
    /** A tab a page should open at once (its tag, e.g. "audioTab:sounds"); the page clears it when it has. */
    var openTab by mutableStateOf<String?>(null)
    /** The clip whose blend modes are on the screen (its layer is made ready for the first press, see BlendRoutes). */
    var blendOpen by mutableStateOf<Long?>(null)
    /** The audio and text pages' current tab (the dock at the bottom shows and changes it). */
    var audioTab by mutableStateOf(0)
    /** The track whose effects the sound page's Effects tab shows (0 = A1, 1 = A2 …). */
    var audioFxTrack by mutableStateOf(0)
    /**
     * Draw a box on the picture (what a title should follow): the box as center and half sides (fractions of the
     * picture, y down) goes to the callback; null = not drawing.
     */
    var boxPick by mutableStateOf<((cx: Float, cy: Float, rx: Float, ry: Float) -> Unit)?>(null)
    /** The clip whose crop is edited on the picture (see CropOverlay); null = none. */
    var cropEdit by mutableStateOf<Long?>(null)
    /** The clip whose mask is edited on the picture (see MaskOverlay); null = none. */
    var maskEdit by mutableStateOf<Long?>(null)
    /** The title whose corner pin is being dragged on the picture (see PinOverlay); null = none. */
    var pinEdit by mutableStateOf<Long?>(null)
    /** Live values for the selected clip while a slider/gesture is dragged (previewed in the image). */
    var live by mutableStateOf<ClipProps?>(null)
    var liveToken = 0
    /** The playhead is moved by hand (scrubbing) – the program monitor follows the drag. */
    var scrubbing by mutableStateOf(false)
    /**
     * After 700 ms of waiting for a scrub landing: the program monitor keeps the still – a sharp one, as at
     * rest, not the small quick one of the scrub (it stayed small until the next scrub or play) – while the player is
     * tried again. Off once the player's frame is up, the playhead moves or play is pressed.
     */
    var holdStill by mutableStateOf(false)
    /** Settled scrub, including retries. The place also guards a draw before the movement collector runs. */
    var landing by mutableStateOf<Double?>(null)
    /** Registered even before the layer loop sees a move. An empty picking set alone proves nothing then. */
    val layerAtTarget = HashMap<String, () -> Boolean>()
    /**
     * Paused upper layers (by name) whose frame for the playhead's slot is not on their surface yet (UpperLayers' pick).
     * A scrub's still stays until none is left: the main player's frame alone ended it, and a layer above still showed
     * its frame from before the scrub – for 2 s, until its pick gave up (measured on the vivo, 4K APV in both layers).
     */
    val layersPicking = androidx.compose.runtime.mutableStateMapOf<String, Long>()
    /** The upper layers' players on the screen now (by name): whether each has its picture for the playhead (UpperLayers). */
    val layersReady = HashMap<String, () -> Boolean>()
    /**
     * While scrubbing, the timeline time of the picture the monitor shows when it is behind the playhead (its still for
     * the new place not decoded yet); null = the playhead's. The titles and captions over the picture follow it – drawn
     * for the playhead, a title appeared over another clip's picture.
     */
    var pictureAt by mutableStateOf<Float?>(null)
    /** The scrub preview draws a picture of its own over the player's (then the picture's time is its to tell). */
    var previewCovers = false
    /** The timeline time of the frame in that picture while scrubbing (the clip's farthest from the place); null = no video in it. */
    internal var stillAt: Double? = null
    internal var scrubFinger by mutableStateOf(false)
    internal val dragSeeks = HashMap<String, (Double) -> Unit>()
    internal val dragSurfaces = HashMap<String, (Double) -> ((Long) -> Boolean)?>()
    /** Null when invisible at this target, otherwise whether its texture has caught up. */
    internal val dragLayers = HashMap<String, (Double) -> Boolean?>()
    internal val layerFilmUs = HashMap<String, (Long, Double) -> Long?>()
    internal var playerScrub by mutableStateOf(false)
    internal var dragTarget by mutableStateOf<Double?>(null)
    internal var hidePlayer by mutableStateOf(false)
    /** The still in sight stands for a moment while the player catches up with it (ScrubDrive.holds). */
    internal var stillHeld by mutableStateOf(false)
    /** While a clip edge is trimmed: the frame at the edit point (source time), as in other editing programs. */
    var trimView by mutableStateOf<TrimView?>(null)
    /** Each audio clip's level and its keyframes (the volume line on the clips). */
    var clipLevels by mutableStateOf<Map<Long, ClipLevel>>(emptyMap())
    /** The volume curves the automatic ducking drew (clip → [DuckMark]), saved with the project. */
    var duckMarks by mutableStateOf<Map<Long, DuckMark>>(emptyMap())
    /** The volume lines on the audio clips can be edited (taller audio tracks, the line takes touches). */
    var volLines by mutableStateOf(false)
    /**
     * Tracks opened one by one with a double tap (their track ids, so they stay open when rows shift): taller – an audio
     * track as much as for its volume lines (the line then takes touches), a video track to the same height.
     */
    var openTracks by mutableStateOf<Set<Long>>(emptySet())
    /** Row [track] is opened by a double tap. */
    fun isOpen(track: Int) = tracks.getOrNull(track)?.id?.let { it in openTracks } == true
    /** Audio track [track]'s volume lines can be edited (all of them, or that track opened). */
    fun volOn(track: Int) = tracks.getOrNull(track)?.kind == TrackKind.AUDIO && (volLines || isOpen(track))
    /** Some audio track's volume lines can be edited. */
    val anyVolOn: Boolean get() = volLines || tracks.audioRows.any { isOpen(it) }
    /** Open or close track [track] (a double tap): audio for its volume lines, video taller. */
    fun toggleOpen(track: Int) {
        val id = tracks.getOrNull(track)?.id ?: return
        openTracks = if (id in openTracks) openTracks - id else openTracks + id
    }
    /** While a volume line is dragged: how much (dB) the level at the playhead changes – heard right away. */
    var liveLevelDelta by mutableStateOf<Float?>(null)
    /** The clip whose volume line [liveLevelDelta] belongs to. */
    var liveLevelClip by mutableStateOf<Long?>(null)
    /** Track volume automation per audio track (A1, A2 …): (time, dB). Drawn as a line in the timeline. */
    var trackVolKf by mutableStateOf<List<List<Pair<Float, Float>>>>(emptyList())
    /** An audio effect slider is being dragged: (clip, effect index, parameter, value) to the playback chains. */
    var onFxLive: ((Long, Int, String, Double) -> Unit)? = null
    /** An audio effect slider's drag called off: (clip, effect index, parameter, its saved value) – the drag must not stay. */
    var onFxCancel: ((Long, Int, String, Double) -> Unit)? = null
    /**
     * Audio effect values are written: (clip, effect index, parameter → value) – the live controls' saving (F68); what it
     * returns is the write's callback ([PropsBackend.setAudioFxParams]'s `written`).
     */
    var onFxSaving: ((Long, Int, Map<String, Double>) -> ((Long) -> Unit)?)? = null
    /**
     * A clip's volume is written: (clip, the change in dB from its saved level at the playhead – the slider's space, a
     * keyframe's there): as [onFxSaving].
     */
    var onLevelSaving: ((Long, Float) -> ((Long) -> Unit)?)? = null
    var transitions by mutableStateOf(listOf<UiTransition>())
    /** Selected transition (tap it in the timeline). */
    var selectedTransition by mutableStateOf<Long?>(null)
    /** Selected edit point (tap the boundary between two clips): where a transition can be added. */
    var selectedCut by mutableStateOf<UiCut?>(null)

    /** Select edit point [cut] (everything else is deselected). */
    fun selectCut(cut: UiCut) {
        clearSelection()
        selectedCut = cut
    }
    var captions by mutableStateOf(listOf<UiCaption>())
    /**
     * Typing in a panel over the timeline (a caption's or a title's text, the keyboard up): the transport and the edit
     * page's tool row step aside, so the field lies above the keyboard with the picture in view. Follows from the
     * keyboard and what is open (see WriteMotion): there is no copy of it to fall behind.
     */
    val typingInPanel: Boolean get() = writeMotion.typingInPanel
    // Transient space required above a lowered editor panel, including its seek strip.
    internal var placementView by mutableStateOf<PlacementView?>(null)
    var panelReserve by mutableStateOf<Float?>(null)
    var graphExpanded by mutableStateOf(false)
    /** The next source opened shows its text first (opened from the media panel's text-based editing). */
    var sourceInText by mutableStateOf(false)
    /** The platform whose safe zones are drawn over the preview (a SafeZones.Platform key; null = none) – saved with the project. */
    var safeZone by mutableStateOf<String?>(null)
    /** How strongly the covered zones are shaded (0..1). */
    var safeZoneAlpha by mutableFloatStateOf(0.45f)
    /** A caption track exists (even hidden) – the timeline then shows its caption lane. */
    var hasCaptionLane by mutableStateOf(false)
    /**
     * The timeline shows the TXT lane (pinned under the ruler, above the video tracks): there are captions (on a shown or
     * hidden caption track). Without any captions it disappears entirely; captions are added from Add › Captions.
     */
    val showCaptionLane: Boolean get() = hasCaptionLane && captions.isNotEmpty()
    /** The TXT lane is opened with a double tap on its header, as a track: taller, with room to read (the timeline and Write). */
    var captionLaneOpen by mutableStateOf(false)
    /** Captions are visible (some caption track is on). */
    var captionsOn by mutableStateOf(true)
    /** Show/hide the captions (the eye on the TXT lane). */
    var onCaptionsVisible: ((Boolean) -> Unit)? = null
    /** Selected caption in the timeline, and whether its editor is open. */
    var selectedCaption by mutableStateOf<Long?>(null)
    var editingCaption by mutableStateOf(false)
    /** A caption just added with the placeholder text: its editor takes the keyboard with the text selected (typing replaces it). */
    var freshCaption by mutableStateOf<Long?>(null)
    /** The caption track the overview's style applies to, when there are several (see captionStyleTrack). */
    var captionTrack by mutableStateOf<Long?>(null)
    /** Caption [id] was selected in the timeline: its track is the one being edited. Whether the track shows is left alone. */
    internal fun followCaptionTrack(id: Long) { captions.firstOrNull { it.id == id }?.let { captionTrack = it.track } }
    /** Counts the caption files imported (the captions sheet goes on to the new track, [captionTrack]). */
    var captionImports by mutableIntStateOf(0)
    /**
     * A sheet pinned to its content's height shows (the caption style; dp, the system bar under it not counted): the
     * picture fits itself into the room above it.
     */
    var pinnedSheet by mutableStateOf<Float?>(null)
    /** The caption style's Placement part shows for this caption track: its caption under the playhead is moved in the picture. */
    var captionPlacing by mutableStateOf<Long?>(null)
    /** The platform the captions were last fitted to here (its clear area is the one outlined while they are placed). */
    var captionFitZone by mutableStateOf<String?>(null)
    /**
     * A phone held sideways: a sheet lies over the timeline on the right, not over the picture (the caption style – what
     * it changes shows in the picture). The editor then keeps the timeline's column wide enough for it.
     */
    var sheetOverTimeline by mutableStateOf(false)
    /** Where the timeline's column starts when the phone is held sideways (px from the left), once the editor has laid it out. */
    var timelineLeftPx by mutableStateOf<Float?>(null)
    /** Add › Title being made: the text typed first, then its look (kept if the sheet closes; cleared when added). */
    val titleDraft = TitleDraft()
    /** The new caption being typed, not saved yet (kept if the sheet closes; one for the sheet and for Write). */
    var captionDraft by mutableStateOf("")
    /** Write over the timeline: what it shows, where it goes back to, and the captions sheet as it was left. */
    internal val captionWrite = CaptionWriteState()
    /** Write's move as the keyboard comes and goes. */
    internal val writeMotion = WriteMotion(this)
    /** Write and the captions sheet as one panel, going from one part to another. */
    internal val captionPanel = CaptionPanel(this)
    /** How high the caption style's sheet is and the picture over it, as the editor has room (portrait; null = its own height). */
    internal var stylePlace by mutableStateOf<(() -> StylePlace)?>(null)
    /** A row of steps that replaced the dock's actions (back closes it first, see Back.kt). */
    var dockRow by mutableStateOf(DockRow.NONE)
    /** The edit page shows the timeline or the sequence's transcript. */
    var editView by mutableStateOf(EditView.TIMELINE)
    private var playheadAt by mutableFloatStateOf(14f)
    var playhead: Float
        get() = playheadAt
        set(v) {
            // paused and at rest: the picture stays the old place's until it has caught up – and its titles with it, from
            // this very moment (set a frame later, a title of the new place showed over the old picture for that frame)
            if (v != playheadAt && !playing && !scrubbing && pictureAt == null) pictureAt = playheadAt
            playheadAt = v
        }
    /**
     * The playhead's frame time ([playheadSec]). Whoever reads it is told only when the frame changes: a finger moves the
     * playhead several times within one frame, and the monitor was composed and drawn again, shaders and all, each time.
     */
    internal val playheadFrame: Double by androidx.compose.runtime.derivedStateOf { playheadSec(playheadAt) }
    internal var captionPreview by mutableStateOf<CaptionPreview?>(null)
    private var running by mutableStateOf(false)
    var playing: Boolean
        get() = running
        set(value) {
            // Every stop (pause, navigation, focus loss or playback error) ends the one-shot.
            if (!value) captionPreview = null
            running = value
        }
    /** Loop: at the film's end, playback starts again from the start. */
    var loop by mutableStateOf(false)
    var selected by mutableStateOf<Long?>(null)
    /** The sequence's tracks as the timeline's rows (see Tracks.kt): V_n … V1, A1 … A_m. Set with [setTrackRows]. */
    var tracks by mutableStateOf(DEFAULT_TRACKS)
        private set
    /** Track states per row of [tracks]. */
    var trackStates by mutableStateOf(List(DEFAULT_TRACKS.size) { TrackState() })

    /**
     * New rows (the engine's tracks changed: one added or deleted): what is kept per row follows its track – the target
     * tracks and the track states (the engine's snapshot sets these again right after). Call before clips with the new
     * rows arrive.
     */
    fun setTrackRows(next: List<TrackDef>) {
        if (next == tracks) return
        val old = tracks
        targetVideo = remapRow(targetVideo, old, next)?.takeIf { next[it].kind == TrackKind.VIDEO } ?: next.v1Row
        targetAudio = remapRow(targetAudio, old, next)?.takeIf { next[it].kind == TrackKind.AUDIO } ?: next.a1Row
        val states = trackStates
        trackStates = List(next.size) { r -> old.indexOfFirst { it.id == next[r].id }.let { states.getOrNull(it) } ?: TrackState() }
        openTracks = openTracks.filter { id -> next.any { it.id == id } }.toSet()
        tracks = next
    }

    /** Add a track of [kind] (video on top, audio at the bottom) – up to MAX_VIDEO_TRACKS / MAX_AUDIO_TRACKS. One undo step. */
    fun addTrack(kind: TrackKind) {
        if (if (kind == TrackKind.VIDEO) !tracks.canAddVideo else !tracks.canAddAudio) return
        backend?.let { it.addTrack(kind); return }
        // without the engine (prototype): a new top video track pushes every row down one
        val v = tracks.videoCount + if (kind == TrackKind.VIDEO) 1 else 0
        val a = tracks.audioCount + if (kind == TrackKind.AUDIO) 1 else 0
        val next = trackRows(v, a)
        val shift = if (kind == TrackKind.VIDEO) 1 else 0
        setTrackRows(next)
        if (shift != 0) commit(clips.map { it.copy(track = it.track + shift) })
    }

    /** Delete the empty track at row [row] (see canDelete). One undo step. */
    fun deleteTrack(row: Int) {
        if (!tracks.canDelete(row, clips.filter { it.id !in removing }, transitions)) return
        backend?.let { it.deleteTrack(row); return }
        val t = tracks[row]
        val next = trackRows(tracks.videoCount - if (t.kind == TrackKind.VIDEO) 1 else 0, tracks.audioCount - if (t.kind == TrackKind.AUDIO) 1 else 0)
        // (stand-in ids follow the place: the rows below keep their states by place)
        val states = trackStates.filterIndexed { i, _ -> i != row }
        setTrackRows(next)
        trackStates = states
        commit(clips.map { if (it.track > row) it.copy(track = it.track - 1) else it })
    }
    /** Short message to the user (set by the app to a toast). */
    var onNotice: ((String) -> Unit)? = null
    fun locked(track: Int) = trackStates.getOrNull(track)?.locked == true

    fun setTrackFlag(track: Int, flag: String, on: Boolean) {
        backend?.let { it.setTrackFlag(track, flag, on); return }
        trackStates = trackStates.mapIndexed { i, t ->
            if (i != track) t else when (flag) {
                "locked" -> t.copy(locked = on); "enabled" -> t.copy(enabled = on); "muted" -> t.copy(muted = on)
                "solo" -> t.copy(solo = on); "syncLock" -> t.copy(syncLock = on); else -> t
            }
        }
    }

    /** Slip with the trim tool: the content shifts in the source (limited to what exists). Returns the shift. */
    fun slip(id: Long, dSrc: Float): Float {
        val c = clips.firstOrNull { it.id == id } ?: return 0f
        if (locked(c.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return 0f }
        val d = slipLimit(c, dSrc)
        if (abs(d) < 1e-4f) return 0f
        backend?.let { it.slip(c, d); return d }
        val ids = setOf(c.id) + partnersOf(c).map { it.id }
        commit(clips.map { if (it.id in ids) it.copy(srcIn = it.srcIn + d) else it })
        return d
    }

    /**
     * The source shift that makes [c]'s content follow a finger that moved [dt] s: to the right, earlier frames come in –
     * in a reversed clip, which plays its source from the end, that is a later stretch of the source.
     */
    fun slipFor(c: Clip, dt: Float): Float = (if (c.reverse) dt else -dt) * c.speed

    /** How far the content can shift: not before the source's start or past its end. */
    fun slipLimit(c: Clip, dSrc: Float): Float = dSrc.coerceIn(-c.srcIn, (c.srcLen - c.srcIn - c.length * c.speed).coerceAtLeast(0f))

    /** Roll with the trim tool: the edit point between two clips moves. Returns the movement. */
    fun roll(leftId: Long, rightId: Long, dt: Float): Float {
        val l = clips.firstOrNull { it.id == leftId } ?: return 0f
        val r = clips.firstOrNull { it.id == rightId } ?: return 0f
        if (locked(l.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return 0f }
        val d = rollLimit(l, r, dt)
        if (abs(d) < 1e-4f) return 0f
        backend?.let { it.roll(l, r, d); return d }
        commit(clips.map {
            when (it.id) {
                l.id -> it.copy(length = it.length + d)
                r.id -> it.copy(start = it.start + d, length = it.length - d, srcIn = it.srcIn + d * it.speed)
                else -> it
            }
        })
        return d
    }

    /** The edit point can move as far as there is media: the left clip's source to the right, the right clip's to the left; at least one frame remains. */
    fun rollLimit(l: Clip, r: Clip, dt: Float): Float {
        val frame = FRAME
        // (each clip's material beyond its edge, reversed ones reading theirs from the other end)
        val maxRight = minOf(l.roomAfter(), r.length - frame)
        val maxLeft = minOf(r.roomBefore(), l.length - frame)
        return dt.coerceIn(-maxLeft.coerceAtLeast(0f), maxRight.coerceAtLeast(0f))
    }

    /** Two clips on the same track that meet (left ends where right starts). */
    fun cutPairs(): List<Pair<Clip, Clip>> = adjacentCuts
    // Drawing the playhead must not rebuild track groups or sort clips.
    internal val clipsById by androidx.compose.runtime.derivedStateOf { clips.associateBy { it.id } }
    private val adjacentCuts by androidx.compose.runtime.derivedStateOf {
        val excluded = removing.toHashSet()
        val out = ArrayList<Pair<Clip, Clip>>()
        for ((_, list) in clips.filter { it.id !in excluded }.groupBy { it.track }) {
            val sorted = list.sortedBy { it.start }
            for (i in 0 until sorted.size - 1) if (meetAtCut(sorted[i], sorted[i + 1])) out += sorted[i] to sorted[i + 1]
        }
        out.toList()
    }

    /** Keep the same strict tolerance as transition hit testing. */
    internal val bareVideoCuts by androidx.compose.runtime.derivedStateOf {
        val cuts = transitions.filter { it.anchor == 0 }.groupBy({ it.track }, { it.cut })
            .mapValues { it.value.sorted() }
        cutPairs().filter { (l, r) ->
            if (l.kind.track != TrackKind.VIDEO) return@filter false
            val times = cuts[l.track] ?: return@filter true
            val index = times.binarySearch(r.start)
            if (index >= 0) return@filter false
            val i = -index - 1
            (i == 0 || abs(times[i - 1] - r.start) >= 0.02f) &&
                (i == times.size || abs(times[i] - r.start) >= 0.02f)
        }
    }

    fun hasBareVideoCut(): Boolean = bareVideoCuts.isNotEmpty()

    /** Several selected clips (lasso). Empty = normal selection via [selected]. */
    var multi by mutableStateOf<Set<Long>>(emptySet())
    /** Captions selected with the marquee: moved and deleted together (and with selected clips). */
    var multiCaptions by mutableStateOf<Set<Long>>(emptySet())
    /** Something is selected as a group (clips and/or captions). */
    val groupSelected: Boolean get() = multi.isNotEmpty() || multiCaptions.isNotEmpty()
    /**
     * Transitions selected with the clips (the magnetic timeline: by the marquee, or a tap while a group is selected).
     * Dragged, a clip takes the selected transitions on its edges with it to its new place; the others stay and go.
     */
    var multiTransitions by mutableStateOf<Set<Long>>(emptySet())
    /** The [multiTransitions] on an edge of a selected clip (or its partners): those a drag of the selection takes along. */
    val carriedTransitionIds: Set<Long> get() {
        if (multiTransitions.isEmpty()) return emptySet()
        val sel = withPartners(multi + listOfNotNull(selected))
        if (sel.isEmpty()) return emptySet()
        return transitions.filter { it.id in multiTransitions && (it.from in sel || it.to in sel) }.map { it.id }.toSet()
    }

    /** Tap on a transition while a group is selected: add or remove it. */
    fun toggleMultiTransition(id: Long) { multiTransitions = if (id in multiTransitions) multiTransitions - id else multiTransitions + id }
    var markers by mutableStateOf(listOf(9f, 31f))
    /** Snapping as the advanced mode has it (its toggle in the timeline's row); simple mode always snaps. */
    private var magnetSetting by mutableStateOf(true)
    /** Snapping: the advanced mode's toggle, always on in simple mode (setting it changes the advanced one only). */
    var magnet: Boolean
        get() = simple || magnetSetting
        set(v) { magnetSetting = v }
    /** Snapping in Write as simple mode has it: Write's alone, the simple timeline snaps whatever it is. */
    private var simpleWriteMagnet by mutableStateOf(true)
    /** Snapping in Write: in the advanced mode the timeline's own toggle ([magnet]), in simple mode one of its own. */
    var writeMagnet: Boolean
        get() = if (simple) simpleWriteMagnet else magnetSetting
        set(v) { if (simple) simpleWriteMagnet = v else magnetSetting = v }
    /** The magnetic timeline as the advanced mode has it (Settings → Experimental, the ⋯ menu). */
    private var magneticSetting by mutableStateOf(false)
    /**
     * The magnetic timeline (Settings → Experimental, off by default; see Magnetic.kt): V1 and its sound are the primary
     * storyline that closes up and makes room, the other tracks hold connected clips that follow it. Always on in simple
     * mode – without touching the advanced mode's own choice, which setting this changes (see Simple.kt).
     */
    var magnetic: Boolean
        get() = simple || magneticSetting
        set(v) { magneticSetting = v }
    /**
     * Simple mode (see Simple.kt): what the pages offer, never what the project holds – switching changes nothing in it.
     * Set through [switchMode]; the app keeps it in the settings ([onModeChange]).
     */
    var simple by mutableStateOf(false)
    /**
     * The experimental features are on (Settings → Experimental): only then do the ⋯ menu and Settings offer simple mode
     * and the magnetic timeline (set by the app).
     */
    var experimental by mutableStateOf(false)
    /** The mode was switched: kept in the app's settings (set by the app). */
    var onModeChange: ((Boolean) -> Unit)? = null
    /** Shows a page (0 edit, 1 color, 2 audio) – set by the app (Open in advanced mode goes to the color or audio page). */
    var onShowPage: ((Int) -> Unit)? = null
    /** Each clip's own settings that simple mode reads for its badges (keyframes, sound effects, opacity) – from the engine. */
    var clipExtras by mutableStateOf<Map<Long, ClipExtras>>(emptyMap())
    /** A track's own effects (the mixer's inserts) by audio track index: on/off and remove from a badge (set by the app). */
    var trackFxOps: ((Int) -> AfxRackOps)? = null

    /**
     * Switch between simple and advanced mode: instant, the project stays exactly as it is. [keep]: the choice is kept in
     * the settings (not when the experimental features are turned off – the choice waits for them to come back on).
     */
    fun switchMode(on: Boolean, keep: Boolean = true) {
        if (simple == on) return
        val wasMagnetic = magnetic
        simple = on
        // (a gap clip is selected only on the magnetic timeline; the rows of steps belong to the mode they came from)
        if (wasMagnetic && !magnetic) selectedGap = null
        dockRow = DockRow.NONE
        if (keep) onModeChange?.invoke(on)
    }
    /**
     * Position mode is on (the magnetic timeline's Position tool, set by the app): edits in the timeline overwrite and
     * leave gap clips – moves, trims and Delete – instead of rippling.
     */
    var positionMode by mutableStateOf(false)
    /** While a storyline clip is dragged or trimmed: its connected clips stay where they are (the pill over the timeline). */
    var keepConnected by mutableStateOf(false)
    /** What the magnetic timeline keeps with the project: disconnected clips and moved connection points. */
    var magSide by mutableStateOf(MagSide())
    /** The selected gap clip (magnetic timeline). */
    var selectedGap by mutableStateOf<MGap?>(null)
    /** Playhead locked to the center; the timeline is dragged under it. */
    var centerPlayhead by mutableStateOf(false)
    /**
     * The timeline's zoom (pixels per second; 0 = not set yet) and how far it is scrolled. Kept here, not in the
     * timeline, which leaves the screen (another page, the full-screen viewer, the phone turned) and came back reset.
     */
    val timelineZoom = mutableFloatStateOf(0f)
    val timelineScroll = mutableFloatStateOf(0f)
    /** The playhead as the timeline last showed it: back on screen, it goes to the playhead only if that has moved. */
    var timelineSeen = Float.NaN

    /** The clip and its linked partners (if linked selection is on). */
    fun withPartners(ids: Collection<Long>): Set<Long> {
        val out = LinkedHashSet<Long>(ids)
        // compound clips: the whole group (with linked audio)
        for (id in ids) clips.firstOrNull { it.id == id }?.group?.let { g -> clips.filter { it.group == g && it.id !in removing }.forEach { out += it.id } }
        for (id in out.toList()) clips.firstOrNull { it.id == id }?.let { c -> partnersOf(c).forEach { out += it.id } }
        return out
    }

    /** The clips in [c]'s compound clip (except [c]); empty without a group. */
    fun groupMembers(c: Clip): List<Clip> = c.group?.let { g -> clips.filter { it.group == g && it.id != c.id && it.id !in removing } }.orEmpty()

    /** Tap on a clip: it alone, or its whole compound clip. */
    fun tapSelect(id: Long) {
        val c = clips.firstOrNull { it.id == id } ?: return
        selectedTransition = null
        selectedCut = null
        multiTransitions = emptySet()
        if (groupMembers(c).isNotEmpty()) {
            if (id in multi) clearSelection() else lassoSelect(setOf(id))
        } else {
            selected = if (selected == id) null else id
        }
    }

    /** The selected clips as a compound clip (or, [grouped] = false, dissolved). */
    fun setGrouped(ids: Collection<Long>, grouped: Boolean) {
        val cs = ids.mapNotNull { id -> clips.firstOrNull { it.id == id } }
        if (cs.any { locked(it.track) }) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
        if (grouped && cs.map { it.link?.let { l -> "l$l" } ?: "c${it.id}" }.toSet().size < 2) { onNotice?.invoke(Str.t(R.string.model_select_two_clips)); return }
        backend?.setGrouped(cs.map { it.id }, grouped)
    }

    /** Synchronize the clips by their sound: at least two sources (linked video and audio count as one). */
    fun syncByAudio(ids: Collection<Long>) {
        val cs = ids.mapNotNull { id -> clips.firstOrNull { it.id == id } }
        if (cs.any { locked(it.track) }) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
        if (cs.map { it.link?.let { l -> "l$l" } ?: "c${it.id}" }.toSet().size < 2) { onNotice?.invoke(Str.t(R.string.model_select_two_clips)); return }
        backend?.syncByAudio(cs.map { it.id })
    }

    /** The lasso caught [ids]: one clip (with partners) becomes a normal selection, more become a multi-selection. */
    fun lassoSelect(ids: Set<Long>, add: Boolean = false) {
        applyLasso(lassoClips(ids, add))
    }

    private fun lassoClips(ids: Set<Long>, add: Boolean): Set<Long> {
        // A clip may disappear during the gesture. Ignore it both as a group seed and as a partner.
        fun selectable(id: Long) = id in clipsById && id !in removing
        val all = withPartners(ids.filter(::selectable)).toMutableSet()
        if (add) {
            all.addAll(multi)
            selected?.takeIf(::selectable)?.let { all.addAll(withPartners(listOf(it))) }
        }
        return all.filterTo(linkedSetOf(), ::selectable)
    }

    private fun applyLasso(all: Set<Long>) {
        val groups = all.map { id -> clipsById.getValue(id).link?.let { "l$it" } ?: "c$id" }.toSet()
        selectedGap = null
        if (all.isEmpty()) multiTransitions = emptySet()
        selectedTransition = null
        selectedCut = null
        // with selected captions even a single clip is part of the group (moves with them)
        if (groups.size <= 1 && (linkedSelection || all.size <= 1) && multiCaptions.isEmpty()) {
            multi = emptySet()
            selected = all.firstOrNull { id -> clipsById.getValue(id).kind.track == TrackKind.VIDEO } ?: all.firstOrNull()
        } else {
            multi = all
            selected = null
        }
    }

    /** Tap on a clip while several are selected: add or remove it (with partners). */
    fun toggleMulti(id: Long) {
        val g = withPartners(listOf(id))
        val next = if (id in multi) multi - g else multi + g
        lassoSelect(next)
        if (next.isEmpty()) { multi = emptySet(); selected = null }
    }

    fun clearSelection() { selected = null; multi = emptySet(); multiCaptions = emptySet(); multiTransitions = emptySet(); selectedTransition = null; selectedCaption = null; selectedCut = null; selectedGap = null }

    /**
     * The selection marquee: clips [clipIds], captions [captionIds] and transitions [transitionIds] (taken only with
     * clips: they go with them when dragged). A lone caption (no clips) becomes a normal selection; otherwise everything
     * is selected as a group.
     */
    fun lassoSelectAll(clipIds: Set<Long>, captionIds: Set<Long>, add: Boolean, transitionIds: Set<Long> = emptySet()) {
        val all = lassoClips(clipIds, add)
        val caps = if (add) multiCaptions + listOfNotNull(selectedCaption) + captionIds else captionIds
        multiTransitions = if (all.isEmpty()) emptySet() else (if (add) multiTransitions else emptySet()) + transitionIds
        val single = all.isEmpty() && caps.size == 1
        multiCaptions = if (single) emptySet() else caps
        selectedCaption = if (single) caps.first() else null
        applyLasso(all)
        if (single) followCaptionTrack(caps.first())
    }

    /** Tap on a caption while a group is selected: add or remove it. */
    fun toggleMultiCaption(id: Long) {
        multiCaptions = if (id in multiCaptions) multiCaptions - id else multiCaptions + id
        selectedCaption = null
        if (multiCaptions.isEmpty() && multi.isEmpty()) selected = null
    }

    /** Lowest and highest allowed shift (s) for the selected captions – like the engine (captions.move). */
    fun captionGroupRange(ids: Set<Long> = multiCaptions): ClosedFloatingPointRange<Float> {
        var lo = -Float.MAX_VALUE
        var hi = Float.MAX_VALUE
        for (c in captions.filter { it.id in ids }) {
            lo = maxOf(lo, -c.start)
            for (o in captions) {
                if (o.id in ids || o.track != c.track) continue
                if (o.end <= c.start + 1e-4f) lo = maxOf(lo, o.end - c.start)
                else if (o.start >= c.end - 1e-4f) hi = minOf(hi, o.start - c.end)
            }
        }
        return minOf(lo, 0f)..maxOf(hi, 0f)
    }

    /** Move the whole group (selected clips and captions) [dt] seconds – one undo step. */
    fun moveGroup(dt: Float, insert: Boolean) {
        // (magnetic: the captions hang on the clips and go with them, whichever was taken hold of – an ordinary move wrote
        // over the clips it landed on)
        if (magnetic && clips.any { it.id in multi }) { magMoveBlock(multi, dt, multiCaptions); return }
        val caps = multiCaptions.filter { id -> captions.any { it.id == id } }
        if (caps.isEmpty()) { moveMarked(dt, insert); return }
        val list = clips.filter { it.id in multi && !locked(it.track) }
        if (list.size < clips.count { it.id in multi }) onNotice?.invoke(Str.t(R.string.model_locked_not_moved))
        val r = captionGroupRange(caps.toSet())
        var d = dt.coerceIn(r.start, r.endInclusive)
        if (list.isNotEmpty()) d = d.coerceAtLeast(-list.minOf { it.start })
        if (d == 0f) return
        backend?.let { b -> b.moveGroup(list.map { Triple(it, it.start + d, it.track) }, insert, caps, d); return }
        val moving = list.map { it.id }.toSet()
        commit(clips.map { if (it.id in moving) it.copy(start = it.start + d) else it })
        captions = captions.map { if (it.id in caps) it.copy(start = it.start + d, end = it.end + d, shown = null) else it }
    }

    /** Move all multi-selected clips [dt] seconds (tracks are kept). */
    fun moveMarked(dt: Float, insert: Boolean) {
        val list = clips.filter { it.id in multi && !locked(it.track) }
        if (list.size < clips.count { it.id in multi }) onNotice?.invoke(Str.t(R.string.model_locked_not_moved))
        if (list.isEmpty() || dt == 0f) return
        val d = dt.coerceAtLeast(-list.minOf { it.start })
        if (d == 0f) return
        backend?.let { b -> b.moveMany(list.map { Triple(it, it.start + d, it.track) }, insert); return }
        val moving = list.map { it.id }.toSet()
        commit(clips.map { if (it.id in moving) it.copy(start = it.start + d) else it })
    }

    /**
     * One deletion on its way: the clips animated away together ([ids]), and the [captions] that go in the same step once
     * they are. Each deletion is an object of its own, so that an undone one's animation can't finish a later one of the
     * same clip.
     */
    internal class Removal(val ids: Set<Long>, val ripple: Boolean, val group: Boolean, val captions: List<Long> = emptyList()) {
        /** Undone before it was made: the timeline brings the clips back at once. */
        var undone by mutableStateOf(false)
    }
    /** Several can be in progress at once; a clip is in one of them at most. */
    private val removals = mutableStateListOf<Removal>()
    /** The deletion clip [id] is in, until it is made or undone. */
    internal fun removalOf(id: Long): Removal? = removals.firstOrNull { id in it.ids }

    /** Delete the group: selected captions and clips. */
    /**
     * Delete the selection – clips and captions – as one undo step: the captions go with the clips once their animation
     * is done (they were deleted at once, as a step of their own, and the clips after it: one Undo brought back half).
     */
    fun removeGroup(ripple: Boolean) {
        val caps = multiCaptions.filter { id -> captions.any { it.id == id } }
        multiCaptions = emptySet()
        if (multi.isNotEmpty() && removeMarked(ripple, caps)) return
        if (caps.isNotEmpty()) {
            backend?.deleteCaptions(caps) ?: run { captions = captions.filter { it.id !in caps } }
        }
    }

    /** Delete all multi-selected clips – and [withCaptions] – as one undo step. False when no clip could go (locked). */
    fun removeMarked(ripple: Boolean, withCaptions: List<Long> = emptyList()): Boolean {
        // (one already on its way out belongs to that deletion)
        val all = multi.filter { id -> id !in removing && removalOf(id) == null && clips.any { it.id == id } }.toSet()
        val ids = all.filter { id -> clips.first { it.id == id }.let { !locked(it.track) } }.toSet()
        if (ids.size < all.size) onNotice?.invoke(Str.t(R.string.model_locked_left))
        if (ids.isEmpty()) return false
        multi = emptySet()
        selected = null
        removals += Removal(ids, ripple, group = true, withCaptions)
        removing += ids
        return true
    }

    /** The razor is dragged across tracks [tracks] at [at]: all clips crossing that time are split (one undo). */
    fun razorAcross(at: Float, tracks: IntRange): Int {
        val cut = TimelineTools.razorCuts(clips.filter { it.id !in removing && !locked(it.track) }, at, tracks)
        if (cut.isEmpty()) return 0
        backend?.let { it.razorTracks(at, cut.map { c -> c.track }.distinct().sorted()); return cut.size }
        var next = clips
        for (c in cut) {
            val leftLen = at - c.start
            val right = c.copy(id = newId(), start = at, length = c.length - leftLen, srcIn = c.srcIn + leftLen * c.speed)
            popFrom[right.id] = Pair(at + 0.6f, c.track.toFloat())
            next = next.map { if (it.id == c.id) c.copy(length = leftLen) else it } + right
        }
        commit(next)
        return cut.size
    }

    /** Clips being animated away before they are removed from the model. */
    val removing = mutableStateListOf<Long>()

    /**
     * Undo while a removal is still being animated: the engine hasn't heard of it, so it is called off. (Undo took the
     * step before it, and the clip was deleted all the same.) The latest one, a group whole. False when there is none.
     */
    private fun undoRemoval(): Boolean {
        val last = removing.lastOrNull() ?: return false
        val r = removalOf(last)
        if (r == null) { removing.remove(last); return true }
        removals.remove(r)
        r.undone = true
        removing.removeAll(r.ids)
        return true
    }

    /** Delay (ms) per clip for the cascade animation on ripple. */
    val rippleDelay = mutableMapOf<Long, Int>()

    /** Clip ids that should "pop" in from an offset position (split, new clips). */
    val popFrom = mutableMapOf<Long, Pair<Float, Float>>()

    private val undoStack = ArrayDeque<List<Clip>>()
    private val redoStack = ArrayDeque<List<Clip>>()
    /** Step ids in [undoStack]/[redoStack] (without engine) – like the engine's: new steps get larger ids. */
    private val localIds = ArrayDeque<Long>()
    private val localRedoIds = ArrayDeque<Long>()
    private var nextLocalStep = 1L
    var undoCount by mutableIntStateOf(0)
        private set
    var redoCount by mutableIntStateOf(0)
        private set

    // ------------------------------------------------------------------ changes outside the engine (color)
    //
    // Color changes don't live in the engine, but undo/redo must take everything in the order it was done. Each such
    // step stores the id of the engine's top undo step at the time ([SideStep.anchor]). Undo takes the latest of
    // the two: the color step if no newer engine step exists (top id ≤ anchor), otherwise the engine's.

    class SideStep(var anchor: Long, val label: String, val undo: () -> Unit, val redo: () -> Unit)

    private val side = ArrayDeque<SideStep>()
    private val sideRedo = ArrayDeque<SideStep>()
    /** The engine's undo steps (ids, oldest first) and redo steps (ids, next last), from the latest snapshot. */
    private var engineIds: List<Long> = emptyList()
    private var engineRedoIds: List<Long> = emptyList()
    private var engineSerial = -1L

    /** The timeline comes from the engine (a snapshot has been loaded) – otherwise it is local (tests, demo). */
    private var engineDriven = false
    private val usesEngine get() = backend != null || engineDriven
    private fun engineTop(): Long = if (usesEngine) engineIds.lastOrNull() ?: 0L else localIds.lastOrNull() ?: 0L
    private fun engineCanUndo() = if (usesEngine) engineIds.isNotEmpty() else undoStack.isNotEmpty()
    private fun engineCanRedo() = if (usesEngine) engineRedoIds.isNotEmpty() else redoStack.isNotEmpty()

    /** A change outside the engine as an undo step. The redo steps (the engine's too) no longer apply. */
    fun recordSide(label: String, undo: () -> Unit, redo: () -> Unit) {
        // a change still resting is older than this one: its step first (it went on top and was undone first)
        if (!settling) settle()
        side.addLast(SideStep(engineTop(), label, undo, redo))
        if (side.size > 200) side.removeFirst()
        sideRedo.clear()
        if (usesEngine) {
            if (engineRedoIds.isNotEmpty()) { engineRedoIds = emptyList(); backend?.clearRedo() }
        } else { redoStack.clear(); localRedoIds.clear() }
        syncCounts()
    }

    /** New project opened: the color steps belong to the previous one. */
    fun clearSideHistory() {
        side.clear(); sideRedo.clear()
        stepSides.clear()
        syncCounts()
    }

    /**
     * What belongs to one of the engine's steps but lives outside the engine – the project's Fill / Fit setting, set
     * together with the clips' new scales: taken back and made again with that step, as one. (On its own the setting
     * stayed when the scales were undone: the clips were fitted again, the project still said Fill, and the next clip
     * put in was filled.)
     */
    private val stepSides = HashMap<Long, Pair<() -> Unit, () -> Unit>>()
    /** [linkToStep] for the timeline step just made (the local timeline's: the engine's are linked by the controller). */
    fun linkToLastStep(undo: () -> Unit, redo: () -> Unit) { engineTop().takeIf { it != 0L }?.let { linkToStep(it, undo, redo) } }

    fun linkToStep(step: Long, undo: () -> Unit, redo: () -> Unit) {
        stepSides[step] = undo to redo
        if (stepSides.size > 200) stepSides.keys.minOrNull()?.let { stepSides.remove(it) }
    }

    /** As [linkToStep], beside what the step already takes with it. */
    fun alsoToStep(step: Long, undo: () -> Unit, redo: () -> Unit) {
        val had = stepSides[step]
        if (had == null) linkToStep(step, undo, redo)
        else linkToStep(step, { undo(); had.first() }, { had.second(); redo() })
    }

    private var nextId = 1000L
    fun newId() = nextId++

    val projectEnd: Float get() = maxOf(clips.maxOfOrNull { it.end } ?: 0f, captions.maxOfOrNull { it.end } ?: 0f)

    fun commit(newClips: List<Clip>) {
        undoStack.addLast(clips)
        localIds.addLast(nextLocalStep++)
        if (undoStack.size > 200) { undoStack.removeFirst(); localIds.removeFirst() }
        redoStack.clear()
        localRedoIds.clear()
        sideRedo.clear()
        clips = newClips
        syncCounts()
    }

    /**
     * A change shown but not yet made an undo step (the timeline look becomes one after a rest): made one now, before
     * Undo or Redo – Undo took the edit before it and kept the change.
     */
    var settlePending: (() -> Unit)? = null
    private var settling = false
    private fun settle() { if (settling) return; settling = true; try { settlePending?.invoke() } finally { settling = false } }

    /** Such a change is shown now: Undo is there for it (the button was off until it rested, with no step before it). */
    var pendingChange by mutableStateOf(false)

    /** Undo has something to take: a step, a change still resting, or a deletion still being animated. */
    val canUndo: Boolean get() = undoCount > 0 || pendingChange || removing.isNotEmpty()

    /** Undo the latest – a color step or a timeline step, in the order they were done. */
    fun undo(): Boolean {
        settle()
        if (undoRemoval()) return true
        val s = side.lastOrNull()
        if (s != null && (!engineCanUndo() || s.anchor >= engineTop())) {
            side.removeLast()
            s.undo()
            s.anchor = engineTop()
            sideRedo.addLast(s)
            syncCounts()
            return true
        }
        backend?.let {
            if (engineIds.isEmpty()) return false
            // right here (the snapshot arrives shortly): a quick second tap must see the step as undone.
            // Before the call – if the engine answers immediately, its list is what counts.
            val step = engineIds.last()
            engineRedoIds = engineRedoIds + step
            engineIds = engineIds.dropLast(1)
            syncCounts()
            stepSides[step]?.first?.invoke()
            it.undo()
            return true
        }
        if (usesEngine) return false
        val prev = undoStack.removeLastOrNull() ?: return false
        val undone = localIds.removeLast()
        localRedoIds.addLast(undone)
        stepSides[undone]?.first?.invoke()
        redoStack.addLast(clips)
        clips = prev
        if (selected != null && clips.none { it.id == selected }) selected = null
        multi = multi.filter { id -> clips.any { it.id == id } }.toSet()
        syncCounts()
        return true
    }

    fun redo(): Boolean {
        settle()
        val s = sideRedo.lastOrNull()
        if (s != null && (!engineCanRedo() || s.anchor <= engineTop())) {
            sideRedo.removeLast()
            s.redo()
            s.anchor = engineTop()
            side.addLast(s)
            syncCounts()
            return true
        }
        backend?.let {
            if (engineRedoIds.isEmpty()) return false
            val step = engineRedoIds.last()
            engineIds = engineIds + step
            engineRedoIds = engineRedoIds.dropLast(1)
            syncCounts()
            stepSides[step]?.second?.invoke()
            it.redo()
            return true
        }
        if (usesEngine) return false
        val next = redoStack.removeLastOrNull() ?: return false
        val redone = localRedoIds.removeLast()
        localIds.addLast(redone)
        stepSides[redone]?.second?.invoke()
        undoStack.addLast(clips)
        clips = next
        if (selected != null && clips.none { it.id == selected }) selected = null
        multi = multi.filter { id -> clips.any { it.id == id } }.toSet()
        syncCounts()
        return true
    }

    private fun syncCounts() {
        undoCount = (if (usesEngine) engineIds.size else undoStack.size) + side.size
        redoCount = (if (usesEngine) engineRedoIds.size else redoStack.size) + sideRedo.size
    }

    /** Places a clip and pushes following clips on the same track (insert behavior). */
    fun placeWithRipple(others: List<Clip>, moved: Clip): List<Clip> {
        var m = moved.copy(start = moved.start.coerceAtLeast(0f))
        val same = others.filter { it.track == m.track }.sortedBy { it.start }
        // Lands in the middle of a clip: jump to its end.
        same.firstOrNull { it.start < m.start - 0.001f && it.end > m.start + 0.001f }?.let {
            m = m.copy(start = it.end)
        }
        val result = others.filter { it.track != m.track }.toMutableList()
        var cursor = m.end
        val pushed = ArrayList<Long>()
        for (c in same) {
            if (c.start >= m.start - 0.001f && c.start < cursor - 0.001f) {
                val shifted = c.copy(start = cursor)
                pushed += c.id
                result += shifted
                cursor = shifted.end
            } else {
                result += c
                if (c.start >= m.start) cursor = maxOf(cursor, c.end)
            }
        }
        pushed.forEachIndexed { i, id -> rippleDelay[id] = rippleStagger(i, pushed.size) }
        result += m
        return result
    }

    /** Move a clip. With engine: overwrite (Select) or insert (Ripple). */
    fun moveClip(orig: Clip, start: Float, track: Int, insert: Boolean) {
        if (locked(orig.track) || locked(track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
        backend?.let { b ->
            // to another track: the linked partners move as many tracks the other way out from the middle (V1 → V2 takes
            // A1 → A2), as in other editing programs – otherwise the audio stayed on its track and overwrote the audio there
            val partners = partnersOf(orig)
            val d = levelOf(track) - levelOf(orig.track)
            if (d != 0 && partners.isNotEmpty()) {
                val dt = start - orig.start
                val moves = listOf(Triple(orig, start, track)) + partners.map { p -> Triple(p, p.start + dt, partnerTrack(orig, track, p)) }
                if (moves.any { locked(it.third) }) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
                b.moveMany(moves, insert)
            } else b.move(orig, start, track, insert)
            return
        }
        commit(placeWithRipple(clips.filter { it.id != orig.id }, orig.copy(start = start, track = track)))
    }

    /** How far out from the middle a track is: V1/A1 = 0, V2/A2 = 1, V3/A3 = 2 … */
    private fun levelOf(track: Int): Int = tracks.engineIndex(track)
    /** The track of the same kind as [like] at [level] (clamped to the tracks there are). */
    private fun trackAtLevel(like: Int, level: Int): Int =
        if (tracks.getOrNull(like)?.kind == TrackKind.AUDIO) tracks.audioRow(level.coerceIn(0, tracks.audioCount - 1))
        else tracks.videoRow(level.coerceIn(0, tracks.videoCount - 1))
    /**
     * Where linked [partner] goes when [orig] moves to [track]: as many tracks out from the middle. Where the tracks end,
     * several partners of a kind (a camera's two sounds) stop together: stopped one by one they landed on the same track,
     * and the engine laid the one over the other – a sound was gone.
     */
    fun partnerTrack(orig: Clip, track: Int, partner: Clip): Int {
        if (partner.track == orig.track) return track
        val kind = tracks.getOrNull(partner.track)?.kind
        val d = levelOf(track) - levelOf(orig.track)
        val levels = (partnersOf(orig) + partner).filter { it.track != orig.track && tracks.getOrNull(it.track)?.kind == kind }.map { levelOf(it.track) }
        val last = (if (kind == TrackKind.AUDIO) tracks.audioCount else tracks.videoCount) - 1
        val shift = d.coerceIn(-levels.min(), (last - levels.max()).coerceAtLeast(0))
        // (the same kind as the dragged clip, and no room to go along: they stay, and one on the track it takes gets its old one)
        if (shift != d && kind == tracks.getOrNull(orig.track)?.kind) return if (partner.track == track) orig.track else partner.track
        return trackAtLevel(partner.track, levelOf(partner.track) + shift)
    }

    /** Receives a new timeline from the engine and prepares the animations for what changed. */
    /** Older form (tests): only whether there is anything to undo/redo. */
    /** Counts the edits that changed nothing (refused): the timeline then lets go of what the drag showed. */
    var putBack by androidx.compose.runtime.mutableIntStateOf(0)

    fun applyEngine(next: List<Clip>, canUndo: Boolean, canRedo: Boolean) =
        applyEngine(next, if (canUndo) listOf(1L) else emptyList(), if (canRedo) listOf(2L) else emptyList(), engineSerial.coerceAtLeast(0))

    fun applyEngine(next: List<Clip>, undoIds: List<Long>, redoIds: List<Long>, editSerial: Long) {
        val old = clips.associateBy { it.id }
        // cascade: changed clips per track in time order
        next.filter { o -> old[o.id]?.let { it.start != o.start || it.track != o.track } == true }
            .groupBy { it.track }
            .forEach { (_, list) -> list.sortedBy { it.start }.forEachIndexed { i, c -> rippleDelay[c.id] = rippleStagger(i, list.size) } }
        // new clips: a split pops in sideways, everything else drops in from above
        for (c in next) if (c.id !in old) {
            val wasSplit = clips.any { it.track == c.track && it.start < c.start && it.end >= c.start - 0.001f && it.kind == c.kind && it.name == c.name }
            popFrom[c.id] = if (wasSplit) Pair(c.start + 0.6f, c.track.toFloat()) else Pair(c.start, if (tracks.getOrNull(c.track)?.kind != TrackKind.AUDIO) -3f else tracks.size + 2f)
        }
        clips = next
        engineDriven = true
        // a change still waiting to become its step (the look's 500 ms rest) is older than this edit: its step goes
        // under it (it went on top, and Undo took it before the edit made after it)
        if (editSerial != engineSerial && engineSerial >= 0) settle()
        engineIds = undoIds
        engineRedoIds = redoIds
        // a new edit in the timeline: the color redo steps no longer apply
        if (editSerial != engineSerial) { if (engineSerial >= 0) sideRedo.clear(); engineSerial = editSerial }
        syncCounts()
        if (selected != null && next.none { it.id == selected }) selected = null
        if (multi.isNotEmpty()) multi = multi.filter { id -> next.any { it.id == id } }.toSet()
    }

    /** Freeze frame at [at] in clip [id] (within the clip; at the edge: the clip's first/last frame). */
    fun freezeFrame(id: Long, at: Float, seconds: Float) {
        val c = clips.firstOrNull { it.id == id } ?: return
        if (locked(c.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
        if (c.kind != ClipKind.VIDEO) { onNotice?.invoke(Str.t(R.string.model_freeze_video_only)); return }
        backend?.freezeFrame(id, at.coerceIn(c.start, (c.end - FRAME).coerceAtLeast(c.start)), seconds)
    }

    /** Play the clip in reverse (or forward again); linked audio follows. */
    fun toggleReverse(id: Long) {
        val c = clips.firstOrNull { it.id == id } ?: return
        if (locked(c.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
        if (c.hold) { onNotice?.invoke(Str.t(R.string.model_freeze_no_direction)); return }
        if (c.kind != ClipKind.VIDEO && c.kind != ClipKind.AUDIO && c.kind != ClipKind.MUSIC) { onNotice?.invoke(Str.t(R.string.model_reverse_av_only)); return }
        backend?.setReverse(listOf(id), !c.reverse)
    }

    /** Split clip [id] at [at] (on its nearest whole frame); a cut that would leave no frame on a side says why. */
    fun split(id: Long, at: Float) {
        val c = clips.firstOrNull { it.id == id } ?: return
        if (cutPoint(c, at) == null) {
            val over = snapFrame(at) >= c.start - FRAME / 2 && snapFrame(at) <= c.end + FRAME / 2
            onNotice?.invoke(Str.t(if (over) R.string.model_split_at_edge else R.string.model_split_not_over))
            return
        }
        if (locked(c.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
        backend?.let { it.split(id, at); return }
        val leftLen = at - c.start
        val left = c.copy(length = leftLen)
        val right = c.copy(
            id = newId(),
            start = at,
            length = c.length - leftLen,
            srcIn = c.srcIn + leftLen,
        )
        popFrom[right.id] = Pair(at + 0.6f, c.track.toFloat())
        commit(clips.map { if (it.id == id) left else it } + right)
        selected = right.id
    }

    /**
     * Disable/enable clips (as in other editing programs, Shift+E): a disabled clip stays but is not seen/heard and is not
     * exported. Each clip is toggled separately.
     */
    /** Color label on the clips and their linked partners (null = none). Locked tracks too: a label isn't an edit of the cut. */
    fun setLabel(ids: Collection<Long>, label: ClipLabel?) {
        val links = clips.filter { it.id in ids }.mapNotNull { it.link }.toSet()
        val all = clips.filter { it.id in ids || (it.link != null && it.link in links) }.map { it.id }
        if (all.isEmpty()) return
        backend?.let { it.setLabel(all, label); return }
        val set = all.toHashSet()
        commit(clips.map { if (it.id in set) it.copy(label = label) else it })
    }

    fun toggleEnabled(ids: Collection<Long>) {
        // the linked partners go along (linked selection on) – but none on a locked track: the engine expanded the targets
        // to their partners itself and flipped those too, so a locked dialogue track went silent with no word
        val targets = clips.filter { it.id in ids }
        val cs = (targets + targets.flatMap { partnersOf(it) }).distinctBy { it.id }
        val ok = cs.filter { !locked(it.track) }
        if (ok.size < cs.size) onNotice?.invoke(Str.t(R.string.model_locked_left))
        if (ok.isEmpty()) return
        backend?.let { it.toggleEnabled(ok.map { c -> c.id }); return }
        val set = ok.mapTo(HashSet()) { it.id }
        commit(clips.map { if (it.id in set) it.copy(enabled = !it.enabled) else it })
    }

    /** Copy [ids] (the clip, or the selected group) – see [se.gendut.klipp.engine.ClipCopy]. */
    fun copyClips(ids: Collection<Long>) { if (ids.isNotEmpty()) onCopyClips?.invoke(ids.toList()) }

    /** Paste what was copied at the playhead; [insert] pushes what follows later instead of going over it. */
    fun pasteClips(insert: Boolean) { if (clipboard != null) { playing = false; onPasteClips?.invoke(playhead, insert) } }

    /** Paste [what] of the copied clip's settings onto the clips [ids] (not onto clips of locked tracks). */
    fun pasteAttributes(ids: Collection<Long>, what: se.gendut.klipp.engine.PasteWhat) {
        val cs = ids.mapNotNull { id -> clips.firstOrNull { it.id == id } }
        val ok = cs.filter { !locked(it.track) }
        if (ok.size < cs.size) onNotice?.invoke(Str.t(R.string.model_locked_left))
        if (ok.isNotEmpty() && what.any) onPasteAttributes?.invoke(ok.map { it.id }, what)
    }

    fun setSpeed(id: Long, percent: Int) = setSpeed(id, percent.toDouble())

    /** Speed in percent (a step of the dock's, or any typed value). With engine: clip.speedDuration (ripple); otherwise local. */
    fun setSpeed(id: Long, percent: Double) {
        onSpeed?.let { it(id, percent); return }
        val c = clips.firstOrNull { it.id == id } ?: return
        val f = (percent / 100.0).toFloat()
        val newLen = c.length * c.speed / f
        val delta = newLen - c.length
        trimCommit(c.copy(length = newLen, speed = f), delta)
    }

    /**
     * Fit to a length: the speed that makes the clip [seconds] long (whole frames) – what follows it moves with its
     * end, as with any speed. Refused (a notice) when that speed is outside what the app sets ([SpeedFit]).
     */
    fun fitLength(id: Long, seconds: Double) {
        onFitLength?.let { it(id, seconds); return }
        val c = clips.firstOrNull { it.id == id } ?: return
        val want = (Math.round(seconds * projectFps) / projectFps).coerceAtLeast(1.0 / projectFps)
        val p = SpeedFit.percentFor(c.length.toDouble(), c.speed.toDouble(), want)
        if (p == null || !SpeedFit.allowed(p)) { onNotice?.invoke(Str.t(R.string.speed_range, SpeedFit.MIN.toInt(), SpeedFit.MAX.toInt())); return }
        setSpeed(id, p)
    }

    fun requestRemove(id: Long, ripple: Boolean) {
        if (id in removing || removalOf(id) != null) return
        clips.firstOrNull { it.id == id }?.let { c -> if (locked(c.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return } }
        removals += Removal(setOf(id), ripple, group = false)
        removing += id
        if (selected == id) selected = null
    }

    /** Called when the removal animation is done – or cut short: nothing is removed if the removal was undone meanwhile. */
    fun finishRemove(id: Long): Unit = finishRemove(id, removalOf(id))

    /** Every deletion on its way is made now, without waiting for its animation. */
    fun finishRemovals() { removing.toList().forEach { finishRemove(it) } }

    /** As above, for the animation of the deletion [of]: does nothing if the clip is by now in another one. */
    internal fun finishRemove(id: Long, of: Removal?) {
        if (id !in removing || removalOf(id) !== of) return
        of?.takeIf { it.group }?.let { b ->
            val ids = b.ids
            val ripple = b.ripple
            run {
                removing.remove(id)
                if (ids.any { it in removing }) return
                removals.remove(b)
                // magnetic: storyline clips close up (or become gap clips) and take their connected clips
                if (magnetic) { magDelete(ids, ripple, b.captions); return }
                backend?.let { if (b.captions.isEmpty()) it.removeMany(ids.toList(), ripple) else it.removeWithCaptions(ids.toList(), b.captions, ripple); return }
                if (b.captions.isNotEmpty()) captions = captions.filter { it.id !in b.captions }
                // local: from the back so the ripple shifts don't affect each other
                var next = clips
                for (c in clips.filter { it.id in ids }.sortedByDescending { it.start }) {
                    next = next.filter { it.id != c.id }.map {
                        if (ripple && it.track == c.track && it.start >= c.end - 0.001f) it.copy(start = it.start - c.length) else it
                    }
                }
                commit(next)
                return
            }
        }
        removing.remove(id)
        of?.let { removals.remove(it) }
        val ripple = of?.ripple ?: false
        val c = clips.firstOrNull { it.id == id } ?: return
        if (magnetic) { magDelete(withPartners(listOf(id)), ripple); return }
        backend?.let { it.remove(id, ripple); return }
        val moving = clips.filter { ripple && it.id != id && it.track == c.track && it.start >= c.end - 0.001f }.sortedBy { it.start }
        moving.forEachIndexed { i, m -> rippleDelay[m.id] = rippleStagger(i, moving.size, step = 45) }
        val next = clips.filter { it.id != id }.map {
            if (ripple && it.track == c.track && it.start >= c.end - 0.001f) it.copy(start = it.start - c.length) else it
        }
        commit(next)
    }

    fun trimCommit(updated: Clip, rippleDelta: Float) {
        val old = clips.firstOrNull { it.id == updated.id } ?: return
        if (locked(old.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return }
        backend?.let { it.trim(old, updated, rippleDelta != 0f); return }
        val moving = clips.filter { rippleDelta != 0f && it.id != updated.id && it.track == updated.track && it.start >= old.end - 0.001f }
        moving.forEachIndexed { i, m -> rippleDelay[m.id] = rippleStagger(i, moving.size) }
        val next = clips.map {
            when {
                it.id == updated.id -> updated
                rippleDelta != 0f && it.track == updated.track && it.start >= old.end - 0.001f -> {
                    it.copy(start = (it.start + rippleDelta).coerceAtLeast(0f))
                }
                else -> it
            }
        }
        commit(next)
    }

    private val names = listOf("B-roll_strand", "C014_torg", "A009_intervju", "Drönare_hamn", "B-roll_skog", "Närbild_händer")

    /** New mock clip inserted at the playhead on V1. */
    fun addClipAtPlayhead() {
        val len = 3f + Random.nextInt(0, 4)
        val v1 = 2
        val inside = clips.firstOrNull { it.track == v1 && it.start < playhead && it.end > playhead }
        val at = inside?.let { if (playhead - it.start < it.end - playhead) it.start else it.end } ?: playhead
        val c = Clip(
            id = newId(), name = names.random(), kind = ClipKind.VIDEO, track = v1,
            start = at, length = len, srcIn = 1f, srcLen = len + 4f, scene = Random.nextInt(SCENES.size),
        )
        popFrom[c.id] = Pair(at, -3f)
        commit(placeWithRipple(clips, c))
        selected = c.id
    }

    /**
     * What an edge can snap to: the start, the playhead, the markers and the other clips' edges. [exclude]: the clip
     * being moved or trimmed and the linked partners that follow it – their edges are where its own were, so
     * snapping to them undid a short trim.
     */
    fun snapCandidates(exclude: Set<Long> = emptySet(), includePlayhead: Boolean = true): List<Float> {
        val out = ArrayList<Float>()
        out += 0f
        if (includePlayhead) out += playhead
        out += markers
        for (c in clips) if (c.id !in exclude && c.id !in removing) { out += c.start; out += c.end }
        return out
    }

    /**
     * [nearestSnap] for one time that holds on to the point it is on ([held]): caught within [threshold], let go only
     * past [STICKY_RELEASE] times it – a finger resting at the edge of the reach no longer catches and drops the point
     * over and over (a buzz of clicks, the playhead jumping back and forth).
     */
    fun stickySnap(t: Float, candidates: List<Float>, threshold: Float, held: Float?): Pair<Float, Float>? {
        if (held != null && abs(t - held) < threshold * STICKY_RELEASE && candidates.any { abs(it - held) < 1e-6f }) return Pair(held - t, held)
        return nearestSnap(listOf(t), candidates, threshold)
    }

    fun nearestSnap(times: List<Float>, candidates: List<Float>, threshold: Float): Pair<Float, Float>? {
        // Returns (offset to apply, snap point)
        var best: Pair<Float, Float>? = null
        var bestD = threshold
        for (t in times) for (c in candidates) {
            val d = abs(t - c)
            if (d < bestD) { bestD = d; best = Pair(c - t, c) }
        }
        return best
    }

    companion object {
        fun initialClips(): List<Clip> {
            var id = 1L
            fun v(name: String, track: Int, s: Float, l: Float, scene: Int, kind: ClipKind = ClipKind.VIDEO) =
                Clip(id++, name, kind, track, s, l, 2f, l + 6f, scene)
            return listOf(
                v("A003_intervju", 2, 0f, 8f, 0),
                v("B-roll_hamn", 2, 8f, 5f, 1),
                v("A003_intervju", 2, 13f, 9f, 0),
                v("C012_marknad", 2, 22f, 8f, 3),
                v("Justering", 1, 4f, 5f, 0, ClipKind.ADJUST),
                v("Namnskylt", 0, 15f, 5f, 0, ClipKind.TITLE),
                v("intervju L", 3, 0f, 8f, 0, ClipKind.AUDIO),
                v("intervju L", 3, 13f, 9f, 0, ClipKind.AUDIO),
                v("hamn_amb", 4, 8f, 5f, 1, ClipKind.AUDIO),
                v("marknad_amb", 4, 22f, 8f, 3, ClipKind.AUDIO),
                v("Musik_tema", 5, 1f, 28f, 0, ClipKind.MUSIC),
            )
        }
    }
}

/** The properties panel's tool group for a clip's picture (see [EditorState.inspectGroup]). */
const val GROUP_PICTURE = 1

/** A title being made in Add › Title. [lines] empty = nothing typed yet (the template's example shows). */
class TitleDraft {
    // a new title starts as free text without effects: no animation, plate, outline or shadow (see newTitleLook)
    var template by mutableStateOf(se.gendut.klipp.engine.TitleTemplate.FREE)
    var anim by mutableStateOf(se.gendut.klipp.engine.TitleAnim.NONE)
    var lines by mutableStateOf(listOf<String>())
    /** Simple mode's Text sheet: the style card and how long the text shows (SimpleText.kt). */
    var simpleStyle by mutableStateOf(SimpleTitleStyle.ELEGANT)
    var simpleLength by mutableStateOf(SimpleTitleLength.THREE)
}

/** The edit page's two views of the sequence: the timeline, or its transcript (same picture, playhead and selection). */
enum class EditView { TIMELINE, TRANSCRIPT }

/** The rows of steps that can replace the dock's actions for a selection. */
enum class DockRow { NONE, SPEED, FREEZE, VOLUME, LABEL, MORE, MAGNETIC, BADGES }

/** What the row for an empty selection adds. */
/** (FILTER and FORMAT: simple mode's bottom bar – the simple colour page in a sheet, and the project's format.) */
enum class AddAction { MEDIA, SOUND, TITLE, CAPTIONS, VOICE, FILTER, FORMAT }

/** A snap caught is let go this many times farther away than it catches (see EditorState.stickySnap). */
const val STICKY_RELEASE = 1.8f
