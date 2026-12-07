package se.gendut.klipp.engine.mix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.gendut.klipp.engine.TICKS_PER_SECOND
import kotlin.math.abs
import kotlin.math.tanh

/**
 * F68: the continuous audio graph's core with synthetic PCM. The expected values are worked out by hand (an impulse's
 * echoes are a·fbᵏ at d·k) or by plain loops in the test – never by the mixer under test.
 */
class ContinuousMixTest {
    private val mono = TrackFormat(1000, 1)

    // ---------------------------------------------------------------- fixtures

    /** A voice's audio from an array (voice frame 0 = index 0), opened at voice frame [from]. Counts what it was asked for (voice frames). */
    private class ArraySource(val data: FloatArray, val channels: Int, val from: Long = 0, val log: Log? = null) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            log?.reads?.add(from + at)
            System.arraycopy(data, ((from + at) * channels).toInt(), dest, 0, frames * channels)
        }
        override fun close() { log?.let { it.closed++ } }
    }

    private class Log { var opened = 0; var closed = 0; val reads = ArrayList<Long>() }

    /** Feedback comb, per channel: y[n] = x[n] + fb·y[n−d]. */
    private class Echo(val channels: Int, val d: Int, var fb: Float, val log: Log? = null) : Dsp {
        private val line = Array(channels) { FloatArray(d) }
        private var i = 0
        var frames = 0L
        init { log?.let { it.opened++ } }
        override fun process(samples: FloatArray, frames: Int) {
            for (f in 0 until frames) {
                for (c in 0 until channels) {
                    val y = samples[f * channels + c] + fb * line[c][i]
                    line[c][i] = y
                    samples[f * channels + c] = y
                }
                i = (i + 1) % d
            }
            this.frames += frames
        }
        override fun setParam(effect: Int, param: String, value: Float): Float? {
            if (effect != 0 || param != "feedback") return null
            val before = fb; fb = value; return before
        }
        override fun close() { log?.let { it.closed++ } }
    }

    /** A pure delay of [latency] frames that says so (a look-ahead effect with no other change). */
    private class Lag(val channels: Int, override val latency: Int) : Dsp {
        private val q = ArrayDeque<Float>().apply { repeat(latency * channels) { add(0f) } }
        override fun process(samples: FloatArray, frames: Int) {
            for (i in 0 until frames * channels) { q.addLast(samples[i]); samples[i] = q.removeFirst() }
        }
    }

    /** A pure delay of [latency] frames scaled by a live parameter (effect 0, "gain") at its output – or at its input. */
    private class LagGain(override val latency: Int, val atInput: Boolean = false) : Dsp {
        private val q = ArrayDeque<Float>().apply { repeat(latency) { add(0f) } }
        var g = 1f
        override fun process(samples: FloatArray, frames: Int) {
            for (i in 0 until frames) {
                if (atInput) { q.addLast(samples[i] * g); samples[i] = q.removeFirst() }
                else { q.addLast(samples[i]); samples[i] = q.removeFirst() * g }
            }
        }
        override fun setParam(effect: Int, param: String, value: Float): Float? {
            if (effect != 0 || param != "gain") return null
            val before = g; g = value; return before
        }
    }

    /** Non-linear with state: an envelope follower driving a saturation. */
    private class Squash(val channels: Int) : Dsp {
        private var env = 0f
        override fun process(samples: FloatArray, frames: Int) {
            for (f in 0 until frames) {
                var peak = 0f
                for (c in 0 until channels) peak = maxOf(peak, abs(samples[f * channels + c]))
                env = 0.99f * env + 0.01f * peak
                for (c in 0 until channels) samples[f * channels + c] = tanh(samples[f * channels + c] * (1f + 3f * env))
            }
        }
    }

    /** Non-linear without state; counts the frames it was given. */
    private class Tanh : Dsp {
        var frames = 0L
        override fun process(samples: FloatArray, frames: Int) {
            for (i in 0 until frames) samples[i] = tanh(samples[i])
            this.frames += frames
        }
    }

    private fun impulse(len: Int, at: Int, a: Float = 1f) = FloatArray(len).also { it[at] = a }
    private fun const(len: Int, v: Float) = FloatArray(len) { v }

    private fun voice(id: Long, start: Long, data: FloatArray, ch: Int = 1, gain: (Long) -> Float = { 1f }, dsp: (() -> Dsp)? = null, log: Log? = null) =
        PlannedVoice(id, start, start + data.size / ch, { from -> ArraySource(data, ch, from, log).also { log?.let { l -> l.opened++ } } }, gain, dsp)

    private fun render(plan: MixPlan, block: (Int) -> Int = { 1024 }, at: Long = 0, live: LiveBus? = null, between: (Long) -> Unit = {}): FloatArray {
        val ch = plan.format.channels
        val out = FloatArray(((plan.totalFrames - at) * ch).toInt())
        MixSession.open(plan, at, live, maxBlockFrames = 1024).use { s ->
            var f = at; var k = 0
            val buf = FloatArray(1024 * ch)
            while (f < plan.totalFrames) {
                between(f)
                val n = minOf(block(k++).coerceIn(1, 1024).toLong(), plan.totalFrames - f).toInt()
                s.render(f, n, buf)
                System.arraycopy(buf, 0, out, ((f - at) * ch).toInt(), n * ch)
                f += n
            }
        }
        return out
    }

    private fun near(expected: Float, actual: Float, what: String) = assertEquals(what, expected, actual, 1e-6f)

    // ---------------------------------------------------------------- the two F68 faults

    /** A track insert's echo of a click just before a clip boundary goes on after it (it was cut at the boundary). */
    @Test fun aTrackEchoCarriesOnAcrossAClipBoundary() {
        val plan = MixPlan(mono, 300, listOf(TrackPlan(1, listOf(
            voice(1, 0, impulse(100, 90)),
            voice(2, 100, FloatArray(200)),
        ), dsp = { Echo(1, 30, 0.5f) }, postGain = { 1f })))
        // (also in blocks that end before the next clip starts: the chain mustn't be one made when that clip opens)
        for (block in listOf(1024, 10, 1)) {
            val out = render(plan, block = { block })
            near(1f, out[90], "the click")
            near(0.5f, out[120], "first echo, after the boundary (blocks of $block)")
            near(0.25f, out[150], "second echo (blocks of $block)")
            near(0.125f, out[180], "third echo (blocks of $block)")
        }
    }

    /** A clip is one voice: a plan that gives a clip's pieces (a handle, a fade part) voices of their own is refused. */
    @Test fun aClipsPiecesCantBeVoicesOfTheirOwn() {
        try {
            TrackPlan(1, listOf(voice(1, 0, FloatArray(150)), voice(1, 150, FloatArray(50))), null, { 1f })
            fail("two voices for one clip")
        } catch (e: IllegalArgumentException) {}
    }

    /** … and rings on through a gap (silence fed through the chain) into the next clip. */
    @Test fun aTrackEchoRingsThroughAGap() {
        val log = Log()
        val plan = MixPlan(mono, 300, listOf(TrackPlan(1, listOf(
            voice(1, 0, impulse(100, 90)),
            voice(2, 200, FloatArray(100)),
        ), dsp = { Echo(1, 30, 0.5f, log) }, postGain = { 1f })))
        val out = render(plan)
        near(0.5f, out[120], "in the gap")
        near(0.25f, out[150], "in the gap")
        near(0.0625f, out[210], "in the next clip")
        assertEquals("one track chain for the whole timeline", 1, log.opened)
    }

    /**
     * A clip effect doesn't start over between the clip and its dissolve handle: the handle is the same voice (one
     * chain), its fade applied before the chain as today – the echo of a click before the handle goes on in it.
     */
    @Test fun aClipEffectGoesOnIntoItsTransitionHandle() {
        val log = Log()
        // base 0–150, handle 150–200 fading out
        val gain = { f: Long -> if (f < 150) 1f else (200 - f) / 50f }
        val plan = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(
            voice(1, 0, impulse(200, 140), gain = gain, dsp = { Echo(1, 20, 0.5f, log) }),
        ), dsp = null, postGain = { 1f })))
        val out = render(plan)
        near(0.5f, out[160], "echo inside the handle")
        near(0.25f, out[180], "echo inside the handle")
        assertEquals("one clip chain for the clip and its handle", 1, log.opened)
    }

    // ---------------------------------------------------------------- the graph's properties

    /** Two clips at once through a non-linear track effect: it gets their SUM, once – tanh(a + b), not tanh(a) + tanh(b). */
    @Test fun aTrackEffectProcessesTheSumOfOverlappingClipsOnce() {
        var made: Tanh? = null
        val plan = MixPlan(mono, 150, listOf(TrackPlan(1, listOf(
            voice(1, 0, const(100, 0.6f)),
            voice(2, 50, const(100, 0.6f)),
        ), dsp = { Tanh().also { made = it } }, postGain = { 1f })))
        val out = render(plan)
        near(tanh(0.6f), out[10], "one clip")
        near(tanh(1.2f), out[75], "the sum of both")
        near(tanh(0.6f), out[120], "one clip")
        assertEquals("every frame once", 150L, made!!.frames)
    }

    /** With no effects, the graph is a plain mix: the same samples, channels and levels as a sum worked out sample by sample. */
    @Test fun withoutEffectsItIsThePlainMix() {
        val st = TrackFormat(1000, 2)
        val rnd = java.util.Random(68)
        fun noise(frames: Int) = FloatArray(frames * 2) { rnd.nextFloat() * 2 - 1 }
        val a = noise(400); val b = noise(250); val c = noise(300)
        val ga = { f: Long -> 0.5f + f / 2000f }
        val plan = MixPlan(st, 1000, listOf(
            TrackPlan(1, listOf(voice(1, 0, a, 2, ga), voice(2, 600, b, 2)), null, postGain = { 0.8f }),
            TrackPlan(2, listOf(voice(3, 350, c, 2)), null, postGain = { f -> if (f < 500) 1f else 0.25f }),
        ))
        val out = render(plan, block = { 300 })
        val ref = FloatArray(2000)
        for (f in 0 until 1000) for (ch in 0 until 2) {
            var t1 = 0f
            if (f < 400) t1 += a[f * 2 + ch] * ga(f.toLong())
            if (f in 600 until 850) t1 += b[(f - 600) * 2 + ch]
            var t2 = 0f
            if (f in 350 until 650) t2 += c[(f - 350) * 2 + ch]
            ref[f * 2 + ch] = t1 * 0.8f + t2 * (if (f < 500) 1f else 0.25f)
        }
        for (i in ref.indices) assertEquals("sample $i", ref[i], out[i], 1e-6f)
    }

    /**
     * Two tracks with state on clips and tracks, a gap (2000–2500 on track 1) and overlaps. [cut]: the same with every
     * voice cut to begin at that frame – those ending before it gone, one sounding there begun there with its own sound
     * from there (what a seek's session is to be: nothing before the target).
     */
    private fun statefulPlan(cut: Long = 0): MixPlan {
        val st = TrackFormat(1000, 2)
        val rnd = java.util.Random(7)
        fun noise(frames: Int) = FloatArray(frames * 2) { (rnd.nextFloat() * 2 - 1) * 0.7f }
        val d1 = noise(900); val d2 = noise(1200); val d3 = noise(400); val d4 = noise(2500)
        fun v(id: Long, start: Long, data: FloatArray, gain: (Long) -> Float = { 1f }, dsp: (() -> Dsp)? = null): ClipVoiceFactory? {
            val end = start + data.size / 2
            if (end <= cut) return null
            val from = maxOf(0L, cut - start)
            return voice(id, start + from, data.copyOfRange((from * 2).toInt(), data.size), 2, gain, dsp)
        }
        return MixPlan(st, 3000, listOf(
            TrackPlan(1, listOfNotNull(
                v(1, 0, d1, dsp = { Echo(2, 37, 0.6f) }),
                v(2, 800, d2, gain = { f -> (f % 500) / 500f }),
                v(3, 2500, d3),
            ), dsp = { Squash(2) }, postGain = { f -> 0.5f + (f % 1000) / 2000f }),
            TrackPlan(2, listOfNotNull(v(4, 100, d4, dsp = { Echo(2, 211, 0.3f) })), dsp = { Echo(2, 450, 0.5f) }, postGain = { 1f }),
        ).filter { it.voices.isNotEmpty() })
    }

    /** The result doesn't depend on how the audio is pulled: 1, 127, 1024 frames at a time, or a changing number. */
    @Test fun theBlockSizeDoesntChangeTheResult() {
        val whole = render(statefulPlan(), block = { 1024 })
        for ((name, sizes) in listOf<Pair<String, (Int) -> Int>>("1" to { 1 }, "127" to { 127 }, "varying" to { k -> listOf(5, 1, 333, 64, 1000, 17)[k % 6] })) {
            assertArrayEquals("blocks of $name", whole, render(statefulPlan(), block = sizes), 0f)
        }
    }

    /**
     * A seek starts every chain afresh at its target: the audio from there is what the same timeline gives rendered from
     * its start with every clip cut to begin at the target – no echo, envelope or filter memory of anything before it,
     * and everything after it processed as ever (across clip edges, overlaps and the gap). Inside clips with chains of
     * their own, in a gap, at a clip's first frame, at the last frame.
     */
    @Test fun aSeekStartsEveryChainAfreshAtItsTarget() {
        for (at in listOf(1L, 450L, 799L, 800L, 1234L, 2200L, 2999L)) {
            val cut = render(statefulPlan(cut = at))
            val tail = render(statefulPlan(), at = at, block = { 97 })
            assertArrayEquals("seek to $at", cut.copyOfRange((at * 2).toInt(), cut.size), tail, 0f)
            // (in pieces of any size alike)
            assertArrayEquals("seek to $at in blocks of 1", tail, render(statefulPlan(), at = at, block = { 1 }), 0f)
        }
        // (and it isn't what the continuous render gives: the history before it is gone)
        val whole = render(statefulPlan())
        val tail = render(statefulPlan(), at = 1234)
        assertTrue(!whole.copyOfRange(1234 * 2, whole.size).contentEquals(tail))
    }

    /**
     * The contract heard: a click before the start gives no echo after it – neither the track's chain's nor the clip's –
     * and a click after the start echoes as ever, on through a clip boundary and a gap.
     */
    @Test fun aStartMidwayHearsNoEarlierEchoButItsOwn() {
        // track echo: a click at 90 (before the start at 100), one at 200; the clip ends at 220, the next starts at 300
        fun track() = MixPlan(mono, 400, listOf(TrackPlan(1, listOf(
            voice(1, 0, FloatArray(220).also { it[90] = 1f; it[200] = 1f }),
            voice(2, 300, FloatArray(100)),
        ), dsp = { Echo(1, 30, 0.5f) }, postGain = { 1f })))
        val t = render(track(), at = 100)
        for (f in 100 until 200) near(0f, t[f - 100], "no echo of the click before the start ($f)")
        near(1f, t[200 - 100], "the click after the start")
        near(0.5f, t[230 - 100], "its echo, after the clip's end – in the gap")
        near(0.0625f, t[320 - 100], "and in the next clip")
        // clip echo: the same inside one voice with its own chain
        fun clip() = MixPlan(mono, 400, listOf(TrackPlan(1, listOf(
            voice(1, 0, FloatArray(400).also { it[90] = 1f; it[200] = 1f }, dsp = { Echo(1, 30, 0.5f) }),
        ), null, { 1f })))
        val c = render(clip(), at = 100)
        for (f in 100 until 200) near(0f, c[f - 100], "no clip echo of the click before the start ($f)")
        near(0.5f, c[230 - 100], "the clip's echo of the click after the start")
        near(0.25f, c[260 - 100], "and on")
    }

    /**
     * Nothing before the target is computed for a seek: no source is read before it (a voice sounding at the target is
     * opened there), and the chains get the frames from the target on only.
     */
    @Test fun aSeekComputesNothingBeforeItsTarget() {
        val first = Log(); val second = Log()
        val made = ArrayList<Tanh>()
        val data = FloatArray(1000) { it / 1000f }
        val plan = MixPlan(mono, 2000, listOf(TrackPlan(1, listOf(
            voice(1, 0, data, log = first, dsp = { Tanh().also { made += it } }),
            voice(2, 1000, data, log = second, dsp = { Tanh().also { made += it } }),
        ), { Tanh().also { made += it } }, { 1f })))
        render(plan, at = 600)
        assertEquals("the clip sounding at the target is read from it on", 600L, first.reads.min())
        assertEquals("the next from its start", 0L, second.reads.min())
        // (track chain: 1400 frames; the first clip's: 400; the second's: 1000)
        assertEquals(listOf(1400L, 400L, 1000L), made.map { it.frames })
    }

    /**
     * The effects' look-ahead at a seek is made up for as at the start – the sound lies where it belongs, against the
     * picture – and never with sound from before the target: with pure delays on a clip and the track, a seek gives the
     * timeline's own samples from the target, a click just before it unheard.
     */
    @Test fun aSeeksLatencyIsMadeUpForWithNothingFromBeforeIt() {
        fun plan(lag: Boolean) = MixPlan(mono, 500, listOf(TrackPlan(1, listOf(
            voice(1, 20, FloatArray(300) { if (it == 177) 5f else (it % 17) / 17f }, dsp = if (lag) ({ Lag(1, 11) }) else null),
            voice(2, 250, FloatArray(200) { -(it % 5) / 5f }),
        ), dsp = if (lag) ({ Lag(1, 37) }) else null, postGain = { 1f })))
        for (at in listOf(200L, 230L, 260L, 400L)) {
            val plain = render(plan(false)).copyOfRange(at.toInt(), 500)
            assertArrayEquals("seek to $at", plain, render(plan(true), at = at, block = { 13 }), 0f)
        }
        // (the click at 197 is before the target 200: nowhere in what is heard – and nothing before the target is read
        // to make up for the latencies: the lagged clip's source from the target on, at 200 and 230)
        assertTrue(render(plan(true), at = 200).none { it == 5f })
        for (at in listOf(200L, 230L)) {
            val log = Log()
            val p = MixPlan(mono, 500, listOf(TrackPlan(1, listOf(
                voice(1, 20, FloatArray(300) { (it % 17) / 17f }, dsp = { Lag(1, 11) }, log = log),
            ), dsp = { Lag(1, 37) }, postGain = { 1f })))
            render(p, at = at, block = { 13 })
            assertEquals("the lagged clip read from the target ($at) on", at - 20, log.reads.min())
        }
    }

    /**
     * A seek's session starts with the parameters in force when it opens – the plan's with the overrides there are – on
     * the sound after the target; a drag's history in an earlier session isn't replayed (there is none to replay).
     */
    @Test fun aSeekStartsWithTheParametersInForce() {
        fun plan() = MixPlan(mono, 400, listOf(TrackPlan(1, listOf(voice(1, 0, impulse(400, 10).also { it[250] = 1f }, dsp = { Echo(1, 50, 0.5f) })), null, { 1f })))
        val bus = LiveBus("P")
        bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.2f))
        val tail = render(plan(), at = 230, live = bus, block = { 41 })
        for (f in 230 until 250) near(0f, tail[f - 230], "no echo of the click at 10 ($f)")
        near(0.2f, tail[300 - 230], "the click at 250 echoes with the value in force")
        near(0.04f, tail[350 - 230], "and on")
    }

    /** A chain's look-ahead is made up for: with pure delays on the clip and the track, the output is what it is without them. */
    @Test fun latencyIsCompensated() {
        fun plan(lag: Boolean) = MixPlan(mono, 500, listOf(TrackPlan(1, listOf(
            voice(1, 20, FloatArray(300) { (it % 17) / 17f }, dsp = if (lag) ({ Lag(1, 11) }) else null),
            voice(2, 250, FloatArray(200) { -(it % 5) / 5f }),
        ), dsp = if (lag) ({ Lag(1, 37) }) else null, postGain = { 1f })))
        assertArrayEquals(render(plan(false)), render(plan(true), block = { 13 }), 0f)
    }

    /**
     * 3000 clips of 1001/30000 s each at 44.1 kHz: every clip's first sample lands on the frame its start time maps to –
     * boundaries from absolute times, so no rounding adds up (one rounding per clip length would drift 3000 · ½ frame).
     */
    @Test fun aLongRowOfClipsDoesntDrift() {
        val rate = 44100
        val fmt = TrackFormat(rate, 1)
        val len = TICKS_PER_SECOND / 30000 * 1001
        val n = 3000
        val starts = (0..n).map { SampleClock.frameAt(it * len, rate) }
        val voices = (0 until n).map { k ->
            val frames = (starts[k + 1] - starts[k]).toInt()
            voice(k.toLong() + 1, starts[k], impulse(frames, 0))
        }
        val plan = MixPlan(fmt, starts[n], listOf(TrackPlan(1, voices, null, { 1f })))
        val out = render(plan)
        val hits = out.indices.filter { out[it] != 0f }
        assertEquals(starts.dropLast(1).map { it.toInt() }, hits)
        // (the last clip's start, worked out by hand: 2999 · 1001/30000 s · 44100 = 4412938.53 → 4412938)
        assertEquals(4412938L, starts[n - 1])
    }

    /** Voices are opened as they start and closed as they end: a long project never holds all its sources open. */
    @Test fun aLongProjectDoesntOpenEverySourceAtOnce() {
        val log = Log()
        val voices = (0 until 500).map { voice(it.toLong() + 1, it * 10L, const(10, 0.1f), log = log) }
        val plan = MixPlan(mono, 5000, listOf(TrackPlan(1, voices, null, { 1f })))
        var most = 0
        MixSession.open(plan, maxBlockFrames = 256).use { s ->
            val buf = FloatArray(256)
            var f = 0L
            while (f < 5000) {
                val n = minOf(256L, 5000 - f).toInt()
                s.render(f, n, buf); f += n
                most = maxOf(most, log.opened - log.closed)
            }
        }
        assertEquals(500, log.opened)
        assertEquals("all closed", 500, log.closed)
        assertTrue("open at once: $most", most <= 27) // one block of 256 frames spans at most 27 clips of 10
    }

    /** A failure (a source that can't open) or a cancellation frees every voice and chain, and the session can't go on. */
    @Test fun aFailureOrCancellationFreesEverything() {
        for (cancel in listOf(false, true)) {
            val log = Log()
            var checks = 0
            val voices = (0 until 6).map { k ->
                if (k == 3 && !cancel) PlannedVoice(9, 300, 400, { throw java.io.IOException("can't open") })
                else voice(k.toLong() + 1, k * 100L, const(100, 0.1f), log = log, dsp = { Echo(1, 5, 0.5f, log) })
            }
            val plan = MixPlan(mono, 600, listOf(TrackPlan(1, voices, dsp = { Echo(1, 7, 0.5f, log) }, postGain = { 1f })))
            val s = MixSession.open(plan, checkCancelled = { if (cancel && ++checks > 12) throw java.util.concurrent.CancellationException("stop") }, maxBlockFrames = 64)
            val buf = FloatArray(64)
            try {
                var f = 0L
                while (f < 600) { s.render(f, 64.coerceAtMost((600 - f).toInt()), buf); f += 64 }
                fail("no failure")
            } catch (e: Exception) {
                assertTrue(e is java.io.IOException || e is java.util.concurrent.CancellationException)
            }
            try { s.render(0, 1, buf); fail("used after a failure") } catch (e: IllegalStateException) {}
            s.close()
            assertEquals("cancel=$cancel: everything opened was closed", log.opened, log.closed)
        }
    }

    /**
     * A track chain that was made is closed – exactly once – when the track's session can't be made after all (a bad
     * block size, a chain that can't tell its latency): the caller never got an object it could close.
     */
    @Test fun aTrackChainIsClosedWhenItsSessionCantBeMade() {
        var opened = 0; var closed = 0
        class Counting(val badLatency: Boolean) : Dsp {
            init { opened++ }
            override val latency: Int get() = if (badLatency) throw IllegalStateException("latency") else 0
            override fun process(samples: FloatArray, frames: Int) {}
            override fun close() { closed++ }
        }
        for ((name, blocks, bad) in listOf(Triple("no block size", 0, false), Triple("latency fails", 64, true))) {
            opened = 0; closed = 0
            val plan = TrackPlan(1, emptyList(), { Counting(bad) }, { 1f })
            try { TrackSession(mono, plan, LiveState(), {}, blocks); fail("$name: made") } catch (e: RuntimeException) {}
            assertEquals("$name: closed what it opened", opened, closed)
            assertTrue("$name: closed at most once", closed <= 1)
        }
        // (and through a mix session: the tracks before it are closed too)
        opened = 0; closed = 0
        val plan = MixPlan(mono, 100, listOf(
            TrackPlan(1, emptyList(), { Counting(false) }, { 1f }),
            TrackPlan(2, emptyList(), { Counting(true) }, { 1f }),
        ))
        try { MixSession.open(plan).close(); fail("opened") } catch (e: IllegalStateException) {}
        assertEquals(2, opened)
        assertEquals(2, closed)
    }

    /**
     * Whatever allocation fails while a mix session is being made – the tracks', the voices' or the session's own
     * buffers – everything made before it is closed and the session's live subscription is gone.
     */
    @Test fun aSessionThatCantBeMadeLeavesNothingOpen() {
        val log = Log()
        val plan = MixPlan(mono, 400, listOf(
            TrackPlan(1, listOf(voice(1, 0, const(400, 0.1f), dsp = { Echo(1, 5, 0.5f, log) }, log = log)), dsp = { Echo(1, 7, 0.5f, log) }, postGain = { 1f }),
            TrackPlan(2, listOf(voice(2, 0, const(400, 0.1f), log = log)), dsp = { Echo(1, 9, 0.5f, log) }, postGain = { 1f }),
        ))
        val bus = LiveBus("P")
        val before = MixBuffers.alloc
        var failAt = 1
        try {
            while (true) {
                var n = 0
                MixBuffers.alloc = { size -> if (++n == failAt) throw OutOfMemoryError("allocation $failAt") else FloatArray(size) }
                val s = try { MixSession.open(plan, at = 200, live = bus, maxBlockFrames = 64) } catch (e: OutOfMemoryError) { null }
                if (s != null) { s.close(); break }
                assertEquals("allocation $failAt failed: closed what was opened", log.opened, log.closed)
                assertEquals("allocation $failAt failed: no live subscription left", 0, bus.sessions)
                failAt++
            }
        } finally { MixBuffers.alloc = before }
        assertTrue("every allocation of the making was tried: $failAt", failAt > 5)
        assertEquals(log.opened, log.closed)
        assertEquals(0, bus.sessions)
    }

    /** The timeline is exactly its length in frames: never a frame more (F93's guarantee for what follows). */
    @Test fun theMixIsExactlyTheTimelinesLength() {
        val plan = MixPlan(mono, 1000, listOf(TrackPlan(1, listOf(voice(1, 900, const(100, 1f))), null, { 1f })))
        MixSession.open(plan, at = 990).use { s ->
            val buf = FloatArray(64)
            s.render(990, 10, buf)
            try { s.render(1000, 1, buf); fail("rendered past the end") } catch (e: IllegalArgumentException) {}
        }
    }

    // ---------------------------------------------------------------- live controls (F32)

    /**
     * A live change is taken between blocks – never in the middle of one – exactly once, only for its own clip and
     * only from its own project; a render without a queue (an export's frozen order) never sees it.
     */
    @Test fun liveChangesApplyOnceBetweenBlocksToTheirClipOnly() {
        fun plan() = MixPlan(mono, 400, listOf(
            TrackPlan(1, listOf(voice(1, 0, const(400, 1f))), null, { 1f }),
            TrackPlan(2, listOf(voice(2, 0, const(400, 0.001f))), null, { 1f }),
        ))
        val q = LiveBus("P")
        val out = render(plan(), block = { 100 }, live = q) { f ->
            if (f == 100L) { q.post(LiveChange.Level("P", 1, 0.5f)); q.post(LiveChange.Level("Q", 2, 0f)) }
            if (f == 300L) q.post(LiveChange.Level("P", 1, null))
        }
        near(1.001f, out[99], "before the change")
        near(0.501f, out[100], "from the next block on")
        near(0.501f, out[299], "until it ends")
        near(1.001f, out[300], "the drag ended")
        val frozen = render(plan(), block = { 100 }) { f -> if (f == 100L) q.post(LiveChange.Level("P", 1, 0.5f)) }
        near(1.001f, frozen[150], "an export's order has no live values")
    }

    /** A live effect parameter reaches the chain of its own clip, on the render thread, between blocks. */
    @Test fun aLiveEffectParameterReachesItsOwnClipsChainOnly() {
        val echoes = HashMap<Long, Echo>()
        val plan = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(
            voice(1, 0, impulse(200, 0), dsp = { Echo(1, 50, 0.5f).also { echoes[1] = it } }),
            voice(2, 0, FloatArray(200), dsp = { Echo(1, 50, 0.5f).also { echoes[2] = it } }),
        ), null, { 1f })))
        val q = LiveBus("P")
        val out = render(plan, block = { 75 }, live = q) { f -> if (f == 75L) q.post(LiveChange.Param("P", 1, 0, "feedback", 0.1f)) }
        near(0.5f, out[50], "before")
        near(0.05f, out[100], "after: 0.5 · 0.1")
        assertEquals(0.5f, echoes[2]!!.fb)
    }

    private fun echoClip(id: Long, start: Long, len: Int, made: MutableList<Echo>? = null) =
        voice(id, start, impulse(len, 0), dsp = { Echo(1, 50, 0.5f).also { made?.add(it) } })

    /** A parameter posted before the session opens, or before its first block, reaches the chain (it was lost: no chain yet). */
    @Test fun aParameterBeforeTheFirstBlockIsntLost() {
        val plan = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(echoClip(1, 0, 200)), null, { 1f })))
        val before = LiveBus("P").apply { post(LiveChange.Param("P", 1, 0, "feedback", 0.1f)) }
        near(0.1f, render(plan, live = before)[50], "posted before the session")
        val atOpen = LiveBus("P")
        val out = render(plan, live = atOpen, block = { 25 }) { f -> if (f == 0L) atOpen.post(LiveChange.Param("P", 1, 0, "feedback", 0.1f)) }
        near(0.1f, out[50], "posted before the first block")
    }

    /** A parameter for a clip that starts later reaches its chain when it opens. */
    @Test fun aParameterForAClipFurtherOnReachesItWhenItOpens() {
        val plan = MixPlan(mono, 300, listOf(TrackPlan(1, listOf(echoClip(1, 0, 100), echoClip(2, 100, 200)), null, { 1f })))
        val bus = LiveBus("P")
        val out = render(plan, live = bus, block = { 25 }) { f -> if (f == 25L) bus.post(LiveChange.Param("P", 2, 0, "feedback", 0.1f)) }
        near(0.5f, out[50], "clip 1 untouched")
        near(0.1f, out[150], "clip 2, opened after the change")
    }

    /**
     * A new session (a seek) during a drag has the dragged value from its start, and two sessions alive at once both
     * get every change – neither takes the other's.
     */
    @Test fun aNewSessionDuringADragHasTheDraggedValue() {
        fun plan() = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(echoClip(1, 0, 200)), null, { 1f })))
        val bus = LiveBus("P")
        val buf = FloatArray(1024)
        val old = MixSession.open(plan(), live = bus)
        old.render(0, 10, buf)
        bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.2f))
        val seek = MixSession.open(plan(), at = 0, live = bus)
        bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.1f))
        val o1 = FloatArray(200); System.arraycopy(buf, 0, o1, 0, 10)
        old.render(10, 190, buf); System.arraycopy(buf, 0, o1, 10, 190)
        seek.render(0, 200, buf)
        old.close(); seek.close()
        near(0.1f, o1[50], "the old session")
        near(0.1f, buf[50], "the new session")
        // (a session opened after both changes starts with the latest)
        near(0.1f, render(plan(), live = bus)[50], "a session opened later")
    }

    /**
     * A reverted override gives an open chain back the value it had, and chains opened later have the plan's own; once
     * the edit is saved ([LiveBus.commit] of a new plan), a new session starts from that plan, while one still running keeps its value.
     */
    @Test fun aRevertedOrSavedOverrideEndsAsDefined() {
        val made = ArrayList<Echo>()
        val plan = MixPlan(mono, 300, listOf(TrackPlan(1, listOf(echoClip(1, 0, 100, made), echoClip(2, 150, 150, made)), null, { 1f })))
        val bus = LiveBus("P")
        val out = render(plan, live = bus, block = { 25 }) { f ->
            if (f == 0L) { bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.1f)); bus.post(LiveChange.Param("P", 2, 0, "feedback", 0.2f)) }
            if (f == 75L) { bus.post(LiveChange.Param("P", 1, 0, "feedback", null)); bus.post(LiveChange.Param("P", 2, 0, "feedback", null)) }
        }
        near(0.1f, out[50], "overridden")
        assertEquals("clip 1's chain has its own value back", 0.5f, made[0].fb)
        near(0.5f, out[200], "clip 2 opened after the revert: the plan's value")
        // saved: plan 1 is committed with the edit, a new session is plan 1, the running one keeps the value it has
        val running = MixSession.open(plan, live = bus)
        val saved = LiveChange.Param("P", 1, 0, "feedback", 0.1f)
        val savedSeq = bus.post(saved)
        running.render(0, 10, FloatArray(10))
        bus.commit(1, mapOf(saved.target to savedSeq))
        val plan1 = MixPlan(plan.format, plan.totalFrames, plan.tracks, version = 1)
        near(0.5f, render(plan1, live = bus)[50], "a session opened after the save")
        val rest = FloatArray(1024); running.render(10, 90, rest); running.close()
        near(0.1f, rest[40], "the session still running")
    }

    /**
     * Live changes with look-ahead (the contract, design 2.6): a change is taken at the block boundary before output frame
     * p and acts on what its stage processes next – which, with the chains' latencies made up for, is ahead of p. With a
     * clip chain of latency Lc and a track chain of Lt: a level change (before the clip chain) is heard from p + Lc + Lt; a
     * parameter acting at a chain's output from p + Lt (clip chain) or p (track chain), one acting at its input a chain's
     * latency later (p + Lc + Lt, p + Lt). Never earlier than p, not sample-exact.
     */
    @Test fun liveChangesWithLatencyAreHeardWhereTheContractSays() {
        val lc = 11; val lt = 37; val p = 100
        var atInput = false
        fun plan() = MixPlan(mono, 400, listOf(TrackPlan(1, listOf(
            voice(1, 0, const(400, 1f), dsp = { LagGain(lc, atInput) }),
        ), dsp = { LagGain(lt, atInput) }, postGain = { 1f })))
        fun step(change: LiveChange): Int {
            val bus = LiveBus("P")
            val out = render(plan(), live = bus, block = { 50 }) { f -> if (f == p.toLong()) bus.post(change) }
            assertTrue("never before the boundary", (0 until p).all { out[it] == 1f })
            val at = out.indexOfFirst { it != 1f }
            assertTrue("one step, held: $change", (at until 400).all { out[it] == 0.5f })
            return at
        }
        assertEquals("level", p + lc + lt, step(LiveChange.Level("P", 1, 0.5f)))
        assertEquals("clip chain parameter", p + lt, step(LiveChange.Param("P", 1, 0, "gain", 0.5f)))
        assertEquals("track chain parameter", p, step(LiveChange.Param("P", 1, 0, "gain", 0.5f, track = true)))
        atInput = true
        assertEquals("clip chain parameter at its input", p + lc + lt, step(LiveChange.Param("P", 1, 0, "gain", 0.5f)))
        assertEquals("track chain parameter at its input", p + lt, step(LiveChange.Param("P", 1, 0, "gain", 0.5f, track = true)))
    }

    /** A clip and a track with the same number are different chains: a clip's parameter never reaches the track's chain. */
    @Test fun aClipsParameterDoesntReachATrackWithTheSameNumber() {
        val echoes = HashMap<String, Echo>()
        val plan = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(
            voice(1, 0, impulse(200, 0), dsp = { Echo(1, 50, 0.5f).also { echoes["clip"] = it } }),
        ), dsp = { Echo(1, 70, 0.5f).also { echoes["track"] = it } }, postGain = { 1f })))
        val bus = LiveBus("P")
        render(plan, live = bus) { f -> if (f == 0L) bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.1f)) }
        assertEquals("the clip's chain", 0.1f, echoes["clip"]!!.fb)
        assertEquals("the track's chain", 0.5f, echoes["track"]!!.fb)
        render(plan, live = bus) { f -> if (f == 0L) bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.3f, track = true)) }
        assertEquals("the track's chain, by its own key", 0.3f, echoes["track"]!!.fb)
        assertEquals("… and not the clip's (it keeps its own override)", 0.1f, echoes["clip"]!!.fb)
    }

    /** A revert of an override that reached a chain already open (not one given at its registration) gives it its value back. */
    @Test fun aRevertGivesAnOpenChainItsValueBack() {
        val made = ArrayList<Echo>()
        val plan = MixPlan(mono, 300, listOf(TrackPlan(1, listOf(echoClip(1, 0, 300, made)), null, { 1f })))
        val bus = LiveBus("P")
        val out = render(plan, live = bus, block = { 25 }) { f ->
            if (f == 25L) { bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.1f)); bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.2f)) }
            if (f == 125L) bus.post(LiveChange.Param("P", 1, 0, "feedback", null))
        }
        near(0.2f, out[50], "overridden twice: the last")
        near(0.04f, out[100], "0.2²")
        near(0.04f * 0.5f, out[150], "reverted: its own 0.5 again")
        assertEquals(0.5f, made.single().fb)
    }

    /**
     * Changes posted from another thread while the render thread renders: each reaches the chain on the render thread,
     * between blocks – an output block is never half old value, half new.
     */
    @Test fun changesFromAnotherThreadApplyOnTheRenderThreadBetweenBlocks() {
        val threads = java.util.Collections.synchronizedSet(HashSet<Thread>())
        class Probe : Dsp {
            var g = 1f
            override fun process(samples: FloatArray, frames: Int) { for (i in 0 until frames) samples[i] *= g }
            override fun setParam(effect: Int, param: String, value: Float): Float? { threads += Thread.currentThread(); val b = g; g = value; return b }
        }
        val total = 200_000L
        val plan = MixPlan(mono, total, listOf(TrackPlan(1, listOf(voice(1, 0, const(total.toInt(), 1f), dsp = { Probe() })), null, { 1f })))
        val bus = LiveBus("P")
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val poster = Thread {
            var k = 0
            while (!stop.get()) {
                bus.post(LiveChange.Param("P", 1, 0, "g", 0.5f + (k % 7) / 10f))
                bus.post(LiveChange.Level("P", 1, 0.5f + (k % 5) / 10f))
                k++
            }
        }.apply { start() }
        val buf = FloatArray(97)
        var changes = 0
        try {
            MixSession.open(plan, live = bus, maxBlockFrames = 97).use { s ->
                var f = 0L
                var last = Float.NaN
                while (f < total) {
                    val n = minOf(97L, total - f).toInt()
                    s.render(f, n, buf)
                    for (i in 1 until n) assertEquals("block at $f is one value", buf[0], buf[i], 0f)
                    if (buf[0] != last) changes++
                    last = buf[0]; f += n
                }
            }
        } finally { stop.set(true); poster.join() }
        assertTrue("changes were heard: $changes", changes > 10)
        assertEquals("only the render thread set parameters", setOf(Thread.currentThread()), threads.toSet())
    }

    /** Committing one saved edit drops that edit's override only: another clip still being dragged keeps its value in a new session. */
    @Test fun savingOneEditKeepsAnotherDrag() {
        val plan = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(voice(1, 0, const(200, 1f)), echoClip(2, 0, 200)), null, { 1f })))
        val bus = LiveBus("P")
        bus.post(LiveChange.Level("P", 1, 0.5f))                     // clip 1: a drag going on
        val edit = LiveChange.Param("P", 2, 0, "feedback", 0.1f)    // clip 2: an edit, now saved
        bus.commit(1, mapOf(edit.target to bus.post(edit)))
        val out = render(MixPlan(plan.format, plan.totalFrames, plan.tracks, version = 1), live = bus)
        near(0.5f + 1f, out[0], "clip 1 still at its dragged level (+ clip 2's impulse)")
        near(0.5f + 0.5f, out[50], "clip 2 from its plan again: 0.5")
    }

    /**
     * A session that isn't rendering (paused) holds one waiting change per target, not every drag step: the next block
     * applies the latest of each, nothing in between.
     */
    @Test fun anIdleSessionKeepsOnlyTheLatestChangePerTarget() {
        val made = ArrayList<Echo>()
        val plan = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(echoClip(1, 0, 200, made), voice(2, 0, const(200, 1f))), null, { 1f })))
        val bus = LiveBus("P")
        MixSession.open(plan, live = bus).use { s ->
            for (k in 1..10_000) {
                bus.post(LiveChange.Param("P", 1, 0, "feedback", k / 20_000f))
                bus.post(LiveChange.Level("P", 2, k / 10_000f))
            }
            assertEquals("waiting", 2, s.liveWaiting)
            val buf = FloatArray(200)
            s.render(0, 100, buf)
            near(0.5f, made.single().fb, "the latest feedback")
            near(1f + 1f, buf[0], "the latest level (+ the click)")
            assertEquals(0, s.liveWaiting)
        }
    }

    /**
     * The save of a dragged value is acknowledged after the user dragged on: the plan that holds the older value doesn't
     * take the newer drag's override with it – a session of the new plan has the newer value; a later save takes it.
     */
    @Test fun anOlderSavesAcknowledgementKeepsANewerDrag() {
        fun plan(v: Long) = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(echoClip(1, 0, 200)), null, { 1f })), version = v)
        val bus = LiveBus("P")
        val first = LiveChange.Param("P", 1, 0, "feedback", 0.1f)
        val savedSeq = bus.post(first)                                         // this value is being saved
        val newer = bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.2f))    // dragged on meanwhile
        assertTrue("sequence numbers rise", newer > savedSeq)
        bus.commit(1, mapOf(first.target to savedSeq))                         // plan 1 holds 0.1
        near(0.2f, render(plan(1), live = bus)[50], "the newer drag stays")
        bus.commit(2, mapOf(first.target to newer))                            // plan 2 holds 0.2
        near(0.5f, render(plan(2), live = bus)[50], "no override left: the plan's value (here the fixture's own)")
    }

    /**
     * A session can be opened only from the plan the live controls are at: one of the old plan (opened between a save
     * and the switch) or of a plan not committed yet is refused, and leaves nothing open; a commit must be newer.
     */
    @Test fun aSessionOfAnotherPlanVersionIsRefused() {
        val log = Log()
        fun plan(v: Long) = MixPlan(mono, 100, listOf(TrackPlan(1, listOf(voice(1, 0, const(100, 1f), log = log)), { Echo(1, 5, 0.5f, log) }, { 1f })), version = v)
        val bus = LiveBus("P")
        render(plan(0), live = bus)
        try { MixSession.open(plan(1), live = bus); fail("a plan not committed") } catch (e: StalePlan) {}
        bus.commit(1, emptyMap())
        try { MixSession.open(plan(0), live = bus); fail("the old plan") } catch (e: StalePlan) {}
        render(plan(1), live = bus)
        try { bus.commit(1, emptyMap()); fail("not newer") } catch (e: IllegalArgumentException) {}
        assertEquals(log.opened, log.closed)
        assertEquals(0, bus.sessions)
        render(plan(0))  // (an export has no live controls: any plan)
    }

    /** An export (no live controls) never has a live value, whatever is being dragged in the preview. */
    @Test fun anExportHasNoLiveOverrides() {
        val plan = MixPlan(mono, 200, listOf(TrackPlan(1, listOf(echoClip(1, 0, 200)), null, { 1f })))
        val bus = LiveBus("P")
        bus.post(LiveChange.Param("P", 1, 0, "feedback", 0.1f))
        bus.post(LiveChange.Level("P", 1, 0.5f))
        val out = render(plan)
        near(1f, out[0], "level")
        near(0.5f, out[50], "parameter")
    }

    // ---------------------------------------------------------------- the clock

    @Test fun ticksMapToFramesExactly() {
        assertEquals(48000L, SampleClock.frameAt(TICKS_PER_SECOND, 48000))
        assertEquals(0L, SampleClock.frameAt(TICKS_PER_SECOND / 48000 - 1, 48000))
        assertEquals(1L, SampleClock.frameAt(TICKS_PER_SECOND / 48000, 48000))
        assertEquals(44100L * 3600 * 10, SampleClock.frameAt(TICKS_PER_SECOND * 3600 * 10, 44100))
        // (a rate the tick rate isn't a multiple of: the exact division)
        assertEquals(7L, SampleClock.frameAt(TICKS_PER_SECOND, 7))
        assertEquals(6L, SampleClock.frameAt(TICKS_PER_SECOND - 1, 7))
    }

    /**
     * F100: the track meters are fed from the continuous mix – each track's peak per 10 ms block after its volume (and
     * the master), stamped with the block's timeline time, whatever the render blocks; a track without a meter, or an
     * export (no meter given), reports nothing.
     */
    @Test fun theTrackMetersGetEachTracksPeakPerTenMsAfterItsVolume() {
        // 1000 Hz: 10 frames a block; track A1 (meter 0) a step 0.2 then 0.8 at frame 25, ×0.5; track 7 has no meter
        val a = FloatArray(60) { if (it < 25) 0.2f else 0.8f }
        val plan = MixPlan(mono, 60, listOf(
            TrackPlan(1, listOf(voice(11, 0, a)), null, { 0.5f }, meter = 0),
            TrackPlan(7, listOf(voice(12, 0, const(60, 1f))), null, { 1f }),
        ))
        val got = ArrayList<Triple<Int, Long, Float>>()
        MixSession.open(plan, maxBlockFrames = 7, meter = TrackMeter { t, us, p -> got += Triple(t, us, p) }).use { s ->
            val out = FloatArray(7)
            var f = 0L
            while (f < 60) { val n = minOf(7, (60 - f).toInt()); s.render(f, n, out); f += n }
        }
        assertEquals(listOf(0, 10_000, 20_000, 30_000, 40_000, 50_000).map { it.toLong() }, got.map { it.second })
        assertTrue(got.all { it.first == 0 })
        assertEquals(listOf(0.1f, 0.1f, 0.4f, 0.4f, 0.4f, 0.4f), got.map { it.third })
        // a session opened mid-block (a seek): its first block is reported when the grid's block ends
        got.clear()
        MixSession.open(plan, at = 33, maxBlockFrames = 64, meter = TrackMeter { t, us, p -> got += Triple(t, us, p) }).use { s ->
            s.render(33, 27, FloatArray(27))
        }
        assertEquals(listOf(30_000L, 40_000L, 50_000L), got.map { it.second })
        // the export: no meter, nothing reported (and nothing fails)
        MixSession.open(plan).use { s -> s.render(0, 60, FloatArray(60)) }
    }

    /**
     * F101: a source waiting inside a block (a decoder's output) asks the session's own cancellation check – a seek or a
     * project switch reached it only between blocks. (DecodeGuard's default check is the rendering session's.)
     */
    @Test fun aSourceWaitingInsideABlockSeesTheSessionsCancellation() {
        var inRead = false
        var seenInRead = false
        var cancelNow = false
        val source = object : PcmSource {
            override fun read(at: Long, frames: Int, dest: FloatArray) {
                inRead = true
                try { DecodeGuard().step() } finally { inRead = false }
                java.util.Arrays.fill(dest, 0, frames, 0f)
            }
        }
        val plan = MixPlan(mono, 100, listOf(TrackPlan(1, listOf(PlannedVoice(1, 0, 100, { source })), null, { 1f })))
        val check = { if (inRead) seenInRead = true; if (cancelNow && inRead) throw java.util.concurrent.CancellationException("seek") }
        MixSession.open(plan, checkCancelled = check, maxBlockFrames = 10).use { s ->
            s.render(0, 10, FloatArray(10))
            assertTrue("asked from inside the source", seenInRead)
            cancelNow = true
            try { s.render(10, 10, FloatArray(10)); fail("not cancelled inside the block") } catch (e: java.util.concurrent.CancellationException) {}
        }
        // outside a session's block: nothing to check, nothing thrown
        DecodeGuard().step()
    }
}
