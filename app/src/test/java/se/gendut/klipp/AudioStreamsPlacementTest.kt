package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.Reversals
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A stand-in for audio stream k ≥ 1 keeps the file's times: a block of decoded sound lands at its own time, however
 * late the stream starts. The silence before a block used to be one write of at most 16 MiB (21.8 s of 8 channels at
 * 48 kHz), after which the block was written at once – a stream starting at 200 s began at 21.8 s, its first blocks
 * scattered as fragments – and a gap of an hour or more got no silence at all, shifting the whole stream earlier.
 * It follows the rule of a decoded range (Reversals.RangePlacer): blocks stamped in whole milliseconds join straight
 * on (version 2 put stray frames of silence between them), the first block keeps its own time from the file's 0,
 * priming before 0 and overlaps are cut, and a real gap stays silence.
 */
class AudioStreamsPlacementTest {
    /** Counts what is written without keeping it, and where each write with sound in it starts. */
    private class Counting : OutputStream() {
        var count = 0L
        val sound = ArrayList<Long>()
        override fun write(b: Int) { if (b and 0xff != 0) sound += count; count++ }
        override fun write(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) if (b[i].toInt() != 0) { sound += count; break }
            count += len
        }
    }

    /** A block of [frames] frames of sound (no zero byte in it). */
    private fun block(frames: Int, frameBytes: Int) = ByteArray(frames * frameBytes) { 0x11 }

    @Test fun aLateStreamsFirstBlockLandsAtItsTime() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(200_000_000L, 48_000, 16, block(1024, 16))
        assertEquals("the block's first byte", listOf(200L * 48_000 * 16), out.sound)
        assertEquals(9_600_000L + 1024, p.written)
    }

    @Test fun laterBlocksFollowWithoutFragmentsOrMoreSilence() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(200_000_000L, 48_000, 16, block(1024, 16))
        // the next block's time, rounded down as the decoder gives it
        p.put((9_600_000L + 1024) * 1_000_000 / 48_000, 48_000, 16, block(1024, 16))
        assertEquals(listOf(9_600_000L * 16, (9_600_000L + 1024) * 16), out.sound)
        assertEquals((9_600_000L + 2048) * 16, out.count)
        assertEquals(9_600_000L + 2048, p.written)
    }

    @Test fun aGapOfOverAnHourIsSilenceNotAShift() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(0, 8_000, 2, block(256, 2))
        p.put(3_700_000_000L, 8_000, 2, block(256, 2))
        assertEquals(listOf(0L, 3_700L * 8_000 * 2), out.sound)
        assertEquals(3_700L * 8_000 + 256, p.written)
    }

    @Test fun aStreamTooLateForAWavIsAnErrorBeforeAnythingIsWritten() {
        for (pts in listOf(6_000_000_000L, Long.MAX_VALUE / 2)) {
            val out = Counting()
            val p = AudioStreams.PcmPlacer(out)
            try {
                p.put(pts, 48_000, 16, block(1024, 16))
                fail("a block at $pts µs was written (at byte ${out.sound})")
            } catch (_: IllegalStateException) {}
            assertEquals("bytes written for a block at $pts µs", 0L, out.count)
            assertEquals(0L, p.written)
        }
    }

    @Test fun aFewMsOfJitterEitherWayIsWrittenStraightOn() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(0, 48_000, 4, block(480, 4))
        // one frame later than where the last block ended: no silence
        p.put(481L * 1_000_000 / 48_000 + 1, 48_000, 4, block(480, 4))
        // one frame before it: nothing cut
        p.put(959L * 1_000_000 / 48_000, 48_000, 4, block(480, 4))
        // 3 ms (144 frames) after it, a time rounded to whole milliseconds: no silence either
        p.put((1440L + 144) * 1_000_000 / 48_000, 48_000, 4, block(480, 4))
        assertEquals(listOf(0L, 480L * 4, 960L * 4, 1440L * 4), out.sound)
        assertEquals(1920L, p.written)
    }

    /** 16-bit samples in native order, as the decoder hands them. */
    private fun bytes(s: ShortArray): ByteArray {
        val b = ByteBuffer.allocate(s.size * 2).order(ByteOrder.nativeOrder())
        for (v in s) b.putShort(v)
        return b.array()
    }

    private fun shorts(b: ByteArray): ShortArray {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.nativeOrder())
        return ShortArray(b.size / 2) { bb.short }
    }

    /** The source's sample at [frame] (counted from its first block) in [channel]: never 0, so silence shows. */
    private fun source(frame: Int, channel: Int) = (1 + (frame * 8 + channel) % 30_000).toShort()

    /**
     * [count] blocks of [n] frames ([channels] interleaved) of [source], the first at [first] µs in the file's time, each
     * stamped at its time rounded to the whole millisecond as many containers do ([rounded] false: rounded down to the
     * µs, as a decoder gives exact times); [shift] moves block k's time later (a gap).
     */
    private fun blocks(rate: Int, channels: Int, n: Int, count: Int, first: Long, rounded: Boolean = true, shift: (Int) -> Long = { 0L }): List<Pair<Long, ByteArray>> =
        (0 until count).map { k ->
            // the block's exact time × rate (µs·Hz): k·n frames after [first]
            val exact = (first + shift(k)) * rate + k.toLong() * n * 1_000_000L
            val t = if (rounded) Math.floorDiv(exact + rate * 500L, rate * 1000L) * 1000 else Math.floorDiv(exact, rate.toLong())
            t to bytes(ShortArray(n * channels) { i -> source(k * n + i / channels, i % channels) })
        }

    /** [blocks] through the stand-in's placer: the samples written. */
    private fun standIn(rate: Int, channels: Int, blocks: List<Pair<Long, ByteArray>>): ShortArray {
        val os = ByteArrayOutputStream()
        val p = AudioStreams.PcmPlacer(os)
        for ((t, b) in blocks) p.put(t, rate, 2 * channels, b)
        assertEquals("frames counted as written", os.size().toLong() / (2 * channels), p.written)
        return shorts(os.toByteArray())
    }

    /**
     * [pcm] ([channels] interleaved) is silence for [lead] frames, then the source from its frame [from] on for [frames]
     * frames; [gapAt] and [gap]: that many frames of silence after the source's frame [gapAt].
     */
    private fun assertPlaced(pcm: ShortArray, channels: Int, lead: Int, from: Int, frames: Int, gapAt: Int = Int.MAX_VALUE, gap: Int = 0) {
        assertEquals("the stand-in's length in frames", (lead + frames + gap).toLong(), pcm.size.toLong() / channels)
        var src = from
        var silent = lead
        var f = 0
        while (f < lead + frames + gap) {
            for (c in 0 until channels) {
                val want = if (silent > 0) 0.toShort() else source(src, c)
                val got = pcm[f * channels + c]
                if (got != want) fail("frame $f channel $c is $got, not $want (silence for $lead frames, then the source from its frame $from, $gap frames of silence after its frame $gapAt)")
            }
            if (silent > 0) silent-- else { src++; if (src == gapAt) silent = gap }
            f++
        }
    }

    @Test fun blocksWithMillisecondRoundedTimesFollowBackToBackAt48kAnd44k1() {
        // 1024-frame blocks (21.333 ms at 48 kHz, 23.22 ms at 44.1 kHz) stamped 0, 21000, 43000 …: each is off by up to
        // half a millisecond, which is no gap and no overlap
        for (rate in intArrayOf(48_000, 44_100)) for (ch in intArrayOf(1, 2, 8)) {
            val pcm = standIn(rate, ch, blocks(rate, ch, 1024, 200, 0))
            assertPlaced(pcm, ch, lead = 0, from = 0, frames = 200 * 1024)
        }
    }

    @Test fun aLateStartKeepsItsExactSilenceAndTheRoundedBlocksAfterItFollowOn() {
        // the first block is placed strictly at its own time from the file's 0 – the slack doesn't pull it onto 0
        for (ch in intArrayOf(1, 2, 8)) {
            assertPlaced(standIn(48_000, ch, blocks(48_000, ch, 1024, 60, 3_000)), ch, lead = 144, from = 0, frames = 60 * 1024)
            assertPlaced(standIn(48_000, ch, blocks(48_000, ch, 1024, 60, 2_980_000)), ch, lead = 143_040, from = 0, frames = 60 * 1024)
        }
        // 3 ms at 44.1 kHz is 132.3 frames: 132 of silence
        assertPlaced(standIn(44_100, 2, blocks(44_100, 2, 1024, 60, 3_000)), 2, lead = 132, from = 0, frames = 60 * 1024)
    }

    @Test fun aRealGapIsSilenceOfItsOwnLengthNotHiddenByTheSlack() {
        // the stream jumps 30 ms ahead after its tenth block; the blocks before and after are stamped in whole ms.
        // 48 kHz: the eleventh block is stamped 243 ms (frame 11664), 1424 frames after the first ten end
        assertPlaced(standIn(48_000, 2, blocks(48_000, 2, 1024, 40, 0) { k -> if (k >= 10) 30_000L else 0L }), 2,
            lead = 0, from = 0, frames = 40 * 1024, gapAt = 10 * 1024, gap = 1424)
        // 44.1 kHz: stamped 262 ms (frame 11554), 1314 frames after them
        assertPlaced(standIn(44_100, 1, blocks(44_100, 1, 1024, 40, 0) { k -> if (k >= 10) 30_000L else 0L }), 1,
            lead = 0, from = 0, frames = 40 * 1024, gapAt = 10 * 1024, gap = 1314)
        // a gap just past the slack (6 ms, 288 frames, between 20 ms blocks with exact times) is silence too
        assertPlaced(standIn(48_000, 1, blocks(48_000, 1, 960, 20, 0, rounded = false) { k -> if (k >= 10) 6_000L else 0L }), 1,
            lead = 0, from = 0, frames = 20 * 960, gapAt = 10 * 960, gap = 288)
    }

    @Test fun aPrimingBlockBeforeTheFilesZeroIsCutThereAndTheStreamKeepsItsTime() {
        // a decoder's priming block wholly before 0 (−21.333 ms, 1024 frames at 48 kHz): dropped, and the block at 0
        // is the stand-in's first – it used to be written at 0, so the whole stream played 1024 frames late
        for (ch in intArrayOf(1, 2, 8)) {
            val pcm = standIn(48_000, ch, blocks(48_000, ch, 1024, 30, -21_333, rounded = false))
            assertPlaced(pcm, ch, lead = 0, from = 1024, frames = 29 * 1024)
        }
        // one at −2 ms: the 89 frames before 0 (88.2 at 44.1 kHz) go, the rounded blocks after it follow on
        assertPlaced(standIn(44_100, 2, blocks(44_100, 2, 1024, 30, -2_000)), 2, lead = 0, from = 89, frames = 30 * 1024 - 89)
        // a first block at 0 stays whole
        assertPlaced(standIn(48_000, 2, blocks(48_000, 2, 1024, 30, 0)), 2, lead = 0, from = 0, frames = 30 * 1024)
    }

    @Test fun anOverlapPastTheSlackHasTheFramesAlreadyWrittenCut() {
        // the decoder hands the sixth block again after the tenth (a repeated block, 4 blocks back): nothing of it is
        // written again; it used to be written on, and the rest of the stream played 1024 frames late
        val b = blocks(48_000, 2, 1024, 20, 0)
        val pcm = standIn(48_000, 2, b.take(10) + listOf(b[5]) + b.drop(10))
        assertPlaced(pcm, 2, lead = 0, from = 0, frames = 20 * 1024)
        // a 20 ms block that starts 10 ms (480 frames) before the end of what is written keeps only its frames after it
        val r = blocks(48_000, 1, 960, 2, 0, rounded = false)
        val late = 30_000L to bytes(ShortArray(960) { i -> source(1440 + i, 0) })
        assertPlaced(standIn(48_000, 1, r + listOf(late)), 1, lead = 0, from = 0, frames = 2 * 960 + 960 - 480)
    }

    @Test fun theStandInAndADecodedRangeFromZeroPlaceTheSameBlocksAlike() {
        // the one rule for both: priming cut at 0, rounded times joined, a real gap kept, a repeat cut
        val b = blocks(48_000, 2, 1024, 40, -2_000) { k -> if (k >= 20) 30_000L else 0L }
        val all = b.take(25) + listOf(b[22]) + b.drop(25)
        val pcm = standIn(48_000, 2, all)
        val os = ByteArrayOutputStream()
        val range = Reversals.RangePlacer(os, 0, 10_000_000)
        for ((t, x) in all) range.put(t, 48_000, 4, x)
        assertEquals("frames written by the two", range.written, pcm.size / 2L)
        assertTrue("the stand-in and the decoded range differ", pcm.contentEquals(shorts(os.toByteArray())))
    }

    @Test fun theHeaderSaysWhatWasWrittenAndRefusesWhatAWavCantHold() {
        val h = ByteBuffer.wrap(AudioStreams.PcmPlacer.wavHeader(48_000, 2, 1000)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 4000, h.getInt(4))
        assertEquals(2, h.getShort(22).toInt())
        assertEquals(48_000, h.getInt(24))
        assertEquals(4000, h.getInt(40))
        // 8 channels at 48 kHz for 100 minutes: more than the 32-bit sizes of a WAV can say
        val r = runCatching { AudioStreams.PcmPlacer.wavHeader(48_000, 8, 48_000L * 6000) }
        assertTrue("a header that wraps its sizes was made", r.exceptionOrNull() is IllegalStateException)
    }
}
