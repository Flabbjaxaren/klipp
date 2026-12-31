package se.gendut.klipp.engine.mix

import org.junit.Assert.*
import org.junit.Test
import se.gendut.klipp.engine.TICKS_PER_SECOND

class K90MixBoundsTest {
    private val format = TrackFormat(48_000, 1)
    private val reads = mutableListOf<Long>()
    private val voice = PlannedVoice(7, 10, 18, { offset ->
        object : PcmSource {
            override fun read(at: Long, frames: Int, dest: FloatArray) {
                for (i in 0 until frames) {
                    val frame = at + offset + i
                    reads += frame
                    dest[i] = frame / 8f
                }
            }
        }
    })
    private val track = TrackPlan(1, listOf(voice), null, { 1f })
    private val plan = MixPlan(format, 18, listOf(track))

    private fun invalid(block: () -> Unit) {
        assertThrows(IllegalArgumentException::class.java) { block() }
    }

    @Test fun sampleBoundariesRoundDownEvenWhenTicksDoNotDivideEvenly() {
        for (rate in listOf(48_000, 44_101)) {
            val first = (TICKS_PER_SECOND + rate - 1) / rate
            val hour = 3600L * TICKS_PER_SECOND
            assertEquals(3600L * rate, SampleClock.frameAt(hour + first - 1, rate))
            assertEquals(3600L * rate + 1, SampleClock.frameAt(hour + first, rate))
        }
        invalid { SampleClock.frameAt(-1, 48_000) }
        invalid { SampleClock.frameAt(1, 0) }
    }

    @Test fun invalidPlansFailBeforeOpeningSound() {
        invalid { TrackFormat(0, 2) }
        for (n in listOf(0, 9)) invalid { TrackFormat(48_000, n) }
        assertEquals(8, TrackFormat(48_000, 8).channels)
        invalid { MixPlan(format, -1, emptyList()) }
        invalid { MixPlan(format, 18, listOf(track, track)) }
        for (start in listOf(-1L, 18L)) {
            val bad = PlannedVoice(7, start, 18, { error("opened invalid clip") })
            invalid { TrackPlan(1, listOf(bad), null, { 1f }) }
        }
        for (at in listOf(-1L, 19L)) invalid { MixSession.open(plan, at).close() }
        invalid { MixSession.open(plan, maxBlockFrames = 0).close() }
        invalid { TrackSession(format, track, LiveState(), {}, 4, -1).close() }
        for (at in listOf(-1L, 8L)) invalid { voice.open(format, LiveState(), 4, at).close() }
    }

    @Test fun aVoiceOnlyReadsInOrderFromItsSeekPosition() {
        val v = voice.open(format, LiveState(), 4, 3)
        val out = FloatArray(2)
        v.use {
            for (at in listOf(9L, 12L, 17L)) invalid { it.render(at, 2, out) }
            assertTrue(reads.isEmpty())
            it.render(13, 2, out)
            assertArrayEquals(floatArrayOf(3 / 8f, 4 / 8f), out, 0f)
            invalid { it.render(14, 2, out) }
            it.render(15, 2, out)
            assertArrayEquals(floatArrayOf(5 / 8f, 6 / 8f), out, 0f)
        }
        assertThrows(IllegalStateException::class.java) { v.render(17, 1, out) }
        assertEquals(listOf(3L, 4L, 5L, 6L), reads)
    }

    @Test fun rejectedTrackBlocksLeaveTheFirstSamplesAvailable() {
        TrackSession(format, track, LiveState(), {}, 4, 10).use { session ->
            val out = FloatArray(5)
            invalid { session.render(11, 2, out) }
            invalid { session.render(10, 4, FloatArray(3)) }
            for (n in listOf(0, 5)) invalid { session.render(10, n, out) }
            assertTrue(reads.isEmpty())
            session.render(10, 4, out)
            assertArrayEquals(floatArrayOf(0f, .125f, .25f, .375f), out.copyOf(4), 0f)
            assertEquals(listOf(0L, 1L, 2L, 3L), reads)
        }
    }

    @Test fun aSeekRequiresANewMixAndTheFinalSamplePlaysOnce() {
        val out = FloatArray(5)
        MixSession.open(plan, at = 14, maxBlockFrames = 4).use { s ->
            invalid { s.render(10, 4, out) }
            for (n in listOf(0, 5)) invalid { s.render(14, n, out) }
            assertTrue(reads.isEmpty())
            s.render(14, 4, out)
            assertArrayEquals(floatArrayOf(.5f, .625f, .75f, .875f), out.copyOf(4), 0f)
            invalid { s.render(18, 1, out) }
        }
        MixSession.open(plan, at = 10).use { it.render(10, 1, out) }
        assertEquals(0f, out[0], 0f)
        assertEquals(listOf(4L, 5L, 6L, 7L, 0L), reads)
    }
}
