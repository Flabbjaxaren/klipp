package se.gendut.klipp.engine.mix

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AfxSnap
import java.nio.ByteBuffer

/**
 * The native adapter's contract around the JNI (a fake native here; the real library is tested on the phone and in
 * rust/src/tests.rs f68_*): nothing fails quietly, the chain is reset once before its first audio, a parameter's
 * replaced value is read back, and the chain is freed once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NativeDspTest {
    private class Fake(var loaded: Boolean = true, var made: Long = 7, var lat: Int = 5, var ok: Boolean = true, var missing: Int = 0) : NativeFx {
        val calls = ArrayList<String>()
        val params = HashMap<Pair<Int, String>, Double>().apply { put(2 to "feedback", 50.0) }
        override fun loaded() = loaded
        override fun create(json: String): Long { calls += "create $json"; return made }
        override fun latency(fx: Long, rate: Int): Int { calls += "latency $rate"; if (lat < 0) throw IllegalStateException("latency"); return lat }
        override fun missing(fx: Long, rate: Int): Int { calls += "missing $rate"; return missing }
        override fun reset(fx: Long) { calls += "reset" }
        override fun process(fx: Long, buf: ByteBuffer, frames: Int, channels: Int, rate: Int): Boolean {
            calls += "process $frames×$channels@$rate"
            if (!ok) return false
            val f = buf.asFloatBuffer()
            for (i in 0 until frames * channels) f.put(i, f.get(i) * 2f)
            return true
        }
        override fun get(fx: Long, index: Int, param: String) = params[index to param] ?: Double.NaN
        override fun set(fx: Long, index: Int, param: String, value: Double): Boolean {
            if (!params.containsKey(index to param)) return false
            params[index to param] = value; return true
        }
        override fun free(fx: Long) { calls += "free" }
    }

    private val st = TrackFormat(48000, 2)
    private val echo = listOf(AfxSnap(2, "delay", true, mapOf("feedback" to 50.0)))

    @Test fun noEffectsOnIsNoChain() {
        val f = Fake()
        assertNull(NativeDsp.of(listOf(AfxSnap(0, "delay", false, emptyMap())), st, f))
        assertNull(NativeDsp.of(emptyList(), st, f))
        assertTrue(f.calls.isEmpty())
    }

    @Test fun nothingFailsQuietly() {
        try { NativeDsp.of(echo, st, Fake(loaded = false)); fail("no library") } catch (e: IllegalStateException) {}
        try { NativeDsp.of(echo, st, Fake(made = 0)); fail("no chain") } catch (e: IllegalStateException) {}
        try { NativeDsp.of(echo, TrackFormat(48000, 6), Fake()); fail("6 channels") } catch (e: IllegalArgumentException) {}
        val bad = Fake(lat = -1)
        try { NativeDsp.of(echo, st, bad); fail("latency failed") } catch (e: IllegalStateException) {}
        assertEquals("a chain made and then failed is freed", "free", bad.calls.last())
        val half = Fake(missing = 1)
        try { NativeDsp.of(echo, st, half); fail("a chain without all its effects") } catch (e: IllegalStateException) {}
        assertEquals("… is freed too", "free", half.calls.last())
        val f = Fake(ok = false)
        val d = NativeDsp.of(echo, st, f)!!
        try { d.process(FloatArray(20), 10); fail("a failed call passed the audio through") } catch (e: IllegalStateException) {}
        d.close()
    }

    @Test fun configuredOnceResetOnceProcessedInPlace() {
        val f = Fake()
        val d = NativeDsp.of(echo, st, f)!!
        assertEquals(5, d.latency)
        val a = FloatArray(20) { it.toFloat() }
        d.process(a, 10)
        assertEquals(19f * 2, a[19])
        val big = FloatArray(10000 * 2) { 1f }
        d.process(big, 10000)
        assertEquals(2f, big[19999])
        assertEquals(listOf("latency 48000", "missing 48000", "reset", "process 10×2@48000", "process 10000×2@48000"), f.calls.drop(1))
    }

    @Test fun aParametersReplacedValueIsReadBack() {
        val f = Fake()
        val d = NativeDsp.of(echo, st, f)!!
        assertEquals(50f, d.setParam(2, "feedback", 20f))
        assertEquals(20f, d.setParam(2, "feedback", 50f))
        assertNull(d.setParam(2, "nothing", 1f))
        assertNull(d.setParam(3, "feedback", 1f))
    }

    @Test fun freedOnce() {
        val f = Fake()
        val d = NativeDsp.of(echo, st, f)!!
        d.close(); d.close()
        assertEquals(1, f.calls.count { it == "free" })
        try { d.process(FloatArray(2), 1); fail("used after close") } catch (e: IllegalStateException) {}
    }

    @Test fun latencyBounds() {
        for (n in listOf(-1, 0, 480_000, 480_001)) {
            val f = Fake()
            val x = object : NativeFx by f { override fun latency(fx: Long, rate: Int) = n }
            if (n in 0..480_000) NativeDsp.of(echo, st, x)!!.use { assertEquals(n, it.latency) }
            else assertThrows(IllegalStateException::class.java) { NativeDsp.of(echo, st, x) }
            assertEquals(1, f.calls.count { it == "free" })
        }
    }

    @Test fun channelCounts() {
        for (c in 1..2) NativeDsp.of(echo, TrackFormat(48000, c), Fake())!!.close()
        for (c in listOf(3, 8)) {
            val f = Fake()
            assertThrows(IllegalArgumentException::class.java) { NativeDsp.of(echo, TrackFormat(48000, c), f) }
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test fun cleanupKeepsPrimaryError() {
        val first = IllegalStateException("latency")
        val second = IllegalStateException("free")
        val x = object : NativeFx by Fake() {
            override fun latency(fx: Long, rate: Int): Int = throw first
            override fun free(fx: Long): Unit = throw second
        }
        val e = assertThrows(IllegalStateException::class.java) { NativeDsp.of(echo, st, x) }
        assertSame(first, e)
        assertSame(second, e.suppressed.single())
    }

    @Test fun failedFreeIsNotRepeatedAndClosedRejectsSet() {
        var frees = 0
        var access = 0
        val x = object : NativeFx by Fake() {
            override fun free(fx: Long) { frees++; error("free") }
            override fun get(fx: Long, index: Int, param: String): Double { access++; return 50.0 }
            override fun set(fx: Long, index: Int, param: String, value: Double): Boolean { access++; return true }
        }
        val d = NativeDsp.of(echo, st, x)!!
        assertThrows(IllegalStateException::class.java) { d.close() }
        d.close()
        assertThrows(IllegalStateException::class.java) { d.setParam(2, "feedback", 1f) }
        assertEquals(1, frees)
        assertEquals(0, access)
    }

    @Test fun rejectedOrFailedSetLeavesAudio() {
        for (throws in listOf(false, true)) {
            val f = Fake()
            val x = object : NativeFx by f {
                override fun set(fx: Long, index: Int, param: String, value: Double): Boolean =
                    if (throws) error("set") else false
                override fun process(fx: Long, buf: ByteBuffer, frames: Int, channels: Int, rate: Int): Boolean {
                    val b = buf.asFloatBuffer()
                    val g = f.params.getValue(2 to "feedback").toFloat() / 25f
                    for (i in 0 until frames * channels) b.put(i, b.get(i) * g)
                    return true
                }
            }
            NativeDsp.of(echo, st, x)!!.use { d ->
                if (throws) assertThrows(IllegalStateException::class.java) { d.setParam(2, "feedback", 1f) }
                else assertNull(d.setParam(2, "feedback", 1f))
                val a = floatArrayOf(1f, 2f)
                d.process(a, 1)
                assertArrayEquals(floatArrayOf(2f, 4f), a, 0f)
            }
        }
    }

    @Test fun emptyBlockDoesNotStartChain() {
        val f = Fake()
        NativeDsp.of(echo, st, f)!!.use { d ->
            d.process(FloatArray(0), 0)
            assertTrue("reset" !in f.calls)
            d.process(FloatArray(2), 1)
            assertEquals(listOf("reset", "process 1×2@48000"), f.calls.takeLast(2))
        }
    }
}
