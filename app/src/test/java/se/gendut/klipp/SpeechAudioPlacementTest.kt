package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.SpeechAudio

/**
 * F92: the sound for speech recognition and beat detection is placed by its times, as the player now plays it (F90/F91):
 * silence before a late start and in a gap, overlaps cut, millisecond-rounded times straight on. It used to be pushed
 * sample after sample, so every word after a gap came that much too early.
 */
class SpeechAudioPlacementTest {
    private val rate = 1000

    /** The output of [blocks] (start time, length; the values are 1, 2, 3 … per block) for [from]–[to]. */
    private fun place(from: Double, to: Double, vararg blocks: Pair<Double, Int>): List<Float> {
        val p = SpeechAudio.TimePlacer(from, to)
        val out = ArrayList<Float>()
        blocks.forEachIndexed { i, (t0, n) -> p.block(t0, rate, FloatArray(n) { (i + 1).toFloat() }) { out += it } }
        return out
    }

    @Test fun aGapStaysSilence() {
        // 1 s of sound, nothing from 1 s to 2.5 s, then 1 s more: the second block's first sample at 2.5 s
        val o = place(0.0, 10.0, 0.0 to 1000, 2.5 to 1000)
        assertEquals(3500, o.size)
        assertEquals(1f, o[999])
        assertEquals(0f, o[1000]); assertEquals(0f, o[2499])
        assertEquals(2f, o[2500])
    }

    @Test fun aLateStartKeepsItsLeadingSilence() {
        val o = place(0.0, 10.0, 1.98 to 500)
        assertEquals(1980 + 500, o.size)
        assertEquals(0f, o[1979]); assertEquals(1f, o[1980])
    }

    @Test fun aRangeFromInsideTheSoundAndAcrossAGap() {
        // from 0.5 s: the first block's second half, then the gap, then the block at 2 s – at 1.5 s into the range
        val o = place(0.5, 3.0, 0.0 to 1000, 2.0 to 1000)
        assertEquals(500 + 1000 + 1000, o.size)
        assertEquals(1f, o[0]); assertEquals(0f, o[500]); assertEquals(2f, o[1500])
    }

    @Test fun aFileInTimeIsReadBlockAfterBlockAsThePlayerPlaysIt() {
        // (a file whose timing is in time plays by its sample count: a 30 ms offset is not added to the words)
        val p = SpeechAudio.TimePlacer(0.0, 10.0, byTime = false)
        val out = ArrayList<Float>()
        p.block(0.03, rate, FloatArray(100) { 1f }) { out += it }
        p.block(0.2, rate, FloatArray(100) { 2f }) { out += it }
        assertEquals(200, out.size)
        assertEquals(1f, out[0]); assertEquals(2f, out[100])
    }

    @Test fun millisecondRoundedTimesFollowOnAndAnOverlapIsCut() {
        // 21.333-sample blocks stamped in whole ms at 1 kHz would be 21 or 22: here blocks of 21 stamped 0, 0.022, 0.043 …
        val o = place(0.0, 10.0, 0.0 to 21, 0.022 to 21, 0.043 to 21)
        assertEquals(63, o.size)
        assertEquals(listOf(1f, 2f, 3f), listOf(o[20], o[21], o[42]))
        // a block that starts 10 ms before the end of what is there: its first 10 samples are cut
        val v = place(0.0, 10.0, 0.0 to 100, 0.09 to 50)
        assertEquals(140, v.size)
        assertEquals(2f, v[100])
    }
}
