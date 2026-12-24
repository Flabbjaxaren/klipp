package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * A file's samples for the app's own audio reading (waveforms, reversed sound, rendered effects): Android's extractor,
 * or – when that finds no audio track it can read – the player's (Media3's). Android's reads no AC-3 in Matroska
 * ("A_AC3 is not supported": a film's 5.1 mix in an .mkv): the player played the sound, but the waveform stayed empty
 * and a reversed or rendered clip never got its sound. The same calls as [MediaExtractor].
 */
@OptIn(UnstableApi::class)
class AudioExtractor private constructor(
    private val a: MediaExtractor?,
    private val m: androidx.media3.inspector.MediaExtractorCompat?,
) {
    val trackCount: Int get() = a?.trackCount ?: m!!.trackCount
    fun getTrackFormat(i: Int): MediaFormat = a?.getTrackFormat(i) ?: m!!.getTrackFormat(i)
    fun selectTrack(i: Int) { if (a != null) a.selectTrack(i) else m!!.selectTrack(i) }
    /** [MediaExtractor.SEEK_TO_PREVIOUS_SYNC] and the others (Media3's use the same values). */
    fun seekTo(timeUs: Long, mode: Int) { if (a != null) a.seekTo(timeUs, mode) else m!!.seekTo(timeUs, mode) }
    fun readSampleData(b: ByteBuffer, offset: Int): Int = a?.readSampleData(b, offset) ?: m!!.readSampleData(b, offset)
    val sampleTime: Long get() = a?.sampleTime ?: m!!.sampleTime
    fun advance(): Boolean = a?.advance() ?: m!!.advance()
    fun release() { a?.release(); m?.release() }
    /** Whether this is the player's extractor (Android's had no audio for the file). */
    val isPlayers: Boolean get() = m != null

    companion object {
        private fun hasAudio(count: Int, mime: (Int) -> String?) = (0 until count).any { mime(it)?.startsWith("audio/") == true }

        /**
         * The file at [uri]: Android's extractor when it has an audio track, else the player's when that has one; else
         * Android's (the caller finds no audio, as before). A file Android can't open at all is tried with the player's.
         */
        fun open(c: Context, uri: Uri): AudioExtractor {
            val a = MediaExtractor()
            val opened = try { a.setSource(c, uri); null } catch (t: Throwable) { t }
            if (opened == null && hasAudio(a.trackCount) { a.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }) return AudioExtractor(a, null)
            val m = runCatching { players(c, uri) }.getOrNull()
            if (m != null && hasAudio(m.trackCount) { m.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }) { a.release(); return AudioExtractor(null, m) }
            m?.release()
            if (opened != null) { a.release(); throw opened }
            return AudioExtractor(a, null)
        }

        /** The file at [uri] by the extractor asked for, never the other ([AudioStreams.openStream]). */
        internal fun openBy(c: Context, uri: Uri, player: Boolean): AudioExtractor =
            if (player) AudioExtractor(null, players(c, uri))
            else AudioExtractor(MediaExtractor().also { e -> try { e.setSource(c, uri) } catch (t: Throwable) { e.release(); throw t } }, null)

        private fun players(c: Context, uri: Uri) = androidx.media3.inspector.MediaExtractorCompat(
            se.gendut.klipp.engine.PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(c),
        ).also { e -> try { e.setDataSource(uri, 0) } catch (t: Throwable) { e.release(); throw t } }
    }
}

/**
 * Stereo from a stream of more than two channels, by where its channels play ([ChannelLayout]: the user's choice, the
 * file's or decoder's channel mask, else the usual order for the count – WAVE: front left, front right, centre, LFE,
 * back left, back right, side left, side right): the centre on both sides and the surrounds on theirs at −3 dB, the LFE
 * left out – as the phone folds a 5.1 film down. A clip that plays a whole stream of more than two channels plays this:
 * before, it played only the first two (a film's dialogue, in the centre, was gone), and on the player's old path
 * Media3 refused the six channels and the whole preview went silent. (By the count alone, a 2.1 stream's LFE went into
 * the centre and an L-C-R-S stream's surround to the back left – the alpha.15 review's F15.)
 */
object Downmix {
    /** The (left, right) gains of channel [c] of [layout] (one channel: both sides at full level; L R: as they are). */
    fun gains(layout: ChannelLayout, c: Int): Pair<Float, Float> {
        if (layout.count == 1) return 1f to 1f
        val s = layout.speakers[c]
        return s.left to s.right
    }

    /** By the count alone: the usual order ([ChannelLayouts.assumed]). */
    fun gains(n: Int, c: Int): Pair<Float, Float> = gains(ChannelLayouts.assumed(n), c)

    /** Row-major (input channel, output channel) gains for [layout] → 2, as Media3's ChannelMixingMatrix takes them. */
    fun matrix(layout: ChannelLayout): FloatArray = FloatArray(layout.count * 2).also { m ->
        for (c in 0 until layout.count) { val (l, r) = gains(layout, c); m[c * 2] = l; m[c * 2 + 1] = r }
    }

    fun matrix(n: Int): FloatArray = matrix(ChannelLayouts.assumed(n))

    /** Frames [from, from + frames) of interleaved [src] ([layout]'s channels) as interleaved stereo. */
    fun toStereo(src: FloatArray, layout: ChannelLayout, from: Int, frames: Int): FloatArray {
        val n = layout.count
        val g = matrix(layout)
        val out = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val base = (from + f) * n
            var l = 0f; var r = 0f
            for (c in 0 until n) { val s = src[base + c]; l += s * g[c * 2]; r += s * g[c * 2 + 1] }
            out[f * 2] = l; out[f * 2 + 1] = r
        }
        return out
    }

    fun toStereo(src: FloatArray, n: Int, from: Int, frames: Int): FloatArray = toStereo(src, ChannelLayouts.assumed(n), from, frames)

    fun rawToStereo(raw: java.io.File, n: Int) = rawToStereo(raw, ChannelLayouts.assumed(n))

    fun rawToStereo(raw: java.io.File, layout: ChannelLayout) {
        val n = layout.count
        // 32-bit float in and out (the rendered effects' input): nothing clipped – a 5.1's correlated channels pass full
        // scale, and a later volume must take them down undistorted (the alpha.15 review's F14: 16 bits, clamped)
        val g = matrix(layout)
        val tmp = java.io.File(raw.path + ".mix")
        val inFrame = 4 * n
        raw.inputStream().buffered(1 shl 16).use { ins ->
            tmp.outputStream().buffered(1 shl 16).use { os ->
                val f = ByteArray(inFrame)
                val fb = java.nio.ByteBuffer.wrap(f).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                val o = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                while (true) {
                    var k = 0
                    while (k < inFrame) { val r = ins.read(f, k, inFrame - k); if (r < 0) break; k += r }
                    if (k < inFrame) break
                    var l = 0f; var r = 0f
                    for (c in 0 until n) { val s = fb.getFloat(4 * c); l += s * g[c * 2]; r += s * g[c * 2 + 1] }
                    o.clear(); o.putFloat(l).putFloat(r)
                    os.write(o.array())
                }
            }
        }
        if (!tmp.renameTo(raw)) { tmp.delete(); error("could not fold the channels down to stereo") }
    }
}
