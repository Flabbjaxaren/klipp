package se.gendut.klipp.engine.mix

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import se.gendut.klipp.engine.ChannelLayout
import se.gendut.klipp.engine.Speaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/**
 * The clip source's steps after the decoder (a fake decoder here; the device's decoder is tested on the phone): the start
 * on the sample, then by count; the channel picks; speed and the timeline's rate; mono to both sides; exactly the voice's
 * frames. Expected positions are worked out by hand from the input's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ClipAudioSourceTest {
    /** [frames] frames of [channels] channels at [rate], given in blocks of [block] (times from the frame count + [lateUs]). */
    private class Fake(val rate: Int, val channels: Int, val frames: Int, val block: (Int) -> Int = { 1024 }, val lateUs: Long = 0, val fill: (Int, Int) -> Float) : PcmDecoder {
        var at = 0
        var k = 0
        var sought = -1L
        var closed = false
        override fun seek(us: Long) { sought = us; at = 0 }
        override fun next(): PcmDecoder.Block? {
            if (at >= frames) return null
            val n = minOf(block(k++), frames - at)
            val s = FloatArray(n * channels) { i -> fill(at + i / channels, i % channels) }
            val b = PcmDecoder.Block(lateUs + at * 1_000_000L / rate, rate, channels, s)
            at += n
            return b
        }
        override fun close() { closed = true }
    }

    private fun readAll(s: ClipAudioSource, frames: Long, ch: Int, block: Int = 500): FloatArray {
        val out = FloatArray((frames * ch).toInt())
        val buf = FloatArray(block * ch)
        var f = 0L
        while (f < frames) {
            val n = minOf(block.toLong(), frames - f).toInt()
            s.read(f, n, buf)
            System.arraycopy(buf, 0, out, (f * ch).toInt(), n * ch)
            f += n
        }
        return out
    }

    private fun peaks(x: FloatArray, ch: Int, c: Int = 0, over: Float = 0.5f) = (0 until x.size / ch).filter { abs(x[it * ch + c]) > over }

    @Test fun itStartsOnTheSampleThenFollowsByCount() {
        // a ramp: frame i is i / 1e6 – the first frame out is the source start's
        val dec = Fake(48000, 2, 48000, block = { listOf(1000, 7, 4096, 333)[it % 4] }) { i, c -> i / 1e6f + c }
        val s = ClipAudioSource(dec, srcStartUs = 10_000, speed = 1.0, picks = emptyList(), format = TrackFormat(48000, 2), frames = 1000)
        assertEquals(10_000L, dec.sought)
        val out = readAll(s, 1000, 2, block = 77)
        for (f in 0 until 1000) {
            assertEquals("frame $f, left", (480 + f) / 1e6f, out[f * 2], 0f)
            assertEquals("frame $f, right", (480 + f) / 1e6f + 1, out[f * 2 + 1], 0f)
        }
        s.close()
        assertTrue(dec.closed)
    }

    @Test fun aLateFirstBlockIsReadByCountAsThePlayerDoes() {
        // the stream's first block is 20 ms late: by count, the voice starts with it (no silence put in)
        val dec = Fake(48000, 1, 4800, lateUs = 20_000) { i, _ -> if (i == 0) 1f else 0f }
        val s = ClipAudioSource(dec, 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000)
        assertEquals(listOf(0), peaks(readAll(s, 1000, 2), 2))
    }

    @Test fun picksChooseTheChannelsAndMonoGoesToBothSides() {
        fun dec() = Fake(48000, 4, 2000) { i, c -> if (i == 100 * (c + 1)) 1f else 0f }  // channel c clicks at 100·(c+1)
        val one = readAll(ClipAudioSource(dec(), 0, 1.0, listOf(2), TrackFormat(48000, 2), 1000), 1000, 2)
        assertEquals(listOf(300), peaks(one, 2, 0)); assertEquals(listOf(300), peaks(one, 2, 1))
        val two = readAll(ClipAudioSource(dec(), 0, 1.0, listOf(3, 0), TrackFormat(48000, 2), 1000), 1000, 2)
        assertEquals(listOf(400), peaks(two, 2, 0)); assertEquals(listOf(100), peaks(two, 2, 1))
        // (no picks: the whole stream folded down to stereo – four channels as quad, the back pair at −3 dB on its side;
        // a pick past the last channel reads the last)
        val all = readAll(ClipAudioSource(dec(), 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000), 1000, 2)
        assertEquals(listOf(100, 300), peaks(all, 2, 0)); assertEquals(listOf(200, 400), peaks(all, 2, 1))
        assertEquals(0.70710677f, all[300 * 2], 1e-6f); assertEquals(1f, all[100 * 2], 1e-6f)
        val past = readAll(ClipAudioSource(dec(), 0, 1.0, listOf(9), TrackFormat(48000, 2), 1000), 1000, 2)
        assertEquals(listOf(400), peaks(past, 2, 0))
    }

    /** F04: more than two picks – a stream of several channels inside a wider track – are that stream folded to stereo. */
    @Test fun morePicksThanTwoAreFoldedDown() {
        // eight channels: a 5.1 stream (0–5) and a stereo one (6–7); channel c clicks at 100·(c+1)
        val dec = Fake(48000, 8, 2000) { i, c -> if (i == 100 * (c + 1)) 1f else 0f }
        val out = readAll(ClipAudioSource(dec, 0, 1.0, (0..5).toList(), TrackFormat(48000, 2), 1000), 1000, 2)
        // left: FL (100), FC (300) and BL (500) at −3 dB; right: FR (200), FC, BR (600); the LFE (400) and the other stream out
        assertEquals(listOf(100), peaks(out, 2, 0, over = 0.9f)); assertEquals(listOf(200), peaks(out, 2, 1, over = 0.9f))
        assertEquals(0.70710677f, out[300 * 2], 1e-6f); assertEquals(0.70710677f, out[300 * 2 + 1], 1e-6f)
        assertEquals(0.70710677f, out[500 * 2], 1e-6f); assertEquals(0f, out[500 * 2 + 1], 0f)
        assertEquals(0f, out[400 * 2], 0f); assertEquals(0f, out[700 * 2], 0f)
    }

    @Test fun exactlyTheVoicesFramesSilenceAfterTheMaterial() {
        val dec = Fake(48000, 2, 300) { _, _ -> 0.25f }
        val s = ClipAudioSource(dec, 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000)
        val out = readAll(s, 1000, 2)
        assertTrue((0 until 600).all { out[it] == 0.25f })
        assertTrue((600 until 2000).all { out[it] == 0f })
        try { s.read(1000, 1, FloatArray(2)); fail("past the end") } catch (e: IllegalArgumentException) {}
        val t = ClipAudioSource(Fake(48000, 2, 300) { _, _ -> 0f }, 0, 1.0, emptyList(), TrackFormat(48000, 2), 1000)
        t.read(0, 10, FloatArray(20))
        try { t.read(20, 10, FloatArray(20)); fail("out of order") } catch (e: IllegalArgumentException) {}
    }

    /** Clicks every 4800 frames: speed and rate move them by the ratio – within a frame or two (Sonic's interpolation). */
    @Test fun speedAndRateMoveTheSoundByTheirRatio() {
        fun clicks(rate: Int) = Fake(rate, 1, rate * 2) { i, _ -> if (i > 0 && i % 4800 == 0) 1f else 0f }
        for ((name, rate, speed, expect) in listOf(
            Quad("2× at 48 k", 48000, 2.0, listOf(2400, 4800, 7200)),
            Quad("½× at 48 k", 48000, 0.5, listOf(9600, 19200, 28800)),
            Quad("44.1 k → 48 k", 44100, 1.0, listOf(4800, 9600, 14400).map { Math.round(it * 48000.0 / 44100).toInt() }),
            Quad("44.1 k at 1.5× → 48 k", 44100, 1.5, listOf(4800, 9600, 14400).map { Math.round(it * 48000.0 / 44100 / 1.5).toInt() }),
        )) {
            val s = ClipAudioSource(clicks(rate), 0, speed, emptyList(), TrackFormat(48000, 2), 30000)
            val got = peaks(readAll(s, 30000, 2), 2, over = 0.3f).fold(mutableListOf<Int>()) { acc, p -> if (acc.isEmpty() || p - acc.last() > 10) acc += p; acc }
            for ((i, e) in expect.withIndex()) assertTrue("$name: click ${i + 1} at ${got.getOrNull(i)}, expected $e", got.getOrNull(i)?.let { abs(it - e) <= 2 } == true)
        }
    }

    /** A speed within 0.1 % of 1 is kept: output frame f is the source at f × speed all the way (a ramp tells its own place). */
    @Test fun aSpeedAHairOffNormalIsKept() {
        for (speed in listOf(1.001, 0.999, 1.0005, 0.9995, 1.00005, 0.99995)) {
            val dec = Fake(48000, 2, 201_000, block = { listOf(1000, 1, 4096, 2, 333)[it % 5] }) { i, c -> (if (c == 0) i else -i) / 1e6f }
            val out = readAll(ClipAudioSource(dec, 0, speed, emptyList(), TrackFormat(48000, 2), 200_000), 200_000, 2)
            for (f in 0 until 200_000) {
                assertEquals("$speed, frame $f, left", f * speed, out[f * 2] * 1e6, 0.15)
                assertEquals("$speed, frame $f, right", -f * speed, out[f * 2 + 1] * 1e6, 0.15)
            }
        }
    }

    /** With the file at another rate as well: the clicks at the ratio of both. */
    @Test fun aSpeedAHairOffNormalIsKeptWithAnotherRate() {
        val dec = Fake(44100, 1, 90_000) { i, _ -> if (i > 0 && i % 14_400 == 0) 1f else 0f }
        val got = peaks(readAll(ClipAudioSource(dec, 0, 1.001, emptyList(), TrackFormat(48000, 2), 90_000), 90_000, 2), 2, over = 0.3f)
        for (k in 1..5) {
            val e = k * 14_400 * 48000.0 / 44100 / 1.001
            assertTrue("click $k, expected $e of $got", got.any { abs(it - e) <= 3 })
        }
    }

    /** A whole file slowed a little fills the voice to its end; then silence. */
    @Test fun aFileSlowedAHairFillsItsLength() {
        val s = ClipAudioSource(Fake(48000, 2, 9995) { _, _ -> 0.25f }, 0, 0.9995, emptyList(), TrackFormat(48000, 2), 10_100)
        val out = readAll(s, 10_100, 2)
        assertTrue((0 until 9_999 * 2).all { out[it] == 0.25f })
        assertTrue((10_001 * 2 until out.size).all { out[it] == 0f })
    }

    /** Off 1 by less than a float can tell (rounding in a project): the samples untouched. */
    @Test fun roundingIsNotASpeed() {
        val dec = Fake(48000, 1, 2000) { i, _ -> if (i % 2 == 0) 0.5f else -0.5f }
        val out = readAll(ClipAudioSource(dec, 0, 1.0 + 1e-9, emptyList(), TrackFormat(48000, 2), 1000), 1000, 2)
        assertTrue((0 until 1000).all { out[it * 2] == if (it % 2 == 0) 0.5f else -0.5f })
    }

    private data class Quad(val name: String, val rate: Int, val speed: Double, val expect: List<Int>)

    private class Script(
        val blocks: List<PcmDecoder.Block>,
        val seekError: Throwable? = null,
        val closeError: Throwable? = null,
    ) : PcmDecoder {
        var at = 0
        var closes = 0
        override fun seek(us: Long) { seekError?.let { throw it } }
        override fun next() = blocks.getOrNull(at++)
        override fun close() { closes++; closeError?.let { throw it } }
    }

    private fun sig(f: Int, c: Int) = (f * 8 + c + 1) / 1024f

    private fun blk(t: Long, from: Int, n: Int, ch: Int = 2, rate: Int = 48_000) =
        PcmDecoder.Block(t, rate, ch, FloatArray(n * ch) { sig(from + it / ch, it % ch) })

    private fun src(d: PcmDecoder, frames: Long = 8, start: Long = 0, speed: Double = 1.0,
                    picks: List<Int> = emptyList(), layout: ChannelLayout? = null) =
        ClipAudioSource(d, start, speed, picks, TrackFormat(48_000, 2), frames, layout = layout)

    @Test fun invalidArgumentsCloseDecoder() {
        val cases: List<(Script) -> Unit> = listOf(
            { src(it, start = -1) },
            { src(it, frames = 0) },
            { src(it, frames = -1) },
            { src(it, speed = 0.0) },
            { src(it, speed = Double.NaN) },
        )
        for (make in cases) {
            val d = Script(emptyList())
            assertThrows(IllegalArgumentException::class.java) { make(d) }
            assertEquals(1, d.closes)
        }
    }

    @Test fun seekErrorKeepsCloseErrorSuppressed() {
        val seek = IOException("seek")
        val close = IllegalStateException("close")
        val d = Script(emptyList(), seek, close)
        val thrown = assertThrows(IOException::class.java) { src(d) }
        assertSame(seek, thrown)
        assertSame(close, thrown.suppressed.single())
        assertEquals(1, d.closes)
    }

    @Test fun doubleCloseClosesOnceAndStopsReading() {
        val d = Script(emptyList())
        val s = src(d)
        s.close()
        s.close()
        assertEquals(1, d.closes)
        assertThrows(IllegalStateException::class.java) { s.read(0, 1, FloatArray(2)) }
    }

    private fun assertFormatChangeFails(second: PcmDecoder.Block) {
        val d = Script(listOf(blk(0, 0, 4), second))
        val s = src(d)
        val e = assertThrows(IllegalStateException::class.java) { s.read(0, 8, FloatArray(16)) }
        assertEquals("the file's format changed mid-stream", e.message)
        s.close()
        assertEquals(1, d.closes)
    }

    @Test fun rateChangeMidClipFails() = assertFormatChangeFails(blk(1000, 4, 4, rate = 44_100))

    @Test fun channelChangeMidClipFails() = assertFormatChangeFails(blk(1000, 4, 4, ch = 1))

    @Test fun emptyBlocksLoseNoSamples() {
        val d = Script(listOf(blk(0, 0, 0), blk(10, 0, 3), blk(100, 3, 0), blk(200, 3, 5)))
        val out = src(d).use { readAll(it, 8, 2, 5) }
        assertArrayEquals(FloatArray(16) { sig(it / 2, it % 2) }, out, 0f)
    }

    private fun three(third: Speaker) = ChannelLayout(
        listOf(Speaker.FL, Speaker.FR, third),
        ChannelLayout.Source.USER,
    )

    /** 17 frames: decoder blocks of 3, reads of 5. */
    private fun mix(input: FloatArray, width: Int, picks: List<Int>,
                    layout: ChannelLayout?): FloatArray {
        val blocks = (0 until 17).chunked(3).map { part ->
            PcmDecoder.Block(part.first() * 1_000_000L / 48_000, 48_000, width,
                input.copyOfRange(part.first() * width, (part.last() + 1) * width))
        }
        return src(Script(blocks), 17, picks = picks, layout = layout).use { readAll(it, 17, 2, 5) }
    }

    private fun checkThree(width: Int, picks: List<Int>) {
        val chosen = if (picks.isEmpty()) listOf(0, 1, 2) else picks
        val input = FloatArray(17 * width) { sig(it / width, it % width) }
        val stereo = FloatArray(34) { sig(it / 2, chosen[it % 2]) }
        val withCentre = FloatArray(34) { stereo[it] + sig(it / 2, chosen[2]) * 0.70710677f }
        assertArrayEquals(stereo, mix(input, width, picks, three(Speaker.LFE)), 0f)
        assertArrayEquals(withCentre, mix(input, width, picks, three(Speaker.FC)), 1e-7f)
        assertArrayEquals(withCentre, mix(input, width, picks, null), 1e-7f)

        // wrong size is ignored: assumed L R C
        val wrong = ChannelLayout(
            listOf(Speaker.FL, Speaker.FR),
            ChannelLayout.Source.USER,
        )
        assertArrayEquals(withCentre, mix(input, width, picks, wrong), 1e-7f)
    }

    @Test fun wholeThreeChannelStream() = checkThree(3, emptyList())

    @Test fun pickedPartOfWiderStream() = checkThree(6, listOf(4, 1, 3))
}
