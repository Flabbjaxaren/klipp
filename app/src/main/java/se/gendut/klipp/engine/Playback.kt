package se.gendut.klipp.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import se.gendut.klipp.R
import se.gendut.klipp.Str
import se.gendut.klipp.engine.QtMeta.setSource

/** Color correction for the whole sequence (values −1..1, 0 = neutral). */
data class Look(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val temp: Float = 0f,
    val tint: Float = 0f,
    val sat: Float = 0f,
    val lut: CubeLut? = null,
    val lutMix: Float = 1f,
    val tetra: Boolean = true,
) {
    val isNeutral get() = listOf(exposure, contrast, temp, tint, sat).all { kotlin.math.abs(it) < 0.005f } && (lut == null || lutMix < 0.005f)

    companion object { val NONE = Look() }
}

/** Builds a Media3 composition from the engine's timeline: V1 for video, A1–A3 for audio. */
@OptIn(UnstableApi::class)
object CompositionBuilder {
    /**
     * A video clip is read this much before its start in the file: phones film with slightly uneven times, and a frame
     * a fraction of a millisecond before the start would be dropped by the clipping.
     */
    private const val VIDEO_LEAD_US = 1_000L

    private fun us(sec: Double) = (sec * 1_000_000).roundToLong()

    /** Extra material after an upper layer's video clip (seconds; see layerSequence). */
    private const val UPPER_TAIL = 0.2

    /**
     * The slot (timeline µs) a frame at timeline time [tUs] is shown on in playback – the timeline's frame grid at [fps],
     * FrameGrid's rule (the slot nearest it), not before [firstUs]; [first]: [tUs] is a segment's start – its first slot
     * (at or after it).
     */
    internal fun previewSlotUs(tUs: Long, firstUs: Long, fps: Double, first: Boolean = false): Long {
        val grid = FrameGrid(fps)
        return if (first) grid.timeOf(grid.slotAtOrAfter(tUs)) else maxOf(grid.timeOf(grid.slotOf(tUs)), firstUs)
    }

    /**
     * The tail an upper layer's clip really gets: [room] (up to [UPPER_TAIL], or to the layer's next clip) – but no more
     * than the file has after the clip's end ([left], timeline seconds; null = not known), in whole frames less one (a
     * file's length may run a little past its last frame). A clip that plays to the end of its file has no material
     * for a tail: its item ended at the clip's end while the layer counted on from 0.2 s later, so what followed in
     * the layer came that much early and the export lost those slots – five frames at 25 fps, a freeze in the file,
     * where a clip on V2 ended with its file.
     */
    internal fun upperTail(room: Double, left: Double?, fps: Double): Double {
        if (left == null) return room
        val frame = if (fps > 0.0) 1.0 / fps else 0.04
        val whole = Math.floor(left / frame + 1e-6) - 1.0
        return room.coerceAtMost((whole * frame).coerceAtLeast(0.0))
    }

    /** Video effects for a color correction (same for preview and export). */
    fun videoEffects(look: Look): List<androidx.media3.common.Effect> {
        if (look.isNeutral) return emptyList()
        // a single pass (see LookEffect); Media3's own effects only as a fallback if it does not work on the GPU
        if (look.tetra) return listOf(LookEffect(look))
        val out = ArrayList<androidx.media3.common.Effect>()
        val e = Math.pow(2.0, look.exposure.toDouble()).toFloat()
        val r = e * (1f + 0.18f * look.temp)
        val g = e * (1f - 0.12f * look.tint)
        val b = e * (1f - 0.18f * look.temp)
        if (kotlin.math.abs(r - 1f) > 0.002f || kotlin.math.abs(g - 1f) > 0.002f || kotlin.math.abs(b - 1f) > 0.002f) {
            out += androidx.media3.effect.RgbAdjustment.Builder().setRedScale(r).setGreenScale(g).setBlueScale(b).build()
        }
        look.lut?.let { lut ->
            if (look.lutMix > 0.005f) out += if (look.tetra) TetrahedralLutEffect(lut, look.lutMix.coerceIn(0f, 1f)) else lut.toTrilinear()
        }
        if (kotlin.math.abs(look.contrast) > 0.005f) out += androidx.media3.effect.Contrast(look.contrast.coerceIn(-1f, 1f))
        if (kotlin.math.abs(look.sat) > 0.005f) out += androidx.media3.effect.HslAdjustment.Builder().adjustSaturation((look.sat * 100f).coerceIn(-100f, 100f)).build()
        return out
    }

    /** Volume as an audio processor (mono and stereo). null = unchanged. */
    fun gainProcessor(gain: Float): androidx.media3.common.audio.AudioProcessor? {
        if (kotlin.math.abs(gain - 1f) < 0.001f) return null
        return androidx.media3.common.audio.ChannelMixingAudioProcessor().apply {
            putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(1, 1).scaleBy(gain))
            putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(2, 2).scaleBy(gain))
        }
    }

    fun dbToGain(db: Double): Float = Math.pow(10.0, db / 20.0).toFloat()

    /**
     * Whether audio track [t] is played at all: not when muted or another track is soloed ([anySolo]), nor when it is
     * silent – its volume (without automation that can raise it) or the master. The export's stand-ins follow the same
     * rule ([AudioStreams.needed]).
     */
    fun trackPlays(t: TrackSnap, anySolo: Boolean, master: Float): Boolean {
        if (t.muted || (anySolo && !t.solo)) return false
        // a silent track (without automation that can raise it) need not be played
        if (!t.hasAutomation && dbToGain(t.volumeDb) * master < 0.0005f) return false
        return master >= 0.0005f
    }

    /**
     * Mono sound out as stereo (the one channel at full level on both sides, as in the engine's mixer); stereo passes,
     * more channels are folded down ([Downmix]). Last on every audio item: Media3's mix takes the format of the input it meets first, so a
     * mono clip first would otherwise make the whole mix – preview and export – mono.
     */
    /**
     * A stream of more than two channels (a film's 5.1, played whole) folded down to stereo ([Downmix]); mono and stereo
     * pass. First on an audio item: the clip's and the track's effects and Media3's mix take mono and stereo only – six
     * channels made the player fail ("Unhandled input format"), and the whole preview on this path went silent.
     */
    fun stereoDownmix(layout: ChannelLayout? = null): androidx.media3.common.audio.AudioProcessor = androidx.media3.common.audio.ChannelMixingAudioProcessor().apply {
        putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(1, 1))
        putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(2, 2))
        // (the piece's stream by where its channels play – F15; other counts by the usual order)
        for (n in 3..AudioChannels.MAX_INPUT) putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix(n, 2,
            Downmix.matrix(layout?.takeIf { it.count == n } ?: ChannelLayouts.assumed(n))))
    }

    fun stereoUpmix(): androidx.media3.common.audio.AudioProcessor = androidx.media3.common.audio.ChannelMixingAudioProcessor().apply {
        putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(1, 2))
        putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix.createForConstantGain(2, 2))
        // more channels (a whole 5.1 stream): folded down to stereo – Media3's mix takes mono and stereo only, and six
        // channels made the whole preview on this path fail and go silent
        for (n in 3..AudioChannels.MAX_INPUT) putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix(n, 2, Downmix.matrix(n)))
    }

    fun constantSpeed(speed: Float) = object : androidx.media3.common.audio.SpeedProvider {
        override fun getSpeed(timeUs: Long): Float = speed
        override fun getNextSpeedChangeTimeUs(timeUs: Long): Long = C.TIME_UNSET
    }

    /**
     * Audio sequence of pieces (one track, or the track's cross-dissolve pieces). Per piece: the clip's own stream and
     * channels of its file (AudioChannels – a camera's separate microphone tracks are separate clips), the clip's level
     * and ramps, the clip's audio effects (the engine's DSP), the track's volume with automation × master, and the level
     * meter.
     */
    private fun audioSequence(
        pieces: List<AudioPiece>, total: Double, uriOf: (Long) -> Uri?, mediaDur: (Long) -> Double?,
        track: TrackSnap, master: Float, meter: Int, fx: FxRegistry?, liveLevel: ((Long) -> Float)?, strict: Boolean = false,
    ): EditedMediaItemSequence? {
        val b = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
        var t = 0.0
        var any = false
        val trackGain = dbToGain(track.volumeDb) * master
        for (p in pieces.sortedBy { it.start }) {
            val pick = playedPick(p, uriOf, strict) ?: continue
            val uri = pick.uri
            // every piece ends at its length (Media3 keeps the block that runs past a clip's end whole: up to 100 ms of a
            // WAV – a stand-in, a reversed or rendered file, an imported recording – and a codec frame of others)
            val select = listOf(LengthCap(us(p.dur))) + if (pick.picks.isEmpty()) emptyList() else listOf(AudioChannels.processor(pick.picks, pick.layout))
            if (p.start > t + 0.001) b.addGap(us(p.start - t))
            val speed = itemSpeed(p.speed)
            val chain = fx?.create(p.clip, p.afx) ?: 0L
            // the track's own effects (inserts) after the clip's: a chain per piece, so its state starts over at each
            // piece (an echo's tail stops at the clip's end, and a gap carries none on). A clip is one piece on the base
            // sequence, fades and all (AudioPlanner); in a dissolve its handle under the dissolve is a piece of its own
            // on the other sequence, so both clips' effects start over at the cut. A piece whose file holds the track's
            // rendered effects plays only the track's effects after them
            val trackChain = fx?.create(FxRegistry.trackKey(track.id), p.trackAfx ?: track.afx) ?: 0L
            val procs: List<androidx.media3.common.audio.AudioProcessor> = if (chain != 0L || trackChain != 0L) {
                // effects between the clip's level (before) and the track's volume (after), as in the engine's mixer
                listOfNotNull(
                    GainRampProcessor(p, 1f, live = liveLevel),
                    chain.takeIf { it != 0L }?.let { FxProcessor(it) },
                    trackChain.takeIf { it != 0L }?.let { FxProcessor(it) },
                    GainRampProcessor(p, trackGain, clip = false, track = track.takeIf { it.hasAutomation }, master = master, meter = meter),
                )
            } else {
                // (always the ramp, also for a fixed level: a fixed gain can't follow the clip's level while it is dragged)
                listOf(GainRampProcessor(p, trackGain, track = track.takeIf { it.hasAutomation }, master = master, meter = meter, live = liveLevel))
            }
            b.addItem(
                EditedMediaItem.Builder(clipped(uri, p.srcIn, p.dur, p.speed))
                    .setDurationUs(mediaUs(mediaDur(p.item), p.srcIn, p.dur, p.speed))
                    .setRemoveVideo(true)
                    // (more than two channels folded down first: the effects and Media3's mix take mono and stereo only)
                    .setEffects(androidx.media3.transformer.Effects(select + stereoDownmix(pick.layout) + procs + stereoUpmix(), emptyList()))
                    .apply { if (speed != null) setSpeed(speed) }
                    .build()
            )
            t = p.end
            any = true
        }
        if (!any) return null
        if (total > t + 0.001) b.addGap(us(total - t))
        return b.build()
    }

    /** The continuous core's mixed sound ([frames] at [rate], the timeline's length) as the composition's one audio sequence. */
    private fun mixedSequence(uri: Uri, frames: Long, rate: Int): EditedMediaItemSequence =
        EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO)).addItem(
            EditedMediaItem.Builder(MediaItem.fromUri(uri)).setDurationUs(frames * 1_000_000L / rate).setRemoveVideo(true).build()
        ).build()

    /**
     * What a piece plays – the file and the channel picks – or null (nothing yet, or at all): the one resolver of the old
     * path's pieces and the continuous mix's voices (F68, frozen into its plan). The clip's stream and channels may be
     * another file (a stream's stand-in, or the first stream's when its timing is off) and/or a channel picker.
     * [strict] (the export) throws where a sound would be played unchecked or left out quietly (F90/F91).
     */
    internal fun playedPick(p: AudioPiece, uriOf: (Long) -> Uri?, strict: Boolean): AudioChannels.Pick? {
        val file = uriOf(p.item) ?: return null
        val layout = uriOf(p.layoutItem) ?: file
        // [strict] (the export): a file's own first stream with no verdict (the export waited for every one – one
        // forgotten since, by a change under its address) isn't played as if it were in time
        // (an original media file only – a rendered, reversed or stand-in file is Klipp's own, placed by the times. The
        // export waited for every verdict – AudioStreams.await – and none is forgotten while it runs: no verdict, a
        // FAILED or an UNCERTAIN one here means the sound would be played unchecked, so it stops)
        if (strict && p.stream == 0 && file == layout && p.item >= 0 && p.layoutItem >= 0 && ProRes.audioSlots(layout) == null) {
            when (AudioStreams.timing(layout)) {
                null, AudioStreams.Timing.FAILED -> throw AudioStreams.MissingStreamsException(listOf(Triple(AudioStreams.nameOf(layout), -1, Str.t(R.string.audio_timing_unreadable))))
                AudioStreams.Timing.UNCERTAIN -> throw AudioStreams.TimingUncertainException(listOf(AudioStreams.nameOf(layout) to AudioStreams.whyOf(layout)))
                else -> {}
            }
        }
        return AudioChannels.played(file, layout, p.stream, p.channels) ?: run {
            // [strict] (the export): a clip whose prepared sound is gone since the export waited for it (the system
            // cleared the cache between attempts) fails the export – it must not be left out quietly
            val prepared = (p.stream > 0 && ProRes.audioSlots(layout) == null) || AudioChannels.resolve(file, layout, p.stream, p.channels) != null
            if (strict && prepared) throw AudioStreams.MissingStreamsException(listOf(Triple(AudioStreams.nameOf(layout), p.stream, Str.t(R.string.audio_standin_gone))))
            null
        }
    }

    /**
     * The clip's speed as Media3 plays it on an item: always the one chosen, null only when it is 1 as a float. Within
     * 0.1 % of 1 it was left out while the item was still cut at the clip's speed: ten minutes at 100.05 % showed the wrong
     * source frame, up to 0.3 s off, lasted 0.3 s too long, and Media3 starts every later item after it.
     */
    internal fun itemSpeed(speed: Double): androidx.media3.common.audio.SpeedProvider? =
        speed.toFloat().let { if (it == 1f) null else constantSpeed(it) }

    /**
     * The clip's part of the file. Media3 requires start ≥ 0 and end after start (otherwise IllegalArgumentException
     * without text): camera files (e.g. Samsung's APV) can have a negative start time in the file, so that the clip's
     * start in the source ends up slightly below zero – it is read from the file's start.
     */
    /**
     * The media length passed to Media3 – at least the clip's end in the source. Media3 requires end ≤ length (otherwise
     * IllegalArgumentException without text); the engine's probed length can be a fraction shorter than the clip's end
     * (video and audio tracks of different lengths in the file, rounding to frames).
     */
    private fun mediaUs(mediaDur: Double?, srcIn: Double, dur: Double, speed: Double, leadUs: Long = 0L): Long {
        val lead = leadUs.coerceAtMost(us(srcIn)).coerceAtLeast(0L)
        val start = (us(srcIn) - lead).coerceAtLeast(0L)
        val end = (us(srcIn + dur * kotlin.math.abs(speed)) - lead).coerceAtLeast(start + 1)
        return maxOf(mediaDur?.let { us(it) } ?: 0L, end, 1L)
    }

    private fun clipped(uri: Uri, srcIn: Double, dur: Double, speed: Double, leadUs: Long = 0L, keyFrameStart: Boolean = false): MediaItem {
        val lead = leadUs.coerceAtMost(us(srcIn)).coerceAtLeast(0L)
        val start = (us(srcIn) - lead).coerceAtLeast(0L)
        val end = (us(srcIn + dur * kotlin.math.abs(speed)) - lead).coerceAtLeast(start + 1)
        return MediaItem.Builder()
            .setUri(uri)
            // (see LiveCuts: no initial discontinuity – the one video renderer reads on into the item)
            .setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionUs(start).setEndPositionUs(end).setStartsAtKeyFrame(keyFrameStart).build())
            .build()
    }

    /**
     * The preview's frame size: the timeline's, downscaled so the short side is at most [short] (even dimensions, same
     * shape). Smaller timelines are kept.
     */
    fun previewSize(w: Int, h: Int, short: Int): Pair<Int, Int> {
        val s = minOf(w, h)
        if (short <= 0 || s <= short) return w to h
        val k = short.toDouble() / s
        fun even(v: Double) = (Math.round(v / 2.0) * 2).toInt().coerceAtLeast(2)
        return even(w * k) to even(h * k)
    }

    /** The film's reference size for a clip of [uri]: the source file's short side (see SourceSizes); 0 = not known (scale 1). */
    fun filmRefOf(uri: Uri?): Int = if (testUnscaledFilm) 0 else SourceSizes.short(uri) ?: 0

    /** Test builds (measuring N1's cost): the film unscaled, as before N1 – same chain otherwise. */
    @Volatile var testUnscaledFilm = false

    /**
     * Playback's downscale before the effects: the preview's short side, if the played image's short side [srcShort] is
     * clearly larger (otherwise null – no extra pass for material that is already small enough).
     */
    fun previewShortSide(srcShort: Int?, planW: Int, planH: Int): Int? {
        if (srcShort == null || srcShort <= 0 || planW <= 0 || planH <= 0) return null
        val target = minOf(planW, planH)
        return if (srcShort > target * 1.1) target else null
    }

    /**
     * The export's fill (KlippFrameFill) draws every picture twice at its input's size: 2 × 3840×2160 for a 4K clip that is
     * then fitted into 1080p. Fitted first, it is one pass more but all three at the frame's size [w]×[h]. The fit
     * doesn't depend on the time and the fill only copies. Rounding can differ between GPU passes. True where that is
     * fewer pixels: the source's area (at least its short side [srcShort] squared, 0 = not known) over 1.5 frames.
     * Not before a matrix ([next], the clip's own motion): Media3 joins it with the fit into one sampling of the full
     * size source, and a zoomed clip would lose detail.
     */
    internal fun fitBeforeFill(srcShort: Int, w: Int, h: Int, next: androidx.media3.common.Effect?): Boolean =
        srcShort > 0 && w > 0 && h > 0 && next !is androidx.media3.effect.GlMatrixTransformation &&
            2L * srcShort * srcShort > 3L * w * h

    /** An image layer → a video sequence (gaps where the layer is empty; in the compositor they become transparent). */
    private fun layerSequence(
        layer: Layer, plan: LayerPlan, uriOf: (Long) -> Uri?, mediaDur: (Long) -> Double?, multi: Boolean, time: TimeBase,
        grades: Map<Long, ClipGrade> = emptyMap(), liveGrades: Boolean = false,
        /** The node cache (playback): the original file and its length, to find the clip's cache file. */
        nodeCache: Boolean = false, originalUriOf: (Long) -> Uri? = uriOf, originalLength: (Long) -> Double? = mediaDur,
        /** The frame size in playback (the preview resolution, see [previewSize]); 0 = the timeline's. */
        outW: Int = 0, outH: Int = 0,
        /**
         * The size the effects compute at (playback: the preview's, see [previewSize]); 0 = [outW]×[outH]. Smaller than
         * the frames when pre-rendered parts are full size: a live clip is computed at this size and scaled up last.
         */
        workW: Int = 0, workH: Int = 0,
        /** The project frame rate (freeze frames are shown as images at that rate). */
        fps: Double = 25.0,
        /**
         * The export and pre-rendering: a transition's piece gets a frame for every slot of [fps] before the transition
         * is drawn (KlippFrameFill) – it moves at the timeline's rate, also over a slower source (120 fps at 25 % in a
         * 60 fps timeline: the whip moved at 30 frames a second).
         */
        fillSlots: Boolean = false,
        /** Where segments begin before a part is cut out (timeline µs): a segment starting elsewhere was cut. */
        realStarts: Set<Long>? = null,
        /** Live playback with one video renderer across the items (see [LiveCuts]). */
        oneRenderer: Boolean = false,
        /** The HLG export: the grades' OpenDRT renders Rec.2100 HLG (see [ClipGrade.hlgReady]). */
        hlg: Boolean = false,
        wideGrade: Boolean = false,
        wideFilm: Boolean = false,
        /**
         * The export and the pre-render: a freeze frame only from its picture taken from the original at full size
         * (FrameHolds.fullFile, made by their await) – never the quick one from the proxy that stands in for it in playback.
         */
        fullStills: Boolean = false,
        /** The composition's HDR mode: an HDR clip's freeze frame is the picture made with its tone mapping (FrameHolds.toneFor). */
        hdrMode: Int = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
        /** An export that keeps HDR: its empty stretches black in HDR ([HdrKeep]). */
        hdrKeep: HdrKeep? = null,
        /** The HLG export: what the build made of the HDR clips, for the receipt ([HlgBuildNotes]). */
        hlgNotes: HlgBuildNotes? = null,
        /** Test builds' prototype (TimeMap, off by default: null): the build's run – each item gets its mapping. */
        timeMap: TimeMap.Run? = null,
        /** The user's export (not a pre-render): large clips may be fitted before the fill, see [fitBeforeFill]. */
        fitFirst: Boolean = false,
    ): EditedMediaItemSequence? = LayerBuild(
        layer, plan, uriOf, mediaDur, multi, time, grades, liveGrades, nodeCache, originalUriOf, originalLength,
        outW, outH, workW, workH, fps, fillSlots, realStarts, oneRenderer, hlg, wideGrade, wideFilm,
        fullStills, hdrMode, hdrKeep, hlgNotes, timeMap, fitFirst,
    ).build()

    /** How one segment of a video layer goes into the sequence: its picture (a file or a held frame) and its route. */
    private class SegInput(
        val uri: Uri, val picture: File?, val hdrIn: Boolean, val wide: Boolean, val route: HlgRoute?,
        val hlgHold: Boolean, val still: File?, val holdVideo: File?, val src: SegSrc.Media,
        val speed: androidx.media3.common.audio.SpeedProvider?,
    )

    /** The file a segment's item reads: the clip's own, or its node cache's. */
    private class ItemFile(val uri: Uri, val srcIn: Double, val len: Double?, val cachedPoint: Int, val decodeFix: androidx.media3.common.Effect?)

    /** How a segment's colours meet the HLG export (all neutral outside it). */
    private class SegColor(val hlgGraded: Boolean, val filmPrint: Boolean, val expandPrint: Boolean, val power: Float?)

    private class SegItem(val edited: EditedMediaItem, val tailSec: Double)

    /** One video layer's sequence as it is built, segment by segment (see [layerSequence] for the parameters). */
    private class LayerBuild(
        private val layer: Layer, private val plan: LayerPlan, private val uriOf: (Long) -> Uri?, private val mediaDur: (Long) -> Double?,
        private val multi: Boolean, private val time: TimeBase, private val grades: Map<Long, ClipGrade>, private val liveGrades: Boolean,
        private val nodeCache: Boolean, private val originalUriOf: (Long) -> Uri?, private val originalLength: (Long) -> Double?,
        outW: Int, outH: Int, private val workW: Int, private val workH: Int, private val fps: Double,
        fillSlots: Boolean, private val realStarts: Set<Long>?, private val oneRenderer: Boolean, private val hlg: Boolean,
        private val wideGrade: Boolean, private val wideFilm: Boolean, private val fullStills: Boolean, private val hdrMode: Int,
        private val hdrKeep: HdrKeep?, private val hlgNotes: HlgBuildNotes?, private val timeMap: TimeMap.Run?, private val fitFirst: Boolean,
    ) {
        val previewDownscale = outW > 0 && outH > 0
        val fw = if (previewDownscale) outW else plan.width
        val fh = if (previewDownscale) outH else plan.height
        val b = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        var t = plan.origin
        var any = false
        // all frames get the sequence size (the compositor, the overlays and the motion compute in it)
        // (the motion computes in timeline pixels but yields a matrix in NDC – independent of the frame size)
        val fit = androidx.media3.effect.Presentation.createForWidthAndHeight(fw, fh, androidx.media3.effect.Presentation.LAYOUT_SCALE_TO_FIT)
        // an upper layer is transparent where it has no segment (LayerCompositor), but Media3 fills a clip's last
        // frames with black if the decoder dropped them at the cut (B-frames: the last 2 frames of a transition showed
        // as black) – an upper layer's video clip therefore gets a bit more material after its end, hidden by the compositor
        val upper = multi && layer !== plan.layers.lastOrNull()
        /**
         * The export and pre-rendering: every item of every layer (clips, freeze frames, empty stretches) gives one frame per
         * slot of the timeline, the rule's (SourceSampler, held frames repeated) – the file has a frame on every slot
         * (constant frame rate) and the whole composition is computed on each: the fill comes first in each clip's chain, so
         * the clip's effects, the compositor's motion and opacity, the transitions and the titles all run per slot.
         * Effects that read a frame's source time (stabilization, motion blur, tracked windows, masks – keyed to the
         * picture) get the held frame's own (FillPlanner.sourceOf): during a hold they hold with the picture. Before, with
         * layers the compositor paired each layer's frames by the closest time (a 60 fps bottom layer under a second layer on
         * 25p: all slots one or two source frames off the single-layer export), and a single layer gave a frame per source
         * frame only (variable frame rate, animation only where the source had a frame).
         */
        val cfr = fillSlots && fps > 0.0
        // (the prototype, TimeMap: each item's start in Klipp, composition µs – the item gets its mapping)
        fun mapItem(startSec: Double): TimeMap.Item? = timeMap?.item(Math.round((startSec - plan.origin) * 1e6))
        fun gapFill(from: Double, to: Double): androidx.media3.common.Effect? = if (!cfr) null else
            androidx.media3.effect.KlippFrameFill(FillPlanner(fps, Math.round(plan.origin * 1e6), Math.round(to * 1e6),
                listOf(Long.MIN_VALUE..Long.MAX_VALUE), Math.round(from * 1e6), timeMap = mapItem(from)))
        // (left: what the item's file has after the clip's end, timeline seconds – see upperTail)
        fun tail(i: Int, left: Double?): Double {
            if (!upper) return 0.0
            val next = layer.segs.getOrNull(i + 1)?.start ?: plan.total
            return upperTail((next - layer.segs[i].end).coerceIn(0.0, UPPER_TAIL), left, fps)
        }
        val layerSegs = layer.segs
        // (TauTrace: which layer the items belong to; the loop's own `layer` is a clip's layer effect)
        val traceLayer = if (TauTrace.on) plan.layers.indexOfFirst { it === layer } else -1

        fun build(): EditedMediaItemSequence? {
            for ((index, seg) in layer.segs.withIndex()) add(index, seg)
            if (!any) return null
            if (plan.total > t + LiveCuts.VIDEO_GAP_EPSILON_S) {
                if (!(multi || cfr)) timeMap?.broken("playback: an empty stretch at the end (Media3's gap)")
                videoGap(b, plan.total - t, multi || cfr, fps, fit, gapFill(t, plan.total), hdrKeep, t) { a, z -> gapFill(a, z) }
            }
            return b.build()
        }

        private fun add(index: Int, seg: Seg) {
            val input = segInput(seg) ?: return
            val item = segItem(index, seg, input)
            if (seg.start > t + LiveCuts.VIDEO_GAP_EPSILON_S) addGap(index, seg)
            b.addItem(item.edited)
            // (test builds: each item as Media3 gets it – see TauTrace)
            if (TauTrace.on) trace(index, seg, input, item)
            t = seg.end + (if (input.still == null) item.tailSec else 0.0)
            any = true
        }

        private fun segItem(index: Int, seg: Seg, input: SegInput): SegItem {
            val src = input.src
            val c = seg.clip
            // without the compositor: motion and opacity directly on the clip (opacity = against black)
            // every frame is always fitted to the sequence format (different aspect ratio = black bars, never
            // stretched): the player surface has the sequence's shape and would otherwise stretch a frame of another format
            val onBlack = multi && flattens(seg) { id -> grades[id]?.layer?.blend ?: BlendMode.NORMAL }
            val single = singleEffects(seg, onBlack)
            // speed: Media3 requires the speed effect to come first
            // the clip's grade (nodes) before the timeline's look
            // tracked windows: the shader gets the frame's source time (sequence time → the clip's file)
            // node cache: the image up to and including the cache point from the pre-rendered file (full quality), the rest live
            val file = itemFile(seg, input.uri, src, input.still)
            // the upper layer's tail, as far as the item's file goes on after the clip
            val rate = kotlin.math.abs(src.speed).coerceAtLeast(1e-3)
            val tailSec = tail(index, file.len?.let { len -> ((len - (file.srcIn + seg.dur * rate)) / rate).coerceAtLeast(0.0) })
            // the export's fill (see cfr): a frame for every slot, first in the chain
            val planner = if (!cfr) null else FillPlanner(fps, Math.round(plan.origin * 1e6), Math.round(seg.end * 1e6),
                listOf(Long.MIN_VALUE..Long.MAX_VALUE), Math.round(seg.start * 1e6), nominalUs(file.uri, src.speed),
                Math.round((seg.end + tailSec) * 1e6), pinFirst = realStarts == null || Math.round(seg.start * 1e6) in realStarts,
                timeMap = mapItem(seg.start))
            val effects = itemEffects(seg, input, file, planner, single, onBlack, c)
            return SegItem(editedItem(input, file, seg.dur, tailSec, effects), tailSec)
        }

        /** Null: the segment has no file, or its freeze frame isn't made yet. */
        private fun segInput(seg: Seg): SegInput? {
            val uri = uriOf(seg.src.item) ?: return null
            // freeze frame: the frame as an image (from the original, see FrameHolds); not ready yet = a gap until it is
            val holdSrc = seg.src as? SegSrc.Still
            // a picture in the project (Stills): the image itself, as a freeze frame is shown, whatever part of it plays
            val picture = (originalUriOf(seg.src.item) ?: uri).takeIf { Stills.isStillFile(it) }?.path?.let(::File)
            // the HLG export: how the clip goes in (HlgRoute – the export dialog's note decides by the same rule). Its freeze
            // frames and transition handles go the same way as the clip itself: where its HDR range is kept (ungraded, or
            // graded on SDR values made from the signal and back – see hlgGraded) the picture is its HLG signal
            // (FrameHolds.HLG; a key decides on it as on the clip's, see keyFx); where the clip is tone mapped to SDR before
            // its grade, the picture is tone mapped as the composition does it (its own key, FrameHolds.colourOf) – never
            // one picture taken for the other
            val hdrIn = hlg && Perf.cachedHdr(originalUriOf(seg.src.item) ?: uri) == true
            // A MediaCodec retry already supplies SDR. Keep its effects and holds on the SDR path.
            val wide = hdrIn && hdrMode == androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            val route = if (hlg) HlgRoute.of(seg.clip?.let { grades[it.id] },
                wideGrade = wide && wideGrade, wideFilm = wide && wideFilm) else null
            val hlgHold = hdrIn && hdrMode == androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL && holdSrc != null && route?.keepsHdr == true
            val holdMode = if (hlgHold) FrameHolds.HLG else hdrMode
            val still = picture ?: holdSrc?.let { heldFile(it, uri, holdMode) }
            if (holdSrc != null && still == null) return null
            // (the receipt: the HDR clips' freeze frames this build uses – one Android's grabber made is said, HlgBuildNotes)
            if (hdrIn && holdSrc != null && still != null && picture == null) hlgNotes?.holdPictures?.add(still)
            if (hdrIn) noteRoute(seg, route)
            val holdVideo = holdVideoFor(seg, uri, still)
            val src = seg.src as? SegSrc.Media ?: SegSrc.Media(seg.src.item, (seg.src as SegSrc.Still).sec, 1.0)
            // speed on the item (Media3's supported path). The old speed effect was driven by the audio –
            // on a video item without audio it caused stutter, lag and crashes when the speed changed
            val speed = if (still == null) itemSpeed(src.speed) else null
            return SegInput(uri, picture, hdrIn, wide, route, hlgHold, still, holdVideo, src, speed)
        }

        /** The freeze frame's picture; null while it is being made. */
        private fun heldFile(st: SegSrc.Still, uri: Uri, holdMode: Int): File? = (originalUriOf(st.item) ?: uri).let { u ->
            if (fullStills) FrameHolds.fullFile(u, st.sec, holdMode, st.pick) else FrameHolds.file(u, st.sec, holdMode, st.pick)
        }

        /** The receipt's notes on an HDR clip's route. */
        private fun noteRoute(seg: Seg, route: HlgRoute?) {
            if (route == HlgRoute.OWN) hlgNotes?.hdrBeforeDrt = true
            if (route == HlgRoute.TONE_MAPPED) seg.clip?.let { hlgNotes?.toneMapped?.add(it.id) }
        }

        // live playback with one renderer: the freeze frame as video, read on into by the same renderer – its picture's
        // values over a carrier (see HoldVideos); made in the background – the image until it is there. Not next to HDR.
        private fun holdVideoFor(seg: Seg, uri: Uri, still: File?): File? =
            if (still == null || !oneRenderer || multi || cfr || Perf.cachedHdr(originalUriOf(seg.src.item) ?: uri) == true) null
            else HoldVideos.file(still, seg.dur).also { if (it == null) HoldVideos.ensure(still, seg.dur) }

        /** Without the compositor: motion and opacity on the clip itself. */
        private fun singleEffects(seg: Seg, onBlack: Boolean): List<androidx.media3.common.Effect> {
            val c = seg.clip
            return if (!multi || onBlack) listOfNotNull(
                fit,
                if (c != null && c.hasMotion(plan.width, plan.height)) MotionMatrix(c, plan.width, plan.height, time) else null,
                when {
                    c == null -> null
                    c.kf.containsKey(KfKeys.OPACITY) -> KeyframedOpacity(c, time)
                    c.hasOpacity -> (c.opacity / 100.0).toFloat().coerceIn(0f, 1f).let { a -> androidx.media3.effect.RgbAdjustment.Builder().setRedScale(a).setGreenScale(a).setBlueScale(a).build() }
                    else -> null
                },
                if (onBlack) FlattenBlack() else null,
            ) else emptyList()
        }

        private fun itemFile(seg: Seg, uri: Uri, src: SegSrc.Media, still: File?): ItemFile {
            val c = seg.clip
            var itemUri = uri
            var itemIn = src.srcIn
            var itemLen = mediaDur(src.item)
            var cachedPoint = -1
            // the cache file: the phone's decoding brought back to the same colors as live (see DecodeCalibration)
            var decodeFix: androidx.media3.common.Effect? = null
            // (not with green screen: the key is computed on the source image, the cache file already has the grade)
            if (still == null && nodeCache && c != null && grades[c.id]?.layer?.key == null) grades[c.id]?.let { g ->
                val orig = originalUriOf(src.item) ?: return@let
                val req = NodeCache.request(c, orig, originalLength(src.item), g) ?: return@let
                val e = NodeCache.lookup(req, src.srcIn, src.srcIn + seg.dur * kotlin.math.abs(src.speed)) ?: return@let
                itemUri = Uri.fromFile(e.file)
                itemIn = src.srcIn - e.start
                itemLen = MediaProbe.cached(itemUri)?.duration ?: (e.end - e.start)
                cachedPoint = req.point
                decodeFix = NodeCache.correction(e)?.let { DecodeCalibration.CorrectionEffect(it) }
            }
            return ItemFile(itemUri, itemIn, itemLen, cachedPoint, decodeFix)
        }

        private fun sourceClockFor(c: ClipSnap?, planner: FillPlanner?): ((Long) -> Double?)? {
            // (a local: the returned clock outlives the build and must not hold on to it)
            val time = this.time
            return c?.let { cl ->
                val g = grades[cl.id] ?: return@let null
                if (g.needsClock || liveGrades) { pts: Long -> time.seconds(planner?.sourceOf(pts) ?: pts)?.let { t -> Reversals.originalTime(cl.item, cl.sourceAt(t)) } } else null
            }
        }

        private fun slotClockFor(c: ClipSnap?, seg: Seg, planner: FillPlanner?, clock: ((Long) -> Double?)?): ((Long) -> Double?)? {
            // (locals, as in sourceClockFor)
            val time = this.time
            val fps = this.fps
            return if (clock == null) null else c?.let { cl ->
                if (planner != null) { pts: Long -> time.seconds(pts)?.let { t -> Reversals.originalTime(cl.item, cl.sourceAt(t)) } }
                else if (fps > 0.0) {
                    // (the slot from the frame's timeline time, as the time base reads its timestamp; not before the
                    // segment's first slot – its first frame is shown from there)
                    val firstUs = previewSlotUs(Math.round(seg.start * 1e6), Long.MIN_VALUE, fps, first = true);
                    { pts: Long ->
                        time.seconds(pts)?.let { t -> previewSlotUs(Math.round(t * 1e6), firstUs, fps) / 1e6 }
                            ?.let { t -> Reversals.originalTime(cl.item, cl.sourceAt(t)) }
                    }
                } else null
            }
        }

        private fun segColor(seg: Seg, input: SegInput, cachedPoint: Int): SegColor {
            val c = seg.clip
            val hdrIn = input.hdrIn
            val picture = input.picture
            val route = input.route
            val wide = input.wide
            // the HLG export's graded clip whose grade doesn't render HLG itself (no OpenDRT last): an HDR input – the clip's
            // HLG signal (KlippHlgPass) or its freeze frame's – goes to SDR values with BT.2408's exact inverse before the
            // grade and back after it (SdrHlg.Effect), so a neutral grade is the clip itself. (Before, it was tone mapped
            // to SDR and widened back with BT.2408, which don't undo each other: +5 % saturation made it far darker.)
            // SDR video uses BT.2446 after grading. Decoder-mapped HDR uses reference white.
            // Only where the chain keeps what is above SDR white (HlgRoute.EXACT: floating point, no film, SDR-only LUT/HSL or
            // OpenDRT before the end); otherwise (TONE_MAPPED) the clip has no marker – the GPU tone maps it to SDR as the
            // preview does – and gets BT.2408 after its grade
            val hlgGraded = hlg && c != null && cachedPoint < 0 && route == HlgRoute.EXACT
            // A finished film print has the same reference white on either input.
            // Expanding it again as camera footage would change both colour and light.
            val print = if (hlg && c != null) grades[c.id]?.chain
                ?.firstOrNull { !it.isNeutral && it.film?.effectsOnly == false }?.film else null
            val filmPrint = print != null
            // A real HDR signal already carries the necessary headroom. For SDR
            // video and GPU tone-mapped clips, expand once at the first print.
            // Camera Log is identified by the film input, not by the container's SDR tags.
            val expandPrint = print != null && (!hdrIn || print.input == OpenDrt.Input.REC709.key) && picture == null &&
                cachedPoint < 0 && !hlgGraded && (!hdrIn || wide) && androidx.media3.effect.KlippPrecision.highPrecision
            val power = if (hlg && !hdrIn && picture == null) hlgNotes?.shotPowers?.get(c?.id) else null
            return SegColor(hlgGraded, filmPrint, expandPrint, power)
        }

        private fun sdrOutput(input: SegInput, color: SegColor): androidx.media3.common.Effect =
            if (color.expandPrint) SdrHlg.Effect(toSdr = false)
            else if (input.picture == null && !input.hdrIn && !color.filmPrint) color.power?.let { SdrHlg.MatchedVideo(it) } ?: SdrHlg.Video
            else GradeNodeEffect(GradeNode(Int.MIN_VALUE + 1, sdrToHlg = true).params())

        /** Into the grade: the film's SDR input, or the HLG signal brought to SDR values. */
        private fun inputEffects(input: SegInput, color: SegColor, cachedPoint: Int): List<androidx.media3.common.Effect> =
            if (color.filmPrint && color.power != null && cachedPoint < 0) listOf(SdrHlg.FilmInput(color.power))
            else if (!color.hlgGraded) emptyList() else if (input.hlgHold) listOf(SdrHlg.Effect(toSdr = true))
            else listOf(androidx.media3.effect.KlippHlgPass(null, SdrHlg.Effect(toSdr = true)))

        private fun nodeEffects(
            seg: Seg, input: SegInput, color: SegColor, cachedPoint: Int, clock: ((Long) -> Double?)?, filmRef: Int,
        ): List<androidx.media3.common.Effect> {
            val hlgGraded = color.hlgGraded
            val expandPrint = color.expandPrint
            val wide = input.wide
            return seg.clip?.let { cl ->
                val g = grades[cl.id] ?: return@let null
                if (cachedPoint >= 0) g.effectsAfter(cachedPoint, if (liveGrades) cl.id else null, clock, main = liveGrades, filmRef = filmRef)
                // (HLG from the grade only where it ends in OpenDRT – a clip that goes on after it, e.g. a film, is SDR and converted below)
                else g.effects(if (liveGrades) cl.id else null, main = liveGrades, clock = clock, filmRef = filmRef, hlg = hlg && g.hlgReady, wideGrade = wide && hlgGraded && (wideGrade || wideFilm),
                    expandPrint = expandPrint,
                    filmSource = if (wide && wideFilm && hlgGraded) Perf.cachedHdrKind(originalUriOf(seg.src.item) ?: input.uri) else null)
            }.orEmpty()
        }

        private fun outputEffects(seg: Seg, input: SegInput, color: SegColor, cachedPoint: Int): List<androidx.media3.common.Effect> {
            val c = seg.clip
            val hlgGraded = color.hlgGraded
            val hlgHold = input.hlgHold
            val route = input.route
            // Choose the output transform after grading unless OpenDRT already supplies HLG.
            // – an ungraded one only if its input is SDR: HDR input goes into the HLG file as it is, not tone mapped
            // to SDR and widened back (KlippHlgPass; the export tone maps on the GPU so the input stays HDR)
            return listOfNotNull(if (hlg && c != null && hlgGraded) {
                if (hlgHold) SdrHlg.Effect(toSdr = false)
                else androidx.media3.effect.KlippHlgPass(sdrOutput(input, color), SdrHlg.Effect(toSdr = false))
            } else if (hlg && c != null && !hlgHold && grades[c.id]?.hlgReady != true) sdrOutput(input, color).let { toHlg ->
                if (cachedPoint < 0 && route == HlgRoute.SIGNAL) androidx.media3.effect.KlippHlgPass(toHlg) else toHlg
            } else null)
        }

        private fun scaleDownFor(input: SegInput, file: ItemFile): androidx.media3.common.Effect? {
            val src = input.src
            val still = input.still
            val holdVideo = input.holdVideo
            val itemUri = file.uri
            val cachedPoint = file.cachedPoint
            // playback: 4K material is downscaled to the preview size before the nodes and the film (same
            // image on screen, a fraction of the work). The size of the file being played: the original (the node cache
            // has its size) or the proxy (its short side)
            return if (!previewDownscale && workW <= 0) null else {
                val orig = originalUriOf(src.item)
                val short = when {
                    holdVideo != null && still != null -> HoldVideos.shortFor(still)
                    still != null -> FrameHolds.shortSide(still)
                    cachedPoint >= 0 || itemUri == orig -> SourceSizes.short(orig)
                    else -> orig?.let { Proxies.proxyShort(it) }
                }
                previewShortSide(short, if (workW > 0) workW else fw, if (workH > 0) workH else fh)?.let { androidx.media3.effect.Presentation.createForShortSide(it) }
            }
        }

        /** The clip's place in the frame and its transition. */
        private fun placedEffects(seg: Seg, single: List<androidx.media3.common.Effect>, onBlack: Boolean): List<androidx.media3.common.Effect> {
            // the timeline's look sits on the whole composition (once, after the clips) – not on every clip,
            // so it is not rebuilt at every clip boundary (it flickered, especially around speed-changed clips)
            // (the correction after the downscale: both are linear, so the order does not change the image – but it is
            // computed at preview size instead of 4K)
            // the transition (wipe, push, slide, zoom, iris, dip through a color) last, in the sequence frame
            // (a move on one edge of the clip right after the fit, before the clip's own place and opacity: with the compositor
            // those always come after the chain, so a clip placed small moved another way alone than over another clip)
            val transition = if (seg.hasFx) TransitionFxEffect(seg, time) else null
            return (if (multi && !onBlack) listOf(fit) else single).let { l ->
                if (transition != null && seg.fx?.edgeMove == true) l.take(1) + transition + l.drop(1) else l + listOfNotNull(transition)
            }
        }

        private fun canFitEarly(
            input: SegInput, file: ItemFile, fill: androidx.media3.common.Effect?, scaleDown: androidx.media3.common.Effect?,
            headroomFix: androidx.media3.common.Effect?, keyFx: androidx.media3.common.Effect?, grade: List<androidx.media3.common.Effect>,
            maskFx: LayerFxEffect?, filmRef: Int, placed: List<androidx.media3.common.Effect>,
        ): Boolean =
            fitFirst && fill != null && input.still == null && !hlg && hdrKeep == null && scaleDown == null &&
                file.decodeFix == null && headroomFix == null && keyFx == null && grade.isEmpty() && maskFx == null &&
                file.uri == (originalUriOf(input.src.item) ?: input.uri) && androidx.media3.effect.KlippPrecision.highPrecision &&
                fitBeforeFill(filmRef, fw, fh, placed.getOrNull(1))

        /** The item's effect chain, in order. */
        private fun itemEffects(
            seg: Seg, input: SegInput, file: ItemFile, planner: FillPlanner?, single: List<androidx.media3.common.Effect>, onBlack: Boolean,
            c: ClipSnap?,
        ): List<androidx.media3.common.Effect> {
            val still = input.still
            val holdVideo = input.holdVideo
            val hlgHold = input.hlgHold
            // playback (live): always the clock – a window tracked afterwards then follows without a rebuild
            // (the source time of the picture: with the fill, the held frame's own – not the slot's)
            val clock = sourceClockFor(c, planner)
            // the source time at the slot itself: manual mask keyframes (animation) are taken there (LayerMask.atFor).
            // Playback has no fill: the slot is the one the frame is shown on (FrameGrid's rule, as the export's planner
            // keeps it) – at the frame's own time a keyframe that closes a crop still showed a sliver on its own frame
            // (the camera's frame half a slot before the playhead), which the export doesn't
            val slotClock = slotClockFor(c, seg, planner, clock)
            // the film's sizes in pixels follow the export's input – the original, unscaled (see FilmFx.Frame); at the
            // export itself that is this image, so the scale is 1 there
            // (a freeze frame: the image made from the original, which the export runs the film on – its own size)
            val filmRef = if (still != null) FrameHolds.shortSide(still) ?: 0 else filmRefOf(originalUriOf(input.src.item))
            val color = segColor(seg, input, file.cachedPoint)
            val grade = inputEffects(input, color, file.cachedPoint) +
                nodeEffects(seg, input, color, file.cachedPoint, clock, filmRef) +
                outputEffects(seg, input, color, file.cachedPoint)
            val scaleDown = scaleDownFor(input, file)
            val placed = placedEffects(seg, single, onBlack)
            val fill = planner?.let { androidx.media3.effect.KlippFrameFill(it) }
            // green screen before the grade (the source's colors), the mask after, in the clip's own frame (follows its
            // motion); without a layer below the transparent parts become black
            val layer = c?.let { cl -> grades[cl.id]?.layer?.takeIf { it.hasAlpha } }
            val liveId = if (liveGrades) c?.id else null
            // (a freeze frame holding the HLG signal: the key decides on it as on the moving clip's, which the HLG pass hands
            // the signal – KlippHlgPass.Aware; the picture is an image, which the pass doesn't mark)
            val keyFx = layer?.key?.let { LayerFxEffect(layer, liveId, LayerFxEffect.KEY, LayerFxEffect.STRAIGHT, hdrWhite = hdrKeep?.white ?: 0f) }
                ?.let { k -> if (hlgHold) k.forHlgSignal() else k }
            val maskFx = layer?.let { LayerFxEffect(it, liveId, LayerFxEffect.MASK, if (upper) LayerFxEffect.STRAIGHT else LayerFxEffect.FLATTEN, clock, slotClock) }
            // (the fill after the downscale – it only resizes – and before everything that depends on the time)
            // a file stored with headroom (proxy, cache, reversed clip): its values back first (see Headroom)
            // (only where that file is what plays: a freeze frame's picture plays its values as they are – with the proxy's
            // fix on top it had 16 % more contrast in the preview, the lens's own vignetting showed more than in the clip
            // around it; over the carrier it has the picture's own values, see HoldVideos)
            val headroomFix = headroomOf(holdVideo, still != null, file.uri)
            // one renderer across the items (LiveCuts): the item's frames from its keyframe on reach the chain – those
            // before its start are dropped first, before any work is done on them
            val preroll = if (oneRenderer && (still == null || holdVideo != null)) PrerollDrop(Math.round((seg.start - plan.origin) * 1e6)) else null
            // (the prototype in playback: the item is known by its PrerollDrop – an item without one can't be mapped)
            // (a prototype run whose item has no key: the scope said every item would have one – the run is invalid)
            if (timeMap != null && timeMap.prototype && !cfr) { if (preroll != null) preroll.timeMap = mapItem(seg.start) else timeMap.broken("playback: an item without a key (${if (still != null) "a picture" else "one renderer off"})") }
            // the export of a clip much larger than the frame with nothing to compute at its own size: fitted before the
            // fill, which copies every picture twice (see fitBeforeFill)
            val early = canFitEarly(input, file, fill, scaleDown, headroomFix, keyFx, grade, maskFx, filmRef, placed)
            return if (early) listOfNotNull(preroll) + placed.take(1) + listOfNotNull(fill) + placed.drop(1)
                else listOfNotNull(preroll, holdVideo?.let(HoldVideos::frameEffect), scaleDown, fill, file.decodeFix, headroomFix, keyFx) + grade + listOfNotNull(maskFx) + placed
        }

        private fun editedItem(input: SegInput, file: ItemFile, dur: Double, tailSec: Double, effects: List<androidx.media3.common.Effect>): EditedMediaItem {
            val holdVideo = input.holdVideo
            val still = input.still
            val src = input.src
            val speed = input.speed
            return if (holdVideo != null) {
                EditedMediaItem.Builder(clipped(HoldVideos.carrierOf(holdVideo), 0.0, dur, 1.0, VIDEO_LEAD_US, keyFrameStart = true))
                    .setDurationUs(mediaUs(HoldVideos.mediaLength(holdVideo, dur), 0.0, dur, 1.0, VIDEO_LEAD_US))
                    .setRemoveAudio(true)
                    .setEffects(androidx.media3.transformer.Effects(emptyList(), effects))
                    .build()
            } else if (still != null) {
                EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(still)).setImageDurationMs(Math.round(dur * 1000).coerceAtLeast(1)).build())
                    .setDurationUs(us(dur).coerceAtLeast(1))
                    .setFrameRate(fps.takeIf { it.isFinite() && it >= 1.0 }?.let { Math.round(it).toInt() } ?: 25)
                    .setEffects(androidx.media3.transformer.Effects(emptyList(), effects))
                    .build()
            } else EditedMediaItem.Builder(clipped(file.uri, file.srcIn, dur + tailSec, src.speed, VIDEO_LEAD_US, keyFrameStart = oneRenderer))
                // CompositionPlayer requires the media's own length (before clipping) on every item
                .setDurationUs(mediaUs(file.len, file.srcIn, dur + tailSec, src.speed, VIDEO_LEAD_US))
                .setRemoveAudio(true)
                .setEffects(androidx.media3.transformer.Effects(emptyList(), effects))
                .apply { if (speed != null) setSpeed(speed) }
                .build()
        }

        /** The empty stretch before [seg]. */
        private fun addGap(index: Int, seg: Seg) {
            if (TauTrace.on) TauTrace.log("gap layer=$traceLayer before=$index from=$t to=${seg.start}")
            // live playback with one renderer: the stretch as a black video, read on into by the same renderer (see LiveCuts)
            val before = layerSegs.getOrNull(index - 1)?.let { p -> originalUriOf(p.src.item) }
            val gapVideo = oneRenderer && !multi && !cfr && LiveCuts.gapAsVideo(seg.start - t, before, originalUriOf(seg.src.item))
            if (gapVideo && TauTrace.on) TauTrace.log("gapitem kind=gapvideo sec=${seg.start - t} clipEndUs=${us(seg.start - t)}")
            if (gapVideo) timeMap?.broken("playback: an empty stretch played as video")
            if (gapVideo) b.addItem(
                EditedMediaItem.Builder(clipped(LiveCuts.GAP_URI, 0.0, seg.start - t, 1.0, keyFrameStart = true))
                    .setDurationUs(us(LiveCuts.GAP_LENGTH_S))
                    .setRemoveAudio(true)
                    .setEffects(androidx.media3.transformer.Effects(emptyList(), listOf(fit)))
                    .build()
            ) else {
                if (!(multi || cfr)) timeMap?.broken("playback: an empty stretch (Media3's gap)")
                videoGap(b, seg.start - t, multi || cfr, fps, fit, gapFill(t, seg.start), hdrKeep, t) { a, z -> gapFill(a, z) }
            }
        }

        private fun trace(index: Int, seg: Seg, input: SegInput, item: SegItem) {
            val edited = item.edited
            val cc = edited.mediaItem.clippingConfiguration
            val kind = if (input.holdVideo != null) "holdvideo" else if (input.still != null) "image" else "clip"
            TauTrace.log("item layer=$traceLayer seg=$index clip=${seg.clip?.id} kind=$kind media3=${System.identityHashCode(edited)} segStart=${seg.start} segEnd=${seg.end} clipStartUs=${cc.startPositionUs} clipEndUs=${cc.endPositionUs} " +
                "speed=${input.src.speed} durUs=${edited.durationUs} imageMs=${edited.mediaItem.localConfiguration?.imageDurationMs} tail=${item.tailSec}")
        }
    }

    /**
     * A stretch without a clip in a video layer. With the compositor: a blank image at the project's frame rate. Media3's
     * own gap gives blank frames at a fixed 30 fps, and a layer above that is empty for a while then set the export's
     * frame times – at 25 fps every fifth frame of the clips below was repeated and the next one skipped (measured with
     * frame-coded clips). Without the compositor, or before [BlankFrame] is ready: Media3's gap.
     */
    /**
     * An empty stretch of a layer: the blank image, at the layer's frame size ([fit], as its clips). Smaller (the image's
     * own 16 px), the layer's last effect stage (Media3's FinalShaderProgramWrapper) rebuilt its texture pool when the
     * next clip came, while the compositor still held the blank frame – the stale entry then freed a texture the
     * compositor was still using, and a later frame was drawn into it (traced on the vivo: a push's outgoing picture
     * missing for up to 5 frames in 2 of 6 renders, depending on timing). One size per layer, the pool is never rebuilt.
     */
    /** An export that keeps HDR has empty stretches but no black HDR video for them (see [videoGap], HdrKeep.black). */
    internal class HdrBlackMissing : IllegalStateException("no black HDR video for an empty stretch")

    private fun videoGap(
        b: EditedMediaItemSequence.Builder, sec: Double, multi: Boolean, fps: Double, fit: androidx.media3.common.Effect, fill: androidx.media3.common.Effect? = null,
        /** An export that keeps HDR: the stretch (from [from], timeline seconds) as its black HDR video, the fill per piece from [fillOf]. */
        hdr: HdrKeep? = null, from: Double = 0.0, fillOf: ((Double, Double) -> androidx.media3.common.Effect?)? = null,
    ) {
        val black = hdr?.black?.takeIf { multi && it.exists() }
        if (black != null) {
            // (the blank image is SDR, and an HDR chain refuses it – see HdrKeep; read as the clips are, 1 ms early)
            val uri = Uri.fromFile(black)
            var a = from
            val end = from + sec
            while (end - a > 1e-6) {
                val len = minOf(end - a, hdr.pieceSec)
                b.addItem(
                    EditedMediaItem.Builder(clipped(uri, HdrKeep.BLACK_IN_S, len, 1.0, VIDEO_LEAD_US))
                        .setDurationUs(mediaUs(hdr.blackSec, HdrKeep.BLACK_IN_S, len, 1.0, VIDEO_LEAD_US))
                        .setRemoveAudio(true)
                        .setEffects(androidx.media3.transformer.Effects(emptyList(), listOfNotNull(fit, if (fillOf != null) fillOf(a, a + len) else fill)))
                        .build()
                )
                a += len
            }
            return
        }
        // (no black HDR video: the blank image is SDR and the HDR chain refuses it – Media3's "Video frame processing
        // error"; said what it is instead)
        if (hdr != null && multi) throw HdrBlackMissing()
        val f = if (multi) BlankFrame.file() else null
        if (TauTrace.on) TauTrace.log("gapitem kind=${if (f == null) "gap" else "image"} sec=$sec gapUs=${us(sec)} imageMs=${Math.round(sec * 1000).coerceAtLeast(1)}")
        if (f == null) { b.addGap(us(sec)); return }
        b.addItem(
            EditedMediaItem.Builder(MediaItem.Builder().setUri(Uri.fromFile(f)).setImageDurationMs(Math.round(sec * 1000).coerceAtLeast(1)).build())
                .setDurationUs(us(sec).coerceAtLeast(1))
                .setFrameRate(fps.takeIf { it.isFinite() && it >= 1.0 }?.let { Math.round(it).toInt() } ?: 25)
                .setEffects(androidx.media3.transformer.Effects(emptyList(), listOfNotNull(fit, fill)))
                .build()
        )
    }

    /**
     * Is there something to export: a clip on a video track (a picture or a title – also on a hidden track or disabled,
     * as before) or a caption. Captions alone are shown on the monitor (hasPicture) and now exported on black (see
     * [needsBlankBase]); before, they were refused as an empty timeline. Sound alone is still refused.
     */
    fun exportHasContent(s: Snapshot): Boolean {
        val q = s.sequence ?: return false
        return q.video.any { it.clips.isNotEmpty() } || q.captions.isNotEmpty()
    }

    /** Cheap preflight. The final rendered samples also catch silent source files and cancellation between channels. */
    fun hasSound(s: Snapshot, master: Float): Boolean {
        val q = s.sequence ?: return false
        val solo = q.audio.any { it.solo }
        return q.duration > 0 && q.audio.any { track ->
            trackPlays(track, solo, master) && track.clips.any { it.enabled }
        }
    }

    /**
     * Does the export need a black picture under its text: titles or captions, but no picture sequence ([videoSeqs] = the
     * layers' sequences). Only the whole timeline's export – the preview draws the text itself (and plays without a picture
     * as before), a pre-rendered part ([range]) holds no text.
     */
    internal fun needsBlankBase(plan: LayerPlan?, videoSeqs: Int, range: ClosedFloatingPointRange<Double>?, export: Boolean): Boolean =
        export && plan != null && videoSeqs == 0 && range == null && plan.overlays.isNotEmpty() && plan.length > 0.0

    /**
     * The black base under text without a picture (see [needsBlankBase]): one empty stretch over the whole plan, at the
     * project's size and the export's frame rate – the blank image with a frame on every slot, as a layer's empty
     * stretches in the export ([videoGap], KlippFrameFill); Media3's gap before [BlankFrame] is ready.
     */
    private fun blankBase(plan: LayerPlan, fps: Double): EditedMediaItemSequence {
        val b = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
        val fit = androidx.media3.effect.Presentation.createForWidthAndHeight(plan.width, plan.height, androidx.media3.effect.Presentation.LAYOUT_SCALE_TO_FIT)
        val fill = if (fps > 0.0) androidx.media3.effect.KlippFrameFill(FillPlanner(fps, Math.round(plan.origin * 1e6), Math.round(plan.total * 1e6),
            listOf(Long.MIN_VALUE..Long.MAX_VALUE), Math.round(plan.origin * 1e6))) else null
        videoGap(b, plan.length, multi = true, fps = fps, fit = fit, fill = fill)
        return b.build()
    }

    /** The composition, whether it needs the multi-layer compositor, and the time interpreters (for calibration against the player). */
    class Built(val composition: Composition, val multi: Boolean, val plan: LayerPlan?, val times: List<TimeBase>,
                /** Test builds' prototype: the build's run (null with it off) – checked before a file is published or installed. */
                val run: TimeMap.Run? = null, val hasVideo: Boolean = true, val frameOwner: FrameRateEffect? = null)

    fun build(
        s: Snapshot, uriOf: (Long) -> Uri?, look: Look = Look.NONE, master: Float = 1f, overlays: Boolean = true, grades: Map<Long, ClipGrade> = emptyMap(),
        fx: FxRegistry? = null, hdrMode: Int = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
        /** The export format (size, frame rate, audio) – null = the project's. */
        output: ExportSettings? = null,
        /** The project's own looks beside the timeline (see [buildFull]). */
        side: ProjectSide = ProjectSide.live(),
        /** The export's sound mixed by the continuous core (F68, test builds only): played instead of the pieces. */
        continuous: se.gendut.klipp.engine.mix.ContinuousExport.Mix? = null,
        /** An export that keeps HDR: black and titles in HDR ([HdrKeep]). */
        hdrKeep: HdrKeep? = null,
        /** The HLG export: filled with what the build made of the HDR clips ([HlgBuildNotes]). */
        hlgNotes: HlgBuildNotes? = null,
    ): Composition? = buildFull(s, uriOf, look, master, overlays, grades = grades, fx = fx, hdrMode = hdrMode, output = output, side = side, continuous = continuous, hdrKeep = hdrKeep, hlgNotes = hlgNotes)?.composition

    /**
     * Playback's plan before the pre-render substitution (as [buildFull] makes it): same lengths, layers without a playable
     * file removed. Used for the pre-render chunks ([RenderCache.chunks]) in the main player and in the app's upper layers.
     */
    fun previewPlan(s0: Snapshot, uriOf: (Long) -> Uri?, transitions: Boolean = true, blur: (Long?, Long?) -> Float = TransitionLooks::blurOf): LayerPlan? {
        // the clips' in points on their own frames in the files the preview reads (see FrameSnap)
        val s = FrameSnap.snapshot(s0) { id -> uriOf(id)?.let { Proxies.videoUri(it) } }
        val durs = s.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
        val plan = LayerPlanner.plan(s, transitions, blur = blur, uriOf = uriOf) { MediaProbe.length(uriOf(it), durs[it]) } ?: return null
        return plan.copy(layers = plan.layers.filter { l -> l.segs.any { seg -> uriOf(seg.src.item) != null } })
    }

    /**
     * What playback shows (the main player and the upper layers alike): the timeline with its transitions as cuts, each
     * transition pre-rendered in its place once all of it is ready (see [RenderCache.playPlan]). [chunks] = the pre-render
     * chunks of [previewPlan].
     */
    fun playPlan(s: Snapshot, uriOf: (Long) -> Uri?, chunks: List<RenderCache.Chunk>): LayerPlan? =
        previewPlan(s, uriOf, transitions = false)?.let { RenderCache.playPlan(it, chunks, RenderCache.transitionWindows(s), s.fps) }

    /**
     * A snapshot planned the way [buildFull] plans it, before it slices or transforms the plan: [s] = the playable snapshot
     * with its in points on their own frames ([FrameSnap]), [plan] its layers (without those that have no playable file).
     * Made once, it serves both the caller and the build ([buildFull]'s planned) – playback needs the plan for its cuts
     * as well, and planned it a second time for them (see [PlaybackPlans]).
     */
    class Planned(val s: Snapshot, val plan: LayerPlan?, val transitions: Boolean)

    /** [Planned] for [s0] (the snapshot as it is, as [buildFull] takes it) – the same steps as [buildFull]'s own. */
    fun planned(s0: Snapshot, uriOf: (Long) -> Uri?, videoUriOf: (Long) -> Uri? = uriOf, transitions: Boolean = true, side: ProjectSide = ProjectSide.live()): Planned {
        val s = FrameSnap.snapshot(s0.playable(), videoUriOf)
        val durs = s.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
        return Planned(s, layerPlan(s, transitions, side, videoUriOf, uriOf) { MediaProbe.length(uriOf(it), durs[it]) }, transitions)
    }

    /** The layers of [s] (already FrameSnap'ed), those without a playable file left out. */
    private fun layerPlan(s: Snapshot, transitions: Boolean, side: ProjectSide, videoUriOf: (Long) -> Uri?, uriOf: (Long) -> Uri?, md: (Long) -> Double?): LayerPlan? {
        val plan = LayerPlanner.plan(s, transitions, side.blurOf, uriOf, md) ?: return null
        // layers without a playable file do not count
        return plan.copy(layers = plan.layers.filter { l -> l.segs.any { seg -> videoUriOf(seg.src.item) != null } })
    }

    /** Is there 10-bit material among the video clips (the original files)? Probes the files – not on the main thread. */
    fun anyTenBit(context: Context, s: Snapshot, uriOf: (Long) -> Uri?): Boolean {
        val q = s.visibleVideo().sequence ?: return false
        return q.video.flatMap { it.clips }.filter { it.text == null }.mapNotNull { uriOf(it.item) }.distinct()
            .any { VideoPipeline.bitDepth(context, it) >= 10 }
    }

    /**
     * Does the timeline show a still – a freeze frame (also a transition's padding where a file runs out) or a project
     * picture? Those are SDR images: an HDR export can't carry them (A15-F23, see ExportPlan.Kind.HDR_STILLS).
     */
    fun anyStills(s: Snapshot, uriOf: (Long) -> Uri?): Boolean {
        val q = s.visibleVideo().sequence ?: return false
        if (q.video.flatMap { it.clips }.any { it.text == null && Stills.isStillFile(uriOf(it.item)) }) return true
        return FrameHolds.holdsOf(s.visibleVideo(), uriOf).isNotEmpty()
    }

    /**
     * The headroom's values back first where the played file has them (see Headroom): a clip's proxy, cache or reversed
     * file (a freeze frame's frame over its carrier and a picture's video have none, see HoldVideos). A freeze frame's
     * picture or a project picture plays its values as they are.
     */
    internal fun headroomOf(holdVideo: File?, still: Boolean, itemUri: Uri): androidx.media3.common.Effect? = when {
        holdVideo != null -> Headroom.decodeFor(Uri.fromFile(holdVideo))
        still -> null
        else -> Headroom.decodeFor(itemUri)
    }

    /**
     * The names of the video clips whose files are SDR (pictures aside – see [anyStills]; titles are drawn into HDR). An
     * export that keeps HDR can't take them: Media3 refuses SDR video in a chain with HDR output (checkColors) and the
     * export stopped with "Video frame processing error" (see ExportPlan.Kind.HDR_SDR_VIDEO). A file not yet probed counts
     * only with [probe] (not on the main thread), as in [anyHdr].
     */
    fun sdrVideoNames(context: Context, s: Snapshot, probe: Boolean = false, uriOf: (Long) -> Uri?): List<String> {
        val q = s.visibleVideo().sequence ?: return emptyList()
        return q.video.flatMap { it.clips }.filter { it.text == null }.mapNotNull { c ->
            val u = uriOf(c.item)?.takeUnless { Stills.isStillFile(it) } ?: return@mapNotNull null
            c.name.takeIf { (if (probe) Perf.isHdr(context, u) else Perf.cachedHdr(u)) == false }
        }.distinct()
    }

    /**
     * Is there HDR material among the video clips? [probe] = probe files not yet probed (not on the main thread) – every
     * file, not only up to the first HDR one: the build and the receipt then read each clip's answer from the cache
     * (Perf.cachedHdr), and one that was never asked counted as SDR there (review of 518).
     */
    fun anyHdr(context: Context, s: Snapshot, probe: Boolean = false, uriOf: (Long) -> Uri?): Boolean {
        val q = s.visibleVideo().sequence ?: return false
        return q.video.flatMap { it.clips }.filter { it.text == null }.mapNotNull { uriOf(it.item) }.distinct()
            .map { (if (probe) Perf.isHdr(context, it) else Perf.cachedHdr(it)) == true }.any { it }
    }

    /**
     * Blocking (probes). The seen video clips whose file can't be told HDR or SDR (Perf.isHdr null: Media3's extractors,
     * the render's reader, found no video track in it) – their names. An export doesn't take such a clip as SDR without
     * a word: it stops and names it (a file that can't be read can't be exported anyway).
     */
    fun hdrUnknownNames(context: Context, s: Snapshot, uriOf: (Long) -> Uri?): List<String> {
        val q = s.visibleVideo().sequence ?: return emptyList()
        return q.video.flatMap { it.clips }.filter { it.text == null && it.enabled }.mapNotNull { c ->
            val u = uriOf(c.item)?.takeUnless { Stills.isStillFile(it) } ?: return@mapNotNull null
            c.name.takeIf { Perf.isHdr(context, u) == null }
        }.distinct()
    }

    /**
     * @param overlays draw titles and captions
     * @param forceSingle only the simple path (V1), if the multi-layer compositor does not work on the phone
     */
    fun buildFull(
        s: Snapshot, uriOf: (Long) -> Uri?, look: Look = Look.NONE, master: Float = 1f,
        overlays: Boolean = true, forceSingle: Boolean = false, grades: Map<Long, ClipGrade> = emptyMap(),
        /** Audio effect chains (null = no effects, e.g. in tests without the engine). */
        fx: FxRegistry? = null,
        /** Level meters per track (playback; not export). */
        meters: Boolean = false,
        /** How HDR material is converted to SDR (Composition.HDR_MODE_*), see Perf.hdrMode. */
        hdrMode: Int = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
        /** The file for the video (proxy when available); audio always comes from [uriOf]. */
        videoUriOf: (Long) -> Uri? = uriOf,
        /** The grades' values are read live from [LiveGrades] (playback) instead of being fixed (export). */
        liveGrades: Boolean = false,
        /** The export format (size, frame rate, audio) – null = the project's. */
        output: ExportSettings? = null,
        /** Read the image from the node cache where available (playback – the export always computes from the originals). */
        nodeCache: Boolean = false,
        /**
         * The preview's short side (playback, see [VideoPipeline.previewShort]): the image is downscaled to it before the
         * effects and the chain computes at that size. 0 = full resolution (the export).
         */
        previewShort: Int = 0,
        /** Only the video in this part of the timeline (pre-render, see [RenderCache]); no audio. */
        range: ClosedFloatingPointRange<Double>? = null,
        /** Transform the plan before the build (playback: pre-rendered parts are substituted, see [RenderCache.substitute]). */
        planTransform: ((LayerPlan) -> LayerPlan)? = null,
        /** Draw the transitions between two clips (export, pre-render); playback: false, see [playPlan]. */
        transitions: Boolean = true,
        /**
         * A pre-rendered part read from before its start ([range] begins earlier – RenderCache's pre-roll): only frames
         * from this timeline time on come out (seconds; null: all of [range]).
         */
        visibleFrom: Double? = null,
        /** Playback: the paused player's frame (see PausedPick). */
        pick: PausedPick? = null,
        /**
         * The frame size's short side (0 = the timeline's): [previewShort] unless pre-rendered parts are full size
         * ([VideoPipeline.playerShortFor]) – then the frames have the timeline's size, the live parts are still computed
         * at [previewShort] and scaled up last.
         */
        outShort: Int = previewShort,
        /**
         * What the project has beside its timeline, files, look and grades: the matte over the finished picture, the
         * transitions' motion blur and what titles follow. The open project's unless given. An export gives what its
         * project had when it was ordered ([ProjectSide.frozen]) – the composition is built later (after waiting for
         * ProRes intermediates) and the following is read for every frame, and by then another project may be the open
         * one: the film got that project's matte, or none, and its titles followed that project's clips.
         */
        side: ProjectSide = ProjectSide.live(),
        /**
         * The interactive preview only: a clip's level while it is dragged ([LiveLevel.provider]). Null – an export, a
         * render – reads no live state: what is exported is what is saved.
         */
        liveLevel: ((Long) -> Float)? = null,
        /**
         * [s] already planned ([planned], with the same [uriOf], [videoUriOf] and [transitions]): the build uses that plan
         * instead of making it again. Only for the whole timeline (no [range]).
         */
        planned: Planned? = null,
        /** The export's sound mixed by the continuous core (F68, test builds only, see [build]). */
        continuous: se.gendut.klipp.engine.mix.ContinuousExport.Mix? = null,
        /** An export that keeps HDR (see [build]). */
        hdrKeep: HdrKeep? = null,
        /** The HLG export's notes (see [build]). */
        hlgNotes: HlgBuildNotes? = null,
    ): Built? {
        require(planned == null || (range == null && planned.transitions == transitions)) { "a planned snapshot is for the whole timeline with its own transitions" }
        return buildPlayable(s.playable(), uriOf, look, master, overlays, forceSingle, grades, fx, meters, hdrMode, videoUriOf, liveGrades, output, nodeCache, previewShort, range, planTransform, transitions, visibleFrom, pick, outShort, side = side, liveLevel = liveLevel, planned = planned, continuous = continuous, hdrKeep = hdrKeep, hlgNotes = hlgNotes)
    }

    /** A source frame's time on the timeline (µs) for a file played at [speed] (0: the file's rate not known). */
    private fun nominalUs(uri: Uri?, speed: Double): Long {
        val f = uri?.let { MediaProbe.cached(it)?.fps }?.takeIf { it > 0.0 } ?: return 0L
        val sp = kotlin.math.abs(speed).takeIf { it > 1e-6 } ?: return 0L
        return Math.round(1e6 / (f * sp))
    }

    /**
     * The bottom layer's segments for the frame rate (FrameRateEffect.Streams): their starts and ends in the composition's
     * time (an end is a gap's start), and each one's source frame time – [0] for the stream from the composition's start.
     */
    private fun streamSegments(plan: LayerPlan, videoUriOf: (Long) -> Uri?): Pair<LongArray, LongArray> {
        val bottom = plan.layers.lastOrNull()?.segs.orEmpty()
        fun comp(t: Double) = Math.round((t - plan.origin) * 1e6)
        val starts = (bottom.map { it.start } + bottom.map { it.end }).map(::comp).filter { it > 0 }.distinct().sorted()
        fun nominalAt(c: Long): Long {
            val seg = bottom.firstOrNull { comp(it.start) <= c && c < comp(it.end) } ?: return 0L
            val m = seg.src as? SegSrc.Media ?: return 0L
            return nominalUs(videoUriOf(m.item), m.speed)
        }
        val nominals = LongArray(starts.size + 1) { i -> nominalAt(if (i == 0) 0L else starts[i - 1]) }
        return starts.toLongArray() to nominals
    }

    /** [plan]'s frame size at the preview resolution [short]; 0×0 without a plan or a resolution. */
    private fun sizeAt(plan: LayerPlan?, short: Int): Pair<Int, Int> =
        if (plan == null || short <= 0) 0 to 0 else previewSize(plan.width, plan.height, short)

    private fun buildPlayable(
        s: Snapshot, uriOf: (Long) -> Uri?, look: Look, master: Float, overlays: Boolean, forceSingle: Boolean,
        grades: Map<Long, ClipGrade>, fx: FxRegistry?, meters: Boolean, hdrMode: Int, videoUriOf: (Long) -> Uri?,
        liveGrades: Boolean, output: ExportSettings?, nodeCache: Boolean, previewShort: Int,
        range: ClosedFloatingPointRange<Double>? = null, planTransform: ((LayerPlan) -> LayerPlan)? = null, transitions: Boolean = true,
        visibleFrom: Double? = null,
        pick: PausedPick? = null,
        outShort: Int = previewShort,
        side: ProjectSide = ProjectSide.live(),
        liveLevel: ((Long) -> Float)? = null,
        planned: Planned? = null,
        continuous: se.gendut.klipp.engine.mix.ContinuousExport.Mix? = null,
        hdrKeep: HdrKeep? = null,
        hlgNotes: HlgBuildNotes? = null,
    ): Built? {
        // the clips' in points on their own frames in the files this build reads (see FrameSnap)
        @Suppress("NAME_SHADOWING") val s = planned?.s ?: FrameSnap.snapshot(s, videoUriOf)
        val q = s.sequence ?: return null
        val total = q.duration
        if (total <= 0.0) return null
        val durs = s.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
        // the lengths according to Media3 (same file reader as the player, see MediaProbe): the planning uses the limit
        // that applies, every item the played file's own length (video often from the proxy, audio from the original)
        val md: (Long) -> Double? = { MediaProbe.length(uriOf(it), durs[it]) }
        val mdVideo: (Long) -> Double? = { MediaProbe.cached(videoUriOf(it))?.duration ?: durs[it] }
        val mdAudio: (Long) -> Double? = { MediaProbe.cached(uriOf(it))?.duration ?: durs[it] }
        val whole = if (planned != null) planned.plan else layerPlan(s, transitions, side, videoUriOf, uriOf, md)
        // where segments really begin (a render of a part cuts the ones running across its start: those aren't pinned)
        val realStarts = whole?.layers.orEmpty().flatMap { l -> l.segs.map { Math.round(it.start * 1e6) } }.toSet()
        val (plan, timeRun) = cutPlan(whole, output, range, planTransform, forceSingle)
        val multi = plan?.needsCompositor == true
        val seqs = ArrayList<EditedMediaItemSequence>()
        val times = ArrayList<TimeBase>()
        val clipTime = TimeBase(plan?.length ?: total, plan?.origin ?: 0.0).also { times += it } // time for keyframes on the clips (simple path)
        val (pw, ph) = sizeAt(plan, outShort)
        // the size the effects compute at (the downscale before them): the preview's, also when the frames are larger
        val (ew, eh) = sizeAt(plan, previewShort)
        val rate = output?.outputFps(s.fps)?.takeIf { it > 0.0 } ?: s.fps
        plan?.layers?.forEach { l -> layerSequence(l, plan, videoUriOf, mdVideo, multi, clipTime, grades, liveGrades, nodeCache, uriOf, md, pw, ph, workW = ew, workH = eh, fps = rate, fillSlots = output != null, realStarts = realStarts, oneRenderer = output == null && LiveCuts.oneRenderer, hlg = output?.hlg == true, wideGrade = output?.wideGrade == true, wideFilm = output?.wideFilm == true, fullStills = output != null, hdrMode = hdrMode, hdrKeep = hdrKeep, hlgNotes = hlgNotes, timeMap = timeRun, fitFirst = output != null && range == null)?.let { seqs += it } }
        // text without a picture (titles only, the picture track hidden or its clips disabled, captions): a black base of
        // the timeline's size and length for the titles and captions to be drawn on – they are effects on the picture's
        // chain, and without a picture sequence there was none: the export failed ("the timeline is empty") or, with
        // sound, made a sound-only file
        if (needsBlankBase(plan, seqs.size, range, output != null)) { timeRun?.broken("a black base without a picture"); seqs += blankBase(plan!!, rate) }
        val hasVideo = seqs.isNotEmpty()
        // export without audio (and pre-render): no audio sequences
        val audio = if (output?.audio == false || range != null) emptyList() else q.audio
        // (F68, test builds: the export's sound mixed by the continuous core – one WAV of the timeline's length instead of
        // the pieces; none when the project has no sound to play, as below)
        if (continuous != null && audio.isNotEmpty()) continuous.uri?.let { seqs += mixedSequence(it, continuous.frames, continuous.rate) }
        else addAudioSequences(seqs, audio, total, uriOf, md, mdAudio, master, meters, fx, liveLevel, strict = output != null)
        if (seqs.isEmpty()) return null
        val b = Composition.Builder(seqs)
        b.setHdrMode(hdrMode)
        if (multi) b.setVideoCompositorSettings(LayerCompositor(plan, { id -> grades[id]?.layer?.blend ?: BlendMode.NORMAL }, pw, ph).also { times += it.time })
        val videoFx: List<androidx.media3.common.Effect> = if (!hasVideo || plan == null) emptyList() else {
            val fx = pictureEffects(plan, multi, times, look, overlays, output, range, side, hdrKeep)
            addFrameEffects(fx, plan, s.fps, videoUriOf, output, range, visibleFrom, realStarts, pick, timeRun)
            fx
        }
        val audioFx = outputAudio(q, output)
        if (videoFx.isNotEmpty() || audioFx.isNotEmpty()) b.setEffects(androidx.media3.transformer.Effects(audioFx, videoFx))
        return Built(b.build(), multi, plan, times, timeRun, hasVideo, videoFx.firstOrNull { it is FrameRateEffect } as? FrameRateEffect)
    }

    /**
     * [whole] as this build takes it – a part cut out, transformed, only the bottom layer – and the prototype's run, made
     * before the layers above are left out.
     */
    private fun cutPlan(
        whole: LayerPlan?, output: ExportSettings?, range: ClosedFloatingPointRange<Double>?, planTransform: ((LayerPlan) -> LayerPlan)?,
        forceSingle: Boolean,
    ): Pair<LayerPlan?, TimeMap.Run?> {
        var plan = whole
        if (plan != null && range != null) plan = LayerPlanner.slice(plan, range.start, range.endInclusive)
        if (plan != null && planTransform != null) plan = planTransform(plan)
        // the prototype (TimeMap, off by default): one run per build; only one video layer is covered
        // (under its plan's decision, TimeMap.decide – the same for every path that plans the snapshot; a build assumption
        // that breaks after the decision said yes makes the run invalid, never the baseline in silence)
        val timeRun = plan?.let { TimeMap.run(if (output == null) "play" else if (range != null) "render" else "export", playback = output == null, it.timeMap) }
        if (timeRun != null && timeRun.prototype && plan.layers.size != 1) timeRun.broken("the build has ${plan.layers.size} picture layers")
        // (the preview: the freeze frames the prototype waits for get their videos made – their pictures come with the holds)
        if (output == null) plan?.timeMap?.waiting?.forEach { w -> FrameHolds.file(w.uri, w.sec, pick = w.pick)?.let { HoldVideos.ensure(it, w.dur) } }
        if (plan != null && forceSingle && plan.layers.size > 1) {
            val base = plan.layers.last()
            plan = plan.copy(layers = listOf(base), blackFades = Ramp.ofSegs(base.segs))
        }
        return plan to timeRun
    }

    /** Each playing audio track's pieces as sequences. */
    private fun addAudioSequences(
        seqs: MutableList<EditedMediaItemSequence>, audio: List<TrackSnap>, total: Double, uriOf: (Long) -> Uri?, md: (Long) -> Double?,
        mdAudio: (Long) -> Double?, master: Float, meters: Boolean, fx: FxRegistry?, liveLevel: ((Long) -> Float)?, strict: Boolean,
    ) {
        val anySolo = audio.any { it.solo }
        for ((ti, t) in audio.withIndex()) {
            if (!trackPlays(t, anySolo, master)) continue
            val ap = AudioPlanner.plan(t, md)
            val m = if (meters) ti else -1
            audioSequence(ap.base, total, uriOf, mdAudio, t, master, m, fx, liveLevel, strict = strict)?.let { seqs += it }
            // the cross dissolves' overlapping pieces play in a separate sequence and are mixed in
            if (ap.over.isNotEmpty()) audioSequence(ap.over, total, uriOf, mdAudio, t, master, m, fx, liveLevel, strict = strict)?.let { seqs += it }
        }
    }

    /** Effects on the whole image: the look, fades to black (simple path), the matte, titles and captions. */
    private fun pictureEffects(
        plan: LayerPlan, multi: Boolean, times: MutableList<TimeBase>, look: Look, overlays: Boolean, output: ExportSettings?,
        range: ClosedFloatingPointRange<Double>?, side: ProjectSide, hdrKeep: HdrKeep?,
    ): ArrayList<androidx.media3.common.Effect> {
        val fx = ArrayList<androidx.media3.common.Effect>(videoEffects(look))
        if (!multi && plan.blackFades.isNotEmpty()) fx += BlackFade(plan.blackFades, TimeBase(plan.length, plan.origin).also { times += it }, plan.rendered)
        // the project's matte over the whole picture, before the titles and captions (which stay on top) – only in the
        // finished picture (the export): the preview draws it itself (MatteOverlay), and pre-rendered pieces don't hold it
        if (overlays && range == null) side.matte?.let { m -> fx += MatteEffect(m, TimeBase(plan.length, plan.origin).also { times += it }) }
        if (overlays && plan.overlays.isNotEmpty()) addOverlays(fx, plan, multi, times, output, side, hdrKeep)
        return fx
    }

    /** The titles and captions of the whole picture. */
    private fun addOverlays(
        fx: ArrayList<androidx.media3.common.Effect>, plan: LayerPlan, multi: Boolean, times: MutableList<TimeBase>,
        output: ExportSettings?, side: ProjectSide, hdrKeep: HdrKeep?,
    ) {
        if (!multi) fx.add(0, androidx.media3.effect.Presentation.createForWidthAndHeight(plan.width, plan.height, androidx.media3.effect.Presentation.LAYOUT_SCALE_TO_FIT))
        // titles and captions as separate overlays (they can show at the same time); captions on top
        val tb = TimeBase(plan.total).also { times += it }
        // titles that overlap (a dissolve between two) each in their own overlay
        // (in the HLG export, the titles' and captions' SDR colours as HLG – SdrHlg)
        val toHlg = output?.hlg == true
        // (an export's titles follow what its own project had them follow, see ProjectSide)
        val shown = side.follow?.let { f -> plan.overlays.map { it.copy(follow = f) } } ?: plan.overlays
        // (in an export that keeps HDR, they are drawn at the HDR signal's SDR white – HdrKeep)
        val white = hdrKeep?.white ?: HdrKeep.HLG_WHITE
        val titles = overlayLanes(shown.filter { it.overlay !is Overlay.Caption }).map { TimedOverlay(it, false, plan.width, plan.height, tb, toHlg, white) }
        // captions of several tracks at the same time: each in its own overlay too (one overlay draws one item at a
        // time – with a single one, only one of two simultaneous captions was played and exported)
        val captions = overlayLanes(shown.filter { it.overlay is Overlay.Caption }).map { TimedOverlay(it, true, plan.width, plan.height, tb, toHlg, white) }
        fx += androidx.media3.effect.OverlayEffect(titles + captions)
    }

    /** The frame rate rule of the whole picture and, in a file, its rate and size. */
    private fun addFrameEffects(
        fx: ArrayList<androidx.media3.common.Effect>, plan: LayerPlan, fps: Double, videoUriOf: (Long) -> Uri?, output: ExportSettings?,
        range: ClosedFloatingPointRange<Double>?, visibleFrom: Double?, realStarts: Set<Long>, pick: PausedPick?, timeRun: TimeMap.Run?,
    ) {
        // the timeline's frame rate in the preview too: a slowed 120 fps clip (30 frames a second at 25 %) played every
        // decoded frame – more than the timeline has, and off its grid next to the pre-rendered pieces (a hitch at
        // each switch); the export has always kept one frame per slot. Its items' starts (and ends: a gap is an
        // item too) start the rule over, as the export's rebuilt chain does (composition time = timeline − origin)
        // (the segments, with their source frame times, are the same in the export: one rule, see SourceSampler)
        val (starts, nominals) = streamSegments(plan, videoUriOf)
        // (test builds: what the rule is told – see TauTrace)
        val traceLabel = if (output == null) "play" else if (range != null) "render" else "export"
        if (TauTrace.on) tracePlan(plan, fps, output, traceLabel, starts, nominals)
        // (a live clip after a pre-rendered piece begins at a cut: not pinned, see Seg.cut)
        val cutStarts = plan.layers.lastOrNull()?.segs.orEmpty().filter { it.cut }.map { Math.round((it.start - plan.origin) * 1e6) }.toLongArray()
        if (output == null && fps > 0.0) fx += FrameRateEffect(fps, starts, nominals, itemEnds = true, originUs = Math.round(plan.origin * 1e6), pick = pick, cutsUs = cutStarts, traceLabel = traceLabel, timeMap = timeRun)
        // test builds: the output frame readable before the screen's scaling (see FrameProbe; not armed it only passes frames on)
        if (output == null && se.gendut.klipp.BuildConfig.TEST_HOOKS) fx += FrameProbe.Effect()
        // the export's frame rate and size last (titles and captions are already drawn at the project size)
        if (output != null) {
            // always: clips can have a different (or variable) frame rate than the project – the file gets a constant one
            val outFps = output.outputFps(fps)
            val cut = range != null && plan.layers.lastOrNull()?.segs?.firstOrNull()?.let { Math.round(it.start * 1e6) !in realStarts } == true
            if (outFps > 0.0) fx += FrameRateEffect(outFps, starts, nominals, itemEnds = false, originUs = Math.round(plan.origin * 1e6), cutAtStart = cut, traceLabel = traceLabel)
            // a part of the timeline (pre-rendering): its first frame on its first slot (see StartPinPlanner)
            if (outFps > 0.0 && range != null) fx += androidx.media3.effect.KlippFrameFill(
                StartPinPlanner(outFps, Math.round(plan.origin * 1e6), Math.round((visibleFrom ?: plan.origin) * 1e6), starts))
            val (ow, oh) = output.outputSize(plan.width, plan.height)
            if (ow != plan.width || oh != plan.height) fx += androidx.media3.effect.Presentation.createForWidthAndHeight(ow, oh, androidx.media3.effect.Presentation.LAYOUT_SCALE_TO_FIT)
        }
    }

    private fun tracePlan(plan: LayerPlan, fps: Double, output: ExportSettings?, traceLabel: String, starts: LongArray, nominals: LongArray) {
        TauTrace.log("plan $traceLabel origin=${Math.round(plan.origin * 1e6)} fps=$fps out=${output?.outputFps(fps)} starts=${starts.joinToString(",")} nominals=${nominals.joinToString(",")}")
        for ((k, sg) in plan.layers.lastOrNull()?.segs.orEmpty().withIndex()) {
            val src = when (val x = sg.src) { is SegSrc.Media -> "media item=${x.item} in=${x.srcIn} speed=${x.speed}"; is SegSrc.Still -> "still item=${x.item} sec=${x.sec} pick=${x.pick.tag}" }
            TauTrace.log("seg $traceLabel k=$k clip=${sg.clip?.id} start=${sg.start} end=${sg.end} startUs=${Math.round((sg.start - plan.origin) * 1e6)} endUs=${Math.round((sg.end - plan.origin) * 1e6)} cut=${sg.cut} $src")
        }
    }

    /** The composition's audio effects: the export's rate and channels, a Mono project's playback. */
    private fun outputAudio(q: SequenceSnap, output: ExportSettings?): List<androidx.media3.common.audio.AudioProcessor> {
        // the export's audio: sample rate (the project's unless the export sets one) and mono
        val audioFx = ArrayList<androidx.media3.common.audio.AudioProcessor>()
        if (output != null && output.audio) {
            // mono: a Mono project, or an export set to Mono (it also downmixes a Stereo project) – the project's choice
            // was only kept by the engine, and a Mono project exported two channels with the default export settings
            if (ProjectMix.monoExport(q.mono, output)) audioFx += ProjectMix.downmix(1)
            val rate = if (output.sampleRate > 0) output.sampleRate else q.sampleRate
            if (rate > 0) audioFx += androidx.media3.common.audio.SonicAudioProcessor().apply { setOutputSampleRateHz(rate) }
        }
        // the program's playback of a Mono project: both sides the mean of the mix (dual mono – the player keeps its two
        // channels and its format), after the mix as in the export; it played every clip in stereo. (Pre-rendered pieces
        // and the export have an output and no playback audio here.)
        if (output == null && q.mono) audioFx += ProjectMix.downmix(2)
        return audioFx
    }
}

/**
 * Where a repaint seeks: one millisecond back, and the next time back up again. Media3 shows the first frame at or
 * after the position, so a step forward from a frame's own time (a segment's start is one) showed the next frame –
 * measured on the vivo: the upper layer showed its second frame at its start. At 0 (nothing before): 1 ms on and back.
 */
object Repaint {
    private val down = java.util.WeakHashMap<Any, Long>()

    fun next(player: Any, pos: Long, seek: ((Long) -> Unit)? = null): Long {
        val from = down.remove(player)
        if (from != null && from == pos) return pos + 1
        if (pos <= 0L) { (seek ?: { p -> (player as? androidx.media3.common.Player)?.seekTo(p) })(1L); return 0L }
        down[player] = pos - 1
        return pos - 1
    }
}

/** The project's channel layout (the sequence's mix) in the program's playback and the export. */
@OptIn(UnstableApi::class)
object ProjectMix {
    /** The export makes one channel: the project is Mono, or the export is set to Mono. */
    fun monoExport(projectMono: Boolean, output: ExportSettings): Boolean = output.mono || projectMono

    /**
     * Every channel the mean of all input channels, to [outChannels] channels (1: mono; 2: the same on both sides) – for
     * every input count up to 8 (Media3's own matrices exist only for some), and a mean can never clip.
     */
    fun downmix(outChannels: Int): androidx.media3.common.audio.ChannelMixingAudioProcessor =
        androidx.media3.common.audio.ChannelMixingAudioProcessor().apply {
            for (n in 1..8) putChannelMixingMatrix(androidx.media3.common.audio.ChannelMixingMatrix(n, outChannels, FloatArray(n * outChannels) { 1f / n }))
        }
}

/** A small black image (PNG) for empty stretches of the compositor's layers, see CompositionBuilder.videoGap. */
object BlankFrame {
    @Volatile private var f: File? = null
    fun init(context: Context) {
        if (f != null) return
        val file = File(context.cacheDir, "blank_16.png")
        if (!file.exists() || file.length() == 0L) runCatching {
            val bmp = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLACK) }
            file.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        if (file.length() > 0L) f = file
    }
    fun file(): File? = f?.takeIf { it.exists() }
}

/** Playback of the whole timeline. Rebuilds the composition only when the timeline actually changed. */
@OptIn(UnstableApi::class)
/**
 * Where the player should seek (ms). If the playhead is on an edit point (or rounds to just before it), sometimes
 * nothing shows while the player is paused – it lands in the first clip's last fraction of a frame, or exactly on
 * the boundary between the items. Then we seek to the incoming clip's start + 1 ms, as an editor expects (the
 * frame after the cut).
 */
object CutSeek {
    // At the untrimmed source origin there is no earlier sample to search
    // for. A normal seek leaves the decoder ready to play without a flush.
    internal fun directOrigin(sec: Double, first: Seg?): Boolean {
        if (sec != 0.0 || first == null || first.start != 0.0 || first.cut) return false
        val media = first.src as? SegSrc.Media ?: return false
        return media.srcIn == 0.0 && media.speed == 1.0 && first.clip?.reverse == false
    }

    // The bottom player's actual segment starts, including render-cache boundaries.
    // Compare on the project grid, before subtracting the composition origin.
    fun firstSlot(slotUs: Long, cuts: DoubleArray): Boolean =
        cuts.any { kotlin.math.abs(Math.round(it * 1e6) - slotUs) <= 1L }

    fun ms(sec: Double, cuts: DoubleArray, fps: Double, playing: Boolean): Long {
        val ms = Math.round(sec * 1000).coerceAtLeast(0)
        if (playing) return ms
        val tol = 0.3 / fps.coerceAtLeast(1.0)
        for (c in cuts) if (kotlin.math.abs(c - sec) <= tol) return kotlin.math.ceil(c * 1000).toLong() + 1
        // A synthetic gap shows the first sample at or after the seek. Rounding up skips the slot.
        return Math.floor(sec * 1000 + 1e-3).toLong().coerceAtLeast(0L)
    }

    /**
     * Where playback starts. Media3's composition player never gets going when it starts a few frames before the end of
     * one of its pieces (measured on the vivo: 1–4 frames before the piece where a transition began, ready and "playing"
     * with all of it loaded, the position stood still; 5 frames before or on the edge itself played). So a start less than
     * [STALL_WINDOW] before an edge begins [PRE_ROLL] before that edge instead – the moment that follows is seen whole.
     * The window grew with heavier files (2026-11-13, vivo, 4K APV at 25 % on proxies: 0.20–0.22 s before a cut stood
     * still 5 of 5 times, 0.24 s and further played; on the OnePlus, slower, up to about 0.5 s stood still).
     */
    /**
     * Whether a loop of [loopStart]..: playing at [pos] must jump back to its start – not while the start's pre-roll
     * ([preRollTo]: the time asked for, begun up to [PRE_ROLL] before it) is still running towards it. The loop sought to
     * its start the moment it saw the pre-rolled position before it: right into the window the pre-roll keeps out of, where
     * the player stood still until the stuck-watch reloaded it.
     */
    fun loopJumpsBack(pos: Double, loopStart: Double, halfFrame: Double, preRollTo: Double?): Boolean {
        if (pos >= loopStart - halfFrame) return false
        val rolling = preRollTo != null && pos < preRollTo && preRollTo - pos <= PRE_ROLL * 10 + 1e-6 && loopStart - pos <= PRE_ROLL * 10 + 1e-6
        return !rolling
    }

    fun startSec(sec: Double, edges: DoubleArray): Double {
        var p = sec
        // (a step back can land just before an earlier edge – short pieces, e.g. a transition's: until it doesn't)
        repeat(10) {
            val e = edges.firstOrNull { it - p > 1e-6 && it - p <= stallWindow + 1e-6 } ?: return p
            p = (e - PRE_ROLL).coerceAtLeast(0.0)
        }
        return p
    }
    const val STALL_WINDOW = 0.5

    /** [STALL_WINDOW] in use (diagnostics may change it, to measure whether the player still stands still there). */
    @Volatile var stallWindow = STALL_WINDOW

    /**
     * Where the player stuck at [now] is sought on to: [step] on – or the next edge itself, when that would land right
     * before it (up to four frames before an edge the composition player stood still; on it, it played).
     */
    fun stallTarget(now: Double, step: Double, edges: DoubleArray): Double {
        val to = now + step
        return edges.filter { it > now + 1e-6 && it - to <= 0.16 }.minOrNull()?.let { maxOf(it, to) } ?: to
    }
    const val PRE_ROLL = 0.6

    /** Every place a piece of the composition ends: clips and sound clips, transitions and the pre-rendered chunks. */
    fun edgesOf(s: Snapshot, chunks: List<RenderCache.Chunk>, audio: Boolean = true): DoubleArray {
        val q = s.sequence ?: return DoubleArray(0)
        val e = ArrayList<Double>()
        // ([audio] false: the sound is the continuous mix – one item over the timeline, no piece of it ends at a clip's
        // edge, so a sound clip's edge is no reason to start before the playhead)
        for (t in q.video + (if (audio) q.audio else emptyList())) {
            for (c in t.clips) { e += c.start; e += c.start + c.duration }
            for (x in t.transitions) { e += x.start; e += x.end }
        }
        for (c in chunks) { e += c.a; e += c.b }
        return e.filter { it > 0.0 }.distinct().sorted().toDoubleArray()
    }

    /**
     * The edges a start is moved back from ([startSec]): those of the main player's own pieces ([bottom]) where one of the
     * two beside it is [doubtful] – and, with [audio], the sound's pieces.
     *
     * With one renderer reading on over the cuts ([LiveCuts]) the player no longer stands still before an edge. Measured on
     * the OnePlus and the vivo (tests 590–591; on the vivo 4K APV too, from proxies and originals), 1–14 frames before: clips on proxies and in 4K, into and out of freeze frames, reversed and
     * faster clips, pre-rendered pieces, empty stretches, HDR – every start went from the playhead in 0.1–0.7 s (1.0 at
     * most), while moved back it took 0.7–1.1 s and the picture jumped up to half a second back when Play was pressed.
     * Left where it isn't measured: see [doubtful]'s caller. An edge on a track the main player doesn't play, under a clip
     * that covers it, or of a render that isn't made yet was never its own.
     */
    fun edgesOf(s: Snapshot, bottom: Layer?, audio: Boolean = true, doubtful: (Seg) -> Boolean): DoubleArray {
        if (bottom == null) return edgesOf(s, emptyList<RenderCache.Chunk>(), audio)
        val segs = bottom.segs.sortedBy { it.start }
        val e = ArrayList<Double>()
        for ((i, g) in segs.withIndex()) if (doubtful(g)) {
            e += g.start; e += g.end
            // (over an empty stretch: the neighbours' edges too)
            segs.getOrNull(i - 1)?.let { e += it.end }
            segs.getOrNull(i + 1)?.let { e += it.start }
        }
        // (only sound that plays: a muted track or a clip that is off has no piece in the composition)
        val tracks = s.sequence?.audio.orEmpty()
        val solo = tracks.any { it.solo }
        if (audio) for (t in tracks) if (!t.muted && (!solo || t.solo)) {
            for (c in t.clips) if (c.enabled) { e += c.start; e += c.start + c.duration }
            for (x in t.transitions) { e += x.start; e += x.end }
        }
        return e.filter { it > 0.0 }.distinct().sorted().toDoubleArray()
    }

    /** Edit points in the video tracks (where a video clip starts). */
    fun cutsOf(s: Snapshot): DoubleArray =
        s.sequence?.video?.flatMap { t -> t.clips.filter { it.text == null && it.start > 0.0 }.map { it.start } }?.distinct()?.sorted()?.toDoubleArray() ?: DoubleArray(0)

    /**
     * The edit points of the main player's own pieces: the bottom layer as it plays (pre-rendered chunks swapped in).
     * Only there does a paused seek need the frame after the cut – a clip starting on an upper track made the bottom
     * clip, running on across that time, show its next frame (Media3 shows the first frame at or after the position).
     */
    fun cutsOf(bottom: Layer?): DoubleArray =
        bottom?.segs?.map { it.start }?.filter { it > 0.0 }?.distinct()?.sorted()?.toDoubleArray() ?: DoubleArray(0)
}

class ProgramPlayback(private val context: Context) {
    @Volatile internal var loopBoundaryUs = Long.MAX_VALUE
    @Volatile internal var coveredCuts: se.gendut.klipp.CoveredCuts? = null

    /** Main monitor only. No filtering of decoded media based on pixel values. */
    internal fun holdMonitorFrame(pts: Long): Boolean {
        val time = pts + MainFrames.originUs
        return time >= loopBoundaryUs || coveredCuts?.shouldHold(time) == true
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** The open project (its clips' ids are its own): the dragged level heard is that project's ([LiveLevel]). */
    @Volatile var project: String? = null
    /** The preview's sounds read the dragged level of the open project's clips – and only the preview's. */
    private val liveLevel = LiveLevel.provider { project }

    // --- the scrub's hand-over from the still to the player's frame (ScrubHandoff) ---
    private val handoff = ScrubHandoff()
    /** The scrub's seek and how it stands (RealMode waits on it). */
    var handoffView by androidx.compose.runtime.mutableStateOf(handoff.view)
        private set
    /** Frames handed to the screen are passed on only while one could be the receipt. */
    @Volatile private var handoffListening = false
    /** The chain's finished frames are passed on only while one's picture is awaited ([ScrubHandoff.drawn]). */
    private var frameOwner: FrameRateEffect? = null
    // A repick or a fallback keeps the same UI request but must wait for its own frames.
    private class Attempt(val request: Int)
    @Volatile private var handoffAttempt = Attempt(0)
    /**
     * The composition (and player) the frames come from: a new one with every setComposition and every new player – a
     * frame reported under an older one is never a receipt for a pick started for the new one.
     */
    @Volatile private var compositionGen = 0
    /** Test builds: until this uptime (ms), no frame is the scrub's receipt (bridge scrub_block). */
    @Volatile var blockReceiptsUntil = 0L
    private var handoffSince = 0L
    /** The scrub's own seek is under way (its plain seek doesn't call it off). */
    private var scrubSeeking = false
    private fun nowMs() = android.os.SystemClock.uptimeMillis()
    private val handoffTick = Runnable { if (handoff.tick(nowMs())) noteHandoff(); publishHandoff() }

    private fun publishHandoff(newAttempt: Boolean = false) {
        val v = handoff.view
        if (v.phase == ScrubHandoff.Phase.CONFIRMED && handoffView.phase != ScrubHandoff.Phase.CONFIRMED) noteHandoff()
        handoffView = v
        if (newAttempt || handoffAttempt.request != v.request) handoffAttempt = Attempt(v.request)
        handoffListening = handoff.listening
        installReceipt()
        main.removeCallbacks(handoffTick)
        handoff.deadline()?.let { main.postAtTime(handoffTick, it) }
    }

    /** The chain waits for the GPU and reports its frames only while a hand-over listens: the landing's, or the drag's. */
    private fun installReceipt() {
        frameOwner?.receipt = when {
            handoff.awaitsDrawn -> receipt(handoffAttempt, compositionGen, playOriginUs, clockOwner)
            awaitsDrag -> dragReceipt(dragGeneration, playOriginUs)
            else -> null
        }
    }

    /** Pictures finished on the surface since the drag began to wait for one ([awaitsDrag]). */
    val dragDrawn = DrawnFrames()
    /** During a drag the still covers a player that is to take over (RealMode): its finished pictures are reported. */
    var awaitsDrag = false
        set(value) {
            if (field == value) return
            field = value
            resetDrag()
            installReceipt()
        }
    private var dragGeneration = 0
    private fun resetDrag() = synchronized(dragDrawn) {
        dragGeneration++
        dragDrawn.clear()
    }
    private fun dragReceipt(generation: Int, origin: Long) =
        androidx.media3.effect.KlippPrecision.FrameReceipt { pts, _, done ->
            synchronized(dragDrawn) {
                if (generation == dragGeneration && awaitsDrag && !disposed) dragDrawn.add(pts + origin, done)
            }
        }

    private fun detachFrames() {
        frameOwner?.receipt = null
        frameOwner = null
        resetDrag()
        synchronized(MainFrames.released) {
            activeClock = null
            MainFrames.dropClock(clockOwner)
        }
    }

    private fun noteHandoff() = se.gendut.klipp.CrashReport.note(
        "scrub frame %s after %d ms (request %d)".format(java.util.Locale.ROOT, handoff.phase.name.lowercase(), nowMs() - handoffSince, handoff.request))

    /**
     * The scrub's seek to [sec]: a request of its own – its frame on the screen ends it ([handoffView], see
     * [ScrubHandoff]). Returns its id.
     */
    fun scrubSeek(sec: Double): Int {
        if (disposed) return handoffView.request
        endDrag()
        val paused = !wantsPlayback && cutFps > 0.0 && needsBasePick(sec)
        handoffSince = nowMs()
        val slot = slotUsOf(sec)
        val id = handoff.begin(slot, Math.round(1e6 / cutFps.coerceAtLeast(1.0)), paused, handoffSince, pickWorstMs,
            compositionGen, firstSlot = CutSeek.firstSlot(slot, cuts))
        if (!hasContent) handoff.cancel()
        else {
            scrubSeeking = true
            try { seek(sec) } finally { scrubSeeking = false }
        }
        publishHandoff()
        return id
    }

    /** The timeline time (µs) of the frame slot [sec] lies in (as the paused pick and the export count slots). */
    private fun slotUsOf(sec: Double): Long {
        val fps = cutFps.coerceAtLeast(1.0)
        return FrameGrid(fps).timeOf(Math.round(inside(sec) * fps))
    }

    /** The scrub is over without its frame: play, another project, the view closed. */
    fun cancelHandoff() { handoff.cancel(); publishHandoff() }

    // Bind identity and time origin before the GL thread starts drawing.
    private fun receipt(attempt: Attempt, composition: Int, origin: Long, owner: Any) =
        androidx.media3.effect.KlippPrecision.FrameReceipt { pts, present, done ->
            main.post {
                if (!disposed && owner === activeClock && composition == compositionGen && attempt === handoffAttempt &&
                    handoff.drawn(attempt.request, composition, pts + origin, present, done)) publishHandoff()
            }
        }

    /** The main player's frames handed to its view: for the layers (MainFrames) and as the scrub's receipt. */
    private var clockOwner = Any()
    private var activeClock: Any? = null
    private fun frameMetadata(owner: Any) = object : androidx.media3.exoplayer.video.VideoFrameMetadataListener {
        override fun onVideoFrameAboutToBeRendered(presentationTimeUs: Long, releaseTimeNs: Long, format: androidx.media3.common.Format, mediaFormat: android.media.MediaFormat?) {
            // The old decoder may still be running until the surface has moved. Its timestamps
            // must neither drive the new layers nor acknowledge a seek in the new player.
            val attempt = handoffAttempt
            val composition: Int
            val t: Long
            synchronized(MainFrames.released) {
                if (activeClock !== owner) return
                if (MainFrames.ownsClock(owner)) {
                    MainFrames.released.onVideoFrameAboutToBeRendered(presentationTimeUs, releaseTimeNs, format, mediaFormat)
                }
                if (!handoffListening) return
                if (se.gendut.klipp.BuildConfig.TEST_HOOKS && android.os.SystemClock.uptimeMillis() < blockReceiptsUntil) return
                composition = compositionGen
                t = presentationTimeUs + playOriginUs
            }
            val reported = System.nanoTime()
            main.post {
                if (activeClock !== owner || compositionGen != composition || attempt !== handoffAttempt) return@post
                val request = attempt.request
                val ok = handoff.released(request, composition, t, releaseTimeNs, reported)
                if (CutTrace.on) CutTrace.log("handoff", "frame t=$t release=${releaseTimeNs - reported} ns ahead req=$request comp=$composition → ${if (ok) "receipt" else "not this request's frame"} (${handoff.phase})")
                if (ok) publishHandoff()
            }
        }
    }
    private var renderedFirstFrame = false
    /** The player has shown a frame since the composition was built (otherwise the app shows a still instead of black). */
    var frameShown by androidx.compose.runtime.mutableStateOf(false)
        private set
    /**
     * The surface holds a frame of this playback's: set by the first frame shown, kept over a rebuild (the surface keeps
     * its last frame until the new composition's first) – off when the surface is attached anew (RealMode). While it is
     * on, an unfinished preview never covers it: a paused rebuild (a clip moved, a pre-render ready) blinked black.
     */
    var surfaceHeld by androidx.compose.runtime.mutableStateOf(false)
        private set

    // A monitor can be replaced while its player stays READY. A late disposal belongs only to its own surface.
    private var monitorOwner: Any? = Any()
    private var trackedSurface = true
    internal fun monitorAttached(owner: Any, tracked: Boolean = true) {
        if (disposed) return
        monitorOwner = owner
        trackedSurface = tracked
        surfaceHeld = false
        scheduleAssumption(player.playbackState)
    }

    internal fun monitorDetached(owner: Any) {
        if (monitorOwner !== owner) return
        monitorOwner = null
        surfaceHeld = false
        main.removeCallbacks(assumeShown)
    }

    /**
     * Paused, built again for another grade alone (a film changed, an undo): the surface has this very place, and goes from
     * the grade before to the new one by itself. A still of the new grade in between was seen as a blink – the player tells
     * of its first frame a moment before that is on the screen, and the still gave way to the old grade for one picture.
     * Off when no frame can be counted on (an error, the pick given up, another place): the still is needed then.
     */
    var surfaceWaits by androidx.compose.runtime.mutableStateOf(false)
        private set
    /** Counted up for every frame the player shows after a seek/reload. */
    var framesShown by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    /**
     * Play was pressed before the player showed its first frame after a build: it starts once that frame is out (or after
     * [FIRST_FRAME_WAIT_MS]). Started at once, a player built a moment before stood still for good with 4K APV originals
     * at 25 % (vivo: 3 of 3 starts within 0.1 s of a rebuild – READY and "playing", the position frozen, every reload the
     * same; 0.2 s later always played).
     */
    var startPending = false
        private set
    val wantsPlayback: Boolean get() = player.playWhenReady || startPending
    private var videoExpected = true
    private var deferredPlay: Runnable? = null

    private fun cancelStart() {
        deferredPlay?.let { main.removeCallbacks(it) }
        deferredPlay = null
        startPending = false
    }

    // Only the latest composition may resume. Do not start a new mix session
    // or reset the retry budget when a running composition is replaced.
    private fun playWhenPrepared() {
        cancelStart()
        if (!videoExpected || renderedFirstFrame) { player.play(); return }
        val owner = player
        val generation = compositionGen
        startPending = true
        val task = object : Runnable {
            override fun run() {
                if (deferredPlay !== this || disposed || owner !== player || generation != compositionGen || dead) return
                cancelStart()
                if (shownProject == mixToken()) owner.play()
            }
        }
        deferredPlay = task
        main.postDelayed(task, FIRST_FRAME_WAIT_MS)
    }

    private var pendingReload: Runnable? = null

    private fun cancelReload() {
        pendingReload?.let { main.removeCallbacks(it) }
        pendingReload = null
    }

    /** Finish cleanup before the callback, which may itself start a new player. */
    private fun reportPlaybackFailure(message: String) {
        cancelReload()
        cancelStart()
        player.pause()
        onError(message)
    }

    private fun reloadAfterError(position: Double, delayMs: Long = 0) {
        val failed = player
        val generation = compositionGen
        val task = object : Runnable {
            override fun run() {
                if (pendingReload !== this) return
                pendingReload = null
                if (disposed || failed !== player || generation != compositionGen || !dead) return
                if (shownProject != mixToken()) {
                    cancelStart()
                    player.pause()
                    return
                }
                // paused, the target as it is now: an error inside a rebuild comes before its pick, and a later seek wins
                reload(pausedSec?.takeUnless { wantsPlayback } ?: position)?.let { reportPlaybackFailure(Str.t(R.string.playback_error, it)) }
            }
        }
        pendingReload = task
        main.postDelayed(task, delayMs)
    }
    private val FIRST_FRAME_WAIT_MS = 1500L

    /**
     * Pause, a pending start included. [atSec]: the playhead where it pauses as the app has it (F68: a start from there is
     * a pause and play on; the player's own position otherwise) – the very value the next start is given if nothing
     * moves it, not the player's position a frame later.
     */
    fun pause(atSec: Double? = null) {
        if (disposed) return
        Occlusion.clear()
        // (F68: where the sound paused – a start from anywhere else, or after a sound changed, is a new one: see [start])
        mixStarts.paused(atSec ?: positionSec(), mixPreview.liveChanges)
        cancelStart()
        player.pause()
    }

    private fun awaitingPicture() = !disposed && hasContent && !dead && monitorOwner != null &&
        (!frameShown || (trackedSurface && !surfaceHeld))

    private fun scheduleAssumption(state: Int) {
        main.removeCallbacks(assumeShown)
        if (state == androidx.media3.common.Player.STATE_READY && awaitingPicture())
            main.postDelayed(assumeShown, FIRST_FRAME_WAIT_MS)
    }

    /** If the phone never reports the first frame, end the wait. Reattaching alone is not another frame. */
    private val assumeShown = Runnable {
        if (awaitingPicture() && player.playbackState == androidx.media3.common.Player.STATE_READY) {
            if (!frameShown) framesShown++
            frameShown = true
            surfaceHeld = trackedSurface
        }
    }

    /** Diagnostics (the cut trace): what the sequence's own player does with its renderers around an item boundary. */
    private val traced = java.util.Collections.newSetFromMap(java.util.WeakHashMap<ExoPlayer, Boolean>())
    private fun traceRenderers() {
        if (!CutTrace.on) return
        for ((i, p) in androidx.media3.transformer.KlippPlayerOptions.sequencePlayers(player).withIndex())
            if (traced.add(p)) { p.addAnalyticsListener(RendererTrace(i)); CutTrace.log("seq", "$i traced") }
    }

    // must be created before the player below
    private var listener: androidx.media3.common.Player.Listener = newListener()

    private fun newListener(): androidx.media3.common.Player.Listener = object : androidx.media3.common.Player.Listener {
        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            if (listener !== this || disposed || !hasContent) return
            cancelReload()
            main.removeCallbacks(assumeShown)
            lastKey = null // force a reload on the next play
            // Media3 1.11's CompositionPlayer never clears an error: it stays idle forever, and
            // prepare() or a new composition does not help (only one frame showed, then it stood still).
            // The next reload therefore switches to a new player.
            dead = true
            surfaceWaits = false
            // paused, the player may stand in a pick's pre-roll before the playhead: reload at the playhead itself
            val pos = pausedSec?.takeUnless { wantsPlayback } ?: positionSec()
            // the innermost cause: the composition player hands on the sequence player's error, which wraps the exception
            // thrown (the note showed only where it was wrapped)
            val cause = generateSequence<Throwable>(error) { t -> t.cause?.takeIf { it !== t } }.last()
            lastError = error.errorCodeName + ": " + (error.cause?.message ?: error.message) + where(cause)
            se.gendut.klipp.CrashReport.note("player error: $lastError\n  cause: $cause\n" + cause.stackTrace.take(16).joinToString("\n") { "  at $it" })
            val code = error.errorCode
            // the phone took the codec back: nothing is wrong with the file or the tone mapping. The background jobs let go
            // of theirs, and the player is made again a moment later (F0928)
            if (CodecLoss.seen(code, CodecLoss.errorsOf(error), nowMs())) {
                BackgroundWork.codecLost()
                lossRetry.next()?.let { reloadAfterError(pos, it); return }
            }
            // A codec may time out in queue/dequeue, leaving it unusable even
            // though the file is valid. Retry once per user start, not per
            // rendered frame (a damaged stream could repeatedly fail later).
            if (codecRetry.take(code, cause)) {
                reloadAfterError(pos)
                return
            }
            val toneMapping = hdrMode == androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC ||
                hdrMode == androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
            when (PlayerErrorStep.of(code, timeoutRetried, toneMapping && !hdrCodecFailed, !look.isNeutral && look.tetra)) {
                PlayerErrorStep.RELOAD -> {
                    timeoutRetried = true
                    reloadAfterError(pos)
                }
                PlayerErrorStep.OTHER_TONE_MAPPING -> {
                    hdrCodecFailed = true
                    reloadAfterError(pos)
                }
                PlayerErrorStep.PLAIN_LUT -> {
                    look = look.copy(tetra = false)
                    onLutFallback()
                    reloadAfterError(pos)
                }
                PlayerErrorStep.TELL_DECODER -> reportPlaybackFailure(Str.t(R.string.playback_decoder_failed))
                PlayerErrorStep.TELL -> reportPlaybackFailure(Str.t(R.string.playback_error, Reasons.short(error.cause?.message ?: error.errorCodeName)))
            }
        }

        override fun onRenderedFirstFrame() {
            if (listener !== this || disposed || dead || !hasContent || monitorOwner == null) return
            // While paused there is no moving clock to reset the fallback.
            // A successful frame separates two independent paused failures.
            if (!wantsPlayback) timeoutRetried = false
            renderedFirstFrame = true
            frameShown = true
            surfaceHeld = trackedSurface
            framesShown++
            main.removeCallbacks(assumeShown)
            firstFrameAt = android.os.SystemClock.elapsedRealtime()
            CutTrace.log("firstFrame", "layer=main pos=${player.currentPosition}")
            deferredPlay?.let { main.removeCallbacks(it); main.post(it) }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (listener !== this || disposed) return
            CutTrace.log("isPlaying", "layer=main $isPlaying pos=${player.currentPosition}")
            if (isPlaying) { traceRenderers(); PlaybackMargin.begin() }
            else {
                // the stretch just played: chunks the live preview didn't keep up with are rendered ahead (see PlaybackMargin)
                val late = PlaybackMargin.end()
                if (late.isNotEmpty()) {
                    val slow = PlaybackMargin.lateIn(renderChunks.filter { !RenderCache.isReady(it) }.map { Triple(it.a, it.b, it.hash) }, late, playOriginUs)
                    if (slow.isNotEmpty()) { CutTrace.log("margin", "slow chunks ${slow.size} from ${late.size} late frames"); RenderCache.markSlow(PlaybackMargin.withLayerNeighbors(renderChunks, slow, renderUpper)) }
                }
            }
        }

        override fun onPositionDiscontinuity(old: androidx.media3.common.Player.PositionInfo, new: androidx.media3.common.Player.PositionInfo, reason: Int) {
            if (listener !== this || disposed) return
            CutTrace.log("discontinuity", "layer=main reason=$reason ${old.positionMs} -> ${new.positionMs}")
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (listener !== this || disposed) return
            CutTrace.log("state", "layer=main $playbackState pos=${player.currentPosition}")
            scheduleAssumption(playbackState)
        }
    }

    /** Muted while a voice-over is recorded (the program audio must not get into the microphone) – takes precedence over [liveGain]. */
    var recordingMute = false
        set(v) { field = v; applyVolume() }
    /** The volume while dragging an audio clip's level (preview listening). Before [player]: it is created with the volume. */
    var liveGain = 1f
        set(v) { field = v; applyVolume() }
    private fun applyVolume() { player.volume = if (recordingMute) 0f else liveGain }

    /**
     * The preview plays only the bottom image layer (upper layers, titles and captions are drawn by the app
     * on top, see UpperLayers) – one player with Media3's simple video graph.
     */
    var player: CompositionPlayer by androidx.compose.runtime.mutableStateOf(newPlayer())
        private set
    /** The player got an error and cannot play any more (see onPlayerError) – replaced at the next reload. */
    private var dead = false

    /** A new player instead of one that got an error; the program view and the layers follow along (Compose state). */
    private fun replacePlayer(reason: String) {
        main.removeCallbacks(assumeShown)
        frameShown = false
        surfaceHeld = false
        val old = player
        val scrubbing = runCatching { old.isScrubbingModeEnabled }.getOrDefault(false)
        val nextListener = newListener()
        val nextOwner = Any()
        val next = newPlayer(nextListener, nextOwner)
        detachFrames()
        clockOwner = nextOwner
        old.removeListener(listener)
        listener = nextListener
        player = next
        if (scrubbing) runCatching { player.isScrubbingModeEnabled = true }
        dead = false
        se.gendut.klipp.CrashReport.note("playback: new player after $reason")
        // the old one is released after the surface has moved to the new one
        main.post { runCatching { old.release() } }
    }
    /** A timeout or runtime-check error has just been reloaded (once per sustained playback interval – not in a loop). */
    private var timeoutRetried = false
    internal fun onStableProgress() { timeoutRetried = false; lossRetry.reset() }
    @Volatile private var disposed = false
    private val codecRetry = CodecRetry()
    private val lossRetry = CodecLoss.Retry()
    private val playsNow: () -> Boolean = { !disposed && wantsPlayback }
    var onError: (String) -> Unit = {}

    /** Test builds' prototype (TimeMap): the run of the composition playing (null with it off). */
    @Volatile private var timeRun: TimeMap.Run? = null

    /**
     * The playing composition's prototype run was made invalid: none of its frames is shown any more (the frame rule drops
     * them). Paused and built again ONCE – the new plan's decision is the baseline (TimeMap.baselineAfter), a new run that
     * can't be made invalid; the old run stays invalid. An older composition's run is not this one's concern.
     */
    private fun onTimeMapInvalid(r: TimeMap.Run) {
        if (r !== timeRun) return
        se.gendut.klipp.CrashReport.note("playback: TimeMap run ${r.label}#${r.id} invalid (${r.invalid}) – paused, built again in the baseline")
        pause()
        reload(positionSec())
        onError("TimeMap prototype: the attempt was invalid (${r.invalid}) – playback is paused and plays the baseline")
    }
    var hasContent = false
        private set
    private var lastKey: String? = null
    internal val scrubKey get() = lastKey
    private var lastSnapshot: Snapshot? = null
    private var lastUriOf: ((Long) -> Uri?)? = null
    private var times: List<TimeBase> = emptyList()
    private var firstFrameAt = 0L
    private var preparedAt = 0L
    private var lastError: String? = null
    /** Where the error occurred: the first line in Media3 and the first in the app (for the error message). */
    private fun where(t: Throwable): String {
        val st = t.stackTrace
        val lib = st.firstOrNull { it.className.startsWith("androidx.media3") }
        val app = st.firstOrNull { it.className.startsWith("se.gendut") }
        return listOfNotNull(lib, app).joinToString(prefix = " – ", separator = " ← ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            .takeIf { lib != null || app != null } ?: ""
    }

    /** Why the latest build gave nothing to play (shown instead of a silent error). */
    private var buildProblem: String? = null

    /** Diagnostics for the program view (long-press "Program"). */
    /** The parts of the timeline the main player plays from pre-rendered files (diagnostics: which path is seen). */
    @Volatile var renderedRanges: List<ClosedFloatingPointRange<Double>> = emptyList()
        private set

    fun diagnostics(): String = buildString {
        append("path: bottom layer in the player; upper layers, titles and captions drawn by the app\n")
        append("look: ").append(if (look.isNeutral) "none" else LookOrder.describe(lookPath)).append(" [").append(LookOrder.tag(lookPath)).append("]\n")
        append("frames on screen: %d shown, %d dropped late, %d shown late instead\n".format(
            androidx.media3.effect.KlippPrecision.framesShown, androidx.media3.effect.KlippPrecision.framesLate, androidx.media3.effect.KlippPrecision.framesRescued))
        append("player: ").append(when (player.playbackState) { 1 -> "idle"; 2 -> "buffering"; 3 -> "ready"; else -> "ended" })
            .append(if (player.isPlaying) ", playing" else "").append('\n')
        append("hdr: ").append(when (hdrMode) { 1 -> "tone-mapped in the decoder"; 2 -> "tone-mapped with OpenGL"; else -> "no (SDR)" }).append('\n')
        append(VideoPipeline.describe())
        append(NodeCache.describe().trimEnd()).append(", the player reads ${cacheUsage.count { it == ';' }} clips from the cache\n")
        append(DecodeCalibration.describe())
        append(SdrYuvCheck.describe())
        append(Perf.describe(context))
        append("first frame: ").append(if (renderedFirstFrame) "${firstFrameAt - preparedAt} ms" else "none yet").append('\n')
        append("position: ${player.currentPosition} ms\n")
        // the frames' time base (tracked windows, keyframes): interpreted time vs the player's position – should be close
        times.firstOrNull()?.last?.let { (pts, sec, h) ->
            append("time base: frame %.3f s, player %.3f s (stamp %d)\n".format(sec, h / 1e6, pts))
        }
        lastError?.let { append("error: ").append(it).append('\n') }
        buildProblem?.let { append("build: ").append(it).append('\n') }
    }
    var look: Look by androidx.compose.runtime.mutableStateOf(Look.NONE)
    /**
     * The look is drawn on the screen over the whole stacked picture (main player and upper layers together, see
     * GpuGrade.lookRenderEffect) – then the main player is built without it, as the upper layers are.
     */
    var lookOnScreen: Boolean by androidx.compose.runtime.mutableStateOf(false)
    /** Where the look is applied (A15-F32, see LookOrder): for the playback summary and the bridge. */
    var lookPath: LookPath by androidx.compose.runtime.mutableStateOf(LookPath.NONE)
    /** The look the main player itself applies. */
    val playerLook: Look get() = if (lookOnScreen) Look.NONE else look
    var master: Float = 1f
    /**
     * The normalization's raise past the mix's peaks (dB), with its limiter: the continuous mix's alone – the old path
     * plays [master] (the raise that keeps the peaks under the ceiling), so it never clips.
     */
    var masterBoostDb: Float = 0f
    /** The clips' grades (the color mode). */
    var grades: Map<Long, ClipGrade> = emptyMap()
    /**
     * The grades the playing composition was planned with: which player shows a clip hangs on them (a mask or a blend mode
     * keeps it in a layer of its own, see RenderCache.playPlan). The layers over the main player plan with these, never
     * with the newest: those reach the main player a moment later, and in between a clip had two players or none.
     */
    var planGrades by androidx.compose.runtime.mutableStateOf<Map<Long, ClipGrade>>(emptyMap())
        private set
    /**
     * The plan the playing composition was built from (its bottom layer is the main player's; with the pictures covered
     * left out and lone ones in the main player, see [StackCover]): the layers over the main player play its upper layers –
     * the same plan, never one made apart (a size read in between left a clip with two players or none).
     */
    var shownPlan by androidx.compose.runtime.mutableStateOf<LayerPlan?>(null)
        private set
    // A copy can reuse every clip id. Bind the trial to the loaded snapshot, even if the
    // monitor is still holding the previous picture until beforePictureChange lets it go.
    private var routes = BlendRoutes()
    private var snapshotToken: String? = null
    private fun currentSnapshot() = lastSnapshot?.takeIf { mixToken() == snapshotToken }
    /** The clips the playing composition keeps as layers of their own in Normal too ([BlendRoutes]). */
    internal var planApart by androidx.compose.runtime.mutableStateOf<Set<Long>>(emptySet())
        private set
    /** The same for the newest plan (it may still wait for [beforePictureChange]). */
    internal var apart: Set<Long> = emptySet()
        private set
    /** A blend mode was changed lately: its stretch plays live until a refresh after [BlendRoutes.REST_MS]. */
    internal val blendTried: Boolean get() = routes.trying
    /** How long (ms) until a refresh can end the trial of a blend mode ([BlendRoutes.restsIn]). */
    internal val blendRestsIn: Long get() = routes.restsIn(nowMs()) ?: 0L
    /** Raised when a clip is made ready for its first blend mode, or let go of again ([prepareBlend]): its rest is counted anew. */
    internal var blendsPrepared by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    /** A clip is made ready and not let go of ([prepareBlend] with null). */
    internal val blendReady: Boolean get() = routes.ready
    /** Whether a change of players can be hidden behind the old picture right now (set with [beforePictureChange]). */
    internal var canHideChange: () -> Boolean = { false }

    /**
     * The blend modes of clip [id] are on the screen (null: of none): a photo the main player shows alone is made a layer
     * now, behind its own picture, so the first press only changes how it is drawn (see [BlendRoutes.preparable]).
     */
    internal fun prepareBlend(id: Long?, positionSec: Double): String? {
        if (disposed || !hasContent || wantsPlayback || currentSnapshot() == null) return null
        if (id == null) {
            if (!routes.release()) return null
            blendsPrepared++
            return refresh(positionSec)
        }
        if (!blendPreparable(id)) return null
        routes.prepare(id, nowMs())
        blendsPrepared++
        return refresh(positionSec)
    }

    /** Would [prepareBlend] make clip [id] a layer (not one already, a photo, see [BlendRoutes.preparable])? Changes nothing. */
    internal fun blendPreparable(id: Long): Boolean {
        if (disposed || !hasContent || id in routes.apart) return false
        val s = currentSnapshot() ?: return false
        val uriOf = lastUriOf ?: return false
        if (s.sequence?.video.orEmpty().flatMap { it.clips }.none { it.id == id && Stills.isStillFile(uriOf(it.item)) }) return false
        // (both as they play live: a ready render says nothing of the players)
        fun plan(apart: Set<Long>) = PlaybackPlans.routed(s, uriOf, { i -> uriOf(i)?.let { Proxies.videoUri(it) } }, grades, apart, routes.live + id,
            stacksLive = !LookOrder.rendersStack(look)).play
        return BlendRoutes.preparable(id, plan(routes.apart), plan(routes.apart + id)) { Stills.isStillFile(uriOf(it)) }
    }
    private var shownGrades: Map<Long, ClipGrade>? = null
    /** The timeline of the latest build (or of a later one that needed none), see [surfaceWaits]. */
    private var shownSequence: SequenceSnap? = null
    /**
     * The files of the video clips (address and content generation, per media item) the playing composition was built from –
     * as they were then: the resolver handed to [update] answers with the newest links also when asked about an older build.
     */
    private var shownFiles: Map<Long, String?>? = null
    /** The project load ([mixToken]) the player was last updated for: ids, files and times can be alike in a copied project. */
    private var shownProject: String? = null
    internal val sameProjectAsShown get() = snapshotToken == shownProject
    /** The [LutStore.generation] the shown frame was drawn under: another LUT under a name in use needs a new frame. */
    private var shownLuts = -1
    var onLutFallback: () -> Unit = {}
    /** The audio effect chains for the current composition (live controls go here). */
    val fx = FxRegistry()
    /** The chosen HDR tone mapping did not work on the phone – the other one is used (see VideoPipeline.toneMapMode). */
    private var hdrCodecFailed = false
    private var hdrMode = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR
    /** The clips that read the node cache in the latest composition. */
    private var cacheUsage = ""

    private fun newPlayer(listener: androidx.media3.common.Player.Listener = this.listener, owner: Any = clockOwner): CompositionPlayer {
        // one renderer across the items (see LiveCuts; diagnostics: the file diag/prewarm in the app's external files brings
        // back Media3's prewarming, for comparison)
        LiveCuts.oneRenderer = !java.io.File(context.getExternalFilesDir(null), "diag/prewarm").exists()
        // (the next item's effects are set up while the old item's last frame waits for its release, see LiveCuts)
        androidx.media3.effect.KlippPrecision.earlyStreamEnd = LiveCuts.oneRenderer
        return androidx.media3.transformer.KlippPlayerOptions.videoPrewarming(CompositionPlayer.Builder(context), !LiveCuts.oneRenderer)
            // short buffer: fast start after seek and rebuild (see Perf)
            .setLoadControl(Perf.editingLoadControl())
            // the mix is measured where it is played (the level meters follow the sound, see Meters)
            .setAudioSink(MeterSink(androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context).setAudioTrackProvider(ProgramTracks).build()))
            // the program view: 10-bit surface (RGBA_1010102) when the setting is on; the chain computes in floating point (VideoPipeline)
            .setGlObjectsProvider(TenBitGlObjectsProvider(VideoPipeline.displayTenBit))
            // freeze frames read in floating point, the chain's own values (see HoldDecoders); other pictures as Media3 reads them
            .setImageDecoderFactory(HoldDecoders.ImageFactory(context))
            // (F68: the continuous mix's `klippmix://` item; Media3's own default for everything else)
            .setMediaSourceFactory(se.gendut.klipp.engine.mix.MixSourceFactory(context))
            .build().also { it.addListener(listener); it.volume = if (recordingMute) 0f else liveGain; it.setVideoFrameMetadataListener(frameMetadata(owner)) }
    }

    /** The player's position, so the time interpretation can be calibrated should Media3 change time base. */
    fun hint(sec: Double) {
        val us = (sec * 1_000_000).roundToLong()
        for (t in times) t.hintUs = us
    }

    /** Key for what affects playback (clips, positions, sources, properties) – not in/out in the source. */
    private fun keyOf(s: Snapshot, uriOf: (Long) -> Uri?): String =
        // (not the blend modes: the main player plays one layer and never blends. Where one moves a clip between the players
        // the plan's shape in the key says so)
        PlaybackKey.timeline(s, "" + playerLook + master + "/" + masterBoostDb + hdrCodecFailed + LiveGrades.structureKey(BlendRoutes.withoutBlends(grades))) { id -> uriOf(id)?.let { Proxies.videoUri(it) } }

    /** The pre-render chunks at the latest build (for the render bar and the rendering). */
    private var renderUpper: List<Layer> = emptyList()
    @Volatile var renderChunks: List<RenderCache.Chunk> = emptyList()
        private set

    // A monitor can keep the old plan on screen until it has taken the whole picture.
    internal var beforePictureChange: ((LayerPlan, Boolean) -> Boolean)? = null
    internal fun pictureReady(drawn: Boolean) = !videoExpected || (drawn && renderedFirstFrame && frameShown && !picking)
    /** The composition playing now has drawn a frame: the surface no longer holds the one before's. */
    internal val canCopyMonitor get() = !disposed && hasContent && sameProjectAsShown &&
        currentSnapshot() != null && compositionDrawn
    internal val canCopyFrame get() = videoExpected && canCopyMonitor
    internal val compositionDrawn get() = !videoExpected || (renderedFirstFrame && frameShown)
    internal val pictureGeneration get() = compositionGen
    /** The player runs again after a change made while playing (a paused one, or one with nothing to play, always does). */
    internal val runsAgain get() = !player.playWhenReady || player.playbackState == androidx.media3.common.Player.STATE_ENDED || player.isPlaying
    internal val visibleLayers = HashMap<String, () -> Boolean>()

    internal fun resumePictureChange(at: Double, force: Boolean) {
        if (disposed) return
        (if (force) reload(at) else refresh(at))?.let { onError(Str.t(R.string.playback_error, it)) }
    }

    fun update(s: Snapshot, uriOf: (Long) -> Uri?, positionSec: Double, force: Boolean = false): String? {
        if (disposed) return null
        val project = noteSnapshot(s, uriOf)
        prepareSources(s, uriOf)
        // video from the proxy when available (light 1080p), audio from the original
        val videoUri: (Long) -> Uri? = { id -> uriOf(id)?.let { Proxies.videoUri(it) } }
        val plans = routedPlans(s, uriOf, videoUri)
        // (before the change can be put off below: a wait for the file or project before is over in any case)
        val files = s.sequence?.video.orEmpty().flatMap { it.clips }.map { it.item }.distinct().associateWith { id -> uriOf(id)?.let { ScrubFrames.keyOf(it) } }
        val sameSource = files == shownFiles && project == shownProject
        if (!sameSource) surfaceWaits = false
        if (plans.play != null && beforePictureChange?.invoke(plans.play, force) == true) return null
        val mix = adoptPlans(s, uriOf, plans, project)
        val key = rebuildKey(s, uriOf, plans, mix?.uri)
        // the grades' values go directly to the shader passes; only which nodes exist requires a rebuild. (The LUT generation
        // read once, before: one raised while they are published is told by the next refresh, not taken as shown)
        val lutGen = LutStore.generation
        LiveGrades.publish(grades)
        if (!force && key == lastKey && hasContent && project == shownProject) {
            keepShown(s, plans, project, lutGen)
            return null
        }
        val keepsSurface = keepsSurface(s, plans, positionSec, force, sameSource)
        shownGrades = grades
        shownSequence = s.sequence
        shownLuts = lutGen
        return rebuildPlayer(s, uriOf, positionSec, videoUri, Rebuild(plans, mix, project, files, key, keepsSurface))
    }

    /** What one [update] that rebuilds the player goes by. */
    private class Rebuild(
        val plans: PlaybackPlans, val mix: se.gendut.klipp.engine.mix.ContinuousExport.Mix?, val project: String?,
        val files: Map<Long, String?>, val key: String, val keepsSurface: Boolean,
    )

    /** Takes [s] as the latest one; returns its project load. */
    private fun noteSnapshot(s: Snapshot, uriOf: (Long) -> Uri?): String? {
        val project = mixToken()
        if (project != snapshotToken) {
            routes = BlendRoutes()
            snapshotToken = project
        }
        lastSnapshot = s
        cutFps = s.fps
        endSec = s.playable().sequence?.duration ?: 0.0
        lastUriOf = uriOf
        return project
    }

    /** Starts the background work on the sources, and reads what playback takes from them (HDR mode, node cache). */
    private fun prepareSources(s: Snapshot, uriOf: (Long) -> Uri?) {
        // proxy files are already SDR – HDR only if some video clip plays from an HDR original file (already probed)
        // reversed clips: the files that run backwards, likewise in the background
        Reversals.ensure(context, s, uriOf)
        AudioStreams.ensure(context, s, uriOf)
        // rendered sound effects (noise reduction, speech enhance): worked out in the background, the cards show it
        AudioRenders.ensure(context, s, uriOf)
        // the clips' first frame times (their in points on their own frames, see FrameSnap), likewise
        FrameSnap.ensure(context, s) { id -> uriOf(id)?.let { Proxies.videoUri(it) } }
        hdrMode = VideoPipeline.toneMapMode(CompositionBuilder.anyHdr(context, s) { id -> uriOf(id)?.takeUnless { Proxies.enabled && Proxies.hasProxy(it) } }, hdrCodecFailed)
        MainFrames.hdrMode = hdrMode
        // the freeze frames (images from the originals, made for this tone mapping) are extracted in the background; playback is rebuilt when they are ready
        FrameHolds.ensure(context, FrameHolds.previewHoldsOf(s, uriOf), hdrMode)
        // which clips read the node cache (and which file): if it changes the player is rebuilt
        cacheUsage = NodeCache.usage(s, grades, uriOf)
    }

    private fun routedPlans(s: Snapshot, uriOf: (Long) -> Uri?, videoUri: (Long) -> Uri?): PlaybackPlans {
        // pre-rendered chunks (played from their files – if which exist changes, the player is rebuilt) and what plays:
        // transitions as cuts, each one pre-rendered in its place once it is ready all over (see PlaybackPlans)
        // (a blend mode being tried out moves no picture between the players, see BlendRoutes)
        routes.update(grades, s.sequence?.video.orEmpty().flatMap { it.clips }.mapTo(HashSet()) { it.id }, nowMs(), wantsPlayback)
        // (the layer's decoder is needed from the first press on: the jobs that hold codecs stop before the new plan
        // starts it, and go on once the picture has been built without the trial)
        BackgroundWork.busy = playsNow
        if (blendTried) BackgroundWork.trying(true)
        else if (BackgroundWork.trying) main.post { if (!disposed && !blendTried) BackgroundWork.trying(false) }
        val plans = PlaybackPlans.routed(s, uriOf, videoUri, grades, routes.apart, routes.live, stacksLive = !LookOrder.rendersStack(look))
        apart = plans.apart
        return plans
    }

    /** The timeline as [plans] has it (pre-renders, cuts, freeze edges); returns the continuous mix, if it is ready. */
    private fun adoptPlans(s: Snapshot, uriOf: (Long) -> Uri?, plans: PlaybackPlans, project: String?): se.gendut.klipp.engine.mix.ContinuousExport.Mix? {
        val chunks = plans.chunks
        renderUpper = plans.planned?.plan?.layers.orEmpty().dropLast(1)
        renderChunks = chunks
        // (F68, test builds: the preview's continuous mix when its order is ready, the old path – and why – until then)
        val mix = mixPreview.update(s, uriOf, project, master, masterBoostDb)
        // (asked at each start: a freeze frame's video may be made only after this)
        edges = { CutSeek.edgesOf(s, plans.play?.layers?.lastOrNull(), audio = mix?.uri == null) { g ->
            // (not measured with one renderer: a freeze frame shown as an image until its video is made; and Media3's own
            // prewarming, where the standstill was)
            !LiveCuts.oneRenderer || when (val src = g.src) {
                is SegSrc.Still -> !HoldVideos.playable(uriOf(src.item), src.sec, src.pick, g.dur)
                is SegSrc.Media -> false
            }
        } }
        stallEdges = CutSeek.edgesOf(s, plans.play?.layers?.lastOrNull(), audio = mix?.uri == null) { true }
        cuts = plans.cuts
        monitorBase = plans.play?.layers?.lastOrNull()
        return mix
    }

    /** Everything that takes a new player when it changes. */
    private fun rebuildKey(s: Snapshot, uriOf: (Long) -> Uri?, plans: PlaybackPlans, mixUri: Uri?): String =
        "#mix" + (mixUri ?: mixPreview.state) + "#render" + plans.usedFiles + keyOf(s, uriOf) + "#hdr" + hdrMode + "#cache" + cacheUsage + "#preview" + VideoPipeline.previewShort + "/" + VideoPipeline.renderFull + "#dc" + DecodeCalibration.stamp + "#snap" + FrameSnap.revision + "#holds" + FrameHolds.revision + "#hv" + HoldVideos.revision + "#rev" + Reversals.revision + "#ar" + AudioRenders.revision + "#as" + AudioStreams.revision + "#cl" + ChannelLayouts.revision + "#src" + SourceIds.revision +
            // the film's reference and the preview's downscale follow the sources' sizes: a size that came late rebuilds
            "#sizes" + SourceSizes.revision + 
            // which picture each player plays (a grade can move a clip between them: a blend mode, a mask, stabilization)
            "#plan" + StackCover.shape(plans.play) + (if (CompositionBuilder.testUnscaledFilm) "#unscaled" else "") +
            // (test builds' prototype: its decision – switched, waiting freeze frames made, a baseline after an invalid run)
            (if (TimeMap.enabled) "#tm" + plans.planned?.plan?.timeMap?.reason else "")

    /** An [update] with the same structure as what is shown: the player is kept. */
    private fun keepShown(s: Snapshot, plans: PlaybackPlans, project: String?, lutGen: Int) {
        // same structure: the chains get the engine's current parameter values (undo, released controls …)
        fx.sync(s.sequence?.audio?.flatMap { it.clips }.orEmpty(), s.sequence?.audio.orEmpty())
        // changed grade: a new frame is enough (if it is already playing the change shows directly). A seek to
        // exactly the same position is ignored – hence 1 ms forward, the same frame
        // (a blend mode alone changes no frame of the player's: no seek, whose flush the next press would run into)
        if (!wantsPlayback && (lutGen != shownLuts || !BlendRoutes.samePicture(shownGrades, grades))) nudge()
        shownGrades = grades
        shownSequence = s.sequence
        // (not [shownFiles]: nothing was built, the player goes on with the files it has)
        shownProject = project
        shownLuts = lutGen
        planGrades = grades
        planApart = plans.apart
        if (shownPlan != plans.play) shownPlan = plans.play
    }

    /** Is the rebuilt player's picture the shown one but for its grade – the surface then keeps it until the new one is there. */
    private fun keepsSurface(s: Snapshot, plans: PlaybackPlans, positionSec: Double, force: Boolean, sameSource: Boolean): Boolean =
        // (a build under way for the grade before this one: its place is still the surface's)
        !force && !dead && hasContent && surfaceHeld && !wantsPlayback && sameSource &&
            (if (frameShown) shownGrades != grades else surfaceWaits) && shownSequence == s.sequence &&
            // (layers above change on surfaces of their own, at another moment: the still hides that)
            shownPlan?.needsCompositor == false && plans.play?.needsCompositor == false &&
            slotUsOf(pausedSec ?: positionSec()) == slotUsOf(positionSec)

    private fun rebuildPlayer(s: Snapshot, uriOf: (Long) -> Uri?, positionSec: Double, videoUri: (Long) -> Uri?, next: Rebuild): String? {
        val plans = next.plans
        val mix = next.mix
        // Preview: Media3's CompositionPlayer does not support multiple video layers yet (only export does),
        // so the player shows the bottom layer and the app puts upper layers, titles and captions on top.
        // the old chains are released when the new composition has taken over (the audio thread can run them a while
        // longer); if the rebuild fails they are kept
        val oldChains = fx.takeAllByClip()
        val freeOld: () -> Unit = { val l = oldChains.values.flatten(); main.postDelayed({ fx.free(l) }, 3000) }
        val keepOld: () -> Unit = { val l = fx.swapBack(oldChains); main.postDelayed({ fx.free(l) }, 3000) }
        se.gendut.klipp.CrashReport.note("playback building: ${s.sequence?.video?.sumOf { it.clips.size } ?: 0} video clips, hdr=$hdrMode, proxy=${Proxies.enabled}, speed=${s.sequence?.video?.flatMap { it.clips }?.map { it.speed }?.filter { kotlin.math.abs(it - 1.0) > 0.001 }?.distinct()}")
        val built = runCatching { CompositionBuilder.buildFull(s, uriOf, playerLook, master, overlays = false, forceSingle = true, grades = grades, fx = fx, meters = true, hdrMode = hdrMode, videoUriOf = videoUri, liveGrades = true, nodeCache = true, previewShort = VideoPipeline.previewShort,
            outShort = s.sequence?.let { VideoPipeline.playerShortFor(it.width, it.height) } ?: VideoPipeline.previewShort,
            planTransform = plans::transform, transitions = false, pick = pick, liveLevel = liveLevel, planned = plans.planned, continuous = mix) }.getOrElse {
            keepOld()
            // never an empty error: without text it looked like everything went fine (and then "nothing to play")
            buildProblem = "${it.javaClass.simpleName}: ${it.message ?: Str.t(R.string.playback_no_message)}${where(it)}"
            se.gendut.klipp.CrashReport.note("playback could not be built: $buildProblem\n${it.stackTraceToString().take(1500)}")
            return buildProblem
        }
        cancelReload()
        main.removeCallbacks(assumeShown)
        if (built == null) {
            showEmpty(s, uriOf, next, freeOld)
            return null
        }
        return startBuilt(built, s, positionSec, next, freeOld, keepOld)
    }

    /** Nothing to play on this timeline. */
    private fun showEmpty(s: Snapshot, uriOf: (Long) -> Uri?, next: Rebuild, freeOld: () -> Unit) {
        detachFrames()
        cancelHandoff()
        freeOld()
        timeRun = null
        val clips = s.sequence?.video?.flatMap { it.clips }?.filter { it.text == null }.orEmpty()
        val missing = clips.count { uriOf(it.item) == null }
        buildProblem = if (clips.isEmpty()) null else Str.p(R.plurals.playback_clips_missing_file, clips.size, clips.size, missing)
        se.gendut.klipp.CrashReport.note("playback empty: ${buildProblem ?: "no clips"}")
        cancelStart()
        // The drained player may still deliver callbacks after this timeline is filled again.
        if (hasContent) dead = true
        hasContent = false
        frameShown = false
        surfaceHeld = false
        surfaceWaits = false
        lastKey = next.key
        planGrades = grades
        planApart = next.plans.apart
        shownPlan = null
        // Media3 stop retains playWhenReady. A future timeline has no pending Play.
        player.pause()
        player.stop()
    }

    /** The player made ready for [built], the composition about to be set. */
    private fun readyPlayerFor(built: CompositionBuilder.Built, positionSec: Double, project: String?) {
        cancelStart()
        if (dead) replacePlayer(if (lastError == null) "a player standing still" else "error ($lastError)")
        else if (shownProject != project && (shownProject != null || hasContent)) replacePlayer("project change")
        if (player.playWhenReady) player.pause()
        videoExpected = built.hasVideo
        renderedRanges = built.plan?.rendered.orEmpty()
        times = built.times
        preparedAt = android.os.SystemClock.elapsedRealtime()
        renderedFirstFrame = false
        frameShown = false
        surfaceWaits = false
        hint(positionSec)
        pick.clear(); pausedSec = null; picking = false
    }

    /** The mix's output settings and the clocks of the new composition. */
    private fun prepareOutput(built: CompositionBuilder.Built, s: Snapshot) {
        // the mix at the project's sample rate: Media3 took the first input's, a gap's silence at 44.1 kHz whenever a
        // track began with one – every clip was resampled to it, the output back to the phone's 48 kHz, and the
        // fast audio path was refused (see KlippAudio)
        // (diagnostics: the file diag/nolowlatency – the program track without the low-latency request)
        ProgramTracks.lowLatency = !java.io.File(context.getExternalFilesDir(null), "diag/nolowlatency").exists()
        // (diagnostics: the file diag/mixfirst in the app's external files – Media3's own choice, the first input's rate)
        androidx.media3.transformer.KlippAudio.playbackMixSampleRate =
            if (java.io.File(context.getExternalFilesDir(null), "diag/mixfirst").exists()) androidx.media3.common.Format.NO_VALUE
            else s.sequence?.sampleRate?.takeIf { it > 0 } ?: 48_000
        frameOwner?.receipt = null
        frameOwner = built.frameOwner
        synchronized(MainFrames.released) {
            compositionGen++
            playOriginUs = Math.round((built.plan?.origin ?: 0.0) * 1e6)
            activeClock = clockOwner
            MainFrames.startClock(clockOwner, playOriginUs, times.firstOrNull())
        }
        resetDrag()
        installReceipt()
        // (test builds' prototype: the run of what plays now – made invalid, playback is paused and built again once)
        timeRun = built.run
        built.run?.whenInvalid { r -> main.post { onTimeMapInvalid(r) } }
    }

    private fun startBuilt(
        built: CompositionBuilder.Built, s: Snapshot, positionSec: Double, next: Rebuild, freeOld: () -> Unit, keepOld: () -> Unit,
    ): String? {
        val plans = next.plans
        val mix = next.mix
        val project = next.project
        var handed = false
        return try {
            val wasPlaying = wantsPlayback && shownProject == project
            readyPlayerFor(built, positionSec, project)
            prepareOutput(built, s)
            val atMs = CutSeek.ms(inside(positionSec), cuts, cutFps, wasPlaying)
            // (F68: rebuilt while playing, the new composition's seek to where it plays is the sound going on – the session
            // the user started goes on with it, a new order's first one is the user's; silent until the playhead still if
            // its start's pre-roll goes on. Paused, the next start says)
            if (wasPlaying && mix?.uri != null) mixPreview.start(listOf(atMs), false, preRollTo)
            player.setComposition(built.composition, atMs)
            // scrubbing mode only applies to the players that existed when it was turned on – the new ones (new build) get it too
            if (player.isScrubbingModeEnabled) { player.isScrubbingModeEnabled = false; player.isScrubbingModeEnabled = true }
            handed = true
            // (not before: after a build that failed the surface still has the files before)
            shownFiles = next.files
            shownProject = project
            // (from here the main player plays the new plan: the layers over it take the same one)
            planGrades = grades
            planApart = plans.apart
            shownPlan = plans.play
            player.prepare()
            hasContent = true
            if (wasPlaying) playWhenPrepared()
            // paused: the slot's frame, as the export has it (the start position above shows the first frame after it)
            if (!wasPlaying) pausedSeek(positionSec)
            // (only with a pick under way: its own time limit ends the wait if no frame comes)
            surfaceWaits = next.keepsSurface && picking
            buildProblem = null
            lastKey = next.key
            freeOld()
            null
        } catch (e: Exception) {
            // if the player got the new chains they are in use – then the old ones can be released
            if (handed) freeOld() else keepOld()
            lastKey = null
            buildProblem = "${e.javaClass.simpleName}: ${e.message ?: Str.t(R.string.playback_no_message)}${where(e)}"
            se.gendut.klipp.CrashReport.note("playback could not be started: $buildProblem\n${e.stackTraceToString().take(1500)}")
            buildProblem
        }
    }

    /** Rebuilds only if something affecting playback changed (look, grades, master). */
    fun refresh(positionSec: Double): String? = rebuild(positionSec, force = false)

    private fun rebuild(positionSec: Double, force: Boolean): String? {
        if (disposed) return null
        val s = currentSnapshot() ?: run {
            surfaceWaits = false
            return null
        }
        val u = lastUriOf ?: return null
        return update(s, u, positionSec, force)
    }

    private var attached = false
    /** The video surface has been attached (the program view is shown). The first time no reload is needed. */
    fun onSurfaceAttached(positionSec: Double) {
        if (disposed) return
        if (!attached) { attached = true; if (hasContent) return }
        reload(positionSec)
    }

    /** Frames given to the video decoders so far (they work: see [BufferingWatch]); -1 = can't be told. */
    internal fun decoderWork(): Long = runCatching {
        androidx.media3.transformer.KlippPlayerOptions.sequencePlayers(player).sumOf { p ->
            p.videoDecoderCounters?.let { it.ensureUpdated(); it.queuedInputBufferCount.toLong() } ?: 0L
        }
    }.getOrDefault(-1L)

    /** The seeks asked for so far (not the stall watch's own): after one, the player gets time before it counts as stuck. */
    internal var seeksAsked = 0
        private set

    /**
     * The first try at a stall: the picture a frame on (at least 40 ms), its seek's flush and new reading freeing the
     * player; the sound's session goes on (the picture's own seek, not a start). Not to the same place: a seek to the
     * player's own millisecond is ignored. One seek, not away and back: the composition player holds the second until a
     * frame of the first is out. False: no room for it (the timeline's end) – rebuild instead.
     */
    internal fun nudgeOn(): Boolean {
        if (disposed || !hasContent || !player.playWhenReady) return false
        if (runCatching { player.isScrubbingModeEnabled }.getOrDefault(false)) runCatching { player.isScrubbingModeEnabled = false }
        val now = player.currentPosition
        val to = seekMs(CutSeek.stallTarget(now / 1000.0, maxOf(0.04, 1.0 / cutFps.coerceAtLeast(1.0)), stallEdges))
        if (to <= now) return false
        seekTrace("stall: $now → $to ms")
        player.seekTo(to)
        return true
    }

    /**
     * Paused, and no frame came of two seeks to [positionSec]: a new player. The composition built again on the same one
     * stood just as still, at every place and every try – for minutes, until Play's own stall watch replaced it 4 s after
     * the press (the vivo, two 4K APV clips with film). The new one showed its frame at once.
     */
    internal fun renew(positionSec: Double): String? {
        if (disposed || !hasContent) return null
        dead = true
        lastError = null
        return reload(positionSec)
    }

    internal fun endDrag() {
        if (!disposed && player.isScrubbingModeEnabled) player.isScrubbingModeEnabled = false
    }

    /** The drag's own seek, on and on: Media3's scrubbing mode runs the newest once the one before has shown its frame. */
    internal fun dragSeek(sec: Double) {
        if (disposed || !hasContent || wantsPlayback) return
        if (handoff.awaitsDrawn) cancelHandoff()
        hint(sec)
        Occlusion.clear()
        coveredCuts?.resetBackdrop()
        val held = pick.active && !pick.dragging
        pick.drag(); pausedSec = null; picking = false; main.removeCallbacks(pickTimeout)
        val at = inside(sec)
        val grid = FrameGrid(cutFps)
        val slot = Math.round(at * cutFps)
        val ms = if (CutSeek.firstSlot(grid.timeOf(slot), cuts)) seekMs(at)
            else (grid.dragStartUs(slot) + FrameGrid.LEAD_US) / 1000
        if (!player.isScrubbingModeEnabled) player.isScrubbingModeEnabled = true
        if (held && ms == player.currentPosition) player.seekTo(ms + 1)
        player.seekTo(ms)
    }

    /** Rebuild both the video renderer and continuous mix at the same position.
     * update() carries playWhenReady across the replacement and registers the mix seek. */
    internal fun recoverBuffering(): String? {
        if (disposed || !hasContent || !player.playWhenReady) return null
        val at = positionSec()
        dead = true
        lastError = null
        return reload(at)
    }

    /** Reloads with the latest timeline (e.g. when the video surface is attached again). */
    fun reload(positionSec: Double): String? = rebuild(positionSec, force = true)

    /** Start playback robustly: reloads after errors, wakes the player from the idle and ended states. */
    /**
     * A new frame at the same place (changed grade while the player stands still): a seek one millisecond forward and
     * the next time back – a seek to exactly the same position is ignored, and always forward would drift away from
     * the playhead after many changes.
     */
    private fun nudge() {
        // (a paused pick stands before the playhead on purpose: the pick again, not a step from there)
        pausedSec?.let { if (!wantsPlayback) { pausedSeek(it); return } }
        val pos = player.currentPosition
        // (just after an edit point on purpose, see CutSeek.ms: a step back would land on the boundary between the
        // items – forward there, the next frame is a whole frame away)
        val atCut = cuts.any { kotlin.math.ceil(it * 1000).toLong() + 1 == pos }
        player.seekTo(if (atCut) pos + 1 else Repaint.next(player, pos))
    }

    /**
     * Draw the current frame again (the view changed size while paused: the surface keeps the old frame, drawn at the
     * old size and shifted, until the player renders a new one).
     */
    fun redraw() {
        if (disposed) return
        if (hasContent && !player.isPlaying) nudge()
    }

    fun start(positionSec: Double): String? {
        if (disposed) return null
        Occlusion.clear()
        coveredCuts?.resetBackdrop()
        codecRetry.reset()
        lossRetry.reset()
        timeoutRetried = false
        // A project restored at its exclusive end may still have no first
        // frame after seeking back. Do not start a second full wait on an
        // already stalled renderer. Rebuild once at the requested position.
        val stale = hasContent && !renderedFirstFrame && !frameShown && !player.playWhenReady &&
            preparedAt > 0L && android.os.SystemClock.elapsedRealtime() - preparedAt >= FIRST_FRAME_WAIT_MS &&
            player.playbackState == androidx.media3.common.Player.STATE_BUFFERING &&
            !player.isLoading && !se.gendut.klipp.engine.mix.MixPreview.anyWaiting
        if (stale) dead = true
        if (stale || lastKey == null || player.playbackState == androidx.media3.common.Player.STATE_IDLE || !hasContent) {
            // a failed build is retried once before it becomes an error (an empty timeline is not)
            var err = reload(positionSec)
            if (err != null) err = reload(positionSec)
            if (err != null) return Str.t(R.string.playback_could_not_start, err)
        }
        if (!hasContent) return buildProblem?.let { Str.t(R.string.playback_could_not_start, it) } ?: Str.t(R.string.playback_nothing_to_play)
        val ended = player.playbackState == androidx.media3.common.Player.STATE_ENDED
        // (F68: the user's start is a new one for the continuous mix – a session at the playhead with no history; a pause
        // and play on goes on with the session that played, the picture's own seeks never start one. See MixStarts. Every
        // start is sought while the mix plays, and its seeks registered: the mix knows them from the picture's)
        val mix = mixPreview.active
        val fresh = mixStarts.starting(mix, positionSec, ended, mixPreview.liveChanges)
        // not a few frames before the end of a piece: there the composition player never starts (see CutSeek.startSec)
        val from = CutSeek.startSec(positionSec, edges())
        if (from != positionSec) se.gendut.klipp.CrashReport.note("start: %.3f s is just before an edge – from %.3f s".format(java.util.Locale.ROOT, positionSec, from))
        preRollTo = if (from < positionSec) positionSec else null
        // (playing: no scrub waits for its frame any more)
        cancelHandoff()
        // (a paused pick left the player before the playhead: playback starts at the playhead)
        seekTrace("start at $positionSec s: from $from, pausedSec $pausedSec, pos ${positionSec()}")
        // (F68: started before the playhead – the continuous mix is silent until it and starts there)
        if (pick.dragging || mix || ended || from != positionSec || pausedSec != null || kotlin.math.abs(from - positionSec()) > 0.05) plainSeek(from, positionSec.takeIf { from < it }, start = mix, fresh = fresh)
        playWhenPrepared()
        return null
    }

    private companion object {
        const val MAX_PICK_SEEKS = 6
        const val PICK_TIMEOUT_MS = 2000L
    }

    private var cuts = DoubleArray(0)
    private var monitorBase: Layer? = null

    // A gap supplies a synthetic background. No source frame can answer
    // PausedPick there. Upper layers still run their own exact picks.
    private fun needsBasePick(sec: Double) =
        !CutSeek.directOrigin(sec, monitorBase?.segs?.firstOrNull()) &&
        !(endSec > 0.0 && sec >= endSec - 0.000001) &&
            (monitorBase?.let { it.at(sec) != null } ?: true)
    /** The edges a start is moved back from ([CutSeek.startSec]). */
    private var edges: () -> DoubleArray = { DoubleArray(0) }
    /** Every edge of the main player's pieces (the stuck watch steps past them, see [CutSeek.stallTarget]). */
    private var stallEdges = DoubleArray(0)
    private var cutFps = 25.0
    private fun seekMs(sec: Double) = CutSeek.ms(inside(sec), cuts, cutFps, wantsPlayback)

    /** The timeline's length (s), see [inside]. */
    private var endSec = 0.0

    /**
     * At most the timeline's last frame: a position at its very end (the playhead saved there, "go to end") made Media3's
     * image items (freeze frames, gaps) fail with an empty time range – the player then had to be replaced.
     */
    private fun inside(sec: Double): Double = if (endSec <= 0.0) sec else minOf(sec, endSec - 1.0 / cutFps.coerceAtLeast(1.0)).coerceAtLeast(0.0)

    /**
     * The playhead to [sec]. [moves]: the user's – a new place (the next start from it is a new one for the continuous
     * mix; playing, this seek is); false: the playhead set where playback paused, no new place.
     */
    fun seek(sec: Double, moves: Boolean = true) {
        if (disposed) return
        Occlusion.clear()
        coveredCuts?.resetBackdrop()
        if (!hasContent) return
        if (moves) surfaceWaits = false
        // (a frame "assumed shown" for an earlier seek's READY must not count as this seek's – the scrub's still waits for it)
        main.removeCallbacks(assumeShown)
        hint(sec)
        // (F68: playing, the user's seek – a stretch's start again – is a new start of the continuous mix; paused, the
        // next start says whether the sound goes on – the playhead set where it paused is where it paused)
        when {
            wantsPlayback -> plainSeek(sec, start = moves && mixPreview.active, fresh = moves)
            else -> { if (!moves) mixStarts.settled(sec); if (cutFps > 0.0) pausedSeek(sec) else plainSeek(sec) }
        }
    }

    /** F68: which of playback's starts are new ones for the continuous mix. */
    private val mixStarts = se.gendut.klipp.engine.mix.MixStarts()

    /**
     * [silentUntil] (F68): a start moved back before the playhead – the continuous mix is silent until this time.
     * [start] (F68): a start of playback while the continuous mix plays – its seeks registered with the mix: [fresh], a
     * new session at the playhead with no history; otherwise the session the user started going on.
     */
    private fun plainSeek(sec: Double, silentUntil: Double? = null, start: Boolean = false, fresh: Boolean = false) {
        seeksAsked++
        // (a seek that isn't the scrub's – playing – calls its wait off)
        if (!scrubSeeking) cancelHandoff()
        // a paused pick leaves the frame rate effect holding its input until the next seek's flush (see PausedPick)
        val held = pick.active
        pick.clear(); pausedSec = null; picking = false; main.removeCallbacks(pickTimeout)
        val ms = seekMs(sec)
        // a seek to where the player already stands is ignored – no flush: after a pick at that very position (the
        // timeline's start: go to start, play) the effect waited for ever, the sound and the clock ran with the picture
        // standing, and at the next item the player crept along. Sought a millisecond away first, the flush comes
        // (also a start before the playhead: a seek the player drops would leave what it read ahead while paused – the
        // part before the playhead – to be played without the continuous mix's silence)
        // (F68: a start of the continuous mix too: its seek must reach the mix)
        val nudge = (held || silentUntil != null || start || scrubSeeking) && ms == player.currentPosition
        // (F68: these very seeks – the millisecond on, if any, and the target – are the start's: the continuous mix starts
        // anew on them if fresh, goes on otherwise, and is silent until the playhead if moved back before it)
        if (start || silentUntil != null) mixPreview.start(listOfNotNull(if (nudge) ms + 1 else null, ms), fresh, silentUntil)
        if (nudge) player.seekTo(ms + 1)
        seekTrace("plainSeek $sec s → $ms ms (pos ${player.currentPosition})")
        player.seekTo(ms)
    }

    /** (test builds: the player's own seeks, beside the continuous mix's source trace – tag KlippSeek) */
    private fun seekTrace(s: String) { if (se.gendut.klipp.BuildConfig.TEST_HOOKS) android.util.Log.i("KlippSeek", s) }

    // --- the paused player's frame (see PausedPick): the playhead stays, the decoder is sought before it ---
    private var playOriginUs = 0L
    private var pauseGen = 0
    /** The playhead (s) the paused picture is chosen for; null: none (playing, or a plain seek). */
    private var pausedSec: Double? = null
    /** A paused pick is under way (its steps between seeks may show other frames: the app keeps its still up). */
    var picking by androidx.compose.runtime.mutableStateOf(false)
        private set
    private var pausedAttempt = 0
    private var pausedSeeks = 0
    private var pickMs = 0L
    private var pickAtStart = false
    private var pickFirstSlot = false
    private var pickSlotUs = 0L
    private var pickStepUs = 0.0
    private val pick = PausedPick { r -> main.post { onPicked(r) } }.also { p -> p.trace = { CutTrace.log("pick", it) } }
    private val pickTimeout = Runnable { pickFallback("no frame in time") }

    private fun pausedSeek(sec: Double) {
        // Media3's scrubbing mode (on while the playhead is dragged) runs a seek only once the one before showed a frame
        // – a pick shows none until it has the slot's frame, so its next seek waited for ever (measured on the vivo).
        // Off for the pick; the next drag turns it on again (RealMode)
        if (runCatching { player.isScrubbingModeEnabled }.getOrDefault(false)) runCatching { player.isScrubbingModeEnabled = false }
        // At the exclusive project end the monitor already supplies the exact
        // outgoing still. Do not retry a paused pick beyond the last sample.
        if (!needsBasePick(sec)) {
            plainSeek(sec)
            return
        }
        pauseGen++
        // the scrub's request waits for this pick's frame (the same place chosen again – a rebuild – carries it on)
        handoff.pickStarted(pauseGen, slotUsOf(sec), nowMs(), compositionGen)
        publishHandoff(newAttempt = true)
        pausedSec = sec
        picking = true
        pausedAttempt = 0
        pausedSeeks = 0
        tryPaused()
    }

    private fun tryPaused() {
        val sec = pausedSec ?: return
        val fps = cutFps
        val g = FrameGrid(fps)
        val k = Math.round(inside(sec) * fps)
        val slotSec = g.timeOf(k) / 1e6
        pickSlotUs = g.timeOf(k) - playOriginUs
        pickFirstSlot = CutSeek.firstSlot(g.timeOf(k), cuts)
        // the slot's segment in the played plan (an item of the main player) and where a seek lands on its first frame
        val segStart = cuts.lastOrNull { it <= slotSec + 1e-6 } ?: 0.0
        val p = PausedSeek.position(slotSec, segStart, pausedAttempt, fps) ?: return pickFallback("no attempt left")
        // (a seek to the position the player is at is ignored – no new frames: see PausedSeek.sameSpot – at a segment's
        // start first a millisecond away, then the position itself, the scan waiting for both flushes)
        val (ms, twice) = PausedSeek.sameSpot(p.first, player.currentPosition, p.second)
        pickMs = ms; pickAtStart = p.second
        pickStepUs = g.stepUs
        seekPick(PausedPick.Request(pauseGen, pickSlotUs, p.second, firstSlot = pickFirstSlot, stepUs = pickStepUs, flushes = if (twice) 2 else 1), ms, twice)
    }

    private fun seekPick(r: PausedPick.Request, ms: Long, viaNext: Boolean = false) {
        seekTrace("pick seek $ms ms (viaNext $viaNext)")
        if (++pausedSeeks > MAX_PICK_SEEKS) return pickFallback("too many seeks")
        pick.request(r)
        CutTrace.log("pick", "seek $ms (was ${player.currentPosition}, state ${player.playbackState}, pwr ${player.playWhenReady})${if (viaNext) " via +1" else ""}")
        if (viaNext) player.seekTo(ms + 1)
        player.seekTo(ms)
        main.removeCallbacks(pickTimeout)
        main.postDelayed(pickTimeout, PICK_TIMEOUT_MS)
    }

    private fun onPicked(r: PausedPick.Result) {
        // (posted from the GL thread: the player can have been released meanwhile)
        if (disposed) return
        CutTrace.log("pick", "result ${r.javaClass.simpleName} gen=${r.gen} (now $pauseGen) pos=${player.currentPosition} state=${player.playbackState}")
        if (r.gen != pauseGen || pausedSec == null) return
        when (r) {
            is PausedPick.Result.Found -> {
                main.removeCallbacks(pickTimeout); picking = false
                // (the frame found, by the time it goes out with: only it on the screen is the scrub's receipt)
                handoff.pickFound(r.gen, r.outUs + playOriginUs, nowMs()); publishHandoff()
            }
            is PausedPick.Result.Exact -> {
                // the slot holds an earlier frame: just before it (the first frame from there is it)
                var ms = Math.floorDiv(r.frameUs + playOriginUs, 1000L) - 1
                if (pickAtStart) ms = maxOf(ms, pickMs)
                if (ms == player.currentPosition) ms = (pickMs - 1).coerceAtLeast(0)
                seekPick(PausedPick.Request(pauseGen, pickSlotUs, pickAtStart, exactUs = r.frameUs, firstSlot = pickFirstSlot, stepUs = pickStepUs), ms.coerceAtLeast(0))
            }
            is PausedPick.Result.Earlier -> { pausedAttempt++; tryPaused() }
        }
    }

    /** The time playback was asked to start at when it began earlier (CutSeek's pre-roll before an edge), until it gets there. */
    @Volatile var preRollTo: Double? = null

    /** The longest a paused pick takes (all its seeks timing out): what a still waiting for it holds out for. */
    val pickWorstMs: Long get() = MAX_PICK_SEEKS * PICK_TIMEOUT_MS + 500

    /** The defined way out: the first frame at the playhead (as before), noted in the log. */
    private fun pickFallback(why: String) {
        val sec = pausedSec ?: return
        main.removeCallbacks(pickTimeout)
        pick.clear()
        pausedSec = null
        picking = false
        surfaceWaits = false
        publishHandoff(newAttempt = handoff.pickFailed(pauseGen, nowMs()))
        se.gendut.klipp.CrashReport.note("paused frame at %.3f s: %s – the first frame at the playhead instead".format(java.util.Locale.ROOT, sec, why))
        // (a seek to where the player stands is ignored – the frames of the scan before would come through)
        val ms = seekMs(sec)
        player.seekTo(if (ms == player.currentPosition) ms + 1 else ms)
    }

    private fun positionSec(): Double = player.currentPosition / 1000.0
    val positionSec: Double get() = positionSec()

    fun release() {
        if (disposed) return
        disposed = true
        monitorOwner = null
        detachFrames()
        cancelHandoff()
        main.removeCallbacks(handoffTick)
        main.removeCallbacks(assumeShown)
        cancelReload()
        cancelStart()
        main.removeCallbacks(pickTimeout)
        pick.clear()
        // the player (and its audio thread) first – then the chains it used
        player.release()
        fx.free(fx.takeAll())
        mixPreview.release()
        // (only if no other playback has taken over)
        if (BackgroundWork.busy === playsNow) { BackgroundWork.busy = { false }; BackgroundWork.trying(false) }
    }

    /** F68 (test builds): the preview's continuous mix, planned off the main thread; [state] says what plays and why. */
    val mixPreview = se.gendut.klipp.engine.mix.ContinuousPreview(context)

    /** The project load the preview plays ("<id>#<load>"), for the continuous mix's isolation (set by the app). */
    var mixToken: () -> String? = { null }
}

/** The source monitor: an ordinary ExoPlayer for one clip at a time. */
class SourcePlayback(context: Context) {
    val player: ExoPlayer = ExoPlayer.Builder(context).setLoadControl(Perf.boundedLoadControl())
        // (as every player: other apps' sound gives way, a call or an alarm stops this one, and so do headphones pulled out)
        .setAudioAttributes(androidx.media3.common.AudioAttributes.Builder().setUsage(androidx.media3.common.C.USAGE_MEDIA).setContentType(androidx.media3.common.C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .build().apply { setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT) }
    var currentItem: Long? = null
        private set

    private var currentUri: Uri? = null

    fun open(item: Long, uri: Uri, startSec: Double) {
        if (currentItem != item || currentUri != uri || player.playbackState == androidx.media3.common.Player.STATE_IDLE) {
            currentUri = uri
            player.setMediaItem(MediaItem.fromUri(uri), (startSec * 1000).roundToLong())
            player.prepare()
            currentItem = item
        } else seek(startSec)
    }

    /** Releases the decoder so the timeline's player gets it (phones have few hardware decoders). */
    fun close() {
        player.stop()
        player.clearMediaItems()
        currentItem = null
    }

    val positionSec: Double get() = player.currentPosition / 1000.0
    fun seek(sec: Double) = player.seekTo((sec * 1000).roundToLong().coerceAtLeast(0))
    fun release() = player.release()
}

/** The export's sources copied into the app's own folder ([ExportSources.freeze]); [reads] = the files the export reads. */
private suspend fun freezeSources(
    context: Context, sources: List<Uri>, known: Map<Uri, Int>, reads: () -> List<Uri>,
): Result<ExportSources.Frozen> {
    var copied: ExportSources.Frozen? = null
    return try {
        ExportJobs.checking(0)
        // (a ProRes source is read through its intermediate – Klipp's own file, made for the source's generation:
        // the source itself isn't copied, only a change of it still being dealt with stops the export)
        sources.firstOrNull { SourceIds.beingHandled(it) }?.let { u -> return Result.failure(SourceChangedException(Str.t(R.string.playback_source_changed_before, SourceIds.nameOf(u)))) }
        val files = reads()
        // (off the main thread – the export's job runs on it: gigabytes copied and hashed there froze the whole app, its
        // Cancel too, until Android offered to close it)
        Result.success(withContext(Dispatchers.IO) {
            ExportSources.freeze(context, files, ExportSources.expectedGenerations(known, files), "job" + System.nanoTime()) { ExportJobs.checking(it) }.also { copied = it }
        })
    } catch (e: kotlinx.coroutines.CancellationException) {
        // (cancelled just as the last copy was done: they have no export to delete them)
        copied?.release()
        throw e
    } catch (e: Throwable) { Result.failure(e)
    } finally { ExportJobs.checking(null) }
}

/** Sources read in place: hashed in full, each still the generation [known]; returns the generations verified. */
private suspend fun verifySources(context: Context, sources: List<Uri>, known: Map<Uri, Int>): Result<Map<Uri, Int>> = try {
    verifiedGenerations(context, sources, known)
} finally { ExportJobs.checking(null) }

private suspend fun verifiedGenerations(context: Context, sources: List<Uri>, known: Map<Uri, Int>): Result<Map<Uri, Int>> {
    ExportJobs.checking(0)
    var done = 0
    val got = HashMap<Uri, Int>()
    for (u in sources) {
        val g = SourceIds.verified(context, listOf(u)) ?: return Result.failure(IllegalStateException(Str.t(R.string.playback_source_unreadable, SourceIds.nameOf(u))))
        // (also a change found just before and still being dealt with: the snapshot may hold the old file's words)
        if (g[u] != known[u] || SourceIds.beingHandled(u)) return Result.failure(SourceChangedException(Str.t(R.string.playback_source_changed_before, SourceIds.nameOf(u))))
        got += g
        ExportJobs.checking(Math.round(++done * 100f / sources.size.coerceAtLeast(1)))
    }
    return Result.success(got)
}

/** The check of sources read in place, run after the file is made (an error message: one changed). */
private fun changedSourceCheck(context: Context, watch: SourceWatch, gens: Map<Uri, Int>): suspend () -> String? = {
    watch.stop()
    watch.changed()?.let { u -> Str.t(R.string.playback_source_changed_during, SourceIds.nameOf(u)) }
        ?: SourceIds.afterExport(context, gens)?.let { (u, unreadable) ->
            Str.t(if (unreadable) R.string.playback_source_unreadable_after else R.string.playback_source_changed_during, SourceIds.nameOf(u))
        }
}

/** Waits for what the export reads beside the sources; returns whether some rendered sound effect has to play live. */
private suspend fun awaitExportFiles(
    context: Context, s: Snapshot, uriOf: (Long) -> Uri?, master: Float, settings: ExportSettings,
): Result<Boolean> {
    // the freeze frames must exist (otherwise they became gaps in the file)
    if (!settings.soundOnly) runCatching { FrameHolds.await(context, FrameHolds.holdsOf(s, uriOf)) }.onFailure { return Result.failure(it) }
    // the reversed clips' files likewise (otherwise they played forwards in the file)
    runCatching { Reversals.await(context, s, uriOf) }.onFailure { return Result.failure(it) }
    // audio clips of a file's second, third … stream: their stand-ins (otherwise they played the first stream; one
    // that can't be made fails the export with the stream named, instead of a file with that sound missing)
    runCatching { AudioStreams.await(context, s, uriOf, master, settings.audio) }.onFailure { return Result.failure(it) }
    // the rendered sound effects likewise (one that can't be made plays live)
    val liveAudio = settings.audio && !AudioRenders.await(context, s, uriOf)
    // the clips' first frame times in the originals (their in points on their own frames, see FrameSnap)
    runCatching { FrameSnap.await(context, s, uriOf) }
    return Result.success(liveAudio)
}

/** The export's sound mixed by the continuous core; null when it plays the pieces. */
private suspend fun renderExportMix(
    context: Context, s: Snapshot, uriOf: (Long) -> Uri?, master: Float, settings: ExportSettings, boostDb: Float,
    main: android.os.Handler, onProgress: (Int) -> Unit,
): Result<se.gendut.klipp.engine.mix.ContinuousExport.Mix?> {
    if (!settings.soundOnly && (!se.gendut.klipp.engine.mix.ContinuousAudio.export || !settings.audio)) return Result.success(null)
    return try {
        Result.success(se.gendut.klipp.engine.mix.ContinuousExport.render(
            context, s, uriOf, master, s.sequence?.sampleRate?.takeIf { it > 0 } ?: 48000, note = { se.gendut.klipp.CrashReport.note(it) },
            // (the dialog says it: the sound is mixed first, how far)
            progress = { fraction ->
                if (settings.soundOnly) main.post { onProgress(Math.round(fraction * 65)) }
                else ExportJobs.mixing(Math.round(fraction * 100))
            },
            boostDb = boostDb,
        ))
    } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Throwable) { Result.failure(e) }
}

/** What is made: the same plan the export dialog showed (HDR or SDR, 8 or 10 bits, the codec for the size), and any HDR. */
private suspend fun resolveExportPlan(
    context: Context, s: Snapshot, uriOf: (Long) -> Uri?, look: Look, grades: Map<Long, ClipGrade>, settings: ExportSettings,
): Result<Pair<ExportPlan, Boolean>> {
    val anyHdr = withContext(Dispatchers.IO) { CompositionBuilder.anyHdr(context, s, probe = true, uriOf = uriOf) }
    // (every clip's HDR answer is known before the plan: one that can't be read isn't passed as SDR – see hdrUnknownNames)
    withContext(Dispatchers.IO) { CompositionBuilder.hdrUnknownNames(context, s, uriOf) }.takeIf { it.isNotEmpty() }
        ?.let { return Result.failure(IllegalStateException(Str.t(R.string.playback_hdr_unknown, it.joinToString(", ")))) }
    val anyTen = withContext(Dispatchers.IO) { CompositionBuilder.anyTenBit(context, s, uriOf) }
    val q0 = s.sequence
    // (a freeze frame or picture is SDR: never passed off as HDR – the dialog says so too, see ExportPlan.Kind.HDR_STILLS)
    val stills = withContext(Dispatchers.IO) { CompositionBuilder.anyStills(s, uriOf) }
    // (SDR video can't go into an HDR export either – the dialog names the clips, see ExportPlan.Kind.HDR_SDR_VIDEO)
    val sdrVideo = if (!anyHdr) emptyList() else withContext(Dispatchers.IO) { CompositionBuilder.sdrVideoNames(context, s, probe = true, uriOf = uriOf) }
    // (keeping HDR keeps PQ or HLG: the encoder is checked for that one, and Dolby Vision 8.4 is HLG underneath – not
    // for an export that keeps PQ, see ExportPlan.Kind.DV_PQ)
    val hdrPq = settings.hdr && anyHdr && withContext(Dispatchers.IO) { HdrKeep.keepsPq(context, s, uriOf) }
    val plan = ExportPlan.resolve(settings, q0?.width ?: 1920, q0?.height ?: 1080, s.fps, anyHdr, anyTen, graded = !look.isNeutral || se.gendut.klipp.gradesInUse(s, grades).any { !it.isNeutral },
        caps = PhoneEncoders, hlgReady = settings.hlg && look.isNeutral, stills = stills, sdrVideo = sdrVideo, hdrPq = hdrPq)
    plan.errors.firstOrNull()?.let { return Result.failure(IllegalStateException(se.gendut.klipp.exportIssueText(it, plan))) }
    if (plan.warnings.isNotEmpty()) se.gendut.klipp.CrashReport.note("export plan: ${plan.warnings.joinToString { it.kind.name }} → ${plan.effective.codec}${if (plan.tenBit) " 10-bit" else ""}")
    return Result.success(plan to anyHdr)
}

/** The freeze frames of one export attempt, made with its tone mapping. */
private suspend fun awaitAttemptHolds(
    context: Context, s: Snapshot, uriOf: (Long) -> Uri?, hdrMode: Int, settings: ExportSettings,
): Result<Unit> {
    runCatching { FrameHolds.await(context, FrameHolds.holdsOf(s, uriOf), hdrMode) }.onFailure { return Result.failure(it) } // (A15-F23: this attempt's tone mapping)
    // the HLG export: an HDR clip's freeze frames also as its HLG signal (an ungraded clip's, FrameHolds.HLG)
    // (not in the attempt where the decoder tone maps: its clips come in as SDR, their freeze frames so too)
    if (settings.hlg && hdrMode == androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL) runCatching { FrameHolds.await(context, FrameHolds.holdsOf(s, uriOf).filter { Perf.cachedHdr(it.uri) == true }, FrameHolds.HLG) }
        .onFailure { return Result.failure(it) }
    return Result.success(Unit)
}

/**
 * A size the chosen codec's encoders can't make: another codec that can (8-bit SDR – HDR and 10-bit need theirs).
 * Otherwise the encoder falls back to a size it can do, which may be far smaller.
 */
@OptIn(UnstableApi::class)
private fun withEncodableCodec(st: ExportSettings, expect: Pair<Int, Int>?, tenBit: Boolean, hdrMode: Int): ExportSettings {
    if (expect == null || tenBit || hdrMode == androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR ||
        PhoneEncoders.size(st.codec, expect.first, expect.second) != Support.NO) return st
    val c = ExportPlan.sizeCodec(st.codec, expect.first, expect.second, PhoneEncoders) ?: return st
    se.gendut.klipp.CrashReport.note("export: ${st.codec} can't make ${expect.first}×${expect.second} – $c")
    return st.copy(codec = c)
}

/** The first video clip's file on the timeline. */
private fun firstClipUri(q: SequenceSnap?, uriOf: (Long) -> Uri?): Uri? =
    q?.video.orEmpty().flatMap { it.clips }.filter { it.text == null && it.item > 0 }.minByOrNull { it.start }?.let { uriOf(it.item) }

/** Did the encoder refuse the settings (and not the prototype's run [run])? */
@OptIn(UnstableApi::class)
private fun encoderRefused(e: ExportException, run: TimeMap.Run?): Boolean =
    !TimeMap.isInvalidAttempt(e) && run?.invalid == null &&
        e.errorCode in ExportException.ERROR_CODE_ENCODER_INIT_FAILED..ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED

/** Export to MP4 (H.264/AAC via the phone's hardware encoder) and saving to Movies/Klipp. */
@OptIn(UnstableApi::class)
object Exporter {
    // (the steps of an export that need none of its state are above the object)
    /** The latest export's size and bitrate (as the file actually turned out), for the message afterwards. */
    @Volatile var lastResult: String? = null
        private set

    suspend fun export(
        context: Context,
        s: Snapshot,
        uriOf: (Long) -> Uri?,
        name: String,
        look: Look = Look.NONE,
        master: Float = 1f,
        grades: Map<Long, ClipGrade> = emptyMap(),
        settings: ExportSettings = ExportSettings(),
        /** What the project had beside its timeline when the export was ordered (see CompositionBuilder.buildFull). */
        side: ProjectSide = ProjectSide.frozen(),
        /** The normalization's raise past the peaks, with the mix's limiter (the continuous mix only; see Playback.masterBoostDb). */
        boostDb: Float = 0f,
        onProgress: (Int) -> Unit,
    ): Result<Uri> {
        lastResult = null
        val effective = if (settings.soundOnly) {
            val q = s.sequence
            val rate = q?.sampleRate?.takeIf { it > 0 } ?: 48000
            val spec = SoundOutput(settings, rate, q?.mono == true)
            val plan = ExportPlan.resolve(settings, 0, 0, s.fps, false, false, false, PhoneEncoders,
                hasSound = CompositionBuilder.hasSound(s, master), soundSupported = spec.supported(),
                wavTooLarge = spec.wavTooLarge(q?.duration ?: 0.0, rate))
            plan.errors.firstOrNull()?.let { return Result.failure(IllegalStateException(se.gendut.klipp.exportIssueText(it, plan))) }
            plan.effective
        } else settings
        // separate effect chains for the export (released when it is done)
        val fx = FxRegistry()
        try {
            return exportWith(context, s, uriOf, name, look, master, grades, fx, effective, side, onProgress, boostDb)
        } finally {
            fx.free(fx.takeAll())
        }
    }

    /** The sources' check after the file is made (an error message: one changed) – set by [exportWith] for its run. */
    /** [FilmGl.colorOnly] when the latest attempt began: a film that lost its effects in one that failed isn't said of the file. */
    @Volatile private var filmFallbacks = 0
    @Volatile private var sourcesCheck: (suspend () -> String?)? = null

    /** The user's files the timeline's clips read (a ProRes intermediate stands for its source file). */
    private fun sourcesOf(s: Snapshot, uriOf: (Long) -> Uri?): List<Uri> =
        readsOf(s, uriOf).map { ProRes.originalOf(it) ?: it }.distinct()

    /** The files the export reads for [s]'s clips (a ProRes source's intermediate, not the source). */
    private fun readsOf(s: Snapshot, uriOf: (Long) -> Uri?): List<Uri> {
        val q = s.sequence ?: return emptyList()
        return (q.video + q.audio).flatMap { it.clips }.filter { it.enabled && it.item > 0 }.flatMap { listOfNotNull(it.item, it.layoutItem) }
            .distinct().mapNotNull { uriOf(it) }.distinct()
    }

    private suspend fun exportWith(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, name: String, look: Look, master: Float,
        grades: Map<Long, ClipGrade>, fx: FxRegistry, settings: ExportSettings, side: ProjectSide, onProgress: (Int) -> Unit,
        boostDb: Float = 0f,
    ): Result<Uri> {
        // the blank image (a black base under titles and captions without a picture, see CompositionBuilder.blankBase)
        if (!settings.soundOnly) BlankFrame.init(context)
        // the sources read in full first (F08): what they hold now, by its hash – a source that can't be read stops the
        // export; one whose content changed meanwhile gets a new generation, so nothing made of the old file is used
        val sources = sourcesOf(s, uriOf)
        // (the generations the project was made against: a source found changed by the check below gets a new one, and
        // its transcript and analyses are being dropped – the export of this snapshot would use what was made of the old
        // file: it stops, said; exported again it takes the project as it now is)
        val known = sources.associateWith { SourceIds.gen(it) }
        // Copy first (the default, ExportSources): every source copied into the app's own folder, verified against its
        // accepted identity, and only the copies read from here on – by the encoding and by everything made for it
        // (freeze frames, reversed files, stand-ins, rendered effects, the mix). A source changed while the file is made
        // can't reach it, also one changed and put back with its size and change time restored.
        val frozen: ExportSources.Frozen? = if (!settings.copySources) null else
            freezeSources(context, sources, known) { readsOf(s, uriOf) }.getOrElse { return Result.failure(it) }
        // Read in place (chosen when there's no room for copies): the sources hashed in full first, their size and change
        // time watched while the file is made, and hashed again before it is published. What this can't see: a file
        // changed and put back with its old change time forced (the export dialog says so).
        val gens = if (frozen != null) known else verifySources(context, sources, known).getOrElse { return Result.failure(it) }
        val watch = if (frozen != null) null else SourceWatch(context, gens.keys)
        // the export's addresses: the copies where there are copies
        val xUriOf: (Long) -> Uri? = frozen?.uriOf(uriOf) ?: uriOf
        // (stopped and deleted however the export ends – an error before the file is made too)
        try {
            if (watch != null) sourcesCheck = changedSourceCheck(context, watch, gens)
            val liveAudio = awaitExportFiles(context, s, xUriOf, master, settings).getOrElse { return Result.failure(it) }
            // (F68, test builds: the sound mixed by the continuous core, once for every attempt below; a failure fails the
            // export – a project it can't play is exported the old way, the reason noted)
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val mix = renderExportMix(context, s, xUriOf, master, settings, boostDb, main, onProgress).getOrElse { return Result.failure(it) }
            try {
                val result = if (settings.soundOnly) exportSound(context, s, name, settings, mix) { pc ->
                    main.post { onProgress(65 + pc / 3) }
                } else exportAttempts(context, s, xUriOf, name, look, master, grades, fx, settings, side, onProgress, mix)
                if (liveAudio && result.isSuccess)
                    lastResult = listOfNotNull(lastResult, Str.t(R.string.export_audio_live_fallback)).joinToString(" · ")
                if (!settings.soundOnly && result.isSuccess && FilmGl.colorOnly.get() != filmFallbacks)
                    lastResult = listOfNotNull(lastResult, Str.t(R.string.export_film_color_only)).joinToString(" · ")
                return result
            } finally {
                se.gendut.klipp.engine.mix.ContinuousExport.discard(mix)
            }
        } finally {
            // (also when a preparation failed: left set, it checked this project's files for the next export)
            sourcesCheck = null
            watch?.stop()
            frozen?.release()
        }
    }

    private suspend fun exportSound(
        context: Context, s: Snapshot, name: String, settings: ExportSettings,
        mix: se.gendut.klipp.engine.mix.ContinuousExport.Mix?, progress: (Int) -> Unit,
    ): Result<Uri> {
        if (mix == null) return Result.failure(IllegalStateException(Str.t(R.string.sound_mix_unsupported)))
        if (mix.file == null) return Result.failure(IllegalStateException(Str.t(R.string.sound_empty)))
        val spec = SoundOutput(settings, mix.rate, s.sequence?.mono == true)
        val title = SoundFormat.title(name)
        return runCatching {
            val out = File.createTempFile("export_", ".${spec.format.ext}", context.cacheDir)
            try {
                withContext(Dispatchers.IO) {
                    SoundExport.encode(mix, out, title, spec, { ensureActive() }, progress)
                }
                sourcesCheck?.invoke()?.let { throw SourceChangedException(it) }
                withContext(Dispatchers.IO) {
                    ensureActive()
                    publish(context, out, title, coroutineContext[kotlinx.coroutines.Job], spec.format)
                }
            } finally { out.delete() }
        }
    }

    private suspend fun exportAttempts(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, name: String, look: Look, master: Float,
        grades: Map<Long, ClipGrade>, fx: FxRegistry, settings: ExportSettings, side: ProjectSide, onProgress: (Int) -> Unit,
        mix: se.gendut.klipp.engine.mix.ContinuousExport.Mix?,
    ): Result<Uri> {
        val (plan, anyHdr) = resolveExportPlan(context, s, uriOf, look, grades, settings).getOrElse { return Result.failure(it) }
        if (plan.hlg) return exportHlg(context, s, uriOf, name, look, master, grades, fx, plan, anyHdr, side, onProgress, mix)
        if (plan.hdr) {
            return ExportAttempts.saved(exportOnce(context, s, uriOf, name, look, master, grades, fx, androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR, plan.effective, false, side, onProgress, mix))
        }
        return exportPlanned(context, s, uriOf, name, look, master, grades, fx, settings, plan, anyHdr, side, onProgress, mix)
    }

    /** The HLG export's attempts. */
    private suspend fun exportHlg(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, name: String, look: Look, master: Float,
        grades: Map<Long, ClipGrade>, fx: FxRegistry, plan: ExportPlan, anyHdr: Boolean, side: ProjectSide, onProgress: (Int) -> Unit,
        mix: se.gendut.klipp.engine.mix.ContinuousExport.Mix?,
    ): Result<Uri> {
        // HLG from the grades' OpenDRT: the chain stays SDR (log footage in, HLG code values out of the last node)
        // into a 10-bit surface; only the encoder and the file are told BT.2020 / HLG (see HlgEncoders)
        se.gendut.klipp.CrashReport.note("export: HLG from OpenDRT")
        // HDR clips: tone mapped on the GPU, so an ungraded one reaches the chain as HDR and goes in as HLG
        // (KlippHlgPass); if that fails, the phone's decoder tone maps (decoded HDR then uses BT.2408)
        val gl = androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        val first = if (anyHdr) gl else VideoPipeline.toneMapMode(false, false)
        val r = exportOnce(context, s, uriOf, name, look, master, grades, fx, first, plan.effective, true, side, onProgress, mix)
        if (!anyHdr || android.os.Build.VERSION.SDK_INT < 33 || !ExportAttempts.retryable(r)) return ExportAttempts.saved(r).also { if (it.isSuccess) hlgReceipt(fallback = false) }
        se.gendut.klipp.CrashReport.note("HLG export with GPU tone mapping failed (${r.exceptionOrNull()?.message}) – decoder tone mapping")
        fx.free(fx.takeAll())
        val again = ExportAttempts.saved(exportOnce(context, s, uriOf, name, look, master, grades, fx, androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC, plan.effective, true, side, onProgress, mix))
        // (the file is HLG, but its HDR clips came in tone mapped to SDR: said in the receipt, as the 8-bit one is)
        if (again.isSuccess) {
            lastResult = listOfNotNull(lastResult, Str.t(R.string.playback_hlg_via_sdr)).joinToString(" · ")
            hlgReceipt(fallback = true)
        }
        return again
    }

    /** An SDR export's attempts. */
    private suspend fun exportPlanned(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, name: String, look: Look, master: Float,
        grades: Map<Long, ClipGrade>, fx: FxRegistry, settings: ExportSettings, plan: ExportPlan, anyHdr: Boolean, side: ProjectSide,
        onProgress: (Int) -> Unit, mix: se.gendut.klipp.engine.mix.ContinuousExport.Mix?,
    ): Result<Uri> {
        // the plan's settings; the HDR tone mapping that did not work on the phone: the other path; 10-bit that failed
        // (the encoder's input): once more in 8-bit with the plan's settings – said in the receipt (see ExportAttempts)
        var last: Result<Uri>? = null
        // Freeze the two paths for this job. On older phones both resolve to OpenGL.
        val primary = VideoPipeline.toneMapMode(anyHdr, false)
        val alternate = VideoPipeline.toneMapMode(anyHdr, true)
        val o = ExportAttempts.run(plan.effective, plan.tenBit, anyHdr && primary != alternate, eightBitAllowed = settings.bitDepth != 10) { a ->
            last?.let { r ->
                if (plan.tenBit && !a.tenBit && !a.hdrFallback) se.gendut.klipp.CrashReport.note("10-bit export failed (${causesOf(r.exceptionOrNull())}) – 8-bit")
                fx.free(fx.takeAll())
            }
            exportOnce(context, s, uriOf, name, look, master, grades, fx, if (a.hdrFallback) alternate else primary, a.settings, a.tenBit, side, onProgress, mix)
                .also { last = it }
        }
        if (o.result.isSuccess && o.usedAlternateTone) {
            val method = if (alternate == Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC) "MediaCodec" else "OpenGL"
            lastResult = listOfNotNull(lastResult, Str.t(R.string.playback_tone_fallback, method)).joinToString(" · ")
        }
        // (10 bits chosen by hand: an 8-bit file isn't what was asked for – nothing is saved, and it is said what to choose)
        if (o.tenBitRefused) {
            se.gendut.klipp.CrashReport.note("10-bit export failed (${causesOf(o.result.exceptionOrNull())}) – 10 bits were chosen, no 8-bit file made")
            // (another reason – the sound, a file that can't be read: said as it is)
            if (!ExportAttempts.videoFailed(o.result.exceptionOrNull())) return o.result
            return Result.failure(IllegalStateException(Str.t(R.string.playback_ten_bit_failed), o.result.exceptionOrNull()))
        }
        if (o.eightBit) lastResult = listOfNotNull(lastResult, Str.t(R.string.playback_made_8bit)).joinToString(" · ")
        return o.result
    }

    /** The last [exportOnce]'s build notes (an HLG export's; see [hlgReceipt]). */
    @Volatile private var lastHlgNotes: HlgBuildNotes? = null

    /**
     * The HLG export's receipt, after the attempt that made the file – what its build used, nothing from an attempt that
     * failed or a picture that is only in the cache. Three things kept apart, none saying the whole file is SDR: HDR clips
     * the plan sent through SDR (HlgRoute.TONE_MAPPED – not said after the [fallback], whose own line says every HDR
     * clip went that way), and freeze frames Android's frame grabber made (the video chain gave no frame).
     */
    private fun hlgReceipt(fallback: Boolean) {
        val n = lastHlgNotes ?: return
        val toneMapped = if (fallback) 0 else n.toneMapped.size
        val grabbed = n.grabbed()
        lastResult = listOfNotNull(
            lastResult,
            if (!fallback && n.hdrBeforeDrt) Str.t(R.string.app_hlg_hdr_before_drt) else null,
            if (toneMapped > 0) Str.p(R.plurals.playback_hlg_tone_mapped, toneMapped, toneMapped) else null,
            if (grabbed > 0) Str.p(R.plurals.playback_hlg_hold_grabbed, grabbed, grabbed) else null,
        ).joinToString(" · ")
    }

    private suspend fun exportOnce(
        context: Context, s: Snapshot, uriOf: (Long) -> Uri?, name: String, look: Look, master: Float,
        grades: Map<Long, ClipGrade>, fx: FxRegistry, hdrMode: Int, settings: ExportSettings, tenBit: Boolean, side: ProjectSide, onProgress: (Int) -> Unit,
        mix: se.gendut.klipp.engine.mix.ContinuousExport.Mix? = null,
    ): Result<Uri> {
        awaitAttemptHolds(context, s, uriOf, hdrMode, settings).onFailure { return Result.failure(it) }
        // keeping HDR: the titles at the signal's SDR white and the empty stretches black in HDR (HdrKeep; may encode once)
        // (only the plan's HDR keeps it: an SDR export of SDR clips runs in the same mode, ExportPlan gives it hdr = false)
        val hdrKeep = if (!settings.hdr || hdrMode != androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR) null else
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { HdrKeep.forExport(context, s, uriOf, settings.outputFps(s.fps)) }
        val notes = try {
            if (settings.hlg) HlgBuildNotes(HlgMatch.analyze(context, s, uriOf, grades, settings, hdrMode)) else null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
        lastHlgNotes = notes
        fun build() = CompositionBuilder.buildFull(s, uriOf, look, master, grades = grades, fx = fx, hdrMode = hdrMode, output = settings, side = side, continuous = mix, hdrKeep = hdrKeep, hlgNotes = notes)
        val built = try {
            build()
        } catch (e: CompositionBuilder.HdrBlackMissing) { return Result.failure(IllegalStateException(Str.t(R.string.playback_hdr_black_missing))) } ?: return Result.failure(IllegalStateException(Str.t(R.string.playback_timeline_empty)))
        val comp = built.composition
        // (test builds' prototype: the build's run – its file is not published if the run is invalid, see exportTo)
        val run = built.run
        // Auto: a fixed bitrate for the file's format (not Media3's guess from the source frame rate)
        val q = s.sequence
        var st = if (settings.bitrateMbps > 0f || q == null) settings else settings.copy(bitrateMbps = settings.videoMbps(q.width, q.height, s.fps).toFloat())
        val expect = q?.let { st.outputSize(it.width, it.height) }
        st = withEncodableCodec(st, expect, tenBit, hdrMode)
        val out = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")
        // a bitrate above what the encoder lists goes on as chosen (encoders often take more); if the encoder refuses it,
        // the export runs again with the listed highest
        val listed = if (st.bitrateMbps > 0f) EncoderCaps.maxMbps(st.codec) else null
        if (listed != null && st.bitrateMbps > listed + 0.5) st = st.copy(uncapped = true)
        // the temporary file is deleted whatever happens (error, cancel, failed first HDR attempt, done)
        // the file's date: the first video clip's recording time, written into the file (Media3 copies the first input's,
        // which may be a pre-rendered piece's or none), or the export's own
        val firstDate = if (st.exportDate) null else runCatching { firstClipUri(q, uriOf)?.let { recordedAt(context, it) } }.getOrNull()
        val date = if (st.exportDate) System.currentTimeMillis() else firstDate
        // keeping HDR: the file's transfer is the one decided above (HdrKeep.keepsPq – the titles' white, the black, Dolby
        // Vision go by it), not Media3's pick of the upper layer's first clip (review of 518; measured: PQ under HLG made
        // an HLG file while the titles were placed for PQ)
        hdrKeep?.let { androidx.media3.transformer.KlippHdrOutput.set(out.absolutePath, if (it.pq) androidx.media3.common.C.COLOR_TRANSFER_ST2084 else androidx.media3.common.C.COLOR_TRANSFER_HLG) }
        try {
            // (test builds' prototype: its run belongs to the build – not made anew)
            val anew: () -> Composition? = { if (run?.prototype == true) null else { fx.free(fx.takeAll()); build()?.composition } }
            // (the finished file's frame rate, see SdEncoder; not for the prototype, whose build can't be made anew after a failure)
            val outputFps = st.outputFps(s.fps)
            val finalFps = outputFps.takeIf { run?.prototype != true }
            val r = exportTo(context, comp, out, name, st, tenBit, expect, onProgress, date, run, hdrKeep?.pq == true, anew, finalFps, outputFps)
            val e = r.exceptionOrNull() as? androidx.media3.transformer.ExportException
            if (st.uncapped && e != null && encoderRefused(e, run)) {
                se.gendut.klipp.CrashReport.note("export: the encoder refused ${st.bitrateMbps} Mbit/s (lists $listed) – again at its highest")
                out.delete()
                // (a build of its own: the first one's effects have begun to count its frames, see RenderCache)
                fx.free(fx.takeAll())
                val again = build() ?: return r
                return exportTo(context, again.composition, out, name, st.copy(uncapped = false), tenBit, expect, onProgress, date, again.run, hdrKeep?.pq == true, anew, finalFps, outputFps)
            }
            return r
        } finally {
            androidx.media3.transformer.KlippHdrOutput.clear(out.absolutePath)
            out.delete()
        }
    }

    /**
     * Encoders that always get the same color description (BT.709, limited range): Transformer asks for the first
     * item's, so a pre-rendered chunk beginning with a full-range proxy came out full range and one beginning with a gap
     * or a still limited range (the vivo) – chunks that can't be joined into one file, and a switch of files (a short
     * hold) in the middle of playback. The frames are converted to the range asked for by the encoder itself.
     */
    private class OneColorEncoders(private val base: androidx.media3.transformer.Codec.EncoderFactory) : androidx.media3.transformer.Codec.EncoderFactory by base {
        override fun createForVideoEncoding(format: androidx.media3.common.Format, logSessionId: android.media.metrics.LogSessionId?): androidx.media3.transformer.Codec =
            base.createForVideoEncoding(format.buildUpon().setColorInfo(androidx.media3.common.ColorInfo.SDR_BT709_LIMITED).build(), logSessionId)
    }

    /**
     * The HLG export: the frames already hold HLG code values in BT.2020 (the grades' OpenDRT with its Rec.2100 HLG
     * encoding), but the chain is SDR – the encoder (and through its format the file) is told BT.2020, HLG, limited
     * range. Media3's encoder factory then picks an encoder that can do HDR, HEVC Main10 and 10-bit RGBA input.
     */
    private class HlgEncoders(private val base: androidx.media3.transformer.Codec.EncoderFactory) : androidx.media3.transformer.Codec.EncoderFactory by base {
        override fun createForVideoEncoding(format: androidx.media3.common.Format, logSessionId: android.media.metrics.LogSessionId?): androidx.media3.transformer.Codec =
            base.createForVideoEncoding(format.buildUpon().setColorInfo(HLG_BT2020).build(), logSessionId)

        companion object {
            val HLG_BT2020: androidx.media3.common.ColorInfo = androidx.media3.common.ColorInfo.Builder()
                .setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED).setColorTransfer(C.COLOR_TRANSFER_HLG).build()
        }
    }

    /**
     * The encoders' settings from [st]: bitrate, CBR/VBR, keyframes, profile, audio bitrate. [calm]: without Media3's
     * request for the encoder's highest pace. [outputFps]: see [transform].
     */
    private fun encoderFactory(context: Context, st: ExportSettings, tenBit: Boolean = false, calm: Boolean = false, outputFps: Double? = null): androidx.media3.transformer.DefaultEncoderFactory {
        val v = androidx.media3.transformer.VideoEncoderSettings.Builder()
        if (st.bitrateMbps > 0f) v.setBitrate((st.bitrateMbps * 1_000_000).toInt())
        v.setBitrateMode(if (st.cbr) android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        if (st.keyframeSec > 0f) v.setiFrameIntervalSeconds(st.keyframeSec)
        if (calm) androidx.media3.transformer.VideoEncoderSettings.RATE_UNSET.let { v.setEncoderPerformanceParameters(it, it) }
        // 10-bit in SDR: Main10 with the encoder's highest level (Media3 uses the profile only with a supported level).
        // Not in the HLG export: the encoder's format is HDR there (HlgEncoders) and Media3 sets the HDR profile itself,
        // leaving the level to the encoder – with the highest level (6.2) the phone's encoder made 2.5–3 of 6 Mbit/s
        // (VBR), the export that keeps HDR from the same pictures 5.8
        val ten = if (tenBit && !st.hlg) VideoPipeline.tenBitProfile(st.codec) else null
        if (ten != null) {
            v.setEncodingProfileLevel(ten.first, ten.second)
        } else if (st.highProfile && st.codec == MimeTypes.VIDEO_H264 && !st.hdr && avcHighSupported) {
            // H.264 High only if some encoder has it (otherwise the encoder chooses itself)
            v.setEncodingProfileLevel(android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, androidx.media3.transformer.VideoEncoderSettings.NO_VALUE)
        }
        return androidx.media3.transformer.DefaultEncoderFactory.Builder(context)
            // if the phone cannot do exactly what was chosen (size, bitrate, profile) the closest possible is chosen
            .setEnableFallback(true)
            .setRequestedVideoEncoderSettings(v.build())
            .setRequestedAudioEncoderSettings(androidx.media3.transformer.AudioEncoderSettings.Builder().setBitrate(st.audioKbps * 1000).build())
            .build().also {
                it.ignoreBitrateCap = st.uncapped
                if (outputFps != null) it.klippOutputFrameRate = outputFps.toFloat()
                it.videoFormatHook = java.util.function.BiConsumer { name, f -> EncoderTuning.apply(name, f, st) }
            }
    }

    private val avcHighSupported: Boolean by lazy {
        runCatching {
            androidx.media3.transformer.EncoderUtil.getSupportedEncoders(MimeTypes.VIDEO_H264).any { info ->
                info.getCapabilitiesForType(MimeTypes.VIDEO_H264).profileLevels.any { it.profile == android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
            }
        }.getOrDefault(false)
    }

    /** When a video was recorded (its own creation time), ms; null if it doesn't say. */
    private fun recordedAt(context: Context, uri: Uri): Long? {
        val r = android.media.MediaMetadataRetriever()
        return try {
            r.setSource(context, uri)
            val d = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE) ?: return null
            // "yyyyMMddTHHmmss.SSSZ" (sometimes without the milliseconds); 1904 and 1970 = no date
            val digits = d.filter { it.isDigit() }
            if (digits.length < 14 || digits.startsWith("1904") || digits.startsWith("1970")) return null
            val f = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.ROOT).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            f.parse(digits.substring(0, 14))?.time
        } catch (_: Exception) { null } finally { runCatching { r.release() } }
    }

    private suspend fun exportTo(context: Context, comp: Composition, out: File, name: String, st: ExportSettings, tenBit: Boolean, expect: Pair<Int, Int>?, onProgress: (Int) -> Unit, date: Long? = null,
                                 /** Test builds' prototype: the build's run (null with it off). */
                                 run: TimeMap.Run? = null, pq: Boolean = false,
                                 /** The composition built anew, for another try (see [transform]). */
                                 rebuild: (() -> Composition?)? = null, finalFps: Double? = null, outputFps: Double? = null): Result<Uri> {
        val filmProgress = withContext(Dispatchers.Main.immediate) { ExportJobs.filmProgress() }
        filmFallbacks = FilmGl.colorOnly.get()
        val result = transform(context, comp, out, st, tenBit, expect = expect, onFilmProgress = filmProgress, rebuild = rebuild, finalFps = finalFps, outputFps = outputFps, onProgress = onProgress)
        result.exceptionOrNull()?.let { return Result.failure(it) }
        // (test builds' prototype: a run made invalid while the file was made – also after its last frame, before an error
        // in the chain could stop the encode – is never published: checked here, after the encode, before the save)
        run?.publishable()?.let { e -> out.delete(); return Result.failure(e) }
        // (a source changed while the file was made: not published – F08)
        sourcesCheck?.invoke()?.let { msg -> out.delete(); return Result.failure(SourceChangedException(msg)) }
        // the file's date as chosen (see ExportSettings.exportDate)
        if (date != null) runCatching { Mp4Date.set(out, date) }.onFailure { se.gendut.klipp.CrashReport.note("export date: ${it.message}") }
        // the copy stops at a cancel (its half entry removed) up to the moment it is published; once published, the file
        // stays and the export counts as saved even if a cancel comes after (ExportGuard knows – ExportJobs says it)
        return withContext(Dispatchers.IO) {
            val job = coroutineContext[kotlinx.coroutines.Job]
            runCatching {
                // A codec may silently downgrade the signal even after a successful encode.
                // Inspect the muxed file before creating a document or MediaStore entry.
                if (st.hlg || st.hdr) try {
                    HdrOutputCheck.verify(out, pq, st.dolby)
                } catch (e: Exception) {
                    val target = when { st.dolby -> "Dolby Vision 8.4"; pq -> "PQ"; else -> "HLG" }
                    se.gendut.klipp.CrashReport.note("HDR verification failed ($target): $e")
                    throw IllegalStateException(Str.t(R.string.playback_hdr_invalid, target), e)
                }
                publish(context, out, name, job, null)
            }.let { r ->
                // (a failure here is the save's: the file was made – it is not encoded again, see ExportAttempts)
                val e = r.exceptionOrNull()
                if (e == null || e is kotlinx.coroutines.CancellationException) r else Result.failure(ExportAttempts.SaveFailed(e))
            }
        }
    }

    private fun publish(context: Context, out: File, name: String, job: kotlinx.coroutines.Job?, sound: SoundFormat?): Uri {
        // the folder chosen for exports; one that can't be reached (its grant taken back, the card out, the
        // folder gone) is said, and the finished file goes to MediaStore
        val tree = ExportPlace.load(context)
        val usable = runCatching { ExportPlace.usable(context) }.getOrNull()
        val folder = usable?.let { t -> runCatching { createInFolder(context, t, name, sound) }.onFailure { se.gendut.klipp.CrashReport.note("export: chosen folder not written: ${it.message}") }.getOrNull() }
        fun movies(): Uri {
            if (job?.isActive == false) throw kotlinx.coroutines.CancellationException("export cancelled")
            if (tree != null) lastResult = listOfNotNull(lastResult, Str.t(if (sound == null) R.string.playback_place_unreachable else R.string.sound_fallback, ExportPlace.label(context, tree))).joinToString(" · ")
            return saveToMovies(context, out, name, sound) { job?.isActive == false }
        }
        return if (folder == null) movies()
        else ExportPublish.folderOrMovies(context, ExportPublish.Folder(context, folder), out, { job?.isActive == false }, ::movies)
    }

    /** A new file with the selected extension in the chosen folder [tree] (Android adds " (1)" to a name already taken). */
    private fun createInFolder(context: Context, tree: Uri, name: String, sound: SoundFormat?): Uri {
        val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
        return android.provider.DocumentsContract.createDocument(context.contentResolver, dir, sound?.mime ?: "video/mp4", "$name.${sound?.ext ?: "mp4"}")
            ?: error(Str.t(R.string.playback_create_file_failed))
    }

    /** Throws unless the file at [uri] is [length] bytes (where the provider tells) and opens with its tracks. */
    internal fun verifyCopy(context: Context, uri: Uri, length: Long) {
        val got = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L
        check(got < 0 || got == length) { Str.t(R.string.playback_copy_not_whole, got, length) }
        val tracks = runCatching {
            val ex = android.media.MediaExtractor()
            try { ex.setSource(context, uri); ex.trackCount } finally { ex.release() }
        }.getOrDefault(0)
        check(tracks > 0) { Str.t(R.string.playback_copy_unreadable) }
    }

    private data class FilmInput(val film: Film, val ref: Int, val uri: Uri?)

    internal suspend fun prepareFilm(
        context: Context, comp: Composition, expect: Pair<Int, Int>?, progress: ((Int?) -> Unit)?,
    ) = withContext(Dispatchers.Default) {
        val inputs = linkedSetOf<FilmInput>()
        for (sequence in comp.sequences) for (item in sequence.editedMediaItems) {
            for (effect in item.effects.videoEffects) if (effect is FilmEffect) {
                inputs += FilmInput(effect.film, effect.refShort, item.mediaItem.localConfiguration?.uri)
            }
        }
        if (inputs.isEmpty()) return@withContext
        suspend fun report(value: Int?) {
            ensureActive()
            if (progress != null) withContext(Dispatchers.Main.immediate) { progress(value) }
        }
        try {
            report(0)
            // Warm the first clip last to keep it resident even in a long project.
            for ((i, input) in inputs.toList().asReversed().withIndex()) {
                ensureActive()
                val size = input.uri?.let { Perf.codec(context, it) }
                val w = size?.width?.takeIf { it > 0 } ?: expect?.first ?: 0
                val h = size?.height?.takeIf { it > 0 } ?: expect?.second ?: 0
                val setup = FilmFx.setup(input.film)
                report((i * 2 + 1) * 50 / inputs.size)
                if (w > 0 && h > 0) setup.forImage(w, h, input.ref) { ensureActive() }
                report((i + 1) * 100 / inputs.size)
            }
        } finally {
            if (progress != null) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) { progress(null) }
        }
    }

    /**
     * The composition [comp] → the file [out] with Transformer (the export and the pre-render). [note] = write the result
     * to the crash report (the export). [expect] = the size asked for: a file that came out different is reported in the
     * message afterwards (the encoder chose a size it could make).
     */
    internal suspend fun transform(
        context: Context, comp: Composition, out: File, st: ExportSettings, tenBit: Boolean, note: Boolean = true, expect: Pair<Int, Int>? = null,
        /** The pre-render: every file with the same color description, whatever its first item is (see [OneColorEncoders]). */
        oneColor: Boolean = false, onFilmProgress: ((Int?) -> Unit)? = null,
        /** The composition built anew for the retry below: a build's effects have counted the first try's frames. */
        rebuild: (() -> Composition?)? = null,
        /** The encoder at its ordinary pace from the start (a render begun again after a failure, see [encoderFactory]). */
        calm: Boolean = false,
        /** The user's finished file: its frame rate (null for every other render – they keep the ordinary encoder, see [SdEncoder]). */
        finalFps: Double? = null,
        /**
         * The frame rate of the composition's own grid (FrameRateEffect), told to the encoder in every try; null: Media3's
         * value, the first source's. Apart from [finalFps], which also decides which encoder is taken.
         */
        outputFps: Double? = null, onProgress: (Int) -> Unit,
    ): Result<Unit> {
        // Prepare the actual export nodes before Transformer starts its no-output timer.
        // Cache renders can use a different input resolution and have their own progress.
        if (note) prepareFilm(context, comp, expect, onFilmProgress)
        val software = java.util.concurrent.atomic.AtomicBoolean()
        var progressFailed = false
        // ([sdFps]: null = the ordinary encoder)
        suspend fun encode(comp: Composition, calm: Boolean, sdFps: Double? = null): Result<Unit> = withContext(Dispatchers.Main) {
            // Cancellation can originate on any thread. Keep Transformer and Boost cleanup
            // in the same main-thread scope as start, including a synchronous start failure.
            val handler = android.os.Handler(android.os.Looper.getMainLooper())
            var poll: Runnable? = null
            var active: Transformer? = null
            var boost: Perf.Boost? = null
            try {
                boost = Perf.Boost(context)
                val result = suspendCancellableCoroutine<Result<ExportResult>> { cont ->
                    var fellBack = false
                    val transformer = Transformer.Builder(context)
                        .setAssetLoaderFactory(Perf.assetLoaderFactory(context))
                        .setVideoMimeType(st.codec)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .setEncoderFactory(encoderFactory(context, st, tenBit, calm, outputFps).let { if (st.hlg) HlgEncoders(it) else if (oneColor) OneColorEncoders(it) else SdEncoder.prefer(it, st, tenBit, sdFps, software) })
                        // Dolby Vision through Android's muxer, which writes the Dolby Vision configuration (profile 8.4,
                        // level) into the MP4 – Media3's own muxer leaves it out
                        .apply { if (st.codec == MimeTypes.VIDEO_DOLBY_VISION) setMuxerFactory(androidx.media3.transformer.FrameworkMuxer.Factory()) }
                        // floating point in the whole chain; with 10-bit an RGBA_1010102 surface into the encoder – or a failed
                        // attempt (8 bits into a 10-bit file would be said to be 10; the 8-bit attempt after it says what it is)
                        .setVideoFrameProcessorFactory(VideoPipeline.processorFactory(tenBit, requireTenBit = st.hlg || tenBit))
                        .addListener(object : Transformer.Listener {
                            // keeping HDR: Media3 falls back to tone mapping when no encoder takes the transfer – a file the
                            // user didn't choose, with titles placed for HDR. Refused: stopped, nothing saved (review of 519;
                            // the plan checks the encoder first, this is what a phone answering otherwise gets)
                            override fun onFallbackApplied(composition: Composition, original: androidx.media3.transformer.TransformationRequest, fallback: androidx.media3.transformer.TransformationRequest) {
                                if (original.hdrMode != Composition.HDR_MODE_KEEP_HDR || fallback.hdrMode == Composition.HDR_MODE_KEEP_HDR) return
                                se.gendut.klipp.CrashReport.note("export: Media3 fell back from keeping HDR (mode ${fallback.hdrMode}) – stopped")
                                // (stopped by the progress poll below, as the test build's encoder failure is)
                                fellBack = true
                            }

                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                active = null
                                if (!cont.isActive) return
                                // A short export can finish before the poll observes the fallback.
                                if (fellBack) cont.resume(Result.failure(IllegalStateException(Str.t(R.string.playback_hdr_fallback))))
                                else cont.resume(Result.success(exportResult))
                            }

                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                active = null
                                if (cont.isActive) cont.resume(Result.failure(exportException))
                            }
                        })
                        .build()
                    active = transformer
                    // A cancelled attempt can end before its loss diagnostic was collected.
                    androidx.media3.transformer.KlippLastFrame.takeLost()
                    transformer.start(comp, out.absolutePath)
                    val holder = ProgressHolder()
                    val progress = object : Runnable {
                        override fun run() {
                            if (!cont.isActive) return
                            if (fellBack) {
                                cont.resume(Result.failure(IllegalStateException(Str.t(R.string.playback_hdr_fallback))))
                                return
                            }
                            try {
                                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                                    if (note && ExportTestPoints.takeFailure(holder.progress)) {
                                        cont.resume(Result.failure(IllegalStateException("test point: the encoder failed")))
                                        return
                                    }
                                    onProgress(holder.progress)
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                cont.cancel(e)
                                return
                            } catch (e: Exception) {
                                progressFailed = true
                                if (cont.isActive) cont.resume(Result.failure(e))
                                return
                            }
                            if (cont.isActive) handler.postDelayed(this, 200)
                        }
                    }
                    poll = progress
                    handler.post(progress)
                }
                ensureActive()
                result.map { r ->
                    // what the file actually became (the encoder's choice when it cannot do exactly what was requested)
                    if (note) lastResult = shownSize(expect, r.width, r.height).let { (w, h) -> "${w}×$h" } + (if (r.averageVideoBitrate > 0) " · ${rateText(r.averageVideoBitrate)}" else "") +
                        (sizeMismatch(expect, r.width, r.height)?.let { " · $it" } ?: "")
                    if (note) se.gendut.klipp.CrashReport.note("export done: ${r.width}×${r.height}, requested ${"%.1f".format(st.bitrateMbps)} Mbit/s, got ${"%.1f".format(r.averageVideoBitrate / 1e6)} Mbit/s, ${r.videoEncoderName} ${st.codec.substringAfter('/')}${if (tenBit) " 10-bit" else ""}")
                    Unit
                }
            } finally {
                poll?.let { handler.removeCallbacks(it) }
                try {
                    active?.cancel()
                } catch (e: Exception) {
                    se.gendut.klipp.CrashReport.note("export cancel failed: $e")
                } finally {
                    boost?.close()
                }
            }
        }
        var first = encode(comp, calm, finalFps)
        if (progressFailed) return first
        // The software encoder (SdEncoder) failed on the way: the ordinary one makes the file, with its own retry below.
        if (software.get() && SdEncoder.retryOrdinary(first.exceptionOrNull())) {
            androidx.media3.transformer.KlippLastFrame.takeLost() // (of the file thrown away)
            se.gendut.klipp.CrashReport.note("export 480p: ${SdEncoder.NAME} failed (${causesOf(first.exceptionOrNull())}) – again with the ordinary encoder")
            if (!discardForRetry(out)) return first
            kotlinx.coroutines.delay(250)
            val fresh = (if (rebuild != null) rebuild() else comp) ?: return first
            if (rebuild != null) prepareFilm(context, fresh, expect, onFilmProgress)
            first = encode(fresh, calm)
            if (progressFailed) return first
        }
        return retryMissingFrames(first, note, out) {
            val fresh = (if (rebuild != null) rebuild() else comp) ?: return@retryMissingFrames null
            if (rebuild != null) prepareFilm(context, fresh, expect, onFilmProgress)
            encode(fresh, calm = true)
        }
    }

    private suspend fun discardForRetry(out: File) = withContext(Dispatchers.IO) { !out.exists() || out.delete() }

    private suspend fun retryMissingFrames(
        first: Result<Unit>, note: Boolean, out: File, retry: suspend () -> Result<Unit>?,
    ): Result<Unit> {
        // The encoder can silently lose output during a process suspension.
        // Retry only that failure, before publishing, with the same picture settings – but at the encoder's ordinary pace:
        // asked for its highest (840 frames/s on the S21 Ultra) it lost a frame again in the second try as well.
        // A cancelled job must not start another Transformer.
        androidx.media3.transformer.KlippLastFrame.takeLost().let { if (it > 0) se.gendut.klipp.CrashReport.note("the encoder left out the last frame ($it) – the file ends one frame earlier") }
        val loss = first.exceptionOrNull()?.cause as? androidx.media3.transformer.ExportException.MissingVideoFrames
            ?: return first
        se.gendut.klipp.CrashReport.note("export: ${loss.message} – discarding incomplete file")
        if (!note || !discardForRetry(out)) return first
        kotlinx.coroutines.delay(250)
        val second = retry() ?: return first
        androidx.media3.transformer.KlippLastFrame.takeLost().let { if (it > 0) se.gendut.klipp.CrashReport.note("the encoder left out the last frame ($it) – the file ends one frame earlier") }
        if (second.exceptionOrNull()?.cause is androidx.media3.transformer.ExportException.MissingVideoFrames) {
            withContext(Dispatchers.IO) { out.delete() }
        }
        return second
    }

    /** The message when the file's size isn't the one asked for (a few pixels of encoder alignment don't count). */
    /** The file's size as it plays: a portrait export is written as landscape with a rotation – shown the way the project stands. */
    internal fun shownSize(expect: Pair<Int, Int>?, w: Int, h: Int): Pair<Int, Int> {
        if (expect == null) return w to h
        val portrait = expect.second > expect.first
        return if (portrait == (h > w) || w == h) w to h else h to w
    }

    internal fun sizeMismatch(expect: Pair<Int, Int>?, w: Int, h: Int): String? {
        if (expect == null || w <= 0 || h <= 0) return null
        val (ew, eh) = expect
        // the same frame turned (portrait written as rotated landscape) is the same size
        val same = (kotlin.math.abs(w - ew) <= 16 && kotlin.math.abs(h - eh) <= 16) || (kotlin.math.abs(w - eh) <= 16 && kotlin.math.abs(h - ew) <= 16)
        if (same) return null
        se.gendut.klipp.CrashReport.note("export: asked for ${ew}×${eh}, the file became ${w}×${h}")
        return Str.t(R.string.playback_export_size_mismatch, ew, eh)
    }

    /** [file] → Movies/Klipp as [name] (pending until written, synced, closed and checked); [cancelled] is asked during the copy and before publishing, never after ([ExportPublish]). */
    private fun saveToMovies(context: Context, file: File, name: String, sound: SoundFormat?, cancelled: () -> Boolean): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.${sound?.ext ?: "mp4"}")
            if (sound != null) put(MediaStore.Audio.Media.TITLE, name)
            put(MediaStore.Video.Media.MIME_TYPE, sound?.mime ?: "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Video.Media.RELATIVE_PATH, (if (sound == null) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_MUSIC) + "/Klipp")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        return ExportPublish.moviesOrKeep(context, file, name, cancelled) {
            val uri = context.contentResolver.insert(if (sound == null) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: error(Str.t(R.string.playback_create_file_failed))
            ExportPublish.Movies(context, uri)
        }
    }

    /**
     * [i] → [o]; stops with a CancellationException when [cancelled] (checked every 64 KiB). Halfway (the bytes so far in
     * the file) the test build's [ExportLatch] may hold it.
     */
    internal fun copyFile(i: java.io.InputStream, o: java.io.OutputStream, size: Long, cancelled: () -> Boolean = { false }) {
        val buf = ByteArray(1 shl 16)
        var n = 0L
        var half = false
        while (true) {
            if (cancelled()) throw kotlinx.coroutines.CancellationException("export cancelled in the copy into Movies")
            val r = i.read(buf)
            if (r < 0) break
            o.write(buf, 0, r)
            n += r
            if (!half && n >= size / 2) { half = true; o.flush(); ExportLatch.atCopy(n, cancelled) }
        }
    }
}

/**
 * The timeline's look on the CPU (same order and math as the Media3 effects in [CompositionBuilder.videoEffects]),
 * so the preview can show the change while the slider is dragged.
 */
fun Look.applyTo(src: android.graphics.Bitmap): android.graphics.Bitmap {
    if (isNeutral) return src
    val w = src.width; val h = src.height
    val px = IntArray(w * h)
    src.getPixels(px, 0, w, 0, 0, w, h)
    val e = Math.pow(2.0, exposure.toDouble()).toFloat()
    val rs = e * (1f + 0.18f * temp); val gsc = e * (1f - 0.12f * tint); val bs = e * (1f - 0.18f * temp)
    val c = contrast.coerceIn(-1f, 1f)
    val cf = (1f + c) / (1.0001f - c)
    val doC = kotlin.math.abs(contrast) > 0.005f
    val dS = (sat * 100f).coerceIn(-100f, 100f) / 100f
    val doS = kotlin.math.abs(sat) > 0.005f
    val l = lut?.takeIf { lutMix > 0.005f }
    val mix = lutMix.coerceIn(0f, 1f)
    for (i in px.indices) {
        val p = px[i]
        var r = ((p shr 16) and 255) / 255f * rs
        var g = ((p shr 8) and 255) / 255f * gsc
        var b = (p and 255) / 255f * bs
        r = r.coerceIn(0f, 1f); g = g.coerceIn(0f, 1f); b = b.coerceIn(0f, 1f)
        if (l != null) {
            val o = l.applyTetrahedral(r, g, b)
            r += (o[0] - r) * mix; g += (o[1] - g) * mix; b += (o[2] - b) * mix
        }
        if (doC) {
            r = (cf * (r - 0.5f) + 0.5f).coerceIn(0f, 1f); g = (cf * (g - 0.5f) + 0.5f).coerceIn(0f, 1f); b = (cf * (b - 0.5f) + 0.5f).coerceIn(0f, 1f)
        }
        if (doS) {
            // HSL: the saturation is shifted by dS (like Media3's HslAdjustment)
            val mx = maxOf(r, g, b); val mn = minOf(r, g, b)
            val li = (mx + mn) / 2f
            val d = mx - mn
            if (d > 1e-5f) {
                val s0 = if (li > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
                val s1 = (s0 + dS).coerceIn(0f, 1f)
                val k = s1 / s0
                // same hue and lightness, scaled saturation: the distance to gray is scaled
                r = (li + (r - li) * k).coerceIn(0f, 1f); g = (li + (g - li) * k).coerceIn(0f, 1f); b = (li + (b - li) * k).coerceIn(0f, 1f)
            }
        }
        px[i] = (p and -0x1000000) or ((r * 255f + 0.5f).toInt() shl 16) or ((g * 255f + 0.5f).toInt() shl 8) or (b * 255f + 0.5f).toInt()
    }
    return android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
}

/**
 * The main player's frames as they are released to its view (presentation time = timeline time less [originUs], and the
 * time each is shown at): the layers keep their players on the same screen refresh by them (LayerSync.Rate).
 */
object MainFrames {
    internal val released = se.gendut.klipp.ReleasedFrames(kind = "mainreleased")
    @Volatile var originUs = 0L
    internal var clipTime: TimeBase? = null
    // A token, never the player or its context. One player can serve several compositions.
    @Volatile private var owner: Any? = null
    internal fun ownsClock(token: Any) = owner === token
    internal fun startClock(token: Any, origin: Long, time: TimeBase?) = synchronized(released) {
        released.clear()
        originUs = origin
        clipTime = time
        owner = token
    }
    internal fun dropClock(token: Any) = synchronized(released) {
        if (ownsClock(token)) {
            owner = null
            released.clear()
            originUs = 0L
            clipTime = null
        }
    }

    /**
     * The main player's HDR mode (Composition.HDR_MODE_*, its tone mapping after a failed first path included): a film
     * clip's paused HDR still is read through the chain tone-mapped the same way ([se.gendut.klipp.Frames.loadDeep]).
     */
    @Volatile var hdrMode = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR

    /** Undo the renderer offset removed by TimeBase.seconds. Film runs before grid presentation. */
    internal fun filmUs(at: Double, sourceIn: Double, speed: Double): Long {
        val offset = clipTime?.last?.let { it.first - Math.round(it.second * 1e6) } ?: 0L
        val lead = minOf(FrameGrid.LEAD_US, Math.round(sourceIn * 1e6)).coerceAtLeast(0L)
        return Math.round(at * 1e6 + lead / kotlin.math.abs(speed).coerceAtLeast(1e-6)) - originUs + offset
    }
}

/**
 * What one playback update ([ProgramPlayback.update]) plans, each thing once: the pre-render chunks (from the plan with
 * the transitions), the plan that plays (transitions as cuts, the ready chunks in their place – [RenderCache.playPlan]),
 * its cuts for the paused seeks, the files it plays for the rebuild key, and the plan itself for the build
 * ([CompositionBuilder.buildFull]'s planned, [transform] its planTransform). The update planned the cuts plan twice (once
 * for the cuts, once in the build) and asked each chunk whether it is ready – a file check – three or four times, all on
 * the main thread; and the cuts, the key and the player could each see another chunk ready or another probed length.
 * Nothing is kept from one update to the next.
 */
internal class PlaybackPlans private constructor(
    val chunks: List<RenderCache.Chunk>,
    val windows: List<ClosedFloatingPointRange<Double>>,
    val planned: CompositionBuilder.Planned?,
    /** [planned]'s plan as it plays (null: nothing to plan, or planning failed – the build then plans it itself). */
    val play: LayerPlan?,
    val cuts: DoubleArray,
    val usedFiles: String,
    private val fps: Double,
    private val ready: (RenderCache.Chunk) -> Boolean,
    private val gradeOf: (Long) -> ClipGrade?,
    private val pictureOf: (Long) -> StackCover.Picture? = { null },
    private val fpsOf: (Long) -> Double = { 0.0 },
    /** The clips [play] keeps as layers of their own whatever their blend mode ([BlendRoutes]). */
    val apart: Set<Long> = emptySet(),
) {
    /** The build's planTransform: [play] for [planned]'s plan; a plan the build made itself is substituted as before. */
    fun transform(p: LayerPlan): LayerPlan =
        if (play != null && p === planned?.plan) play else RenderCache.playPlan(p, chunks, windows, fps, ready, gradeOf = gradeOf, pictureOf = pictureOf, fpsOf = fpsOf)

    companion object {
        /** [isReady] = whether a chunk's file is there ([RenderCache.isReady]); asked at most once per chunk here. */
        fun of(
            s: Snapshot, uriOf: (Long) -> Uri?, videoUriOf: (Long) -> Uri?, grades: Map<Long, ClipGrade>,
            isReady: (RenderCache.Chunk) -> Boolean = RenderCache::isReady,
        ): PlaybackPlans = routed(s, uriOf, videoUriOf, grades, emptySet(), emptySet(), isReady)

        /**
         * [of] with the clips kept as layers of their own ([apart]) and those whose stretches play live though a render is
         * ready ([live]), see [BlendRoutes]. Neither where the stack can't be played live: more upper layers than the phone
         * carries, or [stacksLive] false (they show only from their render, see [LookPath.RENDERED]).
         */
        fun routed(
            s: Snapshot, uriOf: (Long) -> Uri?, videoUriOf: (Long) -> Uri?, grades: Map<Long, ClipGrade>,
            apart: Set<Long>, live: Set<Long>, isReady: (RenderCache.Chunk) -> Boolean = RenderCache::isReady, stacksLive: Boolean = true,
        ): PlaybackPlans {
            val chunks = runCatching { CompositionBuilder.previewPlan(s, uriOf)?.let { RenderCache.chunks(it, { id -> grades[id] }, uriOf, s.fps, VideoPipeline.renderShortFor(it.width, it.height)) } }
                .getOrNull().orEmpty()
            val known = java.util.IdentityHashMap<RenderCache.Chunk, Boolean>()
            val windows = RenderCache.transitionWindows(s)
            val planned = runCatching { CompositionBuilder.planned(s, uriOf, videoUriOf, transitions = false) }.getOrNull()
            val carried = stacksLive && planned?.plan?.let { it.layers.size - 1 <= RenderCache.liveUpperLayers } == true
            val kept = if (carried) apart else emptySet()
            val tried = if (!carried || live.isEmpty()) emptyList() else
                s.playable().sequence?.video.orEmpty().flatMap { it.clips }.filter { it.id in live }.map { it.start..it.end }
            fun over(c: RenderCache.Chunk, r: ClosedFloatingPointRange<Double>) = c.a < r.endInclusive - 1e-6 && c.b > r.start + 1e-6
            // (a transition is only ever shown from its render)
            val ready = { c: RenderCache.Chunk ->
                known.getOrPut(c) { (tried.none { over(c, it) } || windows.any { over(c, it) }) && isReady(c) }
            }
            val playable = RenderCache.playable(chunks, windows, ready)
            val gradeOf = { id: Long -> BlendRoutes.planned(grades[id], id in kept) }
            val pictureOf = { item: Long -> CoverSizes.of(uriOf(item)) }
            val fpsOf = s::fpsOf
            val play = runCatching { planned?.plan?.let { RenderCache.playPlan(it, chunks, windows, s.fps, ready, gradeOf = gradeOf, pictureOf = pictureOf, fpsOf = fpsOf) } }.getOrNull()
            val cuts = play?.let { CutSeek.cutsOf(it.layers.lastOrNull()) } ?: CutSeek.cutsOf(s)
            return PlaybackPlans(chunks, windows, planned, play, cuts, RenderCache.usedFiles(playable, ready), s.fps, ready, gradeOf, pictureOf, s::fpsOf, kept)
        }
    }
}

/** The program player's rebuild key for the timeline (see ProgramPlayback.keyOf). */
internal object PlaybackKey {
    /**
     * Key for what affects playback (clips, positions, sources, properties) – not in/out in the source. [head] is the
     * player's own state (look, master, HDR fallback, the grades' structure); [videoUriOf] the file an item plays from.
     */
    fun timeline(s: Snapshot, head: String, videoUriOf: (Long) -> Any?): String {
        val q = s.sequence ?: return ""
        val sb = StringBuilder()
        sb.append(head).append('#').append(q.width).append('x').append(q.height).append(q.captions).append('#')
        // the sequence settings the composition is built from, each on its own: the frame rate (the preview's frame-rate
        // effect), the sample rate (the mix's rate, set at a build) and Mono/Stereo (the preview's downmix). Project
        // settings can change the frame rate or the sample rate alone, with no clip moved – the player kept the old build
        sb.append(s.fps).append('@').append(q.sampleRate).append('/').append(q.mix).append('#')
        for (t in q.video + q.audio) {
            sb.append(t.id).append(t.enabled).append(t.muted).append(t.solo).append(t.volumeDb).append(t.transitions).append(t.volKf).append(t.autoMode)
                .append(t.afx.map { it.copy(params = emptyMap()) }).append('|')
            // a move on one edge of a clip plays live: its motion blur (the app's own, not in the snapshot) is built into the
            // player's effects. (Between two clips it is seen only pre-rendered – the files in use tell of it)
            for (x in t.transitions) if ((x.from == null) != (x.to == null)) TransitionLooks.blurOf(x.from, x.to).let { if (it != 1f) sb.append("blur").append(x.id).append('=').append(it).append('|') }
            // the audio effects' values change live in the chains (no rebuild) – only which effects exist counts. A clip's
            // name, color label, group and link are only shown in the timeline: nothing that builds the player (the
            // composition, the layers, the sound, the render and node caches) reads them, so a label or Group/Ungroup
            // doesn't rebuild the player. Should one of them come to change the picture or sound, take it out of this list.
            for (c in t.clips) {
                sb.append(c.copy(name = "", label = null, group = null, link = null, afx = c.afx.map { it.copy(params = emptyMap()) }))
                    .append(':').append(videoUriOf(c.item)).append(';')
            }
        }
        return sb.toString()
    }
}

/** Only an invalid decoder state merits recreating the player. */
internal class CodecRetry {
    private var used = false
    fun reset() { used = false }
    fun take(code: Int, cause: Throwable): Boolean {
        if (used || code != androidx.media3.common.PlaybackException.ERROR_CODE_DECODING_FAILED ||
            cause !is IllegalStateException || cause is android.media.MediaCodec.CodecException) return false
        used = true
        return true
    }
}

/**
 * What to do about a player that should play and stands still: first a frame on (NUDGE – the seek's flush frees most
 * stalls, and a rebuild costs far more), then a fresh player (REBUILD), then stop and say so. One of each: only two
 * seconds of advancing playback gives them back – seeks on without end stepped through the project. A seek or a new
 * player's first position is not progress.
 */
internal class BufferingWatch {
    enum class Action { WAIT, NUDGE, REBUILD, STOP }
    private var since: Long? = null
    /** The decoder's own work (frames it was given), and since when it has been at it without a picture. */
    private var worked = -1L
    private var workingSince: Long? = null
    /** How many of the steps are used: 0 none, 1 the seek, 2 the rebuild. */
    private var used = 0
    private var previous: Long? = null
    private var buffered: Long? = null
    private var advancingSince: Long? = null
    /** The position last changed by a seek: the decoder may still be on its way from the keyframe before it. */
    private var sought = false
    private var seeksSeen = -1
    /** The seek on couldn't be made (the timeline's end): a rebuild took its place, and is used too. */
    fun rebuilt() { used = 2 }
    val stable get() = advancingSince == Long.MIN_VALUE

    /**
     * [blocked]: buffering though it should play; [ready]: says it plays. [bufferedMs]: how far is loaded – growing, it
     * is only slow, not stuck (Media3's composition player never says that it loads: its isLoading is always false).
     * [work]: how many frames the decoder has been given – growing, it is on its way from the keyframe before (4K with 8 s
     * between them takes seconds; the seek on and the rebuild made it start over twice, 6 s instead of 2). Not for
     * longer than [WORK_LIMIT_MS]: a decoder that never gets there is stuck too.
     * [seeks]: how many seeks were asked for so far (a short one can't be told from playing on by its position).
     */
    fun poll(timeMs: Long, positionMs: Long, playing: Boolean, blocked: Boolean, ready: Boolean = false, bufferedMs: Long = 0, seeks: Int = 0, work: Long = -1): Action {
        val before = previous
        val moved = before != positionMs
        previous = positionMs
        val loading = stillLoading(timeMs, moved, blocked, bufferedMs, work)
        if (moved && before != null) sought = positionMs < before || positionMs - before > 500
        if (seeks != seeksSeen) { sought = seeksSeen >= 0; seeksSeen = seeks; since = null }
        noteRecovery(timeMs, positionMs, before, playing)
        if ((!ready && (!blocked || playing)) || moved || loading) {
            since = null
            return Action.WAIT
        }
        return standing(timeMs, ready)
    }

    /** Is it only slow: more loaded, or the decoder still at work (see [poll]). */
    private fun stillLoading(timeMs: Long, moved: Boolean, blocked: Boolean, bufferedMs: Long, work: Long): Boolean {
        val decoding = blocked && worked >= 0 && work > worked
        worked = work
        if (!blocked || moved) workingSince = null
        else if (decoding && workingSince == null) workingSince = timeMs
        val loading = blocked && (buffered.let { it != null && bufferedMs > it } || (decoding && timeMs - (workingSince ?: timeMs) < WORK_LIMIT_MS))
        buffered = bufferedMs
        return loading
    }

    /** Gives the steps back after two seconds of advancing playback. */
    private fun noteRecovery(timeMs: Long, positionMs: Long, before: Long?, playing: Boolean) {
        // A seek or the first ticks from a replacement are not recovery.
        if (!playing || before == null || positionMs <= before || positionMs - before > 500) {
            advancingSince = null
        } else if (!stable) {
            val first = advancingSince ?: timeMs.also { advancingSince = it }
            if (timeMs - first >= 2000L) {
                used = 0
                advancingSince = Long.MIN_VALUE
            }
        }
    }

    /** Standing still: the next step once it has lasted long enough. */
    private fun standing(timeMs: Long, ready: Boolean): Action {
        val start = since ?: timeMs.also { since = it }
        val limit = when {
            used == 2 -> 5000L
            ready -> 3000L
            used == 1 || sought -> 1500L
            else -> 300L
        }
        if (timeMs - start < limit) return Action.WAIT
        since = null
        // (READY and standing: a seek on never freed that one, measured on the vivo – a fresh player at once)
        return when {
            used == 2 -> Action.STOP
            used == 1 || ready -> { used = 2; Action.REBUILD }
            else -> { used = 1; Action.NUDGE }
        }
    }

    private companion object { const val WORK_LIMIT_MS = 10_000L }
}
