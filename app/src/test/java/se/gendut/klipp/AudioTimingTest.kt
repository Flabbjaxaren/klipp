package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.AudioTiming.Verdict.IRREGULAR
import se.gendut.klipp.engine.AudioTiming.Verdict.REGULAR

/**
 * The check that sends a file's audio to a stand-in placed by its times (F90/F91): a stream that starts late or has a
 * gap is irregular; rounding of the times to whole milliseconds, a few ms of jitter, decoder priming before the file's
 * 0 and a small start offset are not.
 */
class AudioTimingTest {
    private val aac = "audio/mp4a-latm"
    private val raw = "audio/raw"
    private val opus = "audio/opus"

    /** AAC blocks of 1024 samples at [rate]: [n] of them from [startUs], [gap] (block index → extra µs before it). */
    private fun aacTimes(n: Int, rate: Int = 48_000, startUs: Long = 0, gap: Map<Int, Long> = emptyMap(), round: (Double) -> Long = { Math.round(it) }): LongArray {
        var extra = 0L
        return LongArray(n) { i -> extra += gap[i] ?: 0L; round(startUs + extra + i * 1024 * 1_000_000.0 / rate) }
    }

    private fun judge(t: LongArray, mime: String = aac, rate: Int = 48_000, sizes: IntArray = IntArray(t.size) { 300 }, channels: Int = 2, pcmBytes: Int = 2) =
        AudioTiming.judge(t, sizes, t.size, mime, rate, channels, pcmBytes)

    @Test fun aContinuousStreamIsRegular() {
        val r = judge(aacTimes(5000))
        assertEquals(REGULAR, r.verdict)
        assertEquals(0L, r.worstUs)
        assertEquals("aac 1024", r.how)
    }

    @Test fun timesRoundedToWholeMillisecondsAreRegularOverAnHour() {
        // 21.333 ms blocks stamped 0, 21000, 43000 … (a container with a 1 ms time base): never more than 1 ms off
        val r = judge(aacTimes(168_750, round = { Math.round(it / 1000.0) * 1000 }))
        assertEquals(REGULAR, r.verdict)
        assertTrue("rounding stays within a ms, was ${r.worstUs}", Math.abs(r.worstUs) <= 1000)
        // 44.1 kHz too (23.22 ms blocks)
        assertEquals(REGULAR, judge(aacTimes(50_000, 44_100, round = { Math.floor(it / 1000.0).toLong() * 1000 }), rate = 44_100).verdict)
    }

    @Test fun primingBeforeTheFilesZeroIsRegular() {
        // AAC's priming stamped before 0 (one or two blocks, as phone and camera files have it)
        assertEquals(REGULAR, judge(aacTimes(500, startUs = -21_333)).verdict)
        assertEquals(REGULAR, judge(aacTimes(500, 44_100, startUs = -47_891), rate = 44_100).verdict)
    }

    @Test fun aSmallStartOffsetIsRegularALateStartIsNot() {
        assertEquals(REGULAR, judge(aacTimes(500, startUs = 4_208)).verdict)
        assertEquals(REGULAR, judge(aacTimes(500, startUs = 39_000)).verdict)
        // a recorder that started its sound 59 ms after the picture: more than a frame at 25 fps
        assertEquals(IRREGULAR, judge(aacTimes(500, startUs = 59_292)).verdict)
        val late = judge(aacTimes(48, startUs = 2_978_667))
        assertEquals(IRREGULAR, late.verdict)
        assertEquals(2_978_667L, late.firstUs)
    }

    @Test fun anInternalGapIsIrregularAndMeasured() {
        val r = judge(aacTimes(95, startUs = -21_333, gap = mapOf(50 to 3_500_000L)))
        assertEquals(IRREGULAR, r.verdict)
        assertEquals(3_500_000L, r.worstUs)
        assertEquals(1, r.gaps.size)
    }

    @Test fun aLateStartAndAGapTogether() {
        val r = judge(aacTimes(300, startUs = 2_000_000, gap = mapOf(100 to 1_000_000L)))
        assertEquals(IRREGULAR, r.verdict)
        assertEquals(1_000_000L, r.worstUs)
        assertEquals(2_000_000L, r.firstUs)
    }

    @Test fun aGapInMillisecondRoundedTimesIsStillFound() {
        // rounding must not hide a real gap: 30 ms of missing sound in a ms-stamped stream
        val r = judge(aacTimes(2000, gap = mapOf(1000 to 30_000L), round = { Math.round(it / 1000.0) * 1000 }))
        assertEquals(IRREGULAR, r.verdict)
        assertTrue(r.worstUs in 29_000..31_000)
        // a gap of a whole block (a dropped block: 21 ms) too
        assertEquals(IRREGULAR, judge(aacTimes(2000, gap = mapOf(700 to 21_333L))).verdict)
    }

    @Test fun jitterOfAFewMillisecondsIsRegular() {
        // a recorder stamping each block with its own clock: ±4 ms around the sample count, not adding up
        val rnd = java.util.Random(7)
        val t = aacTimes(20_000).map { it + rnd.nextInt(8_001) - 4_000 }.toLongArray()
        t.sort()
        val r = judge(t)
        assertEquals(REGULAR, r.verdict)
        assertTrue(Math.abs(r.worstUs) <= 8_000)
    }

    @Test fun repeatedOrOverlappingBlocksAreIrregular() {
        // two blocks stamped at one time: the count would play everything after it a block late
        val t = aacTimes(1000).toMutableList()
        t.add(400, t[400])
        assertEquals(IRREGULAR, judge(t.toLongArray()).verdict)
    }

    @Test fun pcmBlocksOfAnyLengthFollowTheirSizes() {
        // raw PCM in blocks of uneven length (a camera's 24-bit sound in 1001-sample and 1000-sample blocks)
        val lens = IntArray(3000) { if (it % 5 == 0) 1001 else 1000 }
        val t = LongArray(lens.size)
        var pos = 0L
        for (i in lens.indices) { t[i] = pos * 1_000_000 / 48_000; pos += lens[i] }
        val sizes = IntArray(lens.size) { lens[it] * 3 * 1 }
        assertEquals(REGULAR, judge(t, raw, sizes = sizes, channels = 1, pcmBytes = 3).verdict)
        // the same with half a second missing in the middle
        val g = LongArray(t.size) { if (it >= 1500) t[it] + 500_000 else t[it] }
        val r = judge(g, raw, sizes = sizes, channels = 1, pcmBytes = 3)
        assertEquals(IRREGULAR, r.verdict)
        assertTrue(Math.abs(r.worstUs - 500_000) <= 1)
    }

    @Test fun anEvenCodecWithoutAFixedLengthIsJudgedByItsStepsAnUnevenOneByItsLongestBlocks() {
        // Opus in 20 ms frames, stamped in whole ms: even steps
        val even = LongArray(3000) { it * 20_000L }
        assertEquals(REGULAR, judge(even, opus).verdict)
        assertEquals(IRREGULAR, judge(LongArray(3000) { it * 20_000L + if (it >= 1500) 2_000_000 else 0 }, opus).verdict)
        // blocks of several lengths (Vorbis' long and short blocks; Opus frames of 20, 40, 60 ms): in time …
        var at = 0L
        val mixed = LongArray(3000) { val v = at; at += longArrayOf(20_000, 40_000, 60_000)[it % 3]; v }
        val r = judge(mixed, opus)
        assertEquals(r.how, REGULAR, r.verdict)
        assertTrue(r.how, r.how.startsWith("uneven"))
        // … a gap is a step far past the longest ordinary block
        assertEquals(IRREGULAR, judge(LongArray(mixed.size) { if (it >= 1500) mixed[it] + 500_000 else mixed[it] }, opus).verdict)
        // … and a late start is late
        assertEquals(IRREGULAR, judge(LongArray(mixed.size) { mixed[it] + 300_000 }, opus).verdict)
    }

    @Test fun lacedBlocksStampedAlikeFollowOnAGapBetweenLacesIsStillFound() {
        // a laced Matroska block: its 8 frames carry the block's time
        val laced = aacTimes(4000).mapIndexed { i, t -> if (i % 8 == 0) t else -1 }.toMutableList()
        for (i in laced.indices) if (laced[i] < 0) laced[i] = laced[i - 1]
        val r = judge(laced.toLongArray())
        assertEquals(r.how + " " + r.worstUs, REGULAR, r.verdict)
        assertEquals("aac 1024", r.how)
        // ms-rounded laces too
        assertEquals(REGULAR, judge(laced.map { Math.round(it / 1000.0) * 1000 }.toLongArray()).verdict)
        // and a real 500 ms gap between two laces
        val g = laced.mapIndexed { i, t -> if (i >= 1600) t + 500_000 else t }.toLongArray()
        assertEquals(IRREGULAR, judge(g).verdict)
    }

    @Test fun noBlocksOrOneBlock() {
        assertEquals(REGULAR, AudioTiming.judge(LongArray(0), IntArray(0), 0, aac, 48_000, 2).verdict)
        assertEquals(REGULAR, judge(longArrayOf(0)).verdict)
        assertEquals(IRREGULAR, judge(longArrayOf(500_000)).verdict)
    }
}
