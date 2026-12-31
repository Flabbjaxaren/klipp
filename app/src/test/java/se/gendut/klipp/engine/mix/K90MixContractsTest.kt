package se.gendut.klipp.engine.mix

import org.junit.Assert.*
import org.junit.Test

class K90MixContractsTest {
    private fun format(ch: Int = 1) = TrackFormat(48_000, ch)
    private fun bus() = LiveBus("p")
    private fun MixSession.samples() = FloatArray(8).also { render(frame, 8, it) }

    private class Src(val fail: Throwable? = null) : PcmSource {
        var reads = 0
        var closes = 0
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            reads++
            dest.fill(0.5f, 0, frames)
        }
        override fun close() { closes++; fail?.let { throw it } }
    }

    private class Fx(val hasB: Boolean = true, override val latency: Int = 0) : Dsp {
        var a = 1f
        var b = 0f
        var closes = 0
        var processed = 0
        override fun process(samples: FloatArray, frames: Int) {
            processed += frames
            for (i in 0 until frames) samples[i] = samples[i] * a + b
        }
        override fun setParam(effect: Int, param: String, value: Float): Float? = when {
            effect == 0 && param == "a" -> a.also { a = value }
            effect == 0 && param == "b" && hasB -> b.also { b = value }
            else -> null
        }
        override fun close() { closes++ }
    }

    private fun voice(
        src: Src, gain: Float = 1f, id: Long = 1, start: Long = 0, end: Long = 100,
        dsp: Dsp? = null,
    ) = object : ClipVoiceFactory {
        override val clipId = 1L
        override val startFrame = 0L
        override val endFrame = 100L
        override fun open(format: TrackFormat, live: LiveState, maxBlockFrames: Int, from: Long) =
            ClipVoice(id, start, end, format, src, { gain }, dsp, live, maxBlockFrames, from)
    }

    private fun plan(
        v: ClipVoiceFactory, fx: Fx? = null, post: Float = 1f,
        ch: Int = 1, mono: Boolean = false, version: Long = 0,
    ) = MixPlan(
        format(ch), 100, listOf(TrackPlan(7, listOf(v), fx?.let { { it } }, { post })),
        monoFold = mono, version = version,
    )

    @Test fun wrongVoiceIsRejectedBeforeRead() {
        for ((id, start, end) in listOf(
            Triple(2L, 0L, 100L), Triple(1L, 1L, 100L), Triple(1L, 0L, 99L),
        )) {
            val closeError = RuntimeException("close")
            val src = Src(closeError)
            var made = 0
            val fx = Fx()
            val p = MixPlan(format(), 100, listOf(TrackPlan(
                7, listOf(voice(src, id = id, start = start, end = end)),
                { made++; fx }, { 1f },
            )))
            MixSession.open(p).use { session ->
                val error = assertThrows(IllegalStateException::class.java) { session.samples() }
                assertSame(closeError, error.suppressed.single())
                assertEquals(0, src.reads)
                assertEquals(1, src.closes)
            }
            assertEquals(1, made)
            assertEquals(1, fx.closes)
            assertEquals(1, src.closes)
        }
    }

    @Test fun nonFiniteTrackGainFailsTheSession() {
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val src = Src()
            val clip = Fx()
            val track = Fx()
            MixSession.open(plan(voice(src, dsp = clip), track, post = bad)).use { s ->
                val e = assertThrows(IllegalStateException::class.java) { s.samples() }
                assertEquals("track gain", e.message)
                assertThrows(IllegalStateException::class.java) { s.samples() }
                assertEquals(1, src.reads)
            }
            assertEquals(listOf(1, 1, 1), listOf(src.closes, clip.closes, track.closes))
        }
    }

    @Test fun nonFiniteClipGainNeverEntersEffectsEvenDuringLookAhead() {
        for (latency in listOf(0, 4)) {
            for ((gain, factor) in listOf(Float.NaN to 1f, Float.POSITIVE_INFINITY to 0f,
                Float.NEGATIVE_INFINITY to 1f, Float.MAX_VALUE to 2f)) {
                val live = bus()
                live.post(LiveChange.Level("p", 1, factor))
                val src = Src()
                val clip = Fx()
                val track = Fx()
                val master = Fx(latency = latency)
                val p = MixPlan(format(), 100, listOf(TrackPlan(7,
                    listOf(voice(src, gain, dsp = clip)), { track }, { 1f })), master = { master })
                MixSession.open(p, live = live).use { s ->
                    val first = runCatching { s.samples() }
                    first.onSuccess { out ->
                        throw AssertionError("gain=$gain factor=$factor latency=$latency " +
                            "reads=${src.reads} clip=${clip.processed} first=${out.firstOrNull()}")
                    }
                    val e = assertThrows(IllegalStateException::class.java) { first.getOrThrow() }
                    assertEquals("clip gain", e.message)
                    assertThrows(IllegalStateException::class.java) { s.samples() }
                    assertEquals(1, src.reads)
                    assertEquals(0, clip.processed + track.processed + master.processed)
                }
                assertEquals(0, live.sessions)
                assertEquals(listOf(1, 1, 1, 1), listOf(src.closes, clip.closes, track.closes, master.closes))
            }
        }
    }

    private fun param(name: String, value: Float?, project: String = "p") =
        LiveChange.Param(project, 7, 0, name, value, true)

    private fun MixSession.hears(value: Float) =
        assertArrayEquals(FloatArray(8) { value }, samples(), 0f)

    @Test fun baseAndRevertsAreAudible() {
        val live = bus()
        MixSession.open(plan(voice(Src()), Fx()), live = live).use { full ->
            MixSession.open(plan(voice(Src()), Fx(false)), live = live).use { partial ->
                fun hear(x: Float, y: Float) { full.hears(x); partial.hears(y) }
                assertThrows(IllegalArgumentException::class.java) {
                    live.post(LiveChange.Base("p", 7, 0, "a", 9f, true))
                }
                live.post(param("a", 2f))
                live.post(param("b", 1f))
                hear(2f, 1f)
                assertEquals(-1L, live.post(param("a", 9f, "other")))
                live.commit(1, emptyMap(), listOf(
                    LiveChange.Base("p", 7, 0, "a", 3f, true),
                    LiveChange.Base("other", 7, 0, "a", 9f, true),
                ))
                hear(2f, 1f)
                live.post(param("a", null))
                hear(2.5f, 1.5f)
                live.post(param("b", null))
                hear(1.5f, 1.5f)
            }
        }
    }

    @Test fun repeatedAcknowledgementsKeepNewerValue() {
        val live = bus()
        val old = param("a", 2f)
        val first = live.post(old)
        val latest = live.post(param("a", 4f))
        fun check(version: Long, expected: Float) =
            MixSession.open(plan(voice(Src()), Fx(), version = version), live = live)
                .use { it.hears(expected) }
        live.commit(1, mapOf(old.target to first))
        check(1, 2f)
        live.commit(2, mapOf(old.target to latest))
        check(2, 0.5f)
        live.commit(3, mapOf(old.target to latest))
        check(3, 0.5f)
        assertThrows(IllegalArgumentException::class.java) { live.commit(3, emptyMap()) }
    }

    @Test fun monoFoldLeavesMonoUnchanged() {
        MixSession.open(plan(voice(Src()), mono = true)).use { it.hears(0.5f) }
    }
}
