package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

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
            val opened = try { a.setDataSource(c, uri, null); null } catch (t: Throwable) { t }
            if (opened == null && hasAudio(a.trackCount) { a.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }) return AudioExtractor(a, null)
            val m = runCatching {
                androidx.media3.inspector.MediaExtractorCompat(
                    androidx.media3.extractor.DefaultExtractorsFactory(), androidx.media3.datasource.DefaultDataSource.Factory(c),
                ).also { e -> try { e.setDataSource(uri, 0) } catch (t: Throwable) { e.release(); throw t } }
            }.getOrNull()
            if (m != null && hasAudio(m.trackCount) { m.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }) { a.release(); return AudioExtractor(null, m) }
            m?.release()
            if (opened != null) { a.release(); throw opened }
            return AudioExtractor(a, null)
        }
    }
}

/**
 * Stereo from a stream of more than two channels, by the usual layout of n channels (WAVE order: front left, front
 * right, centre, LFE, back left, back right, side left, side right): the centre on both sides and the surrounds on
 * theirs at −3 dB, the LFE left out – as the phone folds a 5.1 film down. A clip that plays a whole stream of more than
 * two channels plays this: before, it played only the first two (a film's dialogue, in the centre, was gone), and on
 * the player's old path Media3 refused the six channels and the whole preview went silent.
 */
object Downmix {
    private const val H = 0.70710677f

    /** The (left, right) gains of channel [c] of an [n]-channel stream (n ≥ 1; one or two pass as they are). */
    fun gains(n: Int, c: Int): Pair<Float, Float> {
        if (n == 1) return 1f to 1f
        val side: (Int) -> Pair<Float, Float> = { k -> if (k % 2 == 0) H to 0f else 0f to H }
        return when {
            c == 0 -> 1f to 0f
            c == 1 -> 0f to 1f
            n == 2 -> 0f to 0f
            n == 4 -> side(c)                      // FL FR BL BR (quad)
            c == 2 -> H to H                       // the centre
            c == 3 && n >= 6 -> 0f to 0f           // the LFE
            n == 5 -> side(c - 1)                  // FL FR FC BL BR
            n == 7 && c == 4 -> 0.5f to 0.5f       // FL FR FC LFE BC SL SR: the back centre
            n == 7 -> side(c - 1)
            else -> side(c)                        // 6: BL BR; 8: BL BR SL SR; more: by side
        }
    }

    /** Row-major (input channel, output channel) gains for [n] → 2, as Media3's ChannelMixingMatrix takes them. */
    fun matrix(n: Int): FloatArray = FloatArray(n * 2).also { m ->
        for (c in 0 until n) { val (l, r) = gains(n, c); m[c * 2] = l; m[c * 2 + 1] = r }
    }

    /** Frames [from, from + frames) of interleaved [src] ([n] channels) as interleaved stereo. */
    fun toStereo(src: FloatArray, n: Int, from: Int, frames: Int): FloatArray {
        val g = matrix(n)
        val out = FloatArray(frames * 2)
        for (f in 0 until frames) {
            val base = (from + f) * n
            var l = 0f; var r = 0f
            for (c in 0 until n) { val s = src[base + c]; l += s * g[c * 2]; r += s * g[c * 2 + 1] }
            out[f * 2] = l; out[f * 2 + 1] = r
        }
        return out
    }

    /** 16-bit little-endian interleaved PCM of [n] channels in [raw], rewritten as stereo (clipped to 16 bit). */
    fun rawToStereo(raw: java.io.File, n: Int) {
        // 32-bit float in and out (the rendered effects' input): nothing clipped – a 5.1's correlated channels pass full
        // scale, and a later volume must take them down undistorted (the alpha.15 review's F14: 16 bits, clamped)
        val g = matrix(n)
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
