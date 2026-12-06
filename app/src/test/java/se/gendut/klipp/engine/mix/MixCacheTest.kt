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
    private class Noise(val seed: Int, val slowNs: Long = 0, val gate: java.util.concurrent.CountDownLatch? = null, val gateFrom: Long = 0) : PcmSource {
        override fun read(at: Long, frames: Int, dest: FloatArray) {
            if (at >= gateFrom) gate?.await()
            if (slowNs > 0) { val t = System.nanoTime(); while (System.nanoTime() - t < slowNs) Thread.onSpinWait() }
            for (k in 0 until frames) { val x = ((at + k) * 2654435761L + seed * 40503L).toInt(); val v = ((x ushr 8) and 0xffff) / 65536f - 0.5f; dest[k * 2] = v; dest[k * 2 + 1] = -v }
        }
    }
    private class Echo(val d: Int, var fb: Float, val closes: java.util.concurrent.atomic.AtomicInteger? = null) : Dsp {
        override fun close() { closes?.incrementAndGet() }
        private val line = FloatArray(d * 2); private var i = 0
        override fun process(samples: FloatArray, frames: Int) { for (k in 0 until frames * 2) { val y = samples[k] + fb * line[i]; line[i] = y; samples[k] = y; i = (i + 1) % line.size } }
        override fun setParam(effect: Int, param: String, value: Float): Float? { if (param != "fb") return null; val w = fb; fb = value; return w }
    }

    private fun plan(frames: Long = 20_000, slowNs: Long = 0, version: Long = 0, gate: java.util.concurrent.CountDownLatch? = null, closes: java.util.concurrent.atomic.AtomicInteger? = null, gateFrom: Long = 0) = MixPlan(fmt, frames, (0 until 2).map { t ->
        TrackPlan(t + 1L, listOf(PlannedVoice(t + 11L, 0, frames, { Noise(t, slowNs, gate, gateFrom) }, { 0.7f }, { Echo(113 + t, 0.4f, closes) })), { Echo(301, 0.5f, closes) }, { 1f })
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
        a.release(); b.release()                                       // (no one uses them now)
        val c = MixCache.handle(dir, "c", fmt, 5000); MixCache.fill(c, p, { false })
        assertFalse("the least recently used went", a.file.exists())
        assertTrue(b.file.exists() && c.file.exists() && c.complete)
        MixCache.capBytes = size - 1
        val d = MixCache.handle(dir, "d", fmt, 5000)
        assertEquals("too big for the cap: nothing written", 0L, MixCache.fill(d, p, { false }))
        assertFalse(d.file.exists())
    }

    // ---- S7-1: one owner per file, room reserved, files in use kept

    /** Two fills of different orders near the cap, side by side (both held mid-way): together never over the cap. */
    @Test fun twoFillsSideBySideStayUnderTheCap() {
        val p = plan(frames = 5000)
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.capBytes = size + size / 2
        val gate = java.util.concurrent.CountDownLatch(1)
        val held = plan(frames = 5000, gate = gate)
        val a = MixCache.handle(dir, "ra", fmt, 5000); val b = MixCache.handle(dir, "rb", fmt, 5000)
        val ta = Thread { MixCache.fill(a, held, { false }) }.apply { start() }
        val tb = Thread { MixCache.fill(b, held, { false }) }.apply { start() }
        Thread.sleep(300)
        gate.countDown(); ta.join(10_000); tb.join(10_000)
        val total = dir.listFiles().orEmpty().sumOf { it.length() }
        assertTrue("on disk $total, the cap ${MixCache.capBytes}", total <= MixCache.capBytes)
        assertTrue("one of them filled", a.complete || b.complete)
    }

    /**
     * R1: the writer before, stopped but still in its last block, holds its reservation a moment more – the next order's
     * writer waits for it (on its own thread) and fills; it doesn't give up for good.
     */
    @Test fun aStoppedWritersReservationIsWaitedFor() {
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.capBytes = size + size / 2
        val gate = java.util.concurrent.CountDownLatch(1)
        var stopA = false
        val a = MixCache.handle(dir, "wa", fmt, 5000)
        val ta = Thread { MixCache.fill(a, plan(frames = 5000, gate = gate, gateFrom = 1000), { stopA }, block = 500) }.apply { start() }
        val end = System.currentTimeMillis() + 10_000
        while (a.frontier < 1000) { check(System.currentTimeMillis() < end); Thread.sleep(2) }
        a.release(); stopA = true                       // its order went: stopped, but in a block held by the gate
        var got = -1L
        val tb = Thread { got = MixCache.fill(MixCache.handle(dir, "wb", fmt, 5000), plan(frames = 5000), { false }) }.apply { start() }
        Thread.sleep(300)
        gate.countDown(); ta.join(10_000); tb.join(10_000)
        assertEquals("the next order's cache filled", 5000L, got)
    }

    /**
     * Q1: the writer before lets go of its reservation and of its use of the file in one step – the next order's writer,
     * woken by it, never finds the file still in use with no reservation left to wait for.
     */
    @Test fun aStoppedWritersLastUseGoesWithItsReservation() {
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.capBytes = size + size / 2
        val gate = java.util.concurrent.CountDownLatch(1)
        var stopA = false
        val a = MixCache.handle(dir, "la", fmt, 5000)
        // (a moment between the fill's end and its return – as the app's writer thread logging its end)
        MixCache.afterFill = { if (it === a) Thread.sleep(300) }
        try {
            val ta = Thread { MixCache.fill(a, plan(frames = 5000, gate = gate, gateFrom = 4000), { stopA }, block = 500) }.apply { start() }
            val end = System.currentTimeMillis() + 10_000
            while (a.frontier < 4000) { check(System.currentTimeMillis() < end); Thread.sleep(2) }
            a.release(); stopA = true
            var got = -1L
            val tb = Thread { got = MixCache.fill(MixCache.handle(dir, "lb", fmt, 5000), plan(frames = 5000), { false }) }.apply { start() }
            Thread.sleep(200)
            gate.countDown(); ta.join(10_000); tb.join(10_000)
            assertEquals("the next order's cache filled", 5000L, got)
        } finally { MixCache.afterFill = null }
    }

    /** The app's writer adopts the order's use it was given: it goes with the writer's reservation too. */
    @Test fun anAdoptedUseGoesWithTheReservation() {
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.capBytes = size + size / 2
        val gate = java.util.concurrent.CountDownLatch(1)
        var stopA = false
        val a = MixCache.handle(dir, "aa", fmt, 5000)
        MixCache.retain(a)                                  // (the writer's use, taken by the preview before its thread)
        MixCache.afterFill = { if (it === a) Thread.sleep(300) }
        try {
            val ta = Thread { MixCache.fill(a, plan(frames = 5000, gate = gate, gateFrom = 4000), { stopA }, block = 500, adopt = true) }.apply { start() }
            val end = System.currentTimeMillis() + 10_000
            while (a.frontier < 4000) { check(System.currentTimeMillis() < end); Thread.sleep(2) }
            a.release(); stopA = true
            var got = -1L
            val tb = Thread { got = MixCache.fill(MixCache.handle(dir, "ab", fmt, 5000), plan(frames = 5000), { false }) }.apply { start() }
            Thread.sleep(200)
            gate.countDown(); ta.join(10_000); tb.join(10_000)
            assertEquals("the next order's cache filled", 5000L, got)
            assertFalse("the adopted use let go", a.isOpen)
        } finally { MixCache.afterFill = null }
    }

    /** Q2: the cache losing what had been played from it (its file removed, the writer saying so): warming up, then the session behind. */
    @Test fun aCacheThatLosesWhatWasPlayedIsWarmingUp() {
        val p = plan(); val ref = reference(p)
        val h = filled(p, "lose")
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.seek(5_000)
            val head = play(f, 5_000, 300)
            // (cut short below what the play has given – an open finds it so)
            java.io.RandomAccessFile(h.file, "rw").use { it.setLength(MixCache.HEADER + 5_100L * 2 * 4) }
            MixCache.handle(dir, "lose", fmt, p.totalFrames).release()
            assertEquals(5_100L, h.frontier)
            // (what the ring already held from the cache plays out – it was the reference – then nothing more)
            val held = readable(f, 5_300, 2000)
            assertTrue("only what the ring held: $held", held <= 300 + 100)
            val end = System.currentTimeMillis() + 5000
            while (!f.warming && System.currentTimeMillis() < end) { f.read(5_300L + held, 100, FloatArray(200)); Thread.sleep(5) }
            assertTrue("warming while the session behind warms up", f.warming)
            gate.countDown()
            untilTakenOver(f)
            assertEquals(null, f.failed)
            assertArrayEquals(ref.copyOfRange(10_000, 10_600), head, 0f)
        }
    }

    /** Q3: a cache's play that has given all the cache holds, its writer gone: warming up until the session behind takes over. */
    @Test fun aCachePlayAtAFrontierNoOneMovesIsWarmingUp() {
        val p = plan(); val ref = reference(p)
        val h = MixCache.handle(dir, "front", fmt, p.totalFrames)
        MixCache.fill(h, p, { h.frontier >= 6000 }, block = 1000)
        assertEquals(6000L, h.frontier)
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.seek(5_000)
            val head = play(f, 5_000, 1000)
            val end = System.currentTimeMillis() + 5000
            while (!f.warming && System.currentTimeMillis() < end) { f.read(6_000, 100, FloatArray(200)); Thread.sleep(5) }
            assertTrue("warming at the frontier", f.warming)
            gate.countDown()
            untilTakenOver(f)
            assertFalse(f.warming)
            assertArrayEquals(ref.copyOfRange(10_000, 12_000), head, 0f)
            assertArrayEquals(ref.copyOfRange(12_000, 14_000), play(f, 6_000, 1000), 0f)
        }
    }

    /**
     * A cache play that has reached the frontier while its ring still holds sound isn't warming up – a writer still
     * filling keeps going; only once the ring has run dry is it.
     */
    @Test fun aCachePlayWithSoundLeftIsntWarmingUp() {
        val p = plan()
        val h = MixCache.handle(dir, "dry", fmt, p.totalFrames)
        MixCache.fill(h, p, { h.frontier >= 6000 }, block = 1000)
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 1000, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.seek(5_500)
            val end = System.currentTimeMillis() + 5000
            while (f.buffered < 500 && System.currentTimeMillis() < end) Thread.sleep(2)
            assertEquals("the ring holds up to the frontier", 500, f.buffered)
            assertFalse("sound left: not warming", f.warming)
            play(f, 5_500, 500)
            while (!f.warming && System.currentTimeMillis() < end) { f.read(6_000, 100, FloatArray(200)); Thread.sleep(5) }
            assertTrue("run dry at the frontier: warming", f.warming)
            gate.countDown()
            untilTakenOver(f)
        }
    }

    /** R2: a fill paused (the app in the background, an export) checks the disk again when it goes on. */
    @Test fun aPausedFillChecksTheDiskAgain() {
        val p = plan(frames = 20_000)
        val size = MixCache.HEADER + 20_000L * 2 * 4
        var may = false
        MixCache.mayFill = { may }
        MixCache.usable = { size + MixCache.freeReserve }
        try {
            val h = MixCache.handle(dir, "dk", fmt, p.totalFrames)
            val t = Thread { MixCache.fill(h, p, { false }, block = 1000) }.apply { start() }
            Thread.sleep(300)
            MixCache.usable = { MixCache.freeReserve / 2 }   // the disk filled meanwhile
            may = true
            t.join(10_000)
            assertTrue("stopped short of the reserve: ${h.frontier}", h.frontier < p.totalFrames)
        } finally {
            MixCache.usable = { it.usableSpace }
            MixCache.mayFill = { MixCache.foreground && !MixCache.exporting && !MixPreview.anyWarming }
        }
    }

    /** R3: room made by deleting files doesn't hold the registry meanwhile – an order opening or letting go isn't kept waiting. */
    @Test fun deletingForRoomDoesntHoldTheRegistry() {
        val p = plan(frames = 5000)
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.capBytes = size + size / 2
        val old = filled(p, "del-old"); old.release()
        val entered = java.util.concurrent.CountDownLatch(1); val go = java.util.concurrent.CountDownLatch(1)
        MixCache.unlink = { entered.countDown(); go.await(); it.delete() }
        try {
            val t = Thread { MixCache.fill(MixCache.handle(dir, "del-new", fmt, 5000), p, { false }) }.apply { start() }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val other = Thread { MixCache.handle(dir, "del-other", fmt, 5000).release() }.apply { start() }
            other.join(1000)
            val waited = other.isAlive
            go.countDown(); t.join(10_000); other.join(5000)
            assertFalse("an order opening waited for the deleting", waited)
        } finally { MixCache.unlink = { it.delete() }; go.countDown() }
    }

    /** R4: the file removed while it is filled: the writer stops – nothing said filled that isn't there. */
    @Test fun aFileRemovedWhileFilledStopsItsWriter() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val h = MixCache.handle(dir, "gone", fmt, 5000)
        val t = Thread { MixCache.fill(h, plan(frames = 5000, gate = gate, gateFrom = 1000), { false }, block = 500) }.apply { start() }
        val end = System.currentTimeMillis() + 10_000
        while (h.frontier < 1000) { check(System.currentTimeMillis() < end); Thread.sleep(2) }
        h.file.delete()
        gate.countDown(); t.join(10_000)
        assertFalse("complete over a file that isn't there", h.complete)
        assertEquals(0L, h.frontier)
    }

    /** R4: a cache play that finds its file gone gives nothing until the session behind takes over – that is warming up. */
    @Test fun aCachePlayThatMissesIsWarmingUp() {
        val p = plan()
        val h = filled(p, "miss")
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            h.file.delete()
            f.seek(5_000)
            val buf = FloatArray(200)
            val end = System.currentTimeMillis() + 5000
            // (the first read finds the file gone)
            while (System.currentTimeMillis() < end && f.read(5_000, 100, buf) == 0 && !f.warming) Thread.sleep(5)
            assertTrue("warming while the session behind warms up", f.warming)
            gate.countDown()
            untilTakenOver(f)
            assertFalse(f.warming)
        }
    }

    /** Room is never made by deleting a file someone reads. */
    @Test fun aFileInUseIsntDeletedForRoom() {
        val p = plan(frames = 5000)
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.capBytes = size + size / 2
        val a = filled(p, "ua")
        a.file.setLastModified(System.currentTimeMillis() - 60_000)
        val buf = FloatArray(200); assertEquals(100, a.read(0, 100, buf))     // read: in use
        val b = MixCache.handle(dir, "ub", fmt, 5000)
        MixCache.fill(b, p, { false })
        assertTrue("the file in use kept", a.file.exists())
        assertEquals(100, a.read(100, 100, buf))
    }

    /** The disk: a fill leaves the reserve free – too little room on the disk, nothing written. */
    @Test fun aFillLeavesTheDisksReserveFree() {
        val p = plan(frames = 5000)
        val size = MixCache.HEADER + 5000L * 2 * 4
        MixCache.usable = { size + MixCache.freeReserve - 1 }
        try {
            val h = MixCache.handle(dir, "disk", fmt, 5000)
            assertEquals(0L, MixCache.fill(h, p, { false }))
            assertFalse(h.file.exists())
            MixCache.usable = { size + MixCache.freeReserve }
            assertEquals(5000L, MixCache.fill(h, p, { false }))
        } finally { MixCache.usable = { it.usableSpace } }
    }

    /**
     * S7-3: one handle per key while it is used; its read handle closed when the last use is let go – never by an older
     * user while a newer one reads; a use let go reads nothing more.
     */
    @Test fun theReadHandleIsClosedByTheLastUseOnly() {
        val p = plan(frames = 5000)
        val a1 = filled(p, "rh")
        val a2 = MixCache.handle(dir, "rh", fmt, 5000)
        assertTrue("one handle per key", a1 === a2)
        val buf = FloatArray(200)
        a2.read(0, 100, buf)
        assertTrue(a2.isOpen)
        a1.release()                                   // the older user lets go
        assertTrue("still open for the newer", a2.isOpen)
        assertEquals(100, a2.read(100, 100, buf))
        a2.release()                                   // the last
        assertFalse("closed", a2.isOpen)
        try { a2.read(200, 100, buf); org.junit.Assert.fail("a use let go read") } catch (e: java.io.IOException) {}
        assertFalse("not opened again by it", a2.isOpen)
        val a3 = MixCache.handle(dir, "rh", fmt, 5000)
        assertTrue("a new use: a new handle", a3 !== a2)
        assertEquals(100, a3.read(0, 100, buf))
    }

    /** The order's use: a swap lets its old cache go, its close the one it has. */
    @Test fun anOrderLetsGoOfItsCaches() {
        val p = plan(frames = 5000)
        val h1 = filled(p, "o1"); val h2 = filled(p, "o2")
        val e = MixPreview.prepared("oc#1", 1, p, null, h1)
        val buf = FloatArray(20); h1.read(0, 10, buf)
        e.swap(p, h2) {}
        assertFalse("the old one let go", h1.isOpen)
        h2.read(0, 10, buf)
        MixPreview.leave("oc#1")
        assertFalse("the order closed: let go", h2.isOpen)
    }

    /** Playback, seeks and the export go first: a fill waits while it may not go on, and goes on after. */
    @Test fun aFillWaitsWhileItMayNotGoOn() {
        val p = plan(frames = 20_000)
        var may = false
        MixCache.mayFill = { may }
        try {
            val h = MixCache.handle(dir, "wait", fmt, p.totalFrames)
            val t = Thread { MixCache.fill(h, p, { false }, block = 1000) }.apply { start() }
            Thread.sleep(400)
            assertEquals("nothing filled while it may not", 0L, h.frontier)
            may = true
            t.join(10_000)
            assertTrue(h.complete)
        } finally { MixCache.mayFill = { MixCache.foreground && !MixCache.exporting && !MixPreview.anyWarming } }
    }

    /**
     * A → B → A: the first A writer still running (held) when a second A writer starts. One writer per file: what is filled
     * never goes back, and the file ends as the reference.
     */
    @Test fun aSecondWriterOfTheSameFileWaitsForTheFirst() {
        val p = plan(); val ref = reference(p)
        val gate = java.util.concurrent.CountDownLatch(1)
        val h1 = MixCache.handle(dir, "aba", fmt, p.totalFrames)
        // (held at 3.5 s: it has filled 3 s by then, its header said less – every second of sound)
        val first = Thread { MixCache.fill(h1, plan(gate = gate, gateFrom = 3500), { false }, block = 500) }.apply { start() }
        val until = System.currentTimeMillis() + 5000
        while (h1.frontier < 3500 && System.currentTimeMillis() < until) Thread.sleep(2)
        val seen = java.util.Collections.synchronizedList(ArrayList<Long>())
        val h2 = MixCache.handle(dir, "aba", fmt, p.totalFrames)
        val watch = Thread { val end = System.currentTimeMillis() + 3000; while (System.currentTimeMillis() < end) { seen += h2.frontier; Thread.sleep(1) } }.apply { start() }
        val second = Thread { MixCache.fill(h2, p, { false }, block = 1000) }.apply { start() }
        Thread.sleep(300)
        // (the first is held: the second waits for it – it writes nothing meanwhile)
        assertTrue("the second writer waits", second.isAlive)
        assertEquals("nothing written by the second meanwhile", 3500L, h2.frontier)
        gate.countDown()
        first.join(10_000); second.join(10_000); watch.join()
        for (i in 1 until seen.size) assertTrue("what is filled went back: ${seen[i - 1]} → ${seen[i]}", seen[i] >= seen[i - 1])
        assertArrayEquals(ref, fileData(MixCache.handle(dir, "aba", fmt, p.totalFrames), p.totalFrames.toInt()), 0f)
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

    /** Frames readable from [from] within [ms] (polling), at most [cap]. */
    private fun readable(f: MixFeeder, from: Long, cap: Int, ms: Long = 300): Int {
        val b = FloatArray(512); var got = 0; val end = System.currentTimeMillis() + ms
        while (got < cap && System.currentTimeMillis() < end) { val n = f.read(from + got, minOf(256, cap - got), b); if (n > 0) got += n else Thread.sleep(2) }
        return got
    }

    /**
     * A newer seek stops the session behind; a live change while the cache plays stops the cache – the ring plays out what
     * it holds, then nothing until the session behind (which has the change) takes over: the change is heard from there.
     */
    @Test fun aNewerSeekStopsTheSessionBehindAndALiveChangeStopsTheCache() {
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
            assertEquals(-1L, f.handedOverAt)
            bus.post(LiveChange.Param("d", 1, 0, "fb", 0.0f, track = true))
            val more = readable(f, 5_600, 2000)
            assertTrue("after the change only what the ring held: $more", more <= 300 + 100)
            // (the cache stopped with frames still in it: nothing more until the session behind takes over – warming up)
            assertTrue("warming until the session behind takes over", f.warming)
            gate.countDown()
            untilTakenOver(f)
            val later = play(f, 5_600L + more, 1000)
            val old = ref.copyOfRange(((5_600 + more) * 2).toInt(), ((5_600 + more) * 2 + 2000).toInt())
            assertTrue("the change heard from the session", later.indices.any { later[it] != old[it] })
        }
    }

    /** The order's plan and cache replaced while the cache plays (a saved value, an undo): the old cache stops. */
    @Test fun aNewCacheWhileTheOldPlaysStopsTheOld() {
        val p = plan(); val ref = reference(p)
        val h = filled(p, "f6"); val h2 = filled(p, "f6b")
        var cur = h
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 300, block = 100, settleMs = 0, cache = { cur }).use { f ->
            f.seek(5_000)
            play(f, 5_000, 400)
            cur = h2
            val more = readable(f, 5_400, 2000)
            assertTrue("only what the ring held: $more", more <= 400)
            assertTrue("warming until the session behind takes over", f.warming)
            gate.countDown()
            untilTakenOver(f)
            assertArrayEquals(ref.copyOfRange(((5_400 + more) * 2).toInt(), ((5_400 + more) * 2 + 1000).toInt()), play(f, 5_400L + more, 500), 0f)
        }
    }

    /**
     * The handover's race: a cache block read before the session behind froze its handover and published after must not
     * go in – the session takes over exactly where it froze it (with a block cut short at the end of what is filled).
     */
    @Test fun aCacheBlockAfterTheHandoverIsFrozenDoesntGoIn() {
        val p = plan(); val ref = reference(p)
        val part = MixCache.handle(dir, "f7", fmt, p.totalFrames).also { h -> MixCache.fill(h, p, { h.frontier >= 16_050 }, block = 50) }
        assertEquals(16_050, part.frontier)
        MixFeeder(plan(), aheadFrames = 300, block = 100, settleMs = 0, cache = { part }).use { f ->
            f.beforeCachePublish = { from, n -> if (n < 100) { val end = System.currentTimeMillis() + 5000; while (f.handedOverAt < 0 && System.currentTimeMillis() < end) Thread.sleep(1) } }
            f.seek(15_500)
            val got = play(f, 15_500, 2500)
            assertArrayEquals(ref.copyOfRange(31_000, 36_000), got, 0f)
        }
    }

    /** The feeder failing while the cache plays: the session behind stops and closes – nothing handed over to nobody. */
    @Test fun theFeederFailingWhileTheCachePlaysLeavesNothingOpen() {
        val p = plan()
        val h = filled(p, "f8")
        val closes = java.util.concurrent.atomic.AtomicInteger()
        val gate = java.util.concurrent.CountDownLatch(1)
        var calls = 0
        MixFeeder(plan(gate = gate, closes = closes), aheadFrames = 300, block = 100, settleMs = 0, cache = { if (++calls > 6) error("the order's cache broke") else h }).use { f ->
            f.seek(5_000)
            val end = System.currentTimeMillis() + 5000
            var at = 5_000L
            while (f.failed == null && System.currentTimeMillis() < end) { at += readable(f, at, 100, 20) }
            assertTrue("failed", f.failed != null)
            gate.countDown()
            val until = System.currentTimeMillis() + 5000
            while (closes.get() < 3 && System.currentTimeMillis() < until) Thread.sleep(5)
            Thread.sleep(200)
            assertEquals("the session behind closed its 3 chains", 3, closes.get())
            assertEquals("never handed over", -1L, f.handedOverAt)
        }
    }

    /**
     * S7-2: the cache's file removed while the session behind compares what it renders with it: a cache miss – the session
     * goes on and takes over, nothing fails.
     */
    @Test fun aCacheFileRemovedWhileComparingIsntAFailure() {
        val p = plan(); val ref = reference(p)
        val h = filled(p, "cmp")
        val gate = java.util.concurrent.CountDownLatch(1)
        MixFeeder(plan(gate = gate), aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.beforeCompare = { if (h.file.exists()) h.file.delete() }
            f.seek(5_000)
            val head = play(f, 5_000, 300)
            gate.countDown()
            untilTakenOver(f)
            val rest = play(f, 5_300, 2000)
            assertEquals(null, f.failed)
            assertArrayEquals(ref.copyOfRange(10_000, 10_600), head, 0f)
            assertArrayEquals(ref.copyOfRange(10_600, 14_600), rest, 0f)
        }
    }

    /** A cache file removed by the system: the feeder doesn't fail – the session behind takes over; the file is filled anew right. */
    @Test fun aCacheFileRemovedIsntAFailure() {
        val p = plan(); val ref = reference(p)
        val h = filled(p, "f9")
        h.file.delete()
        MixFeeder(plan(), aheadFrames = 300, block = 100, settleMs = 0, cache = { h }).use { f ->
            f.seek(5_000)
            assertArrayEquals(ref.copyOfRange(10_000, 12_000), play(f, 5_000, 1000), 0f)
            assertEquals(null, f.failed)
        }
        val again = MixCache.handle(dir, "f9", fmt, p.totalFrames)
        assertEquals("what this process knew checked against the file", 0L, again.frontier)
        MixCache.fill(again, p, { false })
        assertArrayEquals(ref, fileData(again, p.totalFrames.toInt()), 0f)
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
