package se.gendut.klipp.engine.mix

import org.junit.Assert.*
import org.junit.Test

class K90MixFailuresTest {
    private class Boom(m: String) : RuntimeException(m)
    private val fmt = TrackFormat(48_000, 2)
    private val all = mutableListOf<Res>()
    private fun out() = FloatArray(128)
    private val bus = LiveBus("mix")
    private fun failures(e: Throwable): List<Throwable> = listOf(e) + e.suppressed.flatMap { failures(it) }

    private fun released(expected: Int, failure: Throwable? = null) {
        assertEquals(0, bus.sessions)
        assertEquals(expected, all.size)
        all.forEach { assertEquals(it.name, 1, it.closes) }
        val errors = failure?.let { failures(it) }.orEmpty()
        val closing = all.filter { it.fail }
        assertEquals(closing.size, errors.size)
        closing.forEach { r -> assertSame(r.error, errors.single { it === r.error }) }
    }

    private open inner class Res(val name: String, val fail: Boolean) {
        var closes = 0
        val error = Boom(name)
        init { all += this }
        fun end() { closes++; if (fail) throw error }
    }
    private inner class Effect(n: String, f: Boolean, override val latency: Int = 0) : Res(n, f), Dsp {
        override fun process(samples: FloatArray, frames: Int) {}
        override fun close() = end()
    }
    private inner class Source(n: String, f: Boolean, val bad: Boom?) : Res(n, f), PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            bad?.let { throw it }
            dest.fill(0.25f, 0, frames * fmt.channels)
        }
        override fun close() = end()
    }

    private fun voice(id: Int, f: Boolean, end: Long = 128, bad: Boom? = null) =
        PlannedVoice(id.toLong(), 0, end, { Source("s$id", f, bad) }, dsp = { Effect("d$id", f) })
    private fun track(k: Int, f: Boolean, vararg v: PlannedVoice) =
        TrackPlan(k.toLong(), v.toList(), { Effect("t$k", f) }, { 1f })
    private fun plan(vararg t: TrackPlan, master: (() -> Dsp)? = null) =
        MixPlan(fmt, 128, t.toList(), master = master)

    @Test fun normalAndFailingCloseThenFreshSession() {
        for (fail in listOf(false, true)) {
            all.clear()
            var f = fail
            val p = plan(
                TrackPlan(0, listOf(
                    PlannedVoice(1, 0, 128, { Source("s1", f, null) }, dsp = { Effect("d1", f) }),
                    PlannedVoice(2, 0, 128, { Source("s2", f, null) }, dsp = { Effect("d2", f) })),
                    { Effect("t0", f) }, { 1f }),
                TrackPlan(1, listOf(
                    PlannedVoice(3, 0, 128, { Source("s3", f, null) }, dsp = { Effect("d3", f) }),
                    PlannedVoice(4, 0, 128, { Source("s4", f, null) }, dsp = { Effect("d4", f) })),
                    { Effect("t1", f) }, { 1f }),
                master = { Effect("m", f) })
            val a = MixSession.open(p, live = bus)
            assertEquals(1, bus.sessions)
            a.render(0, 64, out())
            val error = if (fail) assertThrows(Boom::class.java) { a.close() }
                else { a.close(); null }
            if (fail) assertSame(all.single { it.name == "d1" }.error, error)
            a.close()
            released(11, error)

            f = false
            all.clear()
            val x = out()
            MixSession.open(p, live = bus).use { it.render(0, 64, x) }
            assertArrayEquals(FloatArray(128) { 1f }, x, 0f)
            released(11)
        }
    }

    @Test fun readAndCloseBothFail() {
        val root = Boom("read")
        val s = MixSession.open(plan(
            track(0, true, voice(1, true)),
            track(1, true, voice(2, true, bad = root)),
            master = { Effect("m", true) }), live = bus)
        val e = assertThrows(Boom::class.java) { s.render(0, 64, out()) }
        assertSame(root, e)
        assertThrows(IllegalStateException::class.java) { s.render(0, 64, out()) }
        val late = assertThrows(Boom::class.java) { s.close() }
        s.close()
        released(7, late)
    }

    @Test fun voiceEndingInRenderFailsToClose() {
        val s = TrackSession(fmt, track(0, false,
            voice(1, true, end = 64), voice(2, false, end = 64)),
            LiveState(), {}, 64, 0, null)
        val e = assertThrows(Boom::class.java) { s.render(0, 64, out()) }
        assertEquals("d1", e.message)
        assertThrows(IllegalStateException::class.java) { s.render(0, 64, out()) }
        s.close()
        s.close()
        released(5, e)
    }

    @Test fun trackOrMasterFactoryFails() {
        for (master in listOf(false, true)) {
            all.clear()
            val root = Boom("open")
            val bad = TrackPlan(1, emptyList(), { throw root }, { 1f })
            val p = if (master) plan(track(0, true), master = { throw root })
                else plan(track(0, true), bad)
            val e = assertThrows(Boom::class.java) { MixSession.open(p, live = bus) }
            assertSame(root, e)
            released(1, e.suppressed.single())
        }
    }

    @Test fun invalidChainLatencyClosesEvenPreviouslyOpenedTracks() {
        for (latency in listOf(-1, fmt.sampleRate * 10 + 1)) {
            all.clear()
            val p = plan(track(0, true), track(1, true), master = { Effect("m", true, latency) })
            val e = assertThrows(IllegalArgumentException::class.java) { MixSession.open(p, live = bus) }
            assertEquals(listOf("m", "t0", "t1"), e.suppressed.map { it.message })
            all.forEach { assertSame(it.error, e.suppressed.single { err -> err === it.error }) }
            assertEquals(0, bus.sessions)
            all.forEach { assertEquals(1, it.closes) }
        }
        all.clear()
        val bad = TrackPlan(1, emptyList(), { Effect("track", true, -1) }, { 1f })
        val e = assertThrows(IllegalArgumentException::class.java) { MixSession.open(plan(bad), live = bus) }
        released(1, e.suppressed.single())
        all.clear()
        MixSession.open(plan(master = { Effect("m", false, fmt.sampleRate * 10) }), live = bus).close()
        released(1)
    }

    @Test fun aSingleCloseFailureIsNotLost() {
        val v = PlannedVoice(1, 0, 128, { Source("source", true, null) }).open(fmt, LiveState(), 64, 0)
        val e = assertThrows(Boom::class.java) { v.close() }
        v.close()
        released(1, e)
        all.clear()
        val s = MixSession.open(plan(master = { Effect("master", true) }), live = bus)
        val error = assertThrows(Boom::class.java) { s.close() }
        s.close()
        released(1, error)
    }

    @Test fun plannedVoiceOpeningFails() {
        val root = Boom("dsp")
        val a = PlannedVoice(1, 0, 128, { Source("s", true, null) }, dsp = { throw root })
        val e = assertThrows(Boom::class.java) { a.open(fmt, LiveState(), 64, 0) }
        assertSame(root, e)
        released(1, e.suppressed.single())

        all.clear()
        val b = PlannedVoice(2, 0, 128, { Source("s", true, null) }, dsp = { Effect("d", true, -1) })
        val x = assertThrows(IllegalArgumentException::class.java) { b.open(fmt, LiveState(), 64, 0) }
        assertEquals(listOf("d", "s"), x.suppressed.map { it.message })
        assertEquals(all.map { it.error }.reversed(), x.suppressed.toList())
        all.forEach { assertEquals(1, it.closes) }
    }
}
