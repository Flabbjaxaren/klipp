package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.FrameTime
import se.gendut.klipp.engine.TICKS_PER_SECOND

/**
 * F66: the source monitor steps a file on the rate measured from its frames; the marks it stores must give the engine
 * the frames it showed – also when the engine reads the file at another rate (a phone's 100 fps file whose frames
 * alternate 11.7 and 8.3 ms apart, read by the engine as 120 or 85.7).
 */
class SourceMarkRasterTest {
    /** MediaRateTest's 100 fps phone file: its frames' times in µs. */
    private val frames: List<Long> = run { var t = 0L; List(400) { i -> t.also { t += if (i % 2 == 0) 11_667L else 8_333L } } }

    /** The frame the source monitor shows at [pos]: seeked to the whole ms, the first frame at or after it. */
    private fun shown(pos: Double): Int { val us = Math.round(pos * 1000) * 1000; return frames.indexOfFirst { it >= us } }

    /** The first frame a timeline clip with source in [inTicks] shows: read from 1 ms before, the first at or after. */
    private fun firstPlaced(inTicks: Long): Int { val us = Math.round(inTicks.toDouble() / TICKS_PER_SECOND * 1e6) - 1000; return frames.indexOfFirst { it >= us } }

    /** The last frame a clip ending at [endTicks] shows (read 1 ms early as well): the last before that. */
    private fun lastPlaced(endTicks: Long): Int { val us = Math.round(endTicks.toDouble() / TICKS_PER_SECOND * 1e6) - 1000; return frames.indexOfLast { it < us } }

    private val engineRates = listOf(120.0, 600.0 / 7)
    private val projectRates = listOf(25.0, 30.0, 60.0)

    @Test fun theInMarkedIsTheFrameTheMonitorShowed() {
        for (e in engineRates) for (p in projectRates) {
            var pos = 0.0
            for (k in 0..300) {
                val inT = FrameTime.sourceMarkTicks(pos, null, 100.0, e, p).first!!
                assertEquals("engine $e project $p step $k: the clip's first frame", shown(pos), firstPlaced(inT))
                // reopened: the monitor seeks to the stored In and shows that frame, with that frame's number
                val back = inT.toDouble() / TICKS_PER_SECOND
                assertEquals("engine $e step $k: reopened", shown(pos), shown(back))
                assertEquals("engine $e step $k: timecode", formatTcAt(pos, 100.0), formatTcAt(back, 100.0))
                pos += 1.0 / 100.0
            }
        }
    }

    @Test fun theOutMarkedIsTheClipsLastFrameAndReadsBackAsMarked() {
        for (e in engineRates) for (p in projectRates) {
            var pos = 0.0
            for (k in 0..300) {
                val outT = FrameTime.sourceMarkTicks(null, pos, 100.0, e, p).second!!
                // the engine ends the clip one of its own frames after Out
                val end = outT + FrameTime.frameTicks(e)
                assertEquals("engine $e project $p step $k: the clip's last frame", shown(pos), lastPlaced(end))
                // (not before one of the engine's own frames, at the file's start)
                if ((k + 1) / 100.0 >= 1 / e) assertTrue("engine $e step $k: ends where the monitor's frame ends", kotlin.math.abs(end - FrameTime.ticks((k + 1) / 100.0, 100.0)) <= 4)
                // the panel shows the stored Out as the frame marked
                val shownOut = FrameTime.shownMarkOut(outT.toDouble() / TICKS_PER_SECOND, 100.0, e)
                assertEquals("engine $e step $k: Out read back", formatTcAt(pos, 100.0), formatTcAt(shownOut, 100.0))
                pos += 1.0 / 100.0
            }
        }
    }

    /** Every mark re-sends both marks (the panel's Out is the stored one read back): Out must not creep. */
    @Test fun theOutStaysPutThroughMarkAfterMark() {
        for (e in listOf(250.0, 125.0, 100.0 / 1.2, 40.0)) for (k in listOf(0, 1, 2, 7, 50, 299)) {
            var out = k / 100.0
            if ((k + 1) / 100.0 < 1 / e) {
                // the engine's clip can't end before one of its own frames: Out shows the last frame it will place
                val t = FrameTime.sourceMarkTicks(null, out, 100.0, e, 25.0).second!!
                assertEquals("engine $e frame $k: at the file's start", 0L, t)
                val s = FrameTime.shownMarkOut(0.0, 100.0, e)
                assertEquals("engine $e frame $k: shown", lastPlaced(FrameTime.frameTicks(e)).toLong(), Math.round(s * 100))
                continue
            }
            val first = FrameTime.sourceMarkTicks(null, out, 100.0, e, 25.0).second!!
            repeat(4) {
                val t = FrameTime.sourceMarkTicks(null, out, 100.0, e, 25.0).second!!
                assertEquals("engine $e frame $k round ${it + 1}", first, t)
                out = FrameTime.shownMarkOut(t.toDouble() / TICKS_PER_SECOND, 100.0, e)
                assertEquals("engine $e frame $k round ${it + 1}: shown", k.toLong(), Math.round(out * 100))
            }
        }
    }

    /** Open in Source → the marks it stores give the clip back with the same first and last frame. */
    @Test fun openInSourceGivesTheSameFramesBack() {
        for (e in engineRates) for (speed in listOf(1.0, 2.0, -1.0)) for ((a, b) in listOf(0 to 0, 3 to 40, 7 to 8, 100 to 250)) {
            val sourceIn = FrameTime.ticks(a / 100.0, 100.0).toDouble() / TICKS_PER_SECOND
            val endSec = FrameTime.ticks((b + 1) / 100.0, 100.0).toDouble() / TICKS_PER_SECOND
            val (i, o) = FrameTime.copyMarks(sourceIn, (endSec - sourceIn) / kotlin.math.abs(speed), speed, 100.0, 25.0)
            assertEquals("engine $e $a..$b at $speed: Out shown", b, (o * 100 + 1e-4).toInt())
            val (inT, outT) = FrameTime.sourceMarkTicks(i, o, 100.0, e, 25.0)
            assertEquals("engine $e $a..$b at $speed: first", a, firstPlaced(inT!!))
            assertEquals("engine $e $a..$b at $speed: last", b, lastPlaced(outT!! + FrameTime.frameTicks(e)))
        }
    }

    /** Ordinary files (the rates agree, or the file not probed yet) and sound files: the marks as before. */
    @Test fun ratesThatAgreeKeepTheMarksAsBefore() {
        for (f in listOf(30.0, 30000.0 / 1001, 60.0, 25.0, 24000.0 / 1001)) for (p in projectRates) for (k in 0..200) {
            val sec = k / f + 0.3 / f
            assertEquals(FrameTime.markTicks(sec, f, p) to FrameTime.markTicks(sec, f, p), FrameTime.sourceMarkTicks(sec, sec, f, f, p))
            assertEquals(sec, FrameTime.shownMarkOut(sec, f, f), 0.0)
        }
        // a sound file: the project's frames
        assertEquals(FrameTime.markTicks(0.07, null, 25.0) to FrameTime.markTicks(1.31, null, 25.0), FrameTime.sourceMarkTicks(0.07, 1.31, null, null, 25.0))
        assertEquals(1.31, FrameTime.shownMarkOut(1.31, null, null), 0.0)
        // the engine read no rate: the measured frames, no other frame to make up for
        assertEquals(FrameTime.markTicks(1.31, 100.0, 25.0), FrameTime.sourceMarkTicks(null, 1.31, 100.0, null, 25.0).second)
    }

    /** An Out stored by an earlier Klipp (on the engine's frames) reads back as the measured frame nearest its end. */
    @Test fun anOldOutReadsBackOnTheMonitorsFrames() {
        for (e in engineRates) for (m in listOf(1L, 5L, 37L, 200L)) {
            val oldOut = FrameTime.ticks(m / e, e)
            val endSec = (oldOut + FrameTime.frameTicks(e)).toDouble() / TICKS_PER_SECOND
            val shownOut = FrameTime.shownMarkOut(oldOut.toDouble() / TICKS_PER_SECOND, 100.0, e)
            val newEnd = (FrameTime.sourceMarkTicks(null, shownOut, 100.0, e, 25.0).second!! + FrameTime.frameTicks(e)).toDouble() / TICKS_PER_SECOND
            assertTrue("engine $e old frame $m: end moved by ${newEnd - endSec}", kotlin.math.abs(newEnd - endSec) <= 0.5 / 100 + 1e-9)
        }
    }
}
