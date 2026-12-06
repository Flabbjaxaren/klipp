package se.gendut.klipp.engine.mix

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

/**
 * F68 step 7b: the mix cache. Its file is the reference render, bit for bit, kept across a restart and finished after
 * one; room is made under the cap by the least recently used files. A feeder plays a seek from it at once while a session
 * warms up behind, and that session takes over at a block's edge with nothing different; not with a live control
 * overriding, nor past what is filled (it waits, then takes over); a newer seek stops the session behind; a live change
 * meanwhile is heard once the session plays.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MixCacheTest {
    private val fmt = TrackFormat(1000, 2)
    private val dir = File(System.getProperty("java.io.tmpdir"), "mixcache_${System.nanoTime()}").apply { mkdirs() }

    @After fun clean() { dir.deleteRecursively(); MixCache.forget(); MixCache.capBytes = 1L shl 30 }

    /** [gate]: the first read waits for it (a warm-up held while the cache plays, let go by the test). */
    private class Noise(val seed: Int, val slowNs: Long = 0, val gate: java.util.concurrent.CountDownLatch? = null) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            gate?.await()
            if (slowNs > 0) { val t = System.nanoTime(); while (System.nanoTime() - t < slowNs) Thread.onSpinWait() }
            for (k in 0 until frames) { val x = ((at + k) * 2654435761L + seed * 40503L).toInt(); val v = ((x ushr 8) and 0xffff) / 65536f - 0.5f; dest[k * 2] = v; dest[k * 2 + 1] = -v }
        }
    }
    private class Echo(val d: Int, var fb: Float) : Dsp {
        private val line = FloatArray(d * 2); private var i = 0
        override fun process(samples: FloatArray, frames: Int) { for (k in 0 until frames * 2) { val y = samples[k] + fb * line[i]; line[i] = y; samples[k] = y; i = (i + 1) % line.size } }
        override fun setParam(effect: Int, param: String, value: Float): Float? { if (param != "fb") return null; val w = fb; fb = value; return w }
    }

    private fun plan(frames: Long = 20_000, slowNs: Long = 0, version: Long = 0, gate: java.util.concurrent.CountDownLatch? = null) = MixPlan(fmt, frames, (0 until 2).map { t ->
        TrackPlan(t + 1L, listOf(PlannedVoice(t + 11L, 0, frames, { Noise(t, slowNs, gate) }, { 0.7f }, { Echo(113 + t, 0.4f) })), { Echo(301, 0.5f) }, { 1f })
    }, version = version)

    /** Waits (not reading: as playback at its pace leaves the session time) until the session behind took over. */
    private fun untilTakenOver(f: MixFeeder) {
        val end = System.currentTimeMillis() + 20_000
        while (f.handedOverAt < 0) { check(System.currentTimeMillis() < end) { "never taken over" }; Thread.sleep(2) }
    }

    private fun reference(p: MixPlan): FloatArray {
        val out = FloatArray((p.totalFrames * 2).toInt()); val b = FloatArray(2048)
        MixSession.open(p).use { s -> var f = 0L; while (f < p.totalFrames) { val n = minOf(1024L, p.totalFrames - f).toInt(); s.render(f, n, b); System.arraycopy(b, 0, out, (f * 2).toInt(), n * 2); f += n } }
        return out
    }

    private fun fileData(h: MixCache.Handle, frames: Int): FloatArray { val out = FloatArray(frames * 2); assertEquals(frames, h.read(0, frames, out)); return out }

    @Test fun theFileIsTheReferenceAndIsKeptAcrossARestart() {
        val p = plan(); val ref = reference(p)
        val h = MixCache.handle(dir, "k1", fmt, p.totalFrames)
        assertEquals(p.totalFrames, MixCache.fill(h, p, { false }, block = 1000))
        assertArrayEquals(ref, fileData(h, p.totalFrames.toInt()), 0f)
        MixCache.forget()                        // (a restart: what is filled read from the file)
        val again = MixCache.handle(dir, "k1", fmt, p.totalFrames)
        assertTrue(again.complete)
        assertArrayEquals(ref, fileData(again, p.totalFrames.toInt()), 0f)
        assertEquals("another format is another file's", 0L, MixCache.readFilled(again.file, TrackFormat(48000, 2), p.totalFrames))
    }

    @Test fun aFillStoppedHalfWayIsFinishedAfterARestartTheSame() {
        val p = plan(); val ref = reference(p)
        val h = MixCache.handle(dir, "k2", fmt, p.totalFrames)
        // (stopped between two of the header's periodic sayings – every second of sound – : the stop says it too)
        MixCache.fill(h, p, { h.frontier >= 1500 }, block = 100)
        val part = h.frontier
        assertEquals(1500L, part)
        MixCache.forget()
        val again = MixCache.handle(dir, "k2", fmt, p.totalFrames)
        assertEquals("the header said what was filled", part, again.frontier)
        MixCache.fill(again, p, { false }, block = 1000)
        assertTrue(again.complete)
        assertArrayEquals(ref, fileData(again, p.totalFrames.toInt()), 0f)
    }

    @Test fun roomIsMadeByTheLeastRecentlyUsedAndAFileTooBigIsntWritten() {
        val p = plan(frames = 5000)
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.capBytes = size * 2 + 100
        val a = MixCache.handle(dir, "a", fmt, 5000); MixCache.fill(a, p, { false })
        val b = MixCache.handle(dir, "b", fmt, 5000); MixCache.fill(b, p, { false })
        a.file.setLastModified(System.currentTimeMillis() - 60_000)   // a used longest ago
        val c = MixCache.handle(dir, "c", fmt, 5000); MixCache.fill(c, p, { false })
        assertFalse("the least recently used went", a.file.exists())
        assertTrue(b.file.exists() && c.file.exists() && c.complete)
        MixCache.capBytes = size - 1
        val d = MixCache.handle(dir, "d", fmt, 5000)
        assertEquals("too big for the cap: nothing written", 0L, MixCache.fill(d, p, { false }))
        assertFalse(d.file.exists())
    }

    // ---- the feeder playing from the cache

    private fun filled(p: MixPlan, key: String): MixCache.Handle = MixCache.handle(dir, key, fmt, p.totalFrames).also { MixCache.fill(it, p, { false }, block = 1000) }

    private fun play(f: MixFeeder, from: Long, frames: Int, ms: Long = 20_000): FloatArray {
        val out = FloatArray(frames * 2); val b = FloatArray(512); var got = 0
        val end = System.currentTimeMillis() + ms
        while (got < frames) {
            val n = f.read(from + got, minOf(256, frames - got), b)
            check(n >= 0) { "ended: ${f.failed}" }
            if (n == 0) { check(System.currentTimeMillis() < end) { "nothing came" }; Thread.sleep(1); continue }
            System.arraycopy(b, 0, out, got * 2, n * 2); got += n
        }
        return out
    }

    @Test fun aSeekPlaysFromTheCacheAtOnceAndTheSessionTakesOverWithNothingDifferent() {
        val fast = plan(); val ref = reference(fast)
        val h = filled(fast, "f1")
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 300, block = 100, settleMs = 0, trailFrames = 1000, cache = { h }).use { f ->
            f.seek(15_000)
            // the warm-up held: what plays comes from the cache
            val first = play(f, 15_000, 600)
            assertArrayEquals(ref.copyOfRange(30_000, 31_200), first, 0f)
            assertTrue("no session yet", f.handedOverAt < 0)
            gate.countDown()
            untilTakenOver(f)
            val rest = play(f, 15_600, 4_400)
            assertArrayEquals("across the handover", ref.copyOfRange(31_200, 40_000), rest, 0f)
            assertEquals(1, f.cacheSeeks)
            assertTrue("the session took over at ${f.handedOverAt}", f.handedOverAt in 15_600..16_000)
            assertEquals("nothing differed", 0L, f.cacheMismatches)
            assertEquals(1, f.sessionsOpened)
        }
    }

    @Test fun aCacheThatIsntTheReferenceIsCaught() {
        val p = plan(); val ref = reference(p)
        val h = filled(p, "bad")
        RandomAccessFile(h.file, "rw").use { r -> r.seek(MixCache.HEADER + 15_200L * 8); r.writeInt(0x3F800000) }
        MixFeeder(plan(), aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.seek(15_000)
            play(f, 15_000, 400)                // the corrupt frame (15 200) played from the cache…
            untilTakenOver(f)                   // …and rendered by the session behind, compared
            val after = play(f, 15_400, 500)
            assertTrue("the difference counted", f.cacheMismatches > 0)
            assertArrayEquals("the session plays the reference", ref.copyOfRange(30_800, 31_800), after, 0f)
        }
    }

    @Test fun notWithALiveControlOverridingNorPastWhatIsFilled() {
        val p = plan()
        val h = filled(p, "f2")
        val bus = LiveBus("c")
        bus.post(LiveChange.Param("c", 1, 0, "fb", 0.9f, track = true))
        MixFeeder(p, bus, aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.seek(15_000); play(f, 15_000, 100)
            assertEquals("overriding: not from the cache", 0, f.cacheSeeks)
        }
        val part = MixCache.handle(dir, "f3", fmt, p.totalFrames).also { var b = 0; MixCache.fill(it, p, { b++ > 9 }, block = 1000) }
        MixFeeder(p, aheadFrames = 300, block = 100, settleMs = 0, cache = { part }).use { f ->
            f.seek(15_000); play(f, 15_000, 100)
            assertEquals("past what is filled: not from the cache", 0, f.cacheSeeks)
        }
    }

    @Test fun reachingTheEndOfWhatIsFilledItWaitsForTheSessionAndGoesOnRight() {
        val p = plan(); val ref = reference(p)
        val part = MixCache.handle(dir, "f4", fmt, p.totalFrames).also { h -> MixCache.fill(h, p, { h.frontier >= 16_000 }, block = 1000) }
        assertEquals(16_000, part.frontier)
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 300, block = 100, settleMs = 0, cache = { part }).use { f ->
            f.seek(15_500)
            val head = play(f, 15_500, 500)     // up to the end of what is filled: from the cache
            gate.countDown()                    // the session behind then takes over there
            val got = head + play(f, 16_000, 2000)
            assertArrayEquals(ref.copyOfRange(31_000, 36_000), got, 0f)
            assertEquals(1, f.cacheSeeks)
            assertTrue(f.handedOverAt in 15_500..16_000)
        }
    }

    @Test fun aNewerSeekStopsTheSessionBehindAndALiveChangeIsHeardOnceTheSessionPlays() {
        val p = plan(); val ref = reference(p)
        val h = filled(p, "f5")
        val bus = LiveBus("d")
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), bus, aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.seek(15_000); play(f, 15_000, 50)
            f.seek(5_000)
            val got = play(f, 5_000, 600)
            assertArrayEquals(ref.copyOfRange(10_000, 11_200), got, 0f)
            assertEquals(2, f.cacheSeeks)
            assertEquals("the first session behind never warmed (held), the newer seek's neither", -1L, f.handedOverAt)
            // a drag while the cache plays: the session behind takes it; heard once it took over
            bus.post(LiveChange.Param("d", 1, 0, "fb", 0.0f, track = true))
            gate.countDown()
            untilTakenOver(f)
            play(f, 5_600, 2000)
            val later = play(f, 7_600, 500)
            val old = ref.copyOfRange(15_200, 16_200)
            assertTrue("the change is heard after the handover", later.indices.any { later[it] != old[it] })
        }
    }

    // ---- through the preview: filled in the background, a key per value, an undo finds its file again

    private val base = se.gendut.klipp.engine.Snapshot.parse(org.json.JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()))
    private val uriOf: (Long) -> android.net.Uri? = { android.net.Uri.parse("file:///m/$it.mp4") }

    private fun snap(g: Double, serial: Long): se.gendut.klipp.engine.Snapshot {
        val q = base.sequence!!; val a = q.audio[0]
        val t = a.copy(clips = a.clips.map { c -> c.copy(afx = listOf(se.gendut.klipp.engine.AfxSnap(0, "cgain", true, mapOf("g" to if (c.id == 11L) g else 1.0)))) })
        return base.copy(sequence = q.copy(audio = listOf(t) + q.audio.drop(1)), editSerial = serial)
    }

    private class Gain(var g: Float) : Dsp {
        override fun process(samples: FloatArray, frames: Int) { for (i in 0 until frames * 2) samples[i] *= g }
        override fun setParam(effect: Int, param: String, value: Float): Float? { if (param != "g") return null; val w = g; g = value; return w }
    }

    private fun planner(s: se.gendut.klipp.engine.Snapshot): ContinuousOrder {
        val t = s.sequence!!.audio[0]
        return ContinuousOrder.Ready(MixPlan(fmt, 6000, listOf(TrackPlan(t.id, t.clips.map { c ->
            val g = c.afx[0].params["g"]!!.toFloat()
            PlannedVoice(c.id, Math.round(c.start * 1000), Math.round((c.start + c.duration) * 1000), { Noise(c.id.toInt()) }, { 1f }, { Gain(g) })
        }, null, { 1f }))))
    }

    @Test fun thePreviewFillsItsCacheAKeyPerValueAndAnUndoFindsItsFileAgain() {
        val p = ContinuousPreview(androidx.test.core.app.ApplicationProvider.getApplicationContext(), { true }, { s, _, _, _ -> planner(s) }, dir)
        fun settle(s: se.gendut.klipp.engine.Snapshot): MixPreview.Entry {
            val end = System.currentTimeMillis() + 10_000
            while (true) {
                val m = p.update(s, uriOf, "pc#1", 1f)
                val h = p.cacheNow
                if (m?.uri != null && p.state == "continuous" && h != null) return MixPreview.entryOf(m.uri!!)!!
                check(System.currentTimeMillis() < end) { "never ready: ${p.state}" }
                Thread.sleep(5)
            }
        }
        fun filledNow(): MixCache.Handle {
            val end = System.currentTimeMillis() + 10_000
            while (p.cacheNow?.complete != true) { check(System.currentTimeMillis() < end) { "never filled" }; Thread.sleep(5) }
            return p.cacheNow!!
        }
        try {
            val e = settle(snap(1.0, 5))
            val a = filledNow()
            val v = e.version
            val end = System.currentTimeMillis() + 10_000
            while (e.version == v) { check(System.currentTimeMillis() < end); p.update(snap(0.5, 6), uriOf, "pc#1", 1f); Thread.sleep(5) }
            val b = filledNow()
            assertTrue("a value is another file", a.key != b.key && a.file.exists() && b.file.exists())
            val v2 = e.version
            while (e.version == v2) { check(System.currentTimeMillis() < end + 10_000); p.update(snap(1.0, 6), uriOf, "pc#1", 1f); Thread.sleep(5) }
            assertEquals("the undo's order finds its file again", a.key, p.cacheNow!!.key)
            assertTrue("filled already", p.cacheNow!!.complete)
            val me = Any()
            val f = e.attach(me)
            f.seek(3000)
            play(f, 3000, 100)
            assertEquals("played from the cache", 1, f.cacheSeeks)
            e.detach(me)
        } finally { p.release() }
    }
}
