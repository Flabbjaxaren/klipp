package se.gendut.klipp.engine

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.inspector.MediaExtractorCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Klipp's own AC-3 / E-AC-3 decoder on the phone ([Ac3Decoder], through [MediaDecoder.audio] as every decoding loop gets
 * it): every channel at the level it was coded at, in Android's order and mask, linear at every level. The phone's own
 * decoder raised a tone 40 dB below full scale by 22 dB and clipped one 10 dB below it.
 *
 * The files (assets/ac3, made with FFmpeg): tones51 – 5.1 AC-3 in Matroska, a tone per channel at −18 dBFS (front left
 * 500 Hz, front right 700, centre 300, LFE 60, surround left 900, surround right 1100); tones51_eac3 – the same as E-AC-3
 * in MP4; tones20 – stereo AC-3, 300 Hz left and 500 right; sweep51 – 5.1 AC-3, a 500 Hz tone on the front left stepping
 * through −40, −30, −20, −10, −3 and −0.4 dBFS, a second each.
 */
@RunWith(AndroidJUnit4::class)
class Ac3DecoderTest {
    private class Decoded(val name: String, val channels: Int, val mask: Int, val rate: Int, val encoding: Int, val samples: FloatArray, val firstUs: Long, val lastUs: Long) {
        val frames get() = samples.size / channels
    }

    private fun decode(asset: String, float: Boolean = false): Decoded {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val f = File(ctx.cacheDir, asset.substringAfterLast('/'))
        InstrumentationRegistry.getInstrumentation().context.assets.open(asset).use { i -> f.outputStream().use { i.copyTo(it) } }
        val ex = MediaExtractorCompat(PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(ctx))
        ex.setDataSource(Uri.fromFile(f), 0)
        val track = (0 until ex.trackCount).first { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        if (float) fmt.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
        val c = MediaDecoder.audio(fmt.getString(MediaFormat.KEY_MIME)!!)
        try {
            c.configure(fmt, null, null, 0)
            c.start()
            val feed = CodecInput(c)
            val info = MediaCodec.BufferInfo()
            val out = ArrayList<FloatArray>()
            var inDone = false
            var ch = 0; var mask = 0; var rate = 0; var enc = AudioFormat.ENCODING_PCM_16BIT
            var first = -1L; var last = -1L
            var spins = 0
            while (spins++ < 100_000) {
                if (!inDone) {
                    val i = c.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(feed.buffer(i), 0)
                        if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { feed.queue(i, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = c.outputFormat
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT); rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    mask = if (of.containsKey(MediaFormat.KEY_CHANNEL_MASK)) of.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0
                    enc = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                } else if (o >= 0) {
                    if (info.size > 0) {
                        val b = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        b.position(info.offset); b.limit(info.offset + info.size)
                        out += PcmSamples.floats(b.slice().order(ByteOrder.nativeOrder()), info.size, enc)
                        if (first < 0) first = info.presentationTimeUs
                        last = info.presentationTimeUs
                    }
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            val all = FloatArray(out.sumOf { it.size }).also { var p = 0; for (s in out) { s.copyInto(it, p); p += s.size } }
            return Decoded(c.name, ch, mask, rate, enc, all, first, last)
        } finally {
            c.stop(); c.release(); ex.release(); f.delete()
        }
    }

    /** The amplitude of [hz] in channel [k] over frames [from, to). */
    private fun tone(d: Decoded, k: Int, hz: Double, from: Int, to: Int): Double {
        var re = 0.0; var im = 0.0
        for (f in from until to) { val v = d.samples[f * d.channels + k]; val w = 2 * Math.PI * hz * f / d.rate; re += v * cos(w); im += v * sin(w) }
        return 2 * sqrt(re * re + im * im) / (to - from)
    }

    private fun db(v: Double) = 20 * log10(v + 1e-12)

    private val tones51 = doubleArrayOf(500.0, 700.0, 300.0, 60.0, 900.0, 1100.0)
    /** Front left, right, centre, LFE, surround left and right (FFmpeg's 5.1: side surrounds). */
    private val mask51 = 0x4 or 0x8 or 0x10 or 0x20 or 0x800 or 0x1000

    private fun checkTones51(d: Decoded) {
        assertEquals("klipp.ac3.decoder", d.name)
        assertEquals(6, d.channels)
        assertEquals(mask51, d.mask)
        assertEquals(48000, d.rate)
        assertTrue("about 2 s: ${d.frames}", abs(d.frames - 96000) <= 2 * 1536)
        val from = 24000; val to = 72000
        for (k in 0 until 6) for ((j, hz) in tones51.withIndex()) {
            val a = db(tone(d, k, hz, from, to))
            if (j == k) assertEquals("channel $k, its own $hz Hz at −18 dBFS", -18.06, a, 0.3)
            else assertTrue("channel $k: $hz Hz belongs elsewhere ($a dB)", a < -50)
        }
    }

    @Test fun ac3InMatroskaKeepsEveryChannelAtItsLevel() = checkTones51(decode("ac3/tones51.mka"))

    @Test fun eac3InMp4KeepsEveryChannelAtItsLevel() = checkTones51(decode("ac3/tones51_eac3.mp4"))

    @Test fun stereoStaysApart() {
        val d = decode("ac3/tones20.mka")
        assertEquals(2, d.channels)
        assertEquals(0x4 or 0x8, d.mask)
        assertEquals(-18.06, db(tone(d, 0, 300.0, 24000, 72000)), 0.3)
        assertEquals(-18.06, db(tone(d, 1, 500.0, 24000, 72000)), 0.3)
        assertTrue(db(tone(d, 0, 500.0, 24000, 72000)) < -50 && db(tone(d, 1, 300.0, 24000, 72000)) < -50)
    }

    /** No levelling: the same gain (none) at every level, no clipping. */
    @Test fun linearAtEveryLevel() {
        val d = decode("ac3/sweep51.mka")
        for ((k, level) in listOf(-40.0, -30.0, -20.0, -10.0, -3.1, -0.45).withIndex()) {
            val a = db(tone(d, 0, 500.0, k * 48000 + 12000, k * 48000 + 36000))
            assertEquals("step $k", level, a, 0.3)
        }
        assertTrue(d.samples.maxOf { abs(it) } < 0.97f)
    }

    /** Asked for float: float, the same values (16-bit: within one step). */
    @Test fun floatWhenAsked() {
        val s = decode("ac3/tones51.mka")
        val f = decode("ac3/tones51.mka", float = true)
        assertEquals(AudioFormat.ENCODING_PCM_16BIT, s.encoding)
        assertEquals(AudioFormat.ENCODING_PCM_FLOAT, f.encoding)
        assertEquals(s.samples.size, f.samples.size)
        for (i in s.samples.indices) assertEquals(f.samples[i], s.samples[i], 1.01f / 32768f)
    }

    /** Times as the file's: the first block at 0, the last one frame of 1536 samples from the end. */
    @Test fun blockTimes() {
        val d = decode("ac3/tones51.mka")
        assertEquals(0L, d.firstUs)
        val want = (d.frames - 1536) * 1_000_000L / 48000
        assertTrue("last block at ${d.lastUs} µs, not $want", abs(d.lastUs - want) <= 1000)
    }
}
