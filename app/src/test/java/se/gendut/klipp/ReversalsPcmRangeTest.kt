package se.gendut.klipp

import android.media.MediaCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Reversals
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The decode of a range [a, b) of a file's audio (reversed clips, rendered sound effects) keeps the blocks at their
 * time: a stream that starts late or has a gap gets silence there, overlaps are cut, and the range is its full length.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReversalsPcmRangeTest {
    /** A decoder that hands back the given blocks (pts µs, mono 16-bit samples), the last one with the end flag. */
    private class Blocks(private val blocks: List<Pair<Long, ShortArray>>) : Reversals.PcmDecoder {
        private var next = 0
        override fun dequeueInputBuffer(timeoutUs: Long) = 0
        override fun inputBuffer(index: Int): ByteBuffer = ByteBuffer.allocate(16)
        override fun queueInputBuffer(index: Int, size: Int, timeUs: Long, flags: Int) {}
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            if (next >= blocks.size) return MediaCodec.INFO_TRY_AGAIN_LATER
            val (pts, s) = blocks[next]
            info.set(0, s.size * 2, pts, if (next == blocks.size - 1) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            return next++
        }
        override fun outputFormat() = Triple(RATE, 1, false)
        override fun outputBuffer(index: Int): ByteBuffer {
            val s = blocks[index].second
            val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.nativeOrder())
            for (v in s) b.putShort(v)
            b.flip()
            return b
        }
        override fun releaseOutputBuffer(index: Int) {}
    }

    private object NoSamples : Reversals.PcmSource {
        override fun readSampleData(buf: ByteBuffer) = -1
        override val sampleTime = -1L
        override fun advance() {}
    }

    /** Blocks of 100 frames (0.1 s) of the value [v] from [from] s up to [to] s. */
    private fun tone(from: Double, to: Double, v: Short): List<Pair<Long, ShortArray>> {
        val out = ArrayList<Pair<Long, ShortArray>>()
        var t = Math.round(from * RATE).toInt()
        val end = Math.round(to * RATE).toInt()
        while (t < end) { out += t * 1_000_000L / RATE to ShortArray(minOf(100, end - t)) { v }; t += 100 }
        return out
    }

    private fun decode(blocks: List<Pair<Long, ShortArray>>, a: Double, b: Double): ShortArray {
        val os = ByteArrayOutputStream()
        Reversals.drainPcm(Blocks(blocks), NoSamples, Math.round(a * 1e6), Math.round(b * 1e6), RATE, 1, os)
        val bytes = ByteBuffer.wrap(os.toByteArray()).order(ByteOrder.nativeOrder())
        return ShortArray(bytes.remaining() / 2) { bytes.short }
    }

    /** The samples of a 16-bit mono WAV after its 44-byte header. */
    private fun wavSamples(f: File): ShortArray {
        val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        b.position(44)
        return ShortArray(b.remaining() / 2) { b.short }
    }

    private fun at(s: ShortArray, sec: Double) = s[(sec * RATE).toInt()]

    @Test fun aRangeWithSoundOnlyAtThreeToFourSecondsHasItAtSixToSevenWhenReversed() {
        val pcm = decode(tone(3.0, 4.0, 1000), 0.0, 10.0)
        assertEquals("the range's whole length", 10 * RATE, pcm.size)
        val dir = kotlin.io.path.createTempDirectory("pcm").toFile()
        try {
            val raw = File(dir, "a.raw").apply { writeBytes(ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b -> pcm.forEach { b.putShort(it) } }.array()) }
            val wav = File(dir, "a.wav")
            Reversals.writeReversedWav(raw, wav, RATE, 1)
            val rev = wavSamples(wav)
            assertEquals(10 * RATE, rev.size)
            assertEquals("sound at 6.5 s of the reversed range", 1000.toShort(), at(rev, 6.5))
            assertEquals("silence at 3.5 s of the reversed range", 0.toShort(), at(rev, 3.5))
            assertEquals("silence at 0.5 s of the reversed range", 0.toShort(), at(rev, 0.5))
        } finally { dir.deleteRecursively() }
    }

    @Test fun anInternalGapStaysSilenceAndTheSoundAfterItKeepsItsTime() {
        val pcm = decode(tone(0.0, 2.0, 1000) + tone(5.0, 10.0, 2000), 0.0, 10.0)
        assertEquals(10 * RATE, pcm.size)
        assertEquals(1000.toShort(), at(pcm, 1.5))
        assertEquals("the gap is silence", 0.toShort(), at(pcm, 3.5))
        assertEquals("the sound after the gap at its own time", 2000.toShort(), at(pcm, 6.0))
    }

    @Test fun aRangeInsideTheFileStartsAtItsFirstFrameAndEndsAtItsLast() {
        // 1.5–4.5 s, each tenth its own value; the range 2–4 s
        val blocks = (15 until 45).map { k -> k * 100_000L to ShortArray(100) { k.toShort() } }
        val pcm = decode(blocks, 2.0, 4.0)
        assertEquals(2 * RATE, pcm.size)
        assertEquals(20.toShort(), pcm.first())
        assertEquals(39.toShort(), pcm.last())
    }

    @Test fun anOverlapIsCutAndAShortStreamIsPaddedToTheRange() {
        // 0–1 s, then a block from 0.5 s that repeats time already written, then the stream ends at 1.5 s
        val blocks = tone(0.0, 1.0, 1000) + (500_000L to ShortArray(1000) { 2000 })
        val pcm = decode(blocks, 0.0, 3.0)
        assertEquals("padded to the range", 3 * RATE, pcm.size)
        assertEquals(1000.toShort(), at(pcm, 0.9))
        assertEquals("the overlapping part is cut, the rest at its time", 2000.toShort(), at(pcm, 1.2))
        assertEquals(0.toShort(), at(pcm, 1.6))
    }

    /**
     * The alpha.15 review's F14: the rendered effects' range is decoded to 32-bit float – a decoder's float output past
     * full scale is kept (it was clamped to 16 bits), and 16-bit output is converted, not rounded again.
     */
    @Test fun aFloatRangeKeepsValuesPastFullScale() {
        val dec = object : Reversals.PcmDecoder by Blocks(listOf(0L to ShortArray(100))) {
            override fun outputFormat() = Triple(RATE, 1, true)
            override fun outputBuffer(index: Int): ByteBuffer {
                val b = ByteBuffer.allocate(100 * 4).order(ByteOrder.nativeOrder())
                repeat(100) { b.putFloat(if (it % 2 == 0) 1.5f else -0.25f) }
                b.flip(); return b
            }
            private var step = 0
            // (the decoder says its float format first, then one block of 100 frames)
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int = when (step++) {
                0 -> MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                1 -> { info.set(0, 400, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); 0 }
                else -> MediaCodec.INFO_TRY_AGAIN_LATER
            }
        }
        val os = ByteArrayOutputStream()
        Reversals.drainPcm(dec, NoSamples, 0, 100_000, RATE, 1, os, float32 = true)
        val f = ByteBuffer.wrap(os.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("a float a frame", 100 * 4, f.remaining())
        assertEquals(1.5f, f.getFloat(0), 0f); assertEquals(-0.25f, f.getFloat(4), 0f)
        // 16-bit output, as float
        val os16 = ByteArrayOutputStream()
        Reversals.drainPcm(Blocks(listOf(0L to ShortArray(100) { 16384 })), NoSamples, 0, 100_000, RATE, 1, os16, float32 = true)
        assertEquals(0.5f, ByteBuffer.wrap(os16.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).getFloat(0), 0f)
    }

    @Test fun aBlockAFrameLateIsWrittenStraightOn() {
        // the pts round to a frame later than the end of what is written: no stray silence frame
        val blocks = listOf(0L to ShortArray(100) { 1000 }, 101_000L to ShortArray(100) { 1000 })
        val pcm = decode(blocks, 0.0, 0.2)
        assertTrue(pcm.all { it == 1000.toShort() })
    }

    /** [blocks] decoded at 48 kHz mono over [a, b) µs. */
    private fun decode48k(blocks: List<Pair<Long, ShortArray>>, a: Long, b: Long): ShortArray {
        val os = ByteArrayOutputStream()
        val dec = object : Reversals.PcmDecoder by Blocks(blocks) {
            override fun outputFormat() = Triple(48_000, 1, false)
        }
        Reversals.drainPcm(dec, NoSamples, a, b, 48_000, 1, os)
        val bytes = ByteBuffer.wrap(os.toByteArray()).order(ByteOrder.nativeOrder())
        return ShortArray(bytes.remaining() / 2) { bytes.short }
    }

    @Test fun blocksWithMillisecondRoundedTimesAtARealRateAreJoinedBackToBack() {
        // 1024-frame blocks (21.333 ms) at 48 kHz whose times a container gives in whole milliseconds (0, 21000,
        // 43000, 64000 …): each is off by up to half a millisecond (24 frames), which is no gap and no overlap
        val n = 1024
        val blocks = (0 until 470).map { k ->
            Math.round(k * n * 1000.0 / 48_000) * 1000L to ShortArray(n) { i -> ((k * n + i) % 30_000).toShort() }
        }
        val pcm = decode48k(blocks, 0, 10_000_000)
        assertEquals("the range's whole length", 480_000, pcm.size)
        for (i in pcm.indices) {
            if (pcm[i] != (i % 30_000).toShort()) fail("frame $i is ${pcm[i]}, not the source's frame $i ${(i % 30_000)}")
        }
    }

    @Test fun aRealGapAtARealRateStillBecomesSilence() {
        // 48 kHz, 1024-frame blocks; the stream jumps 30 ms ahead after the tenth block
        val n = 1024
        val blocks = (0 until 20).map { k ->
            val t = k * n * 1_000_000L / 48_000 + (if (k >= 10) 30_000L else 0L)
            t to ShortArray(n) { 1000 }
        }
        val pcm = decode48k(blocks, 0, 500_000)
        assertEquals(24_000, pcm.size)
        assertEquals("sound before the gap", 1000.toShort(), pcm[10 * n - 1])
        assertTrue("the 30 ms gap is silence", (10 * n + 10 until 10 * n + 1430).all { pcm[it] == 0.toShort() })
        assertEquals("the sound after the gap at its own time", 1000.toShort(), pcm[10 * n + 1440 + 10])
    }

    /**
     * [blocks] ([channels] interleaved 16-bit samples each) decoded at [rate] over [a, b) µs; the blocks are
     * [n]-frame stretches of [source], the first starting at [first] µs, each stamped at its time rounded to the
     * whole millisecond as many containers do.
     */
    private fun decodeRounded(rate: Int, channels: Int, n: Int, count: Int, first: Long, a: Long, b: Long): ShortArray {
        val blocks = (0 until count).map { k ->
            // the block's exact time in µs (k·n frames after [first]), rounded to a whole millisecond
            val exact = first * rate + k.toLong() * n * 1_000_000L
            val ms = Math.floorDiv(exact + rate * 500L, rate * 1000L)
            ms * 1000 to ShortArray(n * channels) { i -> source(k * n + i / channels, i % channels) }
        }
        val os = ByteArrayOutputStream()
        val dec = object : Reversals.PcmDecoder by Blocks(blocks) {
            override fun outputFormat() = Triple(rate, channels, false)
        }
        Reversals.drainPcm(dec, NoSamples, a, b, rate, channels, os)
        val bytes = ByteBuffer.wrap(os.toByteArray()).order(ByteOrder.nativeOrder())
        return ShortArray(bytes.remaining() / 2) { bytes.short }
    }

    /** The source's sample at [frame] (counted from its first block) in [channel]: never 0, so silence shows. */
    private fun source(frame: Int, channel: Int) = (1 + (frame * 8 + channel) % 30_000).toShort()

    /** [pcm] is silence for [lead] frames, then the source from its frame [from] on, for the range's whole length. */
    private fun assertSourceFrom(pcm: ShortArray, channels: Int, frames: Int, lead: Int, from: Int) {
        assertEquals("the range's whole length", frames * channels, pcm.size)
        for (f in 0 until frames) for (c in 0 until channels) {
            val want = if (f < lead) 0.toShort() else source(from + f - lead, c)
            val got = pcm[f * channels + c]
            if (got != want) fail("frame $f channel $c is $got, not $want (silence for $lead frames, then the source from its frame $from)")
        }
    }

    @Test fun aFirstBlockThreeMsBeforeTheRangeHasExactly144FramesCutAt48k() {
        // the range starts at 1.000 s, the first decoded block at 0.997 s: its first 3 ms (144 frames) are before the
        // range and go; the following blocks, stamped in whole ms, follow straight on
        for (ch in intArrayOf(1, 2, 8)) {
            val pcm = decodeRounded(48_000, ch, 1024, 30, 997_000, 1_000_000, 1_500_000)
            assertSourceFrom(pcm, ch, 24_000, lead = 0, from = 144)
        }
    }

    @Test fun aFirstBlockThreeMsBeforeTheRangeHasItsFramesBeforeTheRangeCutAt44k1() {
        // 3 ms at 44.1 kHz is 132.3 frames: the 133 frames that start before the range go
        for (ch in intArrayOf(1, 2)) {
            val pcm = decodeRounded(44_100, ch, 1024, 30, 997_000, 1_000_000, 1_500_000)
            assertSourceFrom(pcm, ch, 22_050, lead = 0, from = 133)
        }
    }

    @Test fun aFirstBlockThreeMsAfterTheRangeStartKeepsItsLeadingSilence() {
        // the sound starts 3 ms (144 frames) into the range: that much silence first, then the blocks straight on
        for (ch in intArrayOf(1, 2, 8)) {
            val pcm = decodeRounded(48_000, ch, 1024, 30, 1_003_000, 1_000_000, 1_500_000)
            assertSourceFrom(pcm, ch, 24_000, lead = 144, from = 0)
        }
    }

    @Test fun aPrimingBlockWithANegativeTimeHasItsPartBeforeZeroCut() {
        // a decoder that hands the first (priming) block at −2 ms: the 89 frames before 0 (88.2 at 44.1 kHz) go
        val pcm = decodeRounded(44_100, 2, 1024, 30, -2_000, 0, 500_000)
        assertSourceFrom(pcm, 2, 22_050, lead = 0, from = 89)
        // one wholly before 0 (960 frames, 20 ms) is dropped, and the block at 0 is the range's first
        val whole = decodeRounded(48_000, 1, 960, 30, -20_000, 0, 500_000)
        assertSourceFrom(whole, 1, 24_000, lead = 0, from = 960)
    }

    @Test fun aRangeAWavCannotHoldIsRefusedBeforeAnythingIsWritten() {
        // 8 channels at 48 kHz for 6000 s is 4.6 GB of samples
        val os = ByteArrayOutputStream()
        val dec = object : Reversals.PcmDecoder by Blocks(listOf(0L to ShortArray(8 * 100))) {
            override fun outputFormat() = Triple(48_000, 8, false)
        }
        try {
            Reversals.drainPcm(dec, NoSamples, 0, 6_000_000_000L, 48_000, 8, os)
            fail("a range past 4 GB was decoded")
        } catch (e: IllegalStateException) {
            assertEquals(0, os.size())
        }
    }

    private companion object { const val RATE = 1000 }
}
